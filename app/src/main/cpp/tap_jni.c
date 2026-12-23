/*
 * EvenSteven #834 - JNI bridge for the Linphone PCM tap.
 *
 * Responsibilities:
 *  - resolve the Linphone SDK entry points with dlopen/dlsym (no link-time
 *    dependency on the SDK .so files, so load order is ours),
 *  - register the tap MSFilterDesc on the MSFactory obtained from the Core,
 *  - map a Linphone call to the tap filter instance of its AudioStream
 *    (callKey association) and expose the per-leg rings to Kotlin,
 *  - expose teardown.
 *
 * callKey association (DESIGN-A 5.4): Call.getNativePointer() ->
 * linphone_call_get_stream(call, Audio) -> AudioStream* -> `ec` field (public
 * mediastream.h layout) -> match against the registry of our filter
 * instances (each registers itself in init()). A wrong offset can only make
 * the match fail (the candidate pointer is compared, never dereferenced), so
 * an SDK layout drift degrades to "tap unavailable", never a crash.
 */

#include "tap_internal.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>

#define LOG_TAG "EvenStevenTap"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

/*
 * AudioStream field offsets, derived from the pinned SDK's own headers with a
 * host probe (app/src/main/cpp/tests/audio_stream_offsets_probe.c) and
 * independently cross-checked against the AAR's libmediastreamer2.so
 * disassembly (sizeof(AudioStream) == 768, ec == 360, volsend == 368,
 * volrecv == 376, sample_rate == 628, force_software_ec == 654,
 * MediaStream.factory == 224): linphone-sdk 5.4.129, LP64 only. Re-derive (and
 * review every use) on an SDK bump. 32-bit ABIs have a different layout and
 * are not enabled.
 */
#if defined(__LP64__) || defined(_WIN64)
#define TAP_AUDIO_STREAM_EC_OFFSET 360u
#define TAP_AUDIO_STREAM_VOLSEND_OFFSET 368u
#define TAP_AUDIO_STREAM_VOLRECV_OFFSET 376u
#define TAP_AUDIO_STREAM_SAMPLE_RATE_OFFSET 628u
#define TAP_MEDIA_STREAM_FACTORY_OFFSET 224u
#define TAP_AUDIO_STREAM_EC_OFFSET_AVAILABLE 1
#else
#define TAP_AUDIO_STREAM_EC_OFFSET_AVAILABLE 0
#endif

/* MSStreamState: MSStreamStarted is the third value (mediastream.h). */
#define TAP_MS_STREAM_STARTED 2

/* LinphoneStreamType: Audio is the first enum value. */
#define TAP_LINPHONE_STREAM_TYPE_AUDIO 0

typedef void *(*TapCoreGetMsFactoryFn)(void *core);
typedef void *(*TapCallGetStreamFn)(void *call, int type);
typedef int (*TapMediaStreamGetStateFn)(void *stream);
typedef void *(*TapFilterGetTickerFn)(void *filter);
typedef int (*TapFilterLinkFn)(MSFilter *, int, MSFilter *, int);
typedef void (*TapFilterPreprocessFn)(MSFilter *, MSTicker *);

static TapCoreGetMsFactoryFn p_core_get_ms_factory;
static TapCallGetStreamFn p_call_get_stream;
static TapMediaStreamGetStateFn p_media_stream_get_state;
static TapFilterGetTickerFn p_ms_filter_get_ticker;
static TapFilterLinkFn p_filter_link;
static TapFilterLinkFn p_filter_unlink;
static TapFilterPreprocessFn p_filter_preprocess;
static void (*p_register_filter)(MSFactory *, MSFilterDesc *);
static void (*p_set_ec_name)(MSFactory *, const char *);
static const char *(*p_get_ec_name)(MSFactory *);
static void (*p_force_software_ec)(void *, int);


