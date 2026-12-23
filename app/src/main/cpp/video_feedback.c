/*
 * EvenSteven #819 - key-frame recovery when the peer did not negotiate RTCP
 * feedback.
 *
 * After packet loss the decoder needs a new key frame. Linphone sends an RTCP
 * PLI only when the SDP answer carried a=rtcp-fb; otherwise it only sends SIP
 * INFO (RFC 5168). Many B2BUAs answer that INFO with 200 and drop it, while
 * they do relay a received PLI (Asterisk: res_rtp_asterisk.c turns PSFB PLI
 * into AST_CONTROL_VIDUPDATE without looking at the SDP). So on such calls this
 * file adds a PLI. The SIP INFO of the SDK is unchanged.
 *
 * RFC 4585 section 6.3.1.1: "With the Picture Loss Indication message, a
 * decoder informs the encoder about the loss of an undefined amount of coded
 * video data belonging to one or more pictures."
 *
 * Deliberate deviation: RFC 4585 section 4.2 says offerer and answerer "MUST
 * only use feedback mechanisms negotiated in this way". Here nothing was
 * negotiated. It is safe towards a peer that does not know PLI:
 *   RFC 3550 section 6.1: "An implementation SHOULD ignore incoming RTCP
 *   packets with types unknown to it."
 *   RFC 4585 section 5: "AVP senders will receive RTCP feedback packets from
 *   AVPF receivers and ignore these packets."
 * The packet stays a full compound one (RFC 3550 section 6.1: "all RTCP packets
 * MUST be sent in a compound packet of at least two individual packets").
 *
 * Threading: arm and refresh run on the Core thread, and so does the decoder
 * callback (asynchronous MSFilter notification, delivered by the Core's event
 * queue). The SDK sends its own negotiated PLI from that same callback path.
 */

#include "tap_internal.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#define LOG_TAG "EvenStevenVideoFb"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

/* Results, mirrored in LinphoneEngine.kt. */
#define VFB_ARMED 1
#define VFB_NEGOTIATED 0
#define VFB_NO_STREAM (-1)
#define VFB_UNAVAILABLE (-2)

#if defined(__LP64__)

/* linphone-sdk 5.4.129, LP64: tests/video_stream_offsets_probe.c. */
#define VFB_MEDIA_STREAM_DECODER_OFFSET 96u
#define VFB_MEDIA_STREAM_FACTORY_OFFSET 224u
#define VFB_STREAM_TYPE_VIDEO 1
#define VFB_STREAM_STARTED 2
#define VFB_DECODING_ERRORS 0x40050000u /* MS_VIDEO_DECODER_DECODING_ERRORS */

/* ortp/payloadtype.h, RtpProfile: name, then payload[128]. */
#define VFB_FLAG_RTCP_FEEDBACK (1 << 2)
#define VFB_FEATURE_PLI (1u << 1)
#define VFB_MAX_PAYLOADS 128
typedef struct {
	unsigned char features;
	unsigned char rpsi_compatibility;
	uint16_t trr_interval;
} VfbAvpf;
typedef struct {
	int type;
	int clock_rate;
	char bits_per_sample;
	char *zero_pattern;
	int pattern_length;
	int normal_bitrate;
	char *mime_type;
	int channels;
	char *recv_fmtp;
	char *send_fmtp;
	VfbAvpf avpf;
	int flags;
	void *user_data;
} VfbPayloadType;
typedef struct {
	char *name;
	VfbPayloadType *payload[VFB_MAX_PAYLOADS];
} VfbProfile;
_Static_assert(offsetof(VfbPayloadType, mime_type) == 32, "ortp PayloadType layout");
_Static_assert(offsetof(VfbPayloadType, avpf) == 64, "ortp PayloadType layout");
_Static_assert(offsetof(VfbPayloadType, flags) == 68, "ortp PayloadType layout");
_Static_assert(sizeof(VfbPayloadType) == 80, "ortp PayloadType layout");

/* RFC 4585 section 5: with AVP entities in the session "T_rr_interval SHOULD be
 * set to five seconds". It is also what the session uses without AVPF. */
#define VFB_TRR_INTERVAL_MS 5000

/* One request per lost picture is enough; the repeat covers a lost PLI. */
#define VFB_MIN_INTERVAL_MS 500

