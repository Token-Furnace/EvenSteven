#include "fake_core.h"

bool_t rtp_session_avpf_enabled(void *session) {
	return fake_session_avpf_enabled(session);
}

FakeVfbProfile *rtp_session_get_send_profile(void *session) {
	return fake_session_profile(session);
}

int rtp_session_get_send_payload_type(void *session) {
	return fake_session_send_pt(session);
}

bool_t rtp_session_has_fb_packets_to_send(void *session) {
	return fake_session_has_fb(session);
}

void rtp_session_send_rtcp_fb_pli(void *session) {
	fake_session_send_pli(session);
}

void rtp_session_send_regular_rtcp_packet_and_reschedule(void *session, uint64_t now) {
	fake_session_send_regular(session, now);
}

#ifndef FAKE_NO_FEATURE_HELPER
bool_t rtp_session_avpf_payload_type_feature_enabled(void *session, unsigned char feature) {
	return fake_session_feature_enabled(session, feature);
}
#endif