static int load_symbols(void) {
	static int state; /* 0 = not tried, 1 = ok, -1 = failed */
	if (state != 0) return state == 1;
	void *linphone = dlopen("liblinphone.so", RTLD_NOW | RTLD_LOCAL);
	void *ms2 = dlopen("libmediastreamer2.so", RTLD_NOW | RTLD_LOCAL);
	void *ortp = dlopen("libortp.so", RTLD_NOW | RTLD_LOCAL);
	int missing = 0;
	if (linphone == NULL) {
		LOGW("dlopen liblinphone category=unavailable");
		missing++;
	} else {
		p_core_get_ms_factory = (TapCoreGetMsFactoryFn)dlsym(linphone, "linphone_core_get_ms_factory");
		p_call_get_stream = (TapCallGetStreamFn)dlsym(linphone, "linphone_call_get_stream");
		if (p_core_get_ms_factory == NULL) missing++;
		if (p_call_get_stream == NULL) missing++;
	}
	if (ms2 == NULL) {
		LOGW("dlopen libmediastreamer2 category=unavailable");
		missing++;
	} else {
		p_register_filter = (void (*)(MSFactory *, MSFilterDesc *))dlsym(ms2, "ms_factory_register_filter");
		p_set_ec_name = (void (*)(MSFactory *, const char *))dlsym(ms2, "ms_factory_set_echo_canceller_filter_name");
		p_get_ec_name = (const char *(*)(MSFactory *))dlsym(ms2, "ms_factory_get_echo_canceller_filter_name");
		p_force_software_ec = (void (*)(void *, int))dlsym(ms2, "audio_stream_force_software_echo_canceller");
		g_tap_lookup_desc = (TapLookupDescFn)dlsym(ms2, "ms_factory_lookup_filter_by_name");
		g_tap_create_from_desc = (TapCreateFromDescFn)dlsym(ms2, "ms_factory_create_filter_from_desc");
		g_tap_call_method = (TapCallMethodFn)dlsym(ms2, "ms_filter_call_method");
		g_tap_destroy_filter = (TapFilterDestroyFn)dlsym(ms2, "ms_filter_destroy");
		g_tap_add_notify = (TapAddNotifyFn)dlsym(ms2, "ms_filter_add_notify_callback");
		g_tap_notify = (TapNotifyFn)dlsym(ms2, "ms_filter_notify");
		/* D1: the inner stock AEC is not part of the ticker graph, so its pins
		 * are linked by us; these two build and free those private queues. */
		g_tap_queue_new = (TapQueueNewFn)dlsym(ms2, "ms_queue_new");
		g_tap_queue_destroy = (TapQueueDestroyFn)dlsym(ms2, "ms_queue_destroy");
		p_media_stream_get_state = (TapMediaStreamGetStateFn)dlsym(ms2, "media_stream_get_state");
		p_ms_filter_get_ticker = (TapFilterGetTickerFn)dlsym(ms2, "ms_filter_get_ticker");
		/* Graph-surgery fallback (hardware-AEC devices): splice the tap at
		 * the EC positions and keep stream->ec pointing at it, so the SDK's
		 * own teardown stays consistent (see tap_bind_surgery). */
		p_filter_link = (TapFilterLinkFn)dlsym(ms2, "ms_filter_link");
		p_filter_unlink = (TapFilterLinkFn)dlsym(ms2, "ms_filter_unlink");
		p_filter_preprocess = (TapFilterPreprocessFn)dlsym(ms2, "ms_filter_preprocess");
		if (p_register_filter == NULL) missing++;
		if (p_set_ec_name == NULL) missing++;
		if (p_get_ec_name == NULL) missing++;
		if (g_tap_lookup_desc == NULL) missing++;
		if (g_tap_create_from_desc == NULL) missing++;
		if (g_tap_call_method == NULL) missing++;
		if (g_tap_destroy_filter == NULL) missing++;
		/* D1: without these the inner stock AEC cannot be linked, and an
		 * unlinked AEC must never be enabled - refuse the tap instead
		 * (the stock echo canceller then stays exactly as it is). */
		if (g_tap_queue_new == NULL) missing++;
	}
	if (ortp == NULL) {
		LOGW("dlopen libortp category=unavailable");
		missing++;
	} else {
		g_tap_getq = (TapGetqFn)dlsym(ortp, "getq");
		g_tap_putq = (TapPutqFn)dlsym(ortp, "putq");
		if (g_tap_getq == NULL || g_tap_putq == NULL) missing++;
	}
	if (missing != 0) {
		LOGW("tap symbols missing=%d category=unavailable", missing);
		state = -1;
		return 0;
	}
	state = 1;
	return 1;
}

