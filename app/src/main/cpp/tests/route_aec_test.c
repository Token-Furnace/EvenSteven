// Native callback cadence tests for the route-aware AEC wrapper. Synthetic PCM only.
// In app/src/main/cpp, build on an Android NDK builder with x86_64-linux-android30-clang
// -std=c11 -Wall -Wextra -Werror -O2 -I. tests/route_aec_test.c route_aec.c -ldl -o cadence
// Run on x86_64 Android with LD_LIBRARY_PATH pointing to the same APK’s extracted x86_64 libs.
// Assertions must be enabled. Uses the public 5.5.52 ticker prefix and the real WebRTC filter.
#include "ms_abi.h"
#include <assert.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

extern MSFilterDesc *route_aec_descriptor(void *sdk, MSFilterDesc *stock);

typedef struct _MSTicker {
    pthread_mutex_t lock;
    pthread_cond_t cond;
    void *execution, *tasks;
    pthread_t thread;
    int interval, id;
    uint32_t ticks;
    uint64_t time;
    char unused[1024];
} MSTicker;

typedef struct Api {
    MSFactory *(*factory_new)(void);
    MSFilter *(*create)(MSFactory *, MSFilterDesc *);
    int (*method)(MSFilter *, unsigned int, void *);
    MSQueue *(*queue_new)(MSFilter *, int, MSFilter *, int);
    void (*queue_destroy)(MSQueue *);
    void (*filter_destroy)(MSFilter *);
    void (*factory_destroy)(MSFactory *);
    mblk_t *(*allocb)(size_t, int);
    void (*freemsg)(mblk_t *);
    void (*putq)(queue_t *, mblk_t *);
    mblk_t *(*getq)(queue_t *);
} Api;

typedef struct Bytes {
    unsigned char *data;
    size_t len, cap;
} Bytes;

typedef struct Instance {
    MSFactory *factory;
    MSFilter *filter;
    MSTicker *ticker;
    int rate;
} Instance;

static Api api;
static void *sdk;
static MSFilterDesc *stock_desc, *candidate_desc;

static void append(Bytes *b, const void *data, size_t len) {
    if (b->len + len > b->cap) {
        size_t cap = b->cap ? b->cap : 4096;
        while (cap < b->len + len) cap *= 2;
        unsigned char *p = realloc(b->data, cap);
        assert(p);
        b->data = p;
        b->cap = cap;
    }
    memcpy(b->data + b->len, data, len);
    b->len += len;
}

static void load_api(void) {
#define LOAD(field, symbol) do { *(void **)(&api.field) = dlsym(sdk, symbol); assert(api.field); } while (0)
    LOAD(factory_new, "ms_factory_new");
    LOAD(create, "ms_factory_create_filter_from_desc");
    LOAD(method, "ms_filter_call_method");
    LOAD(queue_new, "ms_queue_new");
    LOAD(queue_destroy, "ms_queue_destroy");
    LOAD(filter_destroy, "ms_filter_destroy");
    LOAD(factory_destroy, "ms_factory_destroy");
    LOAD(allocb, "allocb");
    LOAD(freemsg, "freemsg");
    LOAD(putq, "putq");
    LOAD(getq, "getq");
#undef LOAD
}

static Instance make_instance(MSFilterDesc *desc, int rate) {
    Instance x = {0};
    x.rate = rate;
    x.factory = api.factory_new();
    assert(x.factory);
    x.filter = api.create(x.factory, desc);
    assert(x.filter && x.filter->desc == desc);
    x.ticker = calloc(1, sizeof(*x.ticker)); assert(x.ticker); x.ticker->interval = 5;
    x.filter->ticker = x.ticker;
    for (int i = 0; i < 2; ++i) {
        x.filter->inputs[i] = api.queue_new(NULL, 0, x.filter, i);
        x.filter->outputs[i] = api.queue_new(x.filter, i, NULL, 0);
        assert(x.filter->inputs[i] && x.filter->outputs[i]);
    }
    x.filter->n_connected_inputs = x.filter->n_connected_outputs = 2;
    assert(api.method(x.filter, MS_FILTER_SET_SAMPLE_RATE, &rate) == rate);
    int read_rate = 0;
    assert(api.method(x.filter, MS_FILTER_GET_SAMPLE_RATE, &read_rate) == 0);
    assert(read_rate == rate);
    desc->preprocess(x.filter);
    return x;
}

