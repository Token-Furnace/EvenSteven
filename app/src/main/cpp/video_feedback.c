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
 * Threading: refresh() runs on an Android mainHandler runnable (main/UI
 * thread, scheduleVideoStatsLog). arm() and unarm() run on the call-state
 * listener thread. on_decoder_event() runs asynchronously on the mediastreamer2
 * event-queue pump thread. The SDK may send its own negotiated PLI from that
 * same callback path. g_sent and the armed registry are therefore accessed from
 * more than one thread; access is serialized with a single mutex. arm() holds
 * that mutex across the SDK remove/add: the notify functions do not invoke the
 * callback synchronously, so this cannot deadlock. unarm() touches no SDK
 * symbol at all, so it cannot race the SDK notify list and never removes a
 * decoder that may already be destroyed. A callback that survives unarm drops
 * in armed_find_locked(); ms_filter_destroy() removes it from the SDK list. The
 * registry/unarm check narrows the stale-callback window but does not close it
 * (the callback thread and the Kotlin call-end thread can still race; a full
 * fix would serialize on the media ticker).
 */

#include "tap_internal.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <sys/prctl.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define LOG_TAG "EvenStevenVideoFb"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

/* Results, mirrored in LinphoneEngine.kt. */
#define VFB_ARMED 1
#define VFB_NEGOTIATED 0
#define VFB_NO_STREAM (-1)
#define VFB_UNAVAILABLE (-2)

/* Common SDK symbols needed by refresh() on both ABIs and by arm() on LP64. */
static void *(*p_call_get_stream)(void *, int);
static int (*p_stream_state)(void *);
static void *(*p_stream_rtp)(void *);
static void (*p_stream_send_vfu)(void *);
static bool_t (*p_avpf_enabled)(void *);

/* linphone-sdk 5.4.129, LP64: tests/video_stream_offsets_probe.c. */
#if defined(__LP64__)
#define VFB_MEDIA_STREAM_DECODER_OFFSET 96u
#define VFB_MEDIA_STREAM_FACTORY_OFFSET 224u
#endif
#define VFB_STREAM_TYPE_VIDEO 1
#define VFB_STREAM_STARTED 2
#define VFB_DECODING_ERRORS 0x40050000u /* MS_VIDEO_DECODER_DECODING_ERRORS */

#if defined(__LP64__)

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

static void (*p_add_notify)(MSFilter *, MSFilterNotifyFunc, void *, bool_t);
static void (*p_remove_notify)(MSFilter *, MSFilterNotifyFunc, void *);
static VfbProfile *(*p_send_profile)(void *);
static int (*p_send_pt)(void *);
static bool_t (*p_has_fb)(void *);
static void (*p_send_pli)(void *);
static void (*p_send_regular)(void *, uint64_t);
/* The clock of the oRTP RTCP scheduler (CLOCK_BOOTTIME on Android). */
static uint64_t (*p_now_ms)(void);
/*
 * Optional: present in newer oRTP builds. When available we prefer it over the
 * raw struct feature test so layout drift fails closed instead of misreading.
 */
static bool_t (*p_avpf_feature_enabled)(void *, unsigned char);

#endif /* __LP64__ */

static pthread_mutex_t g_load_lock = PTHREAD_MUTEX_INITIALIZER;
#if defined(__LP64__)
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
#endif

