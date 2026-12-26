#ifndef EVENSTEVEN_VFB_HOST_STUBS_OBJECTS_H
#define EVENSTEVEN_VFB_HOST_STUBS_OBJECTS_H

/*
 * Host-only fake objects for video_feedback.c.
 *
 * The production file includes ms_abi.h, which transcribes the SDK's
 * MSFilter prefix. The fake filters below repeat that prefix and add a
 * test-only trailer (magic/poisoned) so the fake notify functions can tell a
 * live filter from a destroyed one. The trailer starts exactly after the real
 * MSFilter size; video_feedback.c only reads decoder->factory inside the
 * prefix, so the trailer cannot affect it.
 *
 * The fake media stream repeats the two offsets video_feedback.c reads on
 * LP64 (decoder=96, factory=224) and keeps the rest reserved, so the
 * production offsets are exercised, not bypassed.
 */

#include <stddef.h>
#include <stdint.h>
#include <stdbool.h>

#include "ms_abi.h"

#define FAKE_FILTER_MAGIC 0x56464246u /* "VFB_F" */
#define FAKE_STREAM_MAGIC 0x56464253u /* "VFB_S" */
#define FAKE_FACTORY_MAGIC 0x56464246u

typedef struct {
	MSFilterDesc *desc;
	ms_mutex_t lock;
	MSQueue **inputs;
	MSQueue **outputs;
	MSFactory *factory;
	int n_connected_inputs, n_connected_outputs;
	void *data;
	MSTicker *ticker;
	uint32_t magic;
	int poisoned;
} FakeMSFilter;

typedef struct {
	unsigned char reserved0[96];
	MSFilter *decoder;
	unsigned char reserved1[224 - 104];
	MSFactory *factory;
	/* Test-only fields after the two offsets production code reads. */
	int state;
	void *session;
	uint64_t magic;
	int poisoned;
} FakeMediaStream;

typedef struct {
	uint64_t magic;
} FakeMSFactory;

/* Mirror of the private VfbAvpf/VfbPayloadType/VfbProfile typedefs in
 * video_feedback.c (LP64 layout, asserted below). */
typedef struct {
	unsigned char features;
	unsigned char rpsi_compatibility;
	uint16_t trr_interval;
} FakeVfbAvpf;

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
	FakeVfbAvpf avpf;
	int flags;
	void *user_data;
} FakeVfbPayloadType;

typedef struct {
	char *name;
	FakeVfbPayloadType *payload[128];
} FakeVfbProfile;

typedef struct {
	FakeVfbProfile profile;
	FakeVfbPayloadType pt;
	int send_pt;
	int avpf_enabled; /* rtp_session_avpf_enabled() */
	int pli_feature;  /* optional feature-helper answer */
	int has_fb;
	uint64_t pli_sends;
	uint64_t regular_sends;
	uint64_t last_regular_now;
} FakeRtpSession;

_Static_assert(offsetof(FakeMSFilter, factory) == offsetof(MSFilter, factory),
	       "FakeMSFilter must keep the SDK factory offset");
_Static_assert(offsetof(FakeMSFilter, magic) >= sizeof(MSFilter),
	       "FakeMSFilter trailer must follow the SDK MSFilter prefix");
_Static_assert(offsetof(FakeMediaStream, decoder) == 96,
	       "FakeMediaStream decoder must sit at offset 96 (LP64 SDK)");
_Static_assert(offsetof(FakeMediaStream, factory) == 224,
	       "FakeMediaStream factory must sit at offset 224 (LP64 SDK)");
_Static_assert(offsetof(FakeVfbPayloadType, mime_type) == 32,
	       "fake payload mime_type offset");
_Static_assert(offsetof(FakeVfbPayloadType, avpf) == 64,
	       "fake payload avpf offset");
_Static_assert(offsetof(FakeVfbPayloadType, flags) == 68,
	       "fake payload flags offset");
_Static_assert(sizeof(FakeVfbPayloadType) == 80,
	       "fake payload size");
_Static_assert(offsetof(FakeVfbProfile, payload) == 8,
	       "fake profile payload array offset");

#endif /* EVENSTEVEN_VFB_HOST_STUBS_OBJECTS_H */