static void destroy_instance(Instance *x) {
    x->filter->desc->postprocess(x->filter);
    for (int i = 0; i < 2; ++i) {
        mblk_t *m;
        while ((m = api.getq(&x->filter->inputs[i]->q))) api.freemsg(m);
        while ((m = api.getq(&x->filter->outputs[i]->q))) api.freemsg(m);
        api.queue_destroy(x->filter->inputs[i]);
        api.queue_destroy(x->filter->outputs[i]);
        x->filter->inputs[i] = NULL;
        x->filter->outputs[i] = NULL;
    }
    x->filter->n_connected_inputs = x->filter->n_connected_outputs = 0;
    x->filter->ticker = NULL;
    api.filter_destroy(x->filter);
    api.factory_destroy(x->factory);
    free(x->ticker);
}

static void put_block(Instance *x, int pin, const unsigned char *data, size_t len) {
    mblk_t *m = api.allocb(len, 0);
    assert(m);
    memcpy(m->b_wptr, data, len);
    m->b_wptr += len;
    api.putq(&x->filter->inputs[pin]->q, m);
}

static size_t drain(Instance *x, int pin, Bytes *bytes, size_t frame_bytes,
                    int exact_frame, int *blocks) {
    size_t total = 0;
    mblk_t *m;
    while ((m = api.getq(&x->filter->outputs[pin]->q))) {
        size_t len = (size_t)(m->b_wptr - m->b_rptr);
        assert(len > 0 && len % 2 == 0);
        if (exact_frame) assert(len == frame_bytes);
        append(bytes, m->b_rptr, len);
        total += len;
        if (blocks) ++*blocks;
        api.freemsg(m);
    }
    return total;
}

static void process(Instance *x, int tick) {
    x->ticker->ticks = (uint32_t)(tick + 1);
    x->ticker->time = (uint64_t)(tick + 1) * 5;
    x->filter->desc->process(x->filter);
}

static void make_pcm(unsigned char *p, size_t samples, int seed) {
    int16_t *s = (int16_t *)p;
    for (size_t i = 0; i < samples; ++i) {
        // Distinct deterministic, bounded signal per direction and callback.
        int v = ((int)((i * 97u + (unsigned)seed * 7919u) % 24001u)) - 12000;
        s[i] = (int16_t)v;
    }
}

static void immediate_render_and_cold_start(void) {
    const int rate = 16000;
    size_t bytes = (size_t)rate * 20 / 1000 * 2;
    unsigned char *src = malloc(bytes);
    assert(src);
    make_pcm(src, bytes / 2, 7);
    Instance old = make_instance(stock_desc, rate);
    Bytes old_out = {0};
    put_block(&old, 0, src, bytes);
    process(&old, 0); // no mic has ever arrived
    drain(&old, 0, &old_out, bytes, 0, NULL);
    assert(old_out.len < bytes); // required detected stock cold-start negative
    printf("NEGATIVE stock cold-start render: emitted=%zu expected=%zu detected=miss\n", old_out.len, bytes);
    free(old_out.data);
    destroy_instance(&old);

    Instance x = make_instance(candidate_desc, rate);
    Bytes got = {0};
    put_block(&x, 0, src, bytes);
    process(&x, 0); // candidate must forward without a microphone callback
    drain(&x, 0, &got, bytes, 0, NULL);
    assert(got.len == bytes && memcmp(got.data, src, bytes) == 0);
    printf("PASS candidate cold-start render: bytes=%zu immediate mic=absent\n", bytes);
    free(got.data);
    destroy_instance(&x);
    free(src);
}

