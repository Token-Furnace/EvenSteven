#define _GNU_SOURCE
#include "fake_core.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FAKE_MAX_REGS 128
#define FAKE_MAX_CALLS 16
#define FAKE_MAX_REMOVE_LOG 64

typedef struct {
	MSFilter *filter;
	MSFilterNotifyFunc fn;
	void *userdata;
} FakeReg;

static FakeReg g_regs[FAKE_MAX_REGS];
static int g_reg_count;

typedef struct {
	long long call;
	FakeMediaStream *stream;
} FakeCall;

static FakeCall g_calls[FAKE_MAX_CALLS];
static int g_call_count;

static MSFilter *g_remove_log_filters[FAKE_MAX_REMOVE_LOG];
static unsigned long g_remove_log_counts[FAKE_MAX_REMOVE_LOG];
static int g_remove_log_count;

static MSFilterNotifyFunc g_last_fn;
static void *g_last_userdata;
static MSFilter *g_last_filter;

static unsigned long g_add_calls;
static unsigned long g_remove_attempts;
static unsigned long g_destroyed;
static unsigned long g_vfu_sends;
static uint64_t g_now_ms;

#define FAKE_MAX_TRACK 64
static FakeMSFactory *g_tracked_factories[FAKE_MAX_TRACK];
static FakeMSFilter *g_tracked_filters[FAKE_MAX_TRACK];
static FakeRtpSession *g_tracked_sessions[FAKE_MAX_TRACK];
static FakeMediaStream *g_tracked_streams[FAKE_MAX_TRACK];
static int n_tracked_factories, n_tracked_filters, n_tracked_sessions, n_tracked_streams;

static void track_factory(FakeMSFactory *f) {
	if (n_tracked_factories == FAKE_MAX_TRACK) fake_fail("factory tracking full");
	g_tracked_factories[n_tracked_factories++] = f;
}
static void track_filter(FakeMSFilter *f) {
	if (n_tracked_filters == FAKE_MAX_TRACK) fake_fail("filter tracking full");
	g_tracked_filters[n_tracked_filters++] = f;
}
static void track_session(FakeRtpSession *s) {
	if (n_tracked_sessions == FAKE_MAX_TRACK) fake_fail("session tracking full");
	g_tracked_sessions[n_tracked_sessions++] = s;
}
static void track_stream(FakeMediaStream *s) {
	if (n_tracked_streams == FAKE_MAX_TRACK) fake_fail("stream tracking full");
	g_tracked_streams[n_tracked_streams++] = s;
}

static void free_tracked(void) {
	for (int i = 0; i < n_tracked_filters; i++) free(g_tracked_filters[i]);
	for (int i = 0; i < n_tracked_streams; i++) free(g_tracked_streams[i]);
	for (int i = 0; i < n_tracked_sessions; i++) free(g_tracked_sessions[i]);
	for (int i = 0; i < n_tracked_factories; i++) free(g_tracked_factories[i]);
	n_tracked_filters = n_tracked_streams = n_tracked_sessions = n_tracked_factories = 0;
}

void fake_free_all(void) {
	free_tracked();
	g_reg_count = 0;
	g_call_count = 0;
	g_remove_log_count = 0;
	g_last_fn = NULL;
	g_last_userdata = NULL;
	g_last_filter = NULL;
	g_add_calls = 0;
	g_remove_attempts = 0;
	g_destroyed = 0;
	g_vfu_sends = 0;
	g_now_ms = 0;
}

void fake_fail(const char *fmt, ...) {
	va_list ap;
	fprintf(stderr, "FATAL: ");
	va_start(ap, fmt);
	vfprintf(stderr, fmt, ap);
	va_end(ap);
	fputc('\n', stderr);
	abort();
}

static FakeMSFilter *check_live_filter(FakeMSFilter *filter, const char *what) {
	if (filter == NULL || filter->magic != FAKE_FILTER_MAGIC) {
		fake_fail("%s: bogus MSFilter %p (no magic)", what, (void *)filter);
	}
	if (filter->poisoned) {
		fake_fail("%s: notify on destroyed/poisoned decoder %p "
			  "(regression: code detached a dead filter)",
			  what, (void *)filter);
	}
	return filter;
}

static void record_remove(MSFilter *filter) {
	for (int i = 0; i < g_remove_log_count; i++) {
		if (g_remove_log_filters[i] == filter) {
			g_remove_log_counts[i]++;
			return;
		}
	}
	if (g_remove_log_count == FAKE_MAX_REMOVE_LOG)
		fake_fail("remove log full");
	g_remove_log_filters[g_remove_log_count] = filter;
	g_remove_log_counts[g_remove_log_count] = 1;
	g_remove_log_count++;
}

