#include "fake_core.h"

int media_stream_get_state(void *stream) {
	FakeMediaStream *s = (FakeMediaStream *)stream;
	if (s == NULL || s->magic != FAKE_STREAM_MAGIC)
		fake_fail("media_stream_get_state: bogus stream %p", stream);
	return s->state;
}

void *media_stream_get_rtp_session(void *stream) {
	FakeMediaStream *s = (FakeMediaStream *)stream;
	if (s == NULL || s->magic != FAKE_STREAM_MAGIC)
		fake_fail("media_stream_get_rtp_session: bogus stream %p", stream);
	return s->session;
}

void video_stream_send_vfu(void *stream) {
	(void)stream;
	fake_note_vfu_send();
}

void ms_filter_add_notify_callback(MSFilter *filter, MSFilterNotifyFunc fn, void *userdata,
				   bool_t propagate) {
	fake_add_notify((FakeMSFilter *)filter, fn, userdata, propagate);
}

void ms_filter_remove_notify_callback(MSFilter *filter, MSFilterNotifyFunc fn, void *userdata) {
	fake_remove_notify((FakeMSFilter *)filter, fn, userdata);
}