static void healthy_control(int rate, MSFilterDesc *desc) {
    size_t render_bytes = (size_t)rate / 100 * 2;
    size_t mic_bytes = (size_t)rate * 10 / 1000 * 2;
    unsigned char *render = malloc(render_bytes), *mic = malloc(mic_bytes);
    assert(render && mic);
    make_pcm(render, render_bytes / 2, rate + 1);
    make_pcm(mic, mic_bytes / 2, rate + 2);
    Instance x = make_instance(desc, rate);
    Bytes rout = {0}, mout = {0};
    put_block(&x, 0, render, render_bytes);
    put_block(&x, 1, mic, mic_bytes);
    process(&x, 0);
    drain(&x, 0, &rout, render_bytes, 1, NULL);
    int mic_blocks = 0;
    drain(&x, 1, &mout, (size_t)rate / 100 * 2, 1, &mic_blocks);
    assert(rout.len == render_bytes && memcmp(rout.data, render, render_bytes) == 0);
    assert(mout.len == mic_bytes && mic_blocks == 1);
    printf("PASS healthy rate=%d desc=%s renderBytes=%zu mic10msPackets=%d\n",
           rate, desc == stock_desc ? "stock" : "candidate", rout.len, mic_blocks);
    free(rout.data); free(mout.data); free(render); free(mic);
    destroy_instance(&x);
}

static void mismatched_render(int rate) {
    const size_t ten = (size_t)rate / 100 * 2, twenty = ten * 2;
    unsigned char *render = malloc(twenty), *mic = malloc(ten);
    assert(render && mic);
    make_pcm(render, twenty / 2, rate + 31);
    make_pcm(mic, ten / 2, rate + 32);
    for (int which = 0; which < 2; ++which) {
        MSFilterDesc *desc = which ? candidate_desc : stock_desc;
        Instance x = make_instance(desc, rate);
        Bytes rout = {0}, mout = {0};
        put_block(&x, 0, render, twenty);
        put_block(&x, 1, mic, ten);
        process(&x, 0);
        int mic_blocks = 0;
        drain(&x, 0, &rout, ten, 0, NULL);
        drain(&x, 1, &mout, ten, 1, &mic_blocks);
        assert(mout.len == ten && mic_blocks == 1);
        size_t first = rout.len;
        assert(first == (which ? twenty : ten));
        assert(memcmp(rout.data, render, first) == 0);

        put_block(&x, 1, mic, ten);
        process(&x, 1);
        drain(&x, 0, &rout, ten, 0, NULL);
        drain(&x, 1, &mout, ten, 1, &mic_blocks);
        assert(mic_blocks == 2 && mout.len == twenty);
        assert(rout.len == twenty && memcmp(rout.data, render, twenty) == 0);
        printf("PASS mismatched rate=%d desc=%s firstRenderBytes=%zu afterSecondMicBytes=%zu exactFinal=yes\n",
               rate, which ? "candidate" : "stock", first, rout.len);
        free(rout.data); free(mout.data);
        destroy_instance(&x);
    }
    free(render); free(mic);
}

static void burst_and_empty_tick(void) {
    const int rate = 48000;
    const size_t ten = (size_t)rate / 100 * 2, burst_bytes = ten * 6;
    unsigned char *mic = malloc(burst_bytes);
    assert(mic);
    make_pcm(mic, burst_bytes / 2, 48060);
    Instance x = make_instance(candidate_desc, rate);
    Bytes sent = {0};
    int packets = 0;
    put_block(&x, 1, mic, burst_bytes);
    process(&x, 0);
    drain(&x, 1, &sent, ten, 1, &packets);
    assert(packets == 6 && sent.len == burst_bytes);
    process(&x, 1); // no input on the following tick
    int extra = 0;
    size_t after_burst = sent.len;
    drain(&x, 1, &sent, ten, 1, &extra);
    int invented = 0;
    for (size_t i = after_burst; i < sent.len; ++i) invented |= sent.data[i];
    assert(extra == 0 && !invented);
    printf("PASS 48kHz 60ms burst packets=%d nextNoInputPackets=%d nextNoInputNonzero=%d\n",
           packets, extra, !!invented);
    free(sent.data); free(mic);
    destroy_instance(&x);
}

static double energy(const unsigned char *p, size_t bytes) {
    const int16_t *s = (const int16_t *)p;
    double sum = 0;
    for (size_t i = 0; i < bytes / 2; ++i) sum += (double)s[i] * s[i];
    return bytes ? sum / (double)(bytes / 2) : 0;
}