JNIEXPORT jboolean JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeRegister(JNIEnv *env, jobject thiz,
                                                                                        jlong core_ptr) {
	(void)env;
	(void)thiz;
	if (core_ptr == 0 || !load_symbols()) return JNI_FALSE;
	MSFactory *factory = p_core_get_ms_factory((void *)(intptr_t)core_ptr);
	if (factory == NULL) {
		LOGW("register: no MSFactory category=unavailable");
		return JNI_FALSE;
	}
	/*
	 * One Core per engine instance: after an engine switch the factory is a
	 * new object, so register there too and make it the active one. The
	 * static desc may appear in several factories' lists; lookups always
	 * compare names and the newest registration wins.
	 */
	if (factory != g_tap_factory) {
		g_tap_factory = factory;
		p_register_filter(g_tap_factory, &g_tap_desc);
	}
	/* ABI self-check: the SDK must see our desc under our name, and the
	 * stock AEC must be available to chain. Otherwise stay inert and let the
	 * caller keep the stock echo canceller name. */
	MSFilterDesc *found = g_tap_lookup_desc(g_tap_factory, TAP_FILTER_NAME);
	if (found != &g_tap_desc) {
		LOGW("register: desc self-check failed category=unavailable");
		return JNI_FALSE;
	}
	if (g_tap_lookup_desc(g_tap_factory, TAP_STOCK_EC_NAME) == NULL) {
		LOGW("register: stock EC missing category=unavailable");
		return JNI_FALSE;
	}
	atomic_store_explicit(&g_tap_registered, 1, memory_order_release);
	LOGI("tap registered category=ready");
	return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSetEchoCancellerFilterName(
    JNIEnv *env, jobject thiz, jstring name) {
	(void)thiz;
	if (!atomic_load_explicit(&g_tap_registered, memory_order_acquire) || p_set_ec_name == NULL) return;
	const char *chars = name == NULL ? NULL : (*env)->GetStringUTFChars(env, name, NULL);
	p_set_ec_name(g_tap_factory, chars);
	if (chars != NULL) (*env)->ReleaseStringUTFChars(env, name, chars);
}

JNIEXPORT jstring JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeGetEchoCancellerFilterName(
    JNIEnv *env, jobject thiz) {
	(void)thiz;
	if (p_get_ec_name == NULL || g_tap_factory == NULL) return NULL;
	const char *name = p_get_ec_name(g_tap_factory);
	return name == NULL ? NULL : (*env)->NewStringUTF(env, name);
}

/*
 * Graph-surgery fallback for devices whose sound card runs a hardware AEC.
 *
 * Why it is needed: audio_stream_start_from_io() clears AUDIO_STREAM_FEATURE_EC
 * and destroys stream->ec when the capture sound card advertises
 * MS_SND_CARD_CAP_BUILTIN_ECHO_CANCELLER and force_software_ec is false
 * (mediastreamer2 5.4.129 audiostream.c:1463-1473), so the EC-slot tap has no
 * anchor. Forcing a software EC instead would make the SDK DISABLE the
 * hardware AEC (audiostream.c:1569-1576) - an echo-quality tradeoff, not a
 * silent fix.
 *
 * What it does: splice the tap exactly where the SDK would have linked
 * stream->ec (send: prev -> ec.in1, ec.out1 -> volsend.in0; recv: prev ->
 * ec.in0, ec.out0 -> write_resampler.in0) and set stream->ec = tap. Setting
 * the field is what keeps the SDK teardown consistent: audio_stream_stop()
 * unlinks the EC pairs only when stream->ec != NULL (audiostream.c:2446/2470)
 * and audio_stream_free() destroys it (audiostream.c:362). On hold/resume the
 * restart destroys it again (audiostream.c:1469) and the next bind splices a
 * fresh instance. The filter is a pure pass-through in this mode (hardware AEC
 * stays active); the slot binding is cleared by nativeUnbind, which never
 * touches the graph.
 *
 * Safety: the splice runs under the ticker's own lock. ms_mutex_t is
 * pthread_mutex_t on Android (bctoolbox port.h) and is the FIRST field of
 * MSTicker (msticker.h 5.4.129:73-75); the ticker thread holds it while
 * running graphs (msticker.c:485) and ms_ticker_detach() takes the same lock
 * (msticker.c:209), so holding it excludes both the audio thread and a
 * concurrent audio_stream_stop(). The stream state is re-checked under it.
 */

#if TAP_AUDIO_STREAM_EC_OFFSET_AVAILABLE

/* Bounded walk from the receive volume filter to the graph's write
 * resampler: the filter the SDK links stream->ec.out0 into. */
#define TAP_RECV_WALK_MAX 16
static MSFilter *find_write_resampler(MSFilter *start) {
	MSFilter *f = start;
	for (int i = 0; i < TAP_RECV_WALK_MAX && f != NULL; i++) {
		if (f->desc != NULL && f->desc->name != NULL && strcmp(f->desc->name, "MSResample") == 0)
			return f;
		if (f->desc == NULL || f->desc->noutputs <= 0 || f->outputs == NULL) return NULL;
		MSQueue *q = f->outputs[0];
		f = q == NULL ? NULL : q->next.filter;
	}
	return NULL;
}

/* Replaces prev->next by prev->tap->next; rolls back completely on failure. */
static int splice_between(MSFilter *prev, int prev_pin, MSFilter *tap, int tap_in, int tap_out,
                          MSFilter *next, int next_pin) {
	if (p_filter_unlink(prev, prev_pin, next, next_pin) != 0) return -1;
	if (p_filter_link(prev, prev_pin, tap, tap_in) != 0) {
		p_filter_link(prev, prev_pin, next, next_pin);
		return -1;
	}
	if (p_filter_link(tap, tap_out, next, next_pin) != 0) {
		p_filter_unlink(prev, prev_pin, tap, tap_in);
		p_filter_link(prev, prev_pin, next, next_pin);
		return -1;
	}
	return 0;
}

/* Splices [tap] at the EC positions; both splices or none. */
static int splice_ec_positions(MSFilter *tap, void *stream) {
	MSFilter *volsend = *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_VOLSEND_OFFSET);
	MSFilter *volrecv = *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_VOLRECV_OFFSET);
	if (volsend == NULL || volrecv == NULL || volsend->desc == NULL || volsend->desc->ninputs < 1 ||
	    volsend->inputs == NULL || volsend->inputs[0] == NULL)
		return -1;
	MSQueue *send_q = volsend->inputs[0];
	MSFilter *send_prev = send_q->prev.filter;
	int send_pin = send_q->prev.pin;
	if (send_prev == NULL) return -1;
	MSFilter *write_resampler = find_write_resampler(volrecv);
	if (write_resampler == NULL || write_resampler->inputs == NULL || write_resampler->inputs[0] == NULL)
		return -1;
	MSQueue *recv_q = write_resampler->inputs[0];
	MSFilter *recv_prev = recv_q->prev.filter;
	int recv_pin = recv_q->prev.pin;
	if (recv_prev == NULL) return -1;
	if (splice_between(send_prev, send_pin, tap, 1, 1, volsend, 0) != 0) return -1;
	if (splice_between(recv_prev, recv_pin, tap, 0, 0, write_resampler, 0) != 0) {
		/* Restore the send side (unlink tap pair, relink original). */
		p_filter_unlink(send_prev, send_pin, tap, 1);
		p_filter_unlink(tap, 1, volsend, 0);
		p_filter_link(send_prev, send_pin, volsend, 0);
		return -1;
	}
	return 0;
}

