/*
 * Host regression test for EvenSteven #1095: arm() must never call
 * ms_filter_remove_notify_callback() on a decoder that is not the fresh live
 * decoder just read from the current stream, and unarm() must not call it at
 * all (the decoder may already be destroyed).
 *
 * Build/run (see build.sh in this directory):
 *   cc ... tests/video_feedback_host_test.c app/src/main/cpp/video_feedback.c
 * The fake SDK .so files provide the 13+1 symbols load_symbols() looks up.
 * A freed decoder is poisoned; fake remove_notify aborts the process, so the
 * old arm()/unarm() code fails here instead of dereferencing freed memory.
 *
 * T1 rebuild: arm(stream1,dec1) -> destroy dec1 -> arm(stream2,dec2).
 * T2 arm->unarm: unarm adds no remove_notify; events drop.
 * T2b re-arm after unarm works.
 * T2c unarm after the decoder was destroyed: unarm adds no remove_notify
 *   (old code aborts on the poisoned decoder).
 * T3 arm same stream twice: dedupe, one net registration, no crash.
 * T4 decoder event: PLI send, 500 ms rate limit, unarmed stream drops.
 * T5 negotiated PLI stands down (feature gate kept).
 * T6 refresh still sends the sender VFU.
 * T7 characterization: a rebuild with no new arm is not picked up by refresh()
 *    (the Kotlin tick only retries when the cached arm result is NO_STREAM/
 *    UNAVAILABLE). This documents the remaining tick gap; it is not a fix.
 */

#include <stdio.h>
#include <stdint.h>

#include "fake_core.h"
#include "jni.h"

extern jint Java_org_evensteven_phone_sip_LinphoneTapNative_nativeArmKeyFrameRequests(
	JNIEnv *env, jobject thiz, jlong call_ptr);
extern jint Java_org_evensteven_phone_sip_LinphoneTapNative_nativeUnarmKeyFrameRequests(
	JNIEnv *env, jobject thiz, jlong call_ptr);
extern jint Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSendKeyFrame(
	JNIEnv *env, jobject thiz, jlong call_ptr);

#define VFB_ARMED 1
#define VFB_NEGOTIATED 0
#define VFB_NO_STREAM (-1)
#define VFB_UNAVAILABLE (-2)
#define VFB_DECODING_ERRORS 0x40050000u /* MS_VIDEO_DECODER_DECODING_ERRORS */

static int failures;

static void check(int cond, const char *what) {
	if (cond) {
		printf("  ok   %s\n", what);
	} else {
		printf("  FAIL %s\n", what);
		failures++;
	}
}

typedef struct {
	FakeMSFactory *factory;
	FakeRtpSession *session;
	FakeMSFilter *decoder;
	FakeMediaStream *stream;
} Fixture;

static Fixture fixture_new(long long call, int avpf_enabled, int pli_feature) {
	Fixture f;
	f.factory = fake_new_factory();
	f.session = fake_new_session(avpf_enabled, pli_feature);
	f.decoder = fake_new_filter(f.factory);
	f.stream = fake_new_stream(f.decoder, f.factory, f.session, 2 /* STARTED */);
	fake_set_call_stream(call, f.stream);
	return f;
}

static jint arm(long long call) {
	return Java_org_evensteven_phone_sip_LinphoneTapNative_nativeArmKeyFrameRequests(NULL, NULL,
										       (jlong)call);
}

static jint unarm(long long call) {
	return Java_org_evensteven_phone_sip_LinphoneTapNative_nativeUnarmKeyFrameRequests(NULL, NULL,
										      (jlong)call);
}

static jint refresh(long long call) {
	return Java_org_evensteven_phone_sip_LinphoneTapNative_nativeSendKeyFrame(NULL, NULL,
									 (jlong)call);
}

/* T1: rebuild after the old stream/decoder were destroyed. The old arm() called
 * p_remove_notify(old_decoder) after the SDK had destroyed it; the fake aborts
 * on a poisoned decoder, so this is the #1095 crash regression. */