static void bypass_round_trip(void) {
    const int rate = 16000;
    const size_t ten = (size_t)rate / 100 * 2;
    unsigned char *render = malloc(ten), *mic = malloc(ten);
    assert(render && mic);
    make_pcm(render, ten / 2, 715);
    make_pcm(mic, ten / 2, 716);
    Instance x = make_instance(candidate_desc, rate);
    Bytes sent = {0};
    bool_t on = 1, state = 0;
    assert(api.method(x.filter, MS_ECHO_CANCELLER_SET_BYPASS_MODE, &on) == 0);
    assert(api.method(x.filter, MS_ECHO_CANCELLER_GET_BYPASS_MODE, &state) == 0 && state == 1);
    put_block(&x, 0, render, ten);
    put_block(&x, 1, mic, ten);
    process(&x, 0);
    int packets = 0;
    drain(&x, 1, &sent, ten, 1, &packets);
    assert(packets == 1 && sent.len == ten && memcmp(sent.data, mic, ten) == 0);

    bool_t off = 0;
    assert(api.method(x.filter, MS_ECHO_CANCELLER_SET_BYPASS_MODE, &off) == 0);
    state = 1;
    assert(api.method(x.filter, MS_ECHO_CANCELLER_GET_BYPASS_MODE, &state) == 0 && state == 0);
    Bytes restored = {0};
    packets = 0;
    memcpy(mic, render, ten); // known fully correlated synthetic echo
    for (int tick = 1; tick <= 25; ++tick) {
        make_pcm(render, ten / 2, 900 + tick);
        memcpy(mic, render, ten);
        put_block(&x, 0, render, ten);
        put_block(&x, 1, mic, ten);
        process(&x, tick);
        int just_now = 0;
        drain(&x, 1, &restored, ten, 1, &just_now);
        assert(just_now == 1);
        packets += just_now;
    }
    assert(packets == 25 && restored.len == 25 * ten && energy(restored.data, restored.len) > 1.0);
    // The normal path must process the matched render/mic echo after bypass is
    // disabled. Report attenuation without assuming a fixed SDK threshold.
    double raw_ms = energy(mic, ten);
    double clean_ms = energy(restored.data + restored.len - ten, ten);
    assert(memcmp(restored.data + restored.len - ten, mic, ten) != 0);
    printf("PASS bypass on=raw; restore=normal-aec state=off matchedEchoRawMS=%.1f outputMS=%.1f\n",
           raw_ms, clean_ms);
    free(sent.data); free(restored.data); free(render); free(mic);
    destroy_instance(&x);
}