static void *(*p_call_get_stream)(void *, int);
static int (*p_stream_state)(void *);
static void *(*p_stream_rtp)(void *);
static void (*p_stream_send_vfu)(void *);
static void (*p_add_notify)(MSFilter *, MSFilterNotifyFunc, void *, bool_t);
static void (*p_remove_notify)(MSFilter *, MSFilterNotifyFunc, void *);
static VfbProfile *(*p_send_profile)(void *);
static int (*p_send_pt)(void *);
static bool_t (*p_avpf_enabled)(void *);
static bool_t (*p_has_fb)(void *);
static void (*p_send_pli)(void *);
static void (*p_send_regular)(void *, uint64_t);
/* The clock of the oRTP RTCP scheduler (CLOCK_BOOTTIME on Android). */
static uint64_t (*p_now_ms)(void);

static int load_symbols(void) {
	static int state; /* 0 = not tried, 1 = ok, -1 = failed */
	if (state != 0) return state == 1;
	void *linphone = dlopen("liblinphone.so", RTLD_NOW | RTLD_LOCAL);
	void *ms2 = dlopen("libmediastreamer2.so", RTLD_NOW | RTLD_LOCAL);
	void *ortp = dlopen("libortp.so", RTLD_NOW | RTLD_LOCAL);
	void *bctoolbox = dlopen("libbctoolbox.so", RTLD_NOW | RTLD_LOCAL);
	state = -1;
	if (linphone == NULL || ms2 == NULL || ortp == NULL || bctoolbox == NULL) return 0;
	const struct {
		void *lib;
		const char *name;
		void **out;
	} symbols[] = {
	    {linphone, "linphone_call_get_stream", (void **)&p_call_get_stream},
	    {ms2, "media_stream_get_state", (void **)&p_stream_state},
	    {ms2, "media_stream_get_rtp_session", (void **)&p_stream_rtp},
	    {ms2, "video_stream_send_vfu", (void **)&p_stream_send_vfu},
	    {ms2, "ms_filter_add_notify_callback", (void **)&p_add_notify},
	    {ms2, "ms_filter_remove_notify_callback", (void **)&p_remove_notify},
	    {ortp, "rtp_session_get_send_profile", (void **)&p_send_profile},
	    {ortp, "rtp_session_get_send_payload_type", (void **)&p_send_pt},
	    {ortp, "rtp_session_avpf_enabled", (void **)&p_avpf_enabled},
	    {ortp, "rtp_session_has_fb_packets_to_send", (void **)&p_has_fb},
	    {ortp, "rtp_session_send_rtcp_fb_pli", (void **)&p_send_pli},
	    {ortp, "rtp_session_send_regular_rtcp_packet_and_reschedule", (void **)&p_send_regular},
	    {bctoolbox, "bctbx_get_cur_time_ms", (void **)&p_now_ms},
	};
	for (size_t i = 0; i < sizeof(symbols) / sizeof(symbols[0]); i++) {
		*symbols[i].out = dlsym(symbols[i].lib, symbols[i].name);
		if (*symbols[i].out == NULL) {
			LOGW("symbol missing name=%s category=unavailable", symbols[i].name);
			return 0;
		}
	}
	state = 1;
	return 1;
}

/* The video payload type in use; NULL when it does not look like one. */
static VfbPayloadType *video_payload(void *session) {
	VfbProfile *profile = p_send_profile(session);
	int number = p_send_pt(session);
	if (profile == NULL || number < 0 || number >= VFB_MAX_PAYLOADS) return NULL;
	VfbPayloadType *pt = profile->payload[number];
	/* All RTP video formats use a 90 kHz clock; also an ABI check. */
	if (pt == NULL || pt->clock_rate != 90000 || pt->mime_type == NULL) return NULL;
	return pt;
}

/*
 * oRTP builds a PLI only while the payload type says RTCP feedback is on. Turn
 * that on for this one packet, so that nothing else in the SDK (its SIP INFO
 * path, the decoder, the RTCP interval) sees a feedback session.
 */
static int send_pli(void *session) {
	VfbPayloadType *pt = video_payload(session);
	if (pt == NULL) return 0;
	const VfbAvpf saved_avpf = pt->avpf;
	const int saved_flags = pt->flags;
	pt->avpf.features |= VFB_FEATURE_PLI;
	pt->avpf.trr_interval = VFB_TRR_INTERVAL_MS;
	pt->flags |= VFB_FLAG_RTCP_FEEDBACK;
	int sent = p_avpf_enabled(session) != 0;
	if (sent) {
		p_send_pli(session);
		/* Only the first PLI of a session leaves at once; the SDK queues the
		 * rest for the next report, up to 5 s away. Send that report now. */
		if (p_has_fb(session)) p_send_regular(session, p_now_ms());
	}
	pt->flags = saved_flags;
	pt->avpf = saved_avpf;
	return sent;
}