static void test_t1_rebuild_destroys_old_decoder(void) {
	fake_reset();
	Fixture a = fixture_new(1001, 1, 0);
	check(arm(1001) == VFB_ARMED, "T1 first arm returns ARMED");
	check(fake_registration_count() == 1, "T1 one net registration after first arm");

	MSFilterNotifyFunc stale_fn = fake_last_callback_fn();
	void *stale_ud = fake_last_callback_userdata();
	FakeMSFilter *stale_filter = fake_last_callback_filter();

	/* Re-INVITE/hold: old stream/decoder destroyed. ms_filter_destroy() drops
	 * its notify list; poison it so any remove_notify is caught. */
	fake_destroy_filter(a.decoder);
	Fixture b = fixture_new(1001, 1, 0);
	unsigned removes_before = fake_remove_attempts();
	unsigned removes_before_a = fake_remove_attempts_for(a.decoder);

	check(arm(1001) == VFB_ARMED, "T1 rebuild arm returns ARMED (no crash)");
	/* The fixed arm does one dedupe remove/add on the FRESH decoder; it must
	 * not touch the destroyed old decoder at all. */
	check(fake_remove_attempts_for(a.decoder) == removes_before_a,
	      "T1 rebuild arm did not remove the destroyed old decoder");
	check(fake_remove_attempts() == removes_before + 1,
	      "T1 rebuild arm issued exactly one new remove");
	check(fake_remove_attempts_for(b.decoder) == 1,
	      "T1 the new remove was on the fresh decoder");
	check(fake_registration_count() == 1, "T1 one net registration after rebuild");
	check(fake_registration_is(0, b.decoder, b.stream),
	      "T1 fresh decoder/stream registered");
	check(!fake_registration_is(0, a.decoder, a.stream),
	      "T1 old decoder not registered");

	fake_fire_event(b.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(b.session) == 1, "T1 PLI sent on the fresh stream");
	check(fake_pli_sends(a.session) == 0, "T1 no PLI on the old session");

	/* A late event for the old filter/stream must drop via the registry. */
	fake_invoke_callback(stale_fn, stale_ud, stale_filter, VFB_DECODING_ERRORS);
	check(fake_pli_sends(b.session) == 1, "T1 stale old callback sent no second PLI");
	check(fake_pli_sends(a.session) == 0, "T1 stale old callback sent nothing to old session");
}

/* T2: unarm() must not add any p_remove_notify (arm's one dedupe remove on
 * the live decoder is the baseline), and a late event must drop through the
 * cleared registry. */
static void test_t2_unarm_no_remove(void) {
	fake_reset();
	Fixture f = fixture_new(2001, 1, 0);
	check(arm(2001) == VFB_ARMED, "T2 arm returns ARMED");
	unsigned removes_after_arm = fake_remove_attempts();
	check(removes_after_arm == 1,
	      "T2 arm's one dedupe remove is on the live decoder");
	check(unarm(2001) == 0, "T2 unarm returns 0");
	check(fake_remove_attempts() == removes_after_arm,
	      "T2 unarm adds no remove_notify");
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 0, "T2 event after unarm drops (no PLI)");
}

/* T2b: re-arm after unarm restores a working callback. */
static void test_t2b_rearm_after_unarm(void) {
	fake_reset();
	Fixture f = fixture_new(2002, 1, 0);
	check(arm(2002) == VFB_ARMED, "T2b arm returns ARMED");
	unsigned removes_after_arm = fake_remove_attempts();
	check(unarm(2002) == 0, "T2b unarm returns 0");
	check(fake_remove_attempts() == removes_after_arm,
	      "T2b unarm adds no remove_notify");
	check(arm(2002) == VFB_ARMED, "T2b re-arm returns ARMED");
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 1, "T2b re-armed callback sends PLI");
}

/* T2c: unarm after the decoder was already destroyed (stream stopped/rebuilt).
 * The old unarm() called p_remove_notify on that dead decoder and aborted;
 * the fixed unarm adds no remove (arm's dedupe remove predates the destroy). */
static void test_t2c_unarm_after_decoder_destroy(void) {
	fake_reset();
	Fixture f = fixture_new(2003, 1, 0);
	check(arm(2003) == VFB_ARMED, "T2c arm returns ARMED");
	unsigned removes_after_arm = fake_remove_attempts();
	fake_destroy_filter(f.decoder);
	check(unarm(2003) == 0, "T2c unarm after decoder destroy returns 0");
	check(fake_remove_attempts() == removes_after_arm,
	      "T2c unarm adds no remove_notify");
	check(fake_remove_attempts_for(f.decoder) == 1,
	      "T2c the only remove was arm's dedupe before the destroy");
	fake_invoke_callback(fake_last_callback_fn(), fake_last_callback_userdata(),
			    f.decoder, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 0, "T2c late event after unarm drops");
}

/* T3: tick retry on the same live stream/decoder: remove+add dedupe, one net
 * registration, no crash, callback still works. */