/* Returns the slot (>= 0) or a negative reason. See nativeBind. */
static int bind_surgery(void *stream, const char *key) {
	if (p_filter_link == NULL || p_filter_unlink == NULL || p_filter_preprocess == NULL ||
	    p_ms_filter_get_ticker == NULL || p_media_stream_get_state == NULL)
		return -7;
	MSFilter *volsend = *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_VOLSEND_OFFSET);
	MSFilter *volrecv = *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_VOLRECV_OFFSET);
	if (volsend == NULL || volrecv == NULL) return -7;
	MSTicker *ticker = p_ms_filter_get_ticker(volsend);
	if (ticker == NULL) ticker = p_ms_filter_get_ticker(volrecv);
	if (ticker == NULL) return -6;
	MSFilter *tap = g_tap_create_from_desc(g_tap_factory, &g_tap_desc);
	if (tap == NULL) return -4;
	int rate = (int)*(const int32_t *)((const char *)stream + TAP_AUDIO_STREAM_SAMPLE_RATE_OFFSET);
	if (rate <= 0) rate = 8000;
	g_tap_call_method(tap, MS_TAP_SET_SURGERY_MODE, NULL);
	g_tap_call_method(tap, MS_FILTER_SET_SAMPLE_RATE, &rate);
	uint32_t generation = 0;
	int slot = tap_slot_acquire(key, rate, &generation);
	if (slot < 0) {
		g_tap_destroy_filter(tap);
		return -4;
	}
	if (tap_bind_ec(tap, slot, generation) != 0) {
		tap_slot_release(slot);
		g_tap_destroy_filter(tap);
		return -4;
	}
	int result = -7;
	int release_slot = 0;
	pthread_mutex_lock((pthread_mutex_t *)ticker);
	if (p_media_stream_get_state(stream) == TAP_MS_STREAM_STARTED &&
	    *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_EC_OFFSET) == NULL &&
	    splice_ec_positions(tap, stream) == 0) {
		/*
		 * Preprocess so f->ticker is set: a later bind for this stream then
		 * takes the EC branch (tap_ec_known + ticker check) and rebinds the
		 * slot instead of trying a second splice. Safe here: we hold the
		 * ticker lock, so the ticker thread is not running the graph.
		 */
		p_filter_preprocess(tap, ticker);
		/* stream->ec keeps the SDK teardown consistent (see above). */
		*(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_EC_OFFSET) = tap;
		result = slot;
	} else if (*(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_EC_OFFSET) == NULL) {
		/*
		 * Nobody took the EC position: the slot is ours to release. If a
		 * concurrent bind won it, its filter shares the same callKey slot,
		 * so releasing here would deactivate the winner - leave it alone.
		 */
		release_slot = 1;
	}
	pthread_mutex_unlock((pthread_mutex_t *)ticker);
	if (result < 0) {
		if (release_slot) {
			tap_unbind_slot(slot);
			tap_slot_release(slot);
		}
		g_tap_destroy_filter(tap);
	}
	return result;
}