static int same_reg(const FakeReg *r, MSFilter *filter, MSFilterNotifyFunc fn, void *userdata) {
	return r->filter == filter && r->fn == fn && r->userdata == userdata;
}

void fake_add_notify(FakeMSFilter *filter, MSFilterNotifyFunc fn, void *userdata,
		     bool_t propagate) {
	(void)check_live_filter(filter, "add_notify");
	(void)propagate;
	g_add_calls++;
	for (int i = 0; i < g_reg_count; i++) {
		if (same_reg(&g_regs[i], (MSFilter *)filter, fn, userdata)) {
			/* SDK dedupe: replace in place, still one net registration. */
			g_regs[i] = (FakeReg){ (MSFilter *)filter, fn, userdata };
			g_last_fn = fn;
			g_last_userdata = userdata;
			g_last_filter = (MSFilter *)filter;
			return;
		}
	}
	if (g_reg_count == FAKE_MAX_REGS)
		fake_fail("add_notify: registration table full");
	g_regs[g_reg_count].filter = (MSFilter *)filter;
	g_regs[g_reg_count].fn = fn;
	g_regs[g_reg_count].userdata = userdata;
	g_reg_count++;
	g_last_fn = fn;
	g_last_userdata = userdata;
	g_last_filter = (MSFilter *)filter;
}

void fake_remove_notify(FakeMSFilter *filter, MSFilterNotifyFunc fn, void *userdata) {
	check_live_filter(filter, "remove_notify");
	g_remove_attempts++;
	record_remove((MSFilter *)filter);
	for (int i = 0; i < g_reg_count; i++) {
		if (same_reg(&g_regs[i], (MSFilter *)filter, fn, userdata)) {
			memmove(&g_regs[i], &g_regs[i + 1],
				sizeof(g_regs[0]) * (size_t)(g_reg_count - i - 1));
			g_reg_count--;
			return;
		}
	}
	/* A no-op removal is legal; the attempt log still records it. */
}

void fake_destroy_filter(FakeMSFilter *filter) {
	check_live_filter(filter, "destroy_filter");
	filter->poisoned = 1;
	g_destroyed++;
	/* ms_filter_destroy() drops the filter's notify list. */
	for (int i = 0; i < g_reg_count; i++) {
		if (g_regs[i].filter == (MSFilter *)filter) {
			memmove(&g_regs[i], &g_regs[i + 1],
				sizeof(g_regs[0]) * (size_t)(g_reg_count - i - 1));
			g_reg_count--;
			i--;
		}
	}
}

void fake_fire_event(FakeMediaStream *stream, unsigned int id) {
	for (int i = 0; i < g_reg_count; i++) {
		if (g_regs[i].userdata == stream) {
			g_regs[i].fn(g_regs[i].userdata, g_regs[i].filter, id, NULL);
			return;
		}
	}
	fake_fail("fire_event: no callback registered for stream %p (was it unarmed/destroyed?)",
		  (void *)stream);
}

void fake_invoke_callback(MSFilterNotifyFunc fn, void *userdata, FakeMSFilter *filter,
			  unsigned int id) {
	fn(userdata, (MSFilter *)filter, id, NULL);
}

int fake_registration_count(void) {
	return g_reg_count;
}

int fake_registration_count_for(FakeMSFilter *filter, void *userdata) {
	int n = 0;
	for (int i = 0; i < g_reg_count; i++) {
		if (g_regs[i].filter == (MSFilter *)filter && g_regs[i].userdata == userdata) n++;
	}
	return n;
}

int fake_registration_is(int index, FakeMSFilter *filter, void *userdata) {
	if (index < 0 || index >= g_reg_count) return 0;
	return g_regs[index].filter == (MSFilter *)filter && g_regs[index].userdata == userdata;
}

MSFilterNotifyFunc fake_last_callback_fn(void) { return g_last_fn; }
void *fake_last_callback_userdata(void) { return g_last_userdata; }
FakeMSFilter *fake_last_callback_filter(void) { return (FakeMSFilter *)g_last_filter; }

unsigned long fake_remove_attempts(void) { return g_remove_attempts; }
unsigned long fake_add_calls(void) { return g_add_calls; }

unsigned long fake_remove_attempts_for(FakeMSFilter *filter) {
	for (int i = 0; i < g_remove_log_count; i++) {
		if (g_remove_log_filters[i] == (MSFilter *)filter) return g_remove_log_counts[i];
	}
	return 0;
}

unsigned long fake_pli_sends(FakeRtpSession *session) { return session->pli_sends; }
unsigned long fake_regular_sends(FakeRtpSession *session) { return session->regular_sends; }
unsigned long fake_vfu_sends(void) { return g_vfu_sends; }
void fake_note_vfu_send(void) { g_vfu_sends++; }
unsigned long fake_destroyed_filters(void) { return g_destroyed; }