/* Rate limit per stream. Core thread only. */
static struct {
	void *stream;
	uint64_t last_ms;
	unsigned count;
} g_sent[4];

static void on_decoder_event(void *stream, MSFilter *decoder, unsigned int id, void *arg) {
	(void)decoder;
	(void)arg;
	if (id != VFB_DECODING_ERRORS) return;
	void *session = p_stream_rtp(stream);
	/* Negotiated meanwhile (re-INVITE): the SDK sends its own PLI. */
	if (session == NULL || p_avpf_enabled(session)) return;
	const uint64_t now = p_now_ms();
	size_t slot = 0;
	for (size_t i = 0; i < sizeof(g_sent) / sizeof(g_sent[0]); i++) {
		if (g_sent[i].stream == stream) {
			slot = i;
			break;
		}
		if (g_sent[i].last_ms < g_sent[slot].last_ms) slot = i;
	}
	if (g_sent[slot].stream != stream) {
		g_sent[slot].stream = stream;
		g_sent[slot].last_ms = 0;
		g_sent[slot].count = 0;
	}
	if (g_sent[slot].last_ms != 0 && now - g_sent[slot].last_ms < VFB_MIN_INTERVAL_MS) return;
	g_sent[slot].last_ms = now;
	if (send_pli(session)) LOGI("key frame requested rtcp=pli count=%u", ++g_sent[slot].count);
}

/* The running video stream of a call, or NULL. */
static void *running_video(jlong call_ptr) {
	void *stream = p_call_get_stream((void *)(intptr_t)call_ptr, VFB_STREAM_TYPE_VIDEO);
	if (stream == NULL || p_stream_state(stream) != VFB_STREAM_STARTED) return NULL;
	return stream;
}

static int arm(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return VFB_UNAVAILABLE;
	void *stream = running_video(call_ptr);
	if (stream == NULL) return VFB_NO_STREAM;
	void *session = p_stream_rtp(stream);
	MSFilter *decoder = *(MSFilter **)((char *)stream + VFB_MEDIA_STREAM_DECODER_OFFSET);
	MSFactory *factory = *(MSFactory **)((char *)stream + VFB_MEDIA_STREAM_FACTORY_OFFSET);
	if (session == NULL || decoder == NULL) return VFB_NO_STREAM;
	if (p_avpf_enabled(session)) return VFB_NEGOTIATED;
	/* ABI self-check: a real filter of this factory, and a video payload. */
	if (factory == NULL || decoder->factory != factory || video_payload(session) == NULL) {
		return VFB_UNAVAILABLE;
	}
	/* The stream and its decoder are new after a re-INVITE or hold; on the same
	 * decoder remove first, so there is never more than one callback. */
	p_remove_notify(decoder, on_decoder_event, stream);
	p_add_notify(decoder, on_decoder_event, stream, 0);
	return VFB_ARMED;
}

static int refresh(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return VFB_UNAVAILABLE;
	void *stream = running_video(call_ptr);
	if (stream == NULL) return VFB_NO_STREAM;
	void *session = p_stream_rtp(stream);
	if (session == NULL) return VFB_NO_STREAM;
	if (p_avpf_enabled(session)) return VFB_NEGOTIATED;
	p_stream_send_vfu(stream);
	return VFB_ARMED;
}

#else /* 32-bit layouts are not derived: SIP INFO only, as before. */

static int arm(jlong call_ptr) {
	(void)call_ptr;
	return VFB_UNAVAILABLE;
}

static int refresh(jlong call_ptr) {
	(void)call_ptr;
	return VFB_UNAVAILABLE;
}

#endif

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeArmKeyFrameRequests(JNIEnv *env,
                                                                                               jobject thiz,
                                                                                               jlong call_ptr) {
	(void)env;
	(void)thiz;
	return arm(call_ptr);
}

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSendKeyFrame(JNIEnv *env, jobject thiz,
                                                                                         jlong call_ptr) {
	(void)env;
	(void)thiz;
	return refresh(call_ptr);
}
