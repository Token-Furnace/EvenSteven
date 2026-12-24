#ifndef EVENSTEVEN_VFB_HOST_STUBS_CORE_H
#define EVENSTEVEN_VFB_HOST_STUBS_CORE_H

#include <stdarg.h>
#include <stdint.h>
#include <stdbool.h>

#include "fake_objects.h"

FakeMSFactory *fake_new_factory(void);
FakeMSFilter *fake_new_filter(FakeMSFactory *factory);
FakeRtpSession *fake_new_session(int avpf_enabled, int pli_feature);
FakeMediaStream *fake_new_stream(FakeMSFilter *decoder, FakeMSFactory *factory,
				 FakeRtpSession *session, int state);
void fake_set_call_stream(long long call, FakeMediaStream *stream);
FakeMediaStream *fake_call_get_stream(long long call, int type);

/* The fake SDK entry points. Filters are the fake objects (the prefix is the
 * SDK MSFilter layout; the trailer is the poison/magic used by the test). */
void fake_add_notify(FakeMSFilter *filter, MSFilterNotifyFunc fn, void *userdata,
		     bool_t propagate);
void fake_remove_notify(FakeMSFilter *filter, MSFilterNotifyFunc fn, void *userdata);
void fake_destroy_filter(FakeMSFilter *filter);

/* Test drivers. */
void fake_fire_event(FakeMediaStream *stream, unsigned int id);
void fake_invoke_callback(MSFilterNotifyFunc fn, void *userdata, FakeMSFilter *filter,
			  unsigned int id);

/* Inspectors. */
int fake_registration_count(void);
int fake_registration_is(int index, FakeMSFilter *filter, void *userdata);
int fake_registration_count_for(FakeMSFilter *filter, void *userdata);
MSFilterNotifyFunc fake_last_callback_fn(void);
void *fake_last_callback_userdata(void);
FakeMSFilter *fake_last_callback_filter(void);
unsigned long fake_remove_attempts(void);
unsigned long fake_add_calls(void);
unsigned long fake_remove_attempts_for(FakeMSFilter *filter);
unsigned long fake_pli_sends(FakeRtpSession *session);
unsigned long fake_regular_sends(FakeRtpSession *session);
unsigned long fake_vfu_sends(void);
void fake_note_vfu_send(void);
unsigned long fake_destroyed_filters(void);
void fake_free_all(void);

void fake_reset(void);
void fake_set_now_ms(uint64_t now);
uint64_t fake_now_ms(void);
void fake_set_avpf_enabled(FakeRtpSession *session, int enabled);
void fake_set_pli_feature(FakeRtpSession *session, int feature);
void fake_set_has_fb(FakeRtpSession *session, int has_fb);

/* RTP helpers used by the libortp stub. */
bool_t fake_session_avpf_enabled(void *session);
FakeVfbProfile *fake_session_profile(void *session);
int fake_session_send_pt(void *session);
bool_t fake_session_has_fb(void *session);
void fake_session_send_pli(void *session);
void fake_session_send_regular(void *session, uint64_t now);
bool_t fake_session_feature_enabled(void *session, unsigned char feature);

void fake_fail(const char *fmt, ...);

#endif /* EVENSTEVEN_VFB_HOST_STUBS_CORE_H */