void fake_reset(void) {
	/* Do not free the fixtures here: video_feedback.c's static armed/rate-limit
	 * registries are not reset by the harness, and freeing would let malloc
	 * reuse addresses and alias stale entries from the previous test. Keep the
	 * objects alive until fake_free_all() at the end of the run. */
	g_reg_count = 0;
	g_call_count = 0;
	g_remove_log_count = 0;
	g_last_fn = NULL;
	g_last_userdata = NULL;
	g_last_filter = NULL;
	g_add_calls = 0;
	g_remove_attempts = 0;
	g_destroyed = 0;
	g_vfu_sends = 0;
	g_now_ms = 0;
}

void fake_set_now_ms(uint64_t now) { g_now_ms = now; }
uint64_t fake_now_ms(void) { return g_now_ms; }

FakeMSFactory *fake_new_factory(void) {
	FakeMSFactory *f = calloc(1, sizeof(*f));
	if (f == NULL) fake_fail("out of memory");
	f->magic = FAKE_FACTORY_MAGIC;
	track_factory(f);
	return f;
}

FakeMSFilter *fake_new_filter(FakeMSFactory *factory) {
	FakeMSFilter *f = calloc(1, sizeof(*f));
	if (f == NULL) fake_fail("out of memory");
	f->magic = FAKE_FILTER_MAGIC;
	f->factory = (MSFactory *)factory;
	track_filter(f);
	return f;
}

FakeRtpSession *fake_new_session(int avpf_enabled, int pli_feature) {
	FakeRtpSession *s = calloc(1, sizeof(*s));
	if (s == NULL) fake_fail("out of memory");
	s->send_pt = 8;
	s->avpf_enabled = avpf_enabled ? 1 : 0;
	s->pli_feature = pli_feature ? 1 : 0;
	s->has_fb = 1;
	s->profile.name = "video";
	s->profile.payload[8] = &s->pt;
	s->pt.type = 96;
	s->pt.clock_rate = 90000;
	s->pt.mime_type = "video/H264";
	s->pt.avpf.features = s->pli_feature ? (1u << 1) : 0u;
	s->pt.avpf.trr_interval = 5000;
	track_session(s);
	return s;
}

FakeMediaStream *fake_new_stream(FakeMSFilter *decoder, FakeMSFactory *factory,
				 FakeRtpSession *session, int state) {
	FakeMediaStream *s = calloc(1, sizeof(*s));
	if (s == NULL) fake_fail("out of memory");
	s->magic = FAKE_STREAM_MAGIC;
	s->decoder = (MSFilter *)decoder;
	s->factory = (MSFactory *)factory;
	s->state = state;
	s->session = session;
	track_stream(s);
	return s;
}

void fake_set_call_stream(long long call, FakeMediaStream *stream) {
	for (int i = 0; i < g_call_count; i++) {
		if (g_calls[i].call == call) {
			g_calls[i].stream = stream;
			return;
		}
	}
	if (g_call_count == FAKE_MAX_CALLS) fake_fail("call table full");
	g_calls[g_call_count].call = call;
	g_calls[g_call_count].stream = stream;
	g_call_count++;
}

FakeMediaStream *fake_call_get_stream(long long call, int type) {
	(void)type;
	for (int i = 0; i < g_call_count; i++) {
		if (g_calls[i].call == call) return g_calls[i].stream;
	}
	return NULL;
}

bool_t fake_session_avpf_enabled(void *session) {
	return ((FakeRtpSession *)session)->avpf_enabled;
}

FakeVfbProfile *fake_session_profile(void *session) {
	return &((FakeRtpSession *)session)->profile;
}

int fake_session_send_pt(void *session) {
	return ((FakeRtpSession *)session)->send_pt;
}

bool_t fake_session_has_fb(void *session) {
	return ((FakeRtpSession *)session)->has_fb;
}

void fake_session_send_pli(void *session) {
	((FakeRtpSession *)session)->pli_sends++;
}

void fake_session_send_regular(void *session, uint64_t now) {
	FakeRtpSession *s = (FakeRtpSession *)session;
	s->regular_sends++;
	s->last_regular_now = now;
}

bool_t fake_session_feature_enabled(void *session, unsigned char feature) {
	FakeRtpSession *s = (FakeRtpSession *)session;
	return (feature == (1u << 1) && s->pli_feature) ? 1 : 0;
}

void fake_set_avpf_enabled(FakeRtpSession *session, int enabled) {
	session->avpf_enabled = enabled ? 1 : 0;
}

void fake_set_pli_feature(FakeRtpSession *session, int feature) {
	session->pli_feature = feature ? 1 : 0;
	session->pt.avpf.features = session->pli_feature ? (1u << 1) : 0u;
}

void fake_set_has_fb(FakeRtpSession *session, int has_fb) {
	session->has_fb = has_fb ? 1 : 0;
}