static void callback_case(int rate, int mic_ms, int stalled) {
    Instance x = make_instance(candidate_desc, rate);
    const size_t sample_bytes = 2;
    const size_t ten_ms_bytes = (size_t)rate / 100 * sample_bytes;
    const size_t render_bytes = (size_t)rate * 20 / 1000 * sample_bytes;
    const size_t mic_bytes = (size_t)rate * (size_t)mic_ms / 1000 * sample_bytes;
    const size_t mic_samples = mic_bytes / sample_bytes;
    unsigned char *render = malloc(render_bytes), *mic = malloc(mic_bytes);
    assert(render && mic);
    Bytes expected_render = {0}, actual_render = {0}, actual_mic = {0};
    size_t captured_bytes = 0;
    int mic_packets = 0, render_events = 0;
    int next_render_ms = 5; // render callback starts 5 ms off the mic cadence
    int next_mic_ms = mic_ms;
    int seed = rate + mic_ms;

    for (int now = 5; now <= 200; now += 5) {
        int has_render = now == next_render_ms;
        int has_mic = now == next_mic_ms;
        if (!has_render && !has_mic) continue;
        if (has_render) {
            make_pcm(render, render_bytes / sample_bytes, seed++);
            append(&expected_render, render, render_bytes);
            put_block(&x, 0, render, render_bytes);
            next_render_ms += 20;
            ++render_events;
        }
        if (has_mic) {
            int in_start_stall = stalled && now <= 20;
            int in_mid_stall = stalled && now >= 80 && now <= 110;
            if (!in_start_stall && !in_mid_stall) {
                make_pcm(mic, mic_samples, seed++);
                put_block(&x, 1, mic, mic_bytes);
                captured_bytes += mic_bytes;
            }
            next_mic_ms += mic_ms;
        }
        process(&x, now / 5);
        drain(&x, 0, &actual_render, ten_ms_bytes, 0, NULL);
        int expected_mic_packets = (int)(captured_bytes / ten_ms_bytes);
        int before = mic_packets;
        drain(&x, 1, &actual_mic, ten_ms_bytes, 1, &mic_packets);
        // The filter must release exactly the complete 10 ms packets now
        // available; short callbacks stay buffered until a whole packet exists.
        assert(mic_packets == expected_mic_packets);
        assert(mic_packets - before <= (mic_ms + 9) / 10);
        // Every render callback, including the initial no-mic callback, must
        // have emerged on this same process call, in original payload order.
        if (has_render) {
            assert(actual_render.len == expected_render.len);
            assert(memcmp(actual_render.data, expected_render.data, expected_render.len) == 0);
        }
        assert(actual_mic.len == (size_t)mic_packets * ten_ms_bytes);
    }
    assert(render_events == 10);
    assert(actual_render.len == expected_render.len);
    assert(mic_packets == (int)(captured_bytes / ten_ms_bytes));
    printf("PASS candidate rate=%d micCallback=%dms stall=%s render20msCallbacks=%d immediateBytes=%zu mic10msPackets=%d capturedBytes=%zu\n",
           rate, mic_ms, stalled ? "start+mid" : "none", render_events,
           actual_render.len, mic_packets, captured_bytes);
    free(expected_render.data); free(actual_render.data); free(actual_mic.data);
    free(render); free(mic);
    destroy_instance(&x);
}

static void reuse_and_concurrent(void) {
    const int rate = 48000;
    const size_t rbytes = (size_t)rate * 20 / 1000 * 2;
    unsigned char *a = malloc(rbytes), *b = malloc(rbytes);
    assert(a && b);
    make_pcm(a, rbytes / 2, 111);
    make_pcm(b, rbytes / 2, 222);
    Instance one = make_instance(candidate_desc, rate);
    Instance two = make_instance(candidate_desc, rate);
    Bytes out1 = {0}, out2 = {0};
    put_block(&one, 0, a, rbytes);
    put_block(&two, 0, b, rbytes); // both live instances queued before either is processed
    process(&one, 1);
    drain(&one, 0, &out1, rbytes, 0, NULL);
    assert(out1.len == rbytes && memcmp(out1.data, a, rbytes) == 0);
    process(&two, 1);
    drain(&two, 0, &out2, rbytes, 0, NULL);
    assert(out2.len == rbytes && memcmp(out2.data, b, rbytes) == 0);
    assert(memcmp(out1.data, out2.data, rbytes) != 0);
    destroy_instance(&one);
    destroy_instance(&two);
    free(out1.data); free(out2.data);

    Instance reused = make_instance(candidate_desc, rate);
    for (int pass = 0; pass < 2; ++pass) {
        if (pass) reused.filter->desc->preprocess(reused.filter);
        Bytes output = {0};
        put_block(&reused, 0, pass ? b : a, rbytes);
        process(&reused, pass + 10);
        drain(&reused, 0, &output, rbytes, 0, NULL);
        assert(output.len == rbytes && memcmp(output.data, pass ? b : a, rbytes) == 0);
        printf("PASS candidate postprocess/preprocess reuse pass=%d renderBytes=%zu\n", pass + 1, output.len);
        free(output.data);
        if (!pass) reused.filter->desc->postprocess(reused.filter);
    }
    destroy_instance(&reused);
    free(a); free(b);
}

// Observe only the reference submitted to WebRTC. The SDK filter still
// processes the real packets. Do not write to its registered descriptor.
static MSFilterDesc observed;
static size_t reference_bytes;
static void observe(MSFilter *inner) {
    queue_t *q = &inner->inputs[0]->q;
    reference_bytes = 0;
    for (mblk_t *m = q->_q_stopper.b_next; m != &q->_q_stopper; m = m->b_next)
        reference_bytes += (size_t)(m->b_wptr - m->b_rptr);
    stock_desc->process(inner);
}