static void test_t3_idempotent_arm(void) {
	fake_reset();
	Fixture f = fixture_new(3001, 1, 0);
	check(arm(3001) == VFB_ARMED, "T3 first arm returns ARMED");
	check(fake_add_calls() == 1 && fake_registration_count() == 1,
	      "T3 first arm one add/one net registration");
	check(arm(3001) == VFB_ARMED, "T3 retry arm returns ARMED");
	check(fake_add_calls() == 2, "T3 retry issued a dedupe add");
	check(fake_registration_count() == 1, "T3 one net registration after retry arm");
	check(fake_remove_attempts() == 2, "T3 dedupe remove before each add");
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 1, "T3 callback still live after retry arm");
}

/* T4: decoder event sends a PLI; the second event inside 500 ms is rate
 * limited; after the interval it sends again; unarmed streams drop. */
static void test_t4_rate_limit(void) {
	fake_reset();
	Fixture f = fixture_new(4001, 1, 0);
	check(arm(4001) == VFB_ARMED, "T4 arm returns ARMED");
	fake_set_now_ms(10000);
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 1, "T4 first event sends PLI");
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 1, "T4 second event within 500ms suppressed");
	fake_set_now_ms(10600);
	fake_fire_event(f.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(f.session) == 2, "T4 event after 600ms sends again");
	fake_fire_event(f.stream, 0x12345678u);
	check(fake_pli_sends(f.session) == 2, "T4 non-decoding-error id ignored");

	Fixture g = fixture_new(4002, 1, 0);
	check(arm(4002) == VFB_ARMED, "T4 arm second stream");
	check(unarm(4002) == 0, "T4 unarm second stream");
	fake_fire_event(g.stream, VFB_DECODING_ERRORS);
	check(fake_pli_sends(g.session) == 0,
	      "T4 event on stream unregistered by unarm drops");
	check(fake_vfu_sends() == 0, "T4 event path did not send a sender VFU");
}

/* T5: negotiated PLI (avpf enabled AND PLI feature) stands down. */
static void test_t5_negotiated_gate(void) {
	fake_reset();
	(void)fixture_new(5001, 1, 1); /* avpf enabled + PLI feature */
	check(arm(5001) == VFB_NEGOTIATED, "T5 negotiated PLI returns NEGOTIATED");
	check(fake_registration_count() == 0, "T5 no callback when negotiated");
	check(fake_add_calls() == 0, "T5 no add when negotiated");
}

/* T6: refresh() keeps sending the sender video frame update and does not PLI. */
static void test_t6_refresh(void) {
	fake_reset();
	Fixture f = fixture_new(6001, 1, 0);
	check(refresh(6001) == VFB_ARMED, "T6 refresh returns ARMED");
	check(fake_vfu_sends() == 1, "T6 refresh sends sender VFU once");
	check(fake_pli_sends(f.session) == 0, "T6 refresh does not send PLI");
}

/* T7 characterization (not a fix): a stream/decoder rebuild with no new arm()
 * leaves the fresh decoder unregistered; refresh() only sends a VFU. The
 * Kotlin tick retries arm only when the cached arm result is NO_STREAM or
 * UNAVAILABLE, so an old ARMED result is not retried. This is the remaining
 * tick-retry gap if the 8.6 s symptom was that case; it needs a Kotlin tick
 * change (outside this single-file fix). */
static void test_t7_rebuild_without_arm_gap(void) {
	fake_reset();
	Fixture a = fixture_new(7001, 1, 0);
	check(arm(7001) == VFB_ARMED, "T7 first arm returns ARMED");
	Fixture b = fixture_new(7001, 1, 0); /* new stream/decoder, no arm() */
	refresh(7001);
	check(fake_vfu_sends() == 1, "T7 refresh sends VFU on the new stream");
	check(fake_registration_count() == 1, "T7 only the old decoder is registered");
	check(fake_registration_is(0, a.decoder, a.stream),
	      "T7 registration still points at the old stream/decoder");
	check(fake_registration_count_for(b.decoder, b.stream) == 0,
	      "T7 fresh decoder/stream has no callback after refresh alone");
}

int main(void) {
	printf("video_feedback host test (fake SDK stubs)\n");

	test_t1_rebuild_destroys_old_decoder();
	test_t2_unarm_no_remove();
	test_t2b_rearm_after_unarm();
	test_t2c_unarm_after_decoder_destroy();
	test_t3_idempotent_arm();
	test_t4_rate_limit();
	test_t5_negotiated_gate();
	test_t6_refresh();
	test_t7_rebuild_without_arm_gap();

	if (failures != 0) {
		printf("\nRESULT: FAIL (%d check(s))\n", failures);
		fake_free_all();
		return 1;
	}
	printf("\nRESULT: PASS (all checks)\n");
	fake_free_all();
	return 0;
}