static int load_symbols(void) {
	static int state; /* 0 = not tried, 1 = ok, -1 = failed */
	pthread_mutex_lock(&g_load_lock);
	if (state != 0) {
		pthread_mutex_unlock(&g_load_lock);
		return state == 1;
	}
	void *linphone = dlopen("liblinphone.so", RTLD_NOW | RTLD_LOCAL);
	void *ms2 = dlopen("libmediastreamer2.so", RTLD_NOW | RTLD_LOCAL);
	void *ortp = dlopen("libortp.so", RTLD_NOW | RTLD_LOCAL);
#if defined(__LP64__)
	void *bctoolbox = dlopen("libbctoolbox.so", RTLD_NOW | RTLD_LOCAL);
#endif
	state = -1;
#if defined(__LP64__)
	if (linphone == NULL || ms2 == NULL || ortp == NULL || bctoolbox == NULL) {
		pthread_mutex_unlock(&g_load_lock);
		return 0;
	}
#else
	if (linphone == NULL || ms2 == NULL || ortp == NULL) {
		pthread_mutex_unlock(&g_load_lock);
		return 0;
	}
#endif
	const struct {
		void *lib;
		const char *name;
		void **out;
	} symbols[] = {
	    {linphone, "linphone_call_get_stream", (void **)&p_call_get_stream},
	    {ms2, "media_stream_get_state", (void **)&p_stream_state},
	    {ms2, "media_stream_get_rtp_session", (void **)&p_stream_rtp},
	    {ms2, "video_stream_send_vfu", (void **)&p_stream_send_vfu},
	    {ortp, "rtp_session_avpf_enabled", (void **)&p_avpf_enabled},
#if defined(__LP64__)
	    {ms2, "ms_filter_add_notify_callback", (void **)&p_add_notify},
	    {ms2, "ms_filter_remove_notify_callback", (void **)&p_remove_notify},
	    {ortp, "rtp_session_get_send_profile", (void **)&p_send_profile},
	    {ortp, "rtp_session_get_send_payload_type", (void **)&p_send_pt},
	    {ortp, "rtp_session_has_fb_packets_to_send", (void **)&p_has_fb},
	    {ortp, "rtp_session_send_rtcp_fb_pli", (void **)&p_send_pli},
	    {ortp, "rtp_session_send_regular_rtcp_packet_and_reschedule", (void **)&p_send_regular},
	    {bctoolbox, "bctbx_get_cur_time_ms", (void **)&p_now_ms},
#endif
	};
	for (size_t i = 0; i < sizeof(symbols) / sizeof(symbols[0]); i++) {
		*symbols[i].out = dlsym(symbols[i].lib, symbols[i].name);
		if (*symbols[i].out == NULL) {
			LOGW("symbol missing name=%s category=unavailable", symbols[i].name);
			pthread_mutex_unlock(&g_load_lock);
			return 0;
		}
	}
#if defined(__LP64__)
	/* Optional: never in the all-or-nothing table. */
	p_avpf_feature_enabled =
	    (bool_t (*)(void *, unsigned char))dlsym(ortp, "rtp_session_avpf_payload_type_feature_enabled");
#endif
	state = 1;
	pthread_mutex_unlock(&g_load_lock);
	return 1;
}

/* The running video stream of a call, or NULL. */
static void *running_video(jlong call_ptr) {
	void *stream = p_call_get_stream((void *)(intptr_t)call_ptr, VFB_STREAM_TYPE_VIDEO);
	if (stream == NULL || p_stream_state(stream) != VFB_STREAM_STARTED) return NULL;
	return stream;
}

#if defined(__LP64__)

/* The video payload type in use; NULL when it does not look like one. */
static VfbPayloadType *video_payload(void *session) {
	VfbProfile *profile = p_send_profile(session);
	int number = p_send_pt(session);
	if (profile == NULL || number < 0 || number >= VFB_MAX_PAYLOADS) return NULL;
	VfbPayloadType *pt = profile->payload[number];
	/* All RTP video formats use a 90 kHz clock; also an ABI plausibility check. */
	if (pt == NULL || pt->clock_rate != 90000 || pt->mime_type == NULL) return NULL;
	return pt;
}

/*
 * PLI feature gate (task a): rtcp_session_avpf_enabled() is true when ANY RTCP
 * feedback was negotiated, but oRTP builds a PLI only while the payload type's
 * PLI feature bit is set. Negotiated AVPF without PLI (e.g. nack only) must not
 * stand down: we still need to arm/send PLI ourselves.
 *
 * Prefer the SDK helper when exported (optional dlsym) so an ABI/layout drift
 * fails closed instead of misreading the struct. Fall back to the verified
 * struct feature bit (PAYLOAD_TYPE_AVPF_PLI == 1u << 1) when absent.
 */