static void resume_without_render(void) {
    Instance x = make_instance(candidate_desc, 16000);
    unsigned char render[640], mic[320];
    reference_bytes = 0;
    make_pcm(render, 320, 90);
    make_pcm(mic, 160, 18);
    put_block(&x, 0, render, sizeof(render));
    process(&x, 0);
    assert(reference_bytes == 0);
    put_block(&x, 1, mic, sizeof(mic));
    process(&x, 2); // first 10ms mic callback follows the 20ms render
    assert(reference_bytes == sizeof(mic));
    put_block(&x, 1, mic, sizeof(mic));
    process(&x, 45); // no render or mic callbacks for over 200ms
    fprintf(stderr, "resume without render: stale bytes=%zu, expected 0\n", reference_bytes);
    assert(reference_bytes == 0);
    put_block(&x, 0, render, sizeof(render));
    put_block(&x, 1, mic, sizeof(mic));
    process(&x, 47);
    assert(reference_bytes == sizeof(mic));
    destroy_instance(&x);
    puts("PASS reference age, before and after gap");
}
static void relink(void) {
    Instance x = make_instance(candidate_desc, 16000);
    unsigned char block[320];
    make_pcm(block, 160, 718);
    MSQueue *render = x.filter->inputs[0], *mic = x.filter->inputs[1];
    MSQueue *play = x.filter->outputs[0], *send = x.filter->outputs[1];
    for (int tick = 0; tick < 12; ++tick) {
        // Switch twice before the old reference expires, then lose a route.
        bool listening = tick % 3 != 1, speaking = tick % 3 != 0;
        x.filter->inputs[0] = listening ? render : NULL;
        x.filter->inputs[1] = speaking ? mic : NULL;
        x.filter->outputs[0] = listening ? play : NULL;
        x.filter->outputs[1] = speaking ? send : NULL;
        if (listening) put_block(&x, 0, block, sizeof(block));
        if (speaking) put_block(&x, 1, block, sizeof(block));
        process(&x, tick);
        mblk_t *out = api.getq(&play->q);
        assert((out != NULL) == listening);
        if (out) {
            assert(!memcmp(out->b_rptr, block, sizeof(block)));
            api.freemsg(out);
        }
        out = api.getq(&send->q);
        assert((out != NULL) == speaking);
        if (out) api.freemsg(out);
        bool_t bypass = 1;
        assert(api.method(x.filter, MS_ECHO_CANCELLER_GET_BYPASS_MODE, &bypass) == 0 && !bypass);
    }
    destroy_instance(&x);
    puts("PASS relink render-only, capture-only, duplex, no forced bypass");
}

int main(void) {
    setbuf(stdout, NULL);
    sdk = dlopen("libmswebrtc.so", RTLD_NOW);
    if (!sdk) { fprintf(stderr, "dlopen libmswebrtc.so: %s\n", dlerror()); return 2; }
    stock_desc = dlsym(sdk, "ms_webrtc_aec_desc");
    assert(stock_desc && !strcmp(stock_desc->name, "MSWebRTCAEC"));
    load_api();
    observed = *stock_desc;
    observed.process = observe;
    candidate_desc = route_aec_descriptor(sdk, &observed);
    assert(candidate_desc && candidate_desc != stock_desc);
    printf("route descriptor=%s stock=%s\n", candidate_desc->name, stock_desc->name);

    immediate_render_and_cold_start();
    const int rates[] = {16000, 32000, 48000};
    for (size_t r = 0; r < sizeof(rates) / sizeof(rates[0]); ++r) {
        int rate = rates[r];
        healthy_control(rate, stock_desc); // independent known-good no-gap control
        healthy_control(rate, candidate_desc);
        mismatched_render(rate);
        callback_case(rate, 5, 0);
        callback_case(rate, 10, 1);
        callback_case(rate, 20, 1);
    }
    burst_and_empty_tick();
    bypass_round_trip();
    reuse_and_concurrent();
    resume_without_render();
    relink();
    dlclose(sdk);
    puts("CADENCE PASS");
    return 0;
}