#endif /* TAP_AUDIO_STREAM_EC_OFFSET_AVAILABLE */

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeBind(JNIEnv *env, jobject thiz,
                                                                                jlong call_ptr, jstring call_key) {
	(void)thiz;
	if (!atomic_load_explicit(&g_tap_registered, memory_order_acquire)) return -1;
#if !TAP_AUDIO_STREAM_EC_OFFSET_AVAILABLE
	(void)env;
	(void)call_ptr;
	(void)call_key;
	return -5; /* 32-bit ABI: AudioStream layout not derived; honest unavailable */
#else
	if (call_ptr == 0 || call_key == NULL || p_call_get_stream == NULL) return -1;
	const char *key = (*env)->GetStringUTFChars(env, call_key, NULL);
	if (key == NULL) return -1;
	jint result = -1;
	/* The name must still be ours: otherwise the stream's EC (if any) is
	 * the stock filter and binding would be a lie. */
	const char *current_name = p_get_ec_name == NULL ? NULL : p_get_ec_name(g_tap_factory);
	if (current_name == NULL || strcmp(current_name, TAP_FILTER_NAME) != 0) {
		(*env)->ReleaseStringUTFChars(env, call_key, key);
		return -3;
	}
	void *stream = p_call_get_stream((void *)(intptr_t)call_ptr, TAP_LINPHONE_STREAM_TYPE_AUDIO);
	if (stream == NULL) {
		result = -1; /* no audio stream yet */
	} else if (p_media_stream_get_state != NULL && p_media_stream_get_state(stream) != TAP_MS_STREAM_STARTED) {
		result = -6; /* stream exists but is not running */
	} else if (*(void **)((char *)stream + TAP_MEDIA_STREAM_FACTORY_OFFSET) != (void *)g_tap_factory) {
		result = -3; /* ABI guard: layout drift or foreign stream - never read further */
	} else {
		MSFilter *ec = *(MSFilter **)((char *)stream + TAP_AUDIO_STREAM_EC_OFFSET);
		if (ec == NULL) {
			/* Hardware-AEC device: the SDK destroyed the EC slot
			 * (audiostream.c:1463-1473). Splice the tap at the EC
			 * positions instead - graph surgery, hardware AEC stays. */
			result = bind_surgery(stream, key);
			if (result >= 0) LOGI("tap spliced engine=linphone category=tap");
		} else if (!tap_ec_known(ec)) {
			result = -3; /* EC slot is not our filter (name not installed) */
		} else if (p_ms_filter_get_ticker != NULL && p_ms_filter_get_ticker(ec) == NULL) {
			result = -6; /* filter exists but is not attached in the ticker */
		} else {
			int rate = tap_ec_sample_rate(ec);
			if (rate <= 0) rate = 8000;
			uint32_t generation = 0;
			int slot = tap_slot_acquire(key, rate, &generation);
			if (slot < 0) {
				result = -4;
			} else if (tap_bind_ec(ec, slot, generation) != 0) {
				tap_slot_release(slot);
				result = -4;
			} else {
				result = slot;
			}
		}
	}
	(*env)->ReleaseStringUTFChars(env, call_key, key);
	return result;
#endif
}

JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeUnbind(JNIEnv *env, jobject thiz,
                                                                                  jstring call_key) {
	(void)thiz;
	if (call_key == NULL) return;
	const char *key = (*env)->GetStringUTFChars(env, call_key, NULL);
	if (key == NULL) return;
	int slot = tap_slot_find(key);
	if (slot >= 0) {
		tap_unbind_slot(slot);
		tap_slot_release(slot);
	}
	(*env)->ReleaseStringUTFChars(env, call_key, key);
}

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeDrain(JNIEnv *env, jobject thiz,
                                                                                  jint slot, jint generation,
                                                                                  jint direction,
                                                                                  jshortArray out) {
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS || out == NULL) return 0;
	TapSlot *s = &g_tap_slots[slot];
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) != generation) return 0;
	/* Quiesce protocol (K9): slot reuse resets the rings only after this
	 * counter drops, and the generation is rechecked inside the window. */
	atomic_fetch_add_explicit(&s->draining, 1, memory_order_seq_cst);
	struct pcm_tap_ring *ring = direction == 0 ? &s->near_ring : &s->far_ring;
	jint read = 0;
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) == generation) {
		jsize length = (*env)->GetArrayLength(env, out);
		jshort *elements = (*env)->GetShortArrayElements(env, out, NULL);
		if (elements != NULL) {
			uint32_t n = pcm_tap_ring_pop_gap_clamped(ring, (int16_t *)elements, (uint32_t)length);
			(*env)->ReleaseShortArrayElements(env, out, elements, 0);
			read = (jint)n;
		}
	}
	atomic_fetch_sub_explicit(&s->draining, 1, memory_order_seq_cst);
	return read;
}

JNIEXPORT jlong JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeTakeDropped(JNIEnv *env, jobject thiz,
                                                                                         jint slot,
                                                                                         jint generation,
                                                                                         jint direction) {
	(void)env;
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return 0;
	TapSlot *s = &g_tap_slots[slot];
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) != generation) return 0;
	struct pcm_tap_ring *ring = direction == 0 ? &s->near_ring : &s->far_ring;
	return (jlong)pcm_tap_ring_take_gap(ring);
}

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeRate(JNIEnv *env, jobject thiz,
                                                                                 jint slot, jint generation) {
	(void)env;
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return 0;
	TapSlot *s = &g_tap_slots[slot];
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) != generation) return 0;
	return atomic_load_explicit(&s->rate, memory_order_acquire);
}

JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeGeneration(JNIEnv *env, jobject thiz,
                                                                                       jint slot) {
	(void)env;
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return 0;
	return (jint)atomic_load_explicit(&g_tap_slots[slot].generation, memory_order_acquire);
}

JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSetPaused(JNIEnv *env, jobject thiz,
                                                                                      jint slot, jint generation,
                                                                                      jboolean paused) {
	(void)env;
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return;
	TapSlot *s = &g_tap_slots[slot];
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) != generation) return;
	atomic_store_explicit(&s->paused, paused ? 1 : 0, memory_order_release);
}

JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSetNearMuted(
    JNIEnv *env, jobject thiz, jint slot, jint generation, jboolean muted) {
	(void)env;
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return;
	TapSlot *s = &g_tap_slots[slot];
	if ((jint)atomic_load_explicit(&s->generation, memory_order_acquire) != generation) return;
	atomic_store_explicit(&s->near_muted, muted ? 1 : 0, memory_order_release);
}

/* out: [nearEnqueued, nearDelivered, nearFill, farEnqueued, farDelivered,
 *       farFill, rate, active, generation] */
JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeStats(JNIEnv *env, jobject thiz,
                                                                                  jint slot, jlongArray out) {
	(void)thiz;
	if (slot < 0 || slot >= TAP_MAX_SLOTS || out == NULL) return;
	if ((*env)->GetArrayLength(env, out) < 9) return;
	TapSlot *s = &g_tap_slots[slot];
	jlong values[9];
	values[0] = (jlong)atomic_load_explicit(&s->near_ring.enqueued, memory_order_relaxed);
	values[1] = (jlong)atomic_load_explicit(&s->near_ring.delivered, memory_order_relaxed);
	values[2] = (jlong)pcm_tap_ring_filled(&s->near_ring);
	values[3] = (jlong)atomic_load_explicit(&s->far_ring.enqueued, memory_order_relaxed);
	values[4] = (jlong)atomic_load_explicit(&s->far_ring.delivered, memory_order_relaxed);
	values[5] = (jlong)pcm_tap_ring_filled(&s->far_ring);
	values[6] = (jlong)atomic_load_explicit(&s->rate, memory_order_acquire);
	values[7] = (jlong)atomic_load_explicit(&s->active, memory_order_acquire);
	values[8] = (jlong)atomic_load_explicit(&s->generation, memory_order_acquire);
	(*env)->SetLongArrayRegion(env, out, 0, 9, values);
}

/*
 * Best effort, call it before media starts (incoming/outgoing ringing): on a
 * device with a hardware echo canceller the SDK destroys the software EC (and
 * with it the tap) unless a software EC is forced. Returns 1 when the flag was
 * set, 0 when there is no stream (yet), -1 when the symbol is missing.
 */
JNIEXPORT jint JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeForceSoftwareEc(JNIEnv *env,
                                                                                            jobject thiz,
                                                                                            jlong call_ptr) {
	(void)env;
	(void)thiz;
	if (call_ptr == 0 || p_call_get_stream == NULL) return 0;
	if (p_force_software_ec == NULL) return -1;
	void *stream = p_call_get_stream((void *)(intptr_t)call_ptr, TAP_LINPHONE_STREAM_TYPE_AUDIO);
	if (stream == NULL) return 0;
	p_force_software_ec(stream, 1);
	return 1;
}

JNIEXPORT void JNICALL Java_org_evensteven_phone_sip_LinphoneTapNative_nativeReset(JNIEnv *env, jobject thiz) {
	(void)env;
	(void)thiz;
	for (int i = 0; i < TAP_MAX_SLOTS; i++) {
		if (atomic_load_explicit(&g_tap_slots[i].active, memory_order_acquire)) tap_slot_release(i);
	}
	for (int i = 0; i < TAP_MAX_FILTERS; i++)
		atomic_store_explicit(&g_tap_states[i].slot, -1, memory_order_release);
}