static int pli_feature(void *session) {
	if (p_avpf_feature_enabled != NULL) {
		return p_avpf_feature_enabled(session, (unsigned char)VFB_FEATURE_PLI) ? 1 : 0;
	}
	VfbPayloadType *pt = video_payload(session);
	return (pt != NULL && (pt->avpf.features & VFB_FEATURE_PLI) != 0) ? 1 : 0;
}

/* Negotiated for PLI specifically (avpf on AND PLI feature present). */
static int negotiated_for_pli(void *session) {
	return p_avpf_enabled(session) && pli_feature(session);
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
	/*
	 * Gate on the PLI feature being buildable after the temporary mutation.
	 * Keep the proven avpf_enabled() check (lab logs show this fires on this
	 * branch; B1 is not dead). On an AVP session the mutation makes the session
	 * look AVPF-capable for this one packet; on a negotiated-PLI session we
	 * never reach here (the callers stand down via negotiated_for_pli()).
	 */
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

/* Rate limit per stream. Access serialized with g_lock. */
static struct {
	void *stream;
	uint64_t last_ms;
	unsigned count;
} g_sent[16];

/* Small armed registry (one per call). Access serialized with g_lock. */
#define VFB_MAX_ARMED 16
typedef struct {
	jlong call;
	void *stream;
	MSFilter *decoder;
} VfbArmed;
static VfbArmed g_armed[VFB_MAX_ARMED];

static int armed_find_locked(void *stream) {
	for (size_t i = 0; i < VFB_MAX_ARMED; i++) {
		if (g_armed[i].stream == stream && g_armed[i].stream != NULL) return 1;
	}
	return 0;
}

static int armed_find_call_locked(jlong call) {
	for (size_t i = 0; i < VFB_MAX_ARMED; i++) {
		if (g_armed[i].call == call && g_armed[i].call != 0) return (int)i;
	}
	return -1;
}

static int armed_record_locked(jlong call, void *stream, MSFilter *decoder) {
	int idx = armed_find_call_locked(call);
	if (idx < 0) {
		/* Reuse a free slot; do not evict a live entry. */
		for (size_t i = 0; i < VFB_MAX_ARMED; i++) {
			if (g_armed[i].call == 0 && g_armed[i].stream == NULL && g_armed[i].decoder == NULL) {
				idx = (int)i;
				break;
			}
		}
	}
	if (idx < 0) return 0; /* full: fail closed, do not arm */
	g_armed[idx].call = call;
	g_armed[idx].stream = stream;
	g_armed[idx].decoder = decoder;
	return 1;
}

static void armed_clear_locked(size_t idx) {
	g_armed[idx].call = 0;
	g_armed[idx].stream = NULL;
	g_armed[idx].decoder = NULL;
}

static void log_thread_name(char *buf, size_t size) {
	/* bionic has no pthread_getname_np; PR_GET_NAME is the Android way. */
	buf[0] = '?';
	buf[1] = '\0';
	if (size < 2 || prctl(PR_GET_NAME, buf, size) != 0 || buf[0] == '\0') {
		buf[0] = '?';
		buf[1] = '\0';
	}
}

static void on_decoder_event(void *stream, MSFilter *decoder, unsigned int id, void *arg) {
	(void)decoder;
	(void)arg;
	if (id != VFB_DECODING_ERRORS) return;
	pthread_mutex_lock(&g_lock);
	/*
	 * Narrow stale-callback window: only act when this stream is still armed.
	 * This is not a lock against the media ticker; the callback thread and the
	 * Kotlin call-end thread can still race (a full fix would serialize on the
	 * media ticker). If not armed, drop the event.
	 */
	if (!armed_find_locked(stream)) {
		pthread_mutex_unlock(&g_lock);
		return;
	}
	void *session = p_stream_rtp(stream);
	/* Negotiated PLI meanwhile (re-INVITE/feature present): the SDK handles it. */
	if (session == NULL || negotiated_for_pli(session)) {
		pthread_mutex_unlock(&g_lock);
		return;
	}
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
	if (g_sent[slot].last_ms != 0 && now - g_sent[slot].last_ms < VFB_MIN_INTERVAL_MS) {
		pthread_mutex_unlock(&g_lock);
		return;
	}
	/* Attempt the send while holding the lock (protects payload mutation). */
	int ok = send_pli(session);
	char tname[32];
	if (ok) {
		/* Count the window only after a successful send (task c). */
		g_sent[slot].last_ms = now;
		g_sent[slot].count++;
		log_thread_name(tname, sizeof(tname));
		unsigned count = g_sent[slot].count;
		pthread_mutex_unlock(&g_lock);
		LOGI("key frame requested rtcp=pli count=%u thread=%s", count, tname);
		return;
	}
	pthread_mutex_unlock(&g_lock);
}

static int arm(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return VFB_UNAVAILABLE;
	void *stream = running_video(call_ptr);
	if (stream == NULL) return VFB_NO_STREAM;
	pthread_mutex_lock(&g_lock);
	void *session = p_stream_rtp(stream);
	MSFilter *decoder = *(MSFilter **)((char *)stream + VFB_MEDIA_STREAM_DECODER_OFFSET);
	MSFactory *factory = *(MSFactory **)((char *)stream + VFB_MEDIA_STREAM_FACTORY_OFFSET);
	if (session == NULL || decoder == NULL) {
		pthread_mutex_unlock(&g_lock);
		return VFB_NO_STREAM;
	}
	/* Feature-bit gate (task a): stand down only when PLI is actually negotiated. */
	if (negotiated_for_pli(session)) {
		pthread_mutex_unlock(&g_lock);
		return VFB_NEGOTIATED;
	}
	/* ABI self-check: a real filter of this factory, and a video payload. */
	if (factory == NULL || decoder->factory != factory || video_payload(session) == NULL) {
		pthread_mutex_unlock(&g_lock);
		return VFB_UNAVAILABLE;
	}

	/*
	 * Record the fresh stream/decoder, then update the SDK notify list, all
	 * under one g_lock hold. The registry must point at the decoder we are
	 * about to add so a callback that fires immediately after add sees the
	 * armed entry. Holding the lock also serializes against on_decoder_event()
	 * (which takes g_lock) and against unarm()/arm() on the same call.
	 *
	 * There is intentionally no p_remove_notify() for the previously armed
	 * decoder: after a re-INVITE/hold the old stream and decoder can already
	 * be destroyed, and ms_filter_destroy() drops that filter's notify list.
	 * Removing the old filter would walk freed memory -- the #1095 SIGSEGV in
	 * ms_filter_remove_notify_callback(). The old callback dies with its filter;
	 * the fresh decoder is dedupe-removed and added for this stream; stale
	 * entries on the old filter die with it, and a same-filter entry with an
	 * old stream userdata is inert because the registry now holds the fresh
	 * stream (and is cleared when the filter is destroyed). */
	if (!armed_record_locked(call_ptr, stream, decoder)) {
		pthread_mutex_unlock(&g_lock);
		LOGW("arm refused: registry full call=%lld", (long long)call_ptr);
		return VFB_UNAVAILABLE;
	}
	p_remove_notify(decoder, on_decoder_event, stream);
	p_add_notify(decoder, on_decoder_event, stream, 0);

	/*
	 * Defensive recheck under the same lock: no other thread can change the
	 * entry while it is held, so this only fails if the registry is full or
	 * inconsistent. On failure do NOT remove the callback: it drops via
	 * armed_find_locked(), and a remove here could target a decoder that has
	 * already been destroyed.
	 */
	int idx = armed_find_call_locked(call_ptr);
	int ok = (idx >= 0 && g_armed[idx].stream == stream && g_armed[idx].decoder == decoder);
	pthread_mutex_unlock(&g_lock);
	if (!ok) {
		LOGW("arm recheck failed call=%lld stream=%p decoder=%p",
		     (long long)call_ptr, stream, decoder);
		return VFB_NO_STREAM;
	}
	return VFB_ARMED;
}

static int unarm(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return 0;
	pthread_mutex_lock(&g_lock);
	int idx = armed_find_call_locked(call_ptr);
	if (idx < 0) {
		pthread_mutex_unlock(&g_lock);
		return 0;
	}
	void *stream = g_armed[idx].stream;
	/* Clear first so a racing callback drops the event. */
	armed_clear_locked((size_t)idx);
	/* Drop stale rate-limit state for this stream (pointer may be reused). */
	for (size_t i = 0; i < sizeof(g_sent) / sizeof(g_sent[0]); i++) {
		if (g_sent[i].stream == stream) {
			g_sent[i].stream = NULL;
			g_sent[i].last_ms = 0;
			g_sent[i].count = 0;
		}
	}
	pthread_mutex_unlock(&g_lock);
	/*
	 * Deliberately no p_remove_notify() here, even though the registry still
	 * held the fresh decoder pointer: that decoder may already be destroyed
	 * (stream rebuilt/stopped between arm and unarm), and
	 * ms_filter_remove_notify_callback() would dereference freed memory -- the
	 * #1095 SIGSEGV. The SDK drops the notify entry when the filter is
	 * destroyed, and a callback that still fires sees the registry cleared and
	 * drops in armed_find_locked(). Keeping unarm() free of SDK calls also
	 * removes the arm/unarm race on the SDK notify list.
	 */
	return 0;
}

static int refresh(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return VFB_UNAVAILABLE;
	void *stream = running_video(call_ptr);
	if (stream == NULL) return VFB_NO_STREAM;
	void *session = p_stream_rtp(stream);
	if (session == NULL) return VFB_NO_STREAM;
	/*
	 * Feature-bit gate (task a): only stand down when PLI is negotiated.
	 * Lock around the feature test: on_decoder_event mutates payload flags
	 * briefly under the same lock.
	 */
	pthread_mutex_lock(&g_lock);
	int negotiated = negotiated_for_pli(session);
	pthread_mutex_unlock(&g_lock);
	if (negotiated) return VFB_NEGOTIATED;
	p_stream_send_vfu(stream);
	return VFB_ARMED;
}

#else /* 32-bit: no derived struct offsets for arm/unarm; refresh still works. */

static int negotiated_for_pli(void *session) {
	/* Task (b): keep the old gate on 32-bit (no feature test there). */
	return p_avpf_enabled(session) != 0;
}

static int arm(jlong call_ptr) {
	(void)call_ptr;
	/* 32-bit layouts are not derived: keep PLI arm unavailable (SIP INFO only). */
	return VFB_UNAVAILABLE;
}

static int unarm(jlong call_ptr) {
	(void)call_ptr;
	/* Nothing was armed on 32-bit. */
	return 0;
}

static int refresh(jlong call_ptr) {
	if (call_ptr == 0 || !load_symbols()) return VFB_UNAVAILABLE;
	void *stream = running_video(call_ptr);
	if (stream == NULL) return VFB_NO_STREAM;
	void *session = p_stream_rtp(stream);
	if (session == NULL) return VFB_NO_STREAM;
	if (negotiated_for_pli(session)) return VFB_NEGOTIATED;
	p_stream_send_vfu(stream);
	return VFB_ARMED;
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

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeUnarmKeyFrameRequests(JNIEnv *env,
                                                                                                 jobject thiz,
                                                                                                 jlong call_ptr) {
	(void)env;
	(void)thiz;
	return unarm(call_ptr);
}
