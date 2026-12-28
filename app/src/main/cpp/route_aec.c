/*
 * #831. SDK 5.5.52 mswebrtc/mswebrtc_aec3.cc drains the playback queue
 * only when it gets capture frames. During an Android route change the
 * microphone can disappear for a second. Play decoded PCM immediately.
 * Only the private echo reference may wait for the microphone.
 *
 * The original WebRTC filter still processes every microphone sample.
 * Nothing substitutes for missing capture, and no recording sink is opened.
 */
#include "ms_abi.h"
#include <dlfcn.h>
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#define STOCK "MSWebRTCAEC"
#define NAME "EvenStevenRenderAEC"

typedef struct {
    MSFilter *(*create)(MSFactory *, MSFilterDesc *);
    void (*destroy)(MSFilter *);
    int (*method)(MSFilter *, unsigned, void *);
    void (*init_queue)(queue_t *);
    mblk_t *(*take)(queue_t *);
    void (*put)(queue_t *, mblk_t *);
    mblk_t *(*allocate)(size_t, int);
    size_t (*size)(const mblk_t *);
    void (*release)(mblk_t *);
} Api;

static Api api;
static MSFilterDesc *stock;
static MSFilterDesc descriptor;

typedef struct {
    MSFilter *inner;
    MSQueue reference, discarded;
    size_t frame, partial, used;
    // Two 10 ms frames of 48 kHz mono 16-bit audio, private to this stream.
    uint8_t recent[2 * 480 * sizeof(int16_t)];
} RouteAec;

static void init(MSFilter *f) {
    RouteAec *s = calloc(1, sizeof(*s));
    if (s == NULL) {
        // Keep the stock lifecycle, methods and data on allocation failure.
        f->desc = stock;
        stock->init(f);
        return;
    }
    f->data = s;
    s->inner = api.create(f->factory, stock);
    api.init_queue(&s->reference.q);
    api.init_queue(&s->discarded.q);
    s->inner->inputs[0] = &s->reference;
    s->inner->outputs[0] = &s->discarded;
    s->inner->n_connected_inputs = s->inner->n_connected_outputs = 2;
}

static void start(MSFilter *f) {
    RouteAec *s = f->data;
    s->inner->ticker = f->ticker;
    s->inner->inputs[1] = f->inputs[1];
    s->inner->outputs[1] = f->outputs[1];
    stock->preprocess(s->inner);
    int rate = 0;
    api.method(s->inner, MS_FILTER_GET_SAMPLE_RATE, &rate);
    s->frame = (rate == 16000 || rate == 32000 || rate == 48000) ? (size_t)rate / 100 * 2 : 0;
}

static void stop(MSFilter *f) {
    RouteAec *s = f->data;
    stock->postprocess(s->inner);
    s->inner->ticker = NULL;
    s->inner->inputs[1] = s->inner->outputs[1] = NULL;
    s->partial = s->used = 0;
}

static void finish(MSFilter *f) {
    RouteAec *s = f->data;
    api.destroy(s->inner);
    free(s);
}

static void remember(RouteAec *s, const uint8_t *p, size_t bytes) {
    const size_t capacity = 2 * s->frame;
    if (bytes >= capacity) {
        p += bytes - capacity;
        bytes = capacity;
        s->used = 0;
    } else if (s->used + bytes > capacity) {
        size_t keep = capacity - bytes;
        memmove(s->recent, s->recent + s->used - keep, keep);
        s->used = keep;
    }
    memcpy(s->recent + s->used, p, bytes);
    s->used += bytes;
}

static void process(MSFilter *f) {
    RouteAec *s = f->data;
    MSFilter *inner = s->inner;
    // Borrow the current capture pins. The SDK can relink them during a call.
    inner->inputs[1] = f->inputs[1];
    inner->outputs[1] = f->outputs[1];
    bool_t bypass = 0;
    api.method(inner, MS_ECHO_CANCELLER_GET_BYPASS_MODE, &bypass);
    if (s->frame == 0 || bypass) {
        s->used = s->partial = 0;
        inner->inputs[0] = f->inputs[0];
        inner->outputs[0] = f->outputs[0];
        stock->process(inner);
        inner->inputs[0] = &s->reference;
        inner->outputs[0] = &s->discarded;
        return;
    }

    mblk_t *packet;
    while ((packet = api.take(&f->inputs[0]->q))) {
        for (mblk_t *part = packet; part; part = part->b_cont)
            remember(s, part->b_rptr, (size_t)(part->b_wptr - part->b_rptr));
        api.put(&f->outputs[0]->q, packet);
    }

    // The SDK accumulates partial mic packets and consumes 10 ms at a time.
    // Only offer reference frames that it will consume on this very tick.
    queue_t *mic = &f->inputs[1]->q;
    for (packet = mic->_q_stopper.b_next; packet != &mic->_q_stopper; packet = packet->b_next)
        s->partial += api.size(packet);
    size_t bytes = (s->partial < s->used ? s->partial : s->used) / s->frame * s->frame;
    s->partial %= s->frame;
    if (bytes) {
        packet = api.allocate(bytes, 0);
        if (packet) {
            memcpy(packet->b_wptr, s->recent, bytes);
            packet->b_wptr += bytes;
            api.put(&s->reference.q, packet);
        }
        s->used -= bytes;
        memmove(s->recent, s->recent + bytes, s->used);
    }
    stock->process(inner);
    while ((packet = api.take(&s->discarded.q))) api.release(packet);
}

#define FORWARD(id) static int forward_##id(MSFilter *f, void *arg) { \
    return api.method(((RouteAec *)f->data)->inner, id, arg); \
}
#define METHODS(M) M(MS_FILTER_SET_SAMPLE_RATE) M(MS_FILTER_GET_SAMPLE_RATE) \
    M(MS_ECHO_CANCELLER_SET_DELAY) M(MS_ECHO_CANCELLER_GET_DELAY) \
    M(MS_ECHO_CANCELLER_SET_FRAMESIZE) M(MS_ECHO_CANCELLER_SET_TAIL_LENGTH) \
    M(MS_ECHO_CANCELLER_SET_BYPASS_MODE) M(MS_ECHO_CANCELLER_GET_BYPASS_MODE) \
    M(MS_ECHO_CANCELLER_SET_STATE_STRING) M(MS_ECHO_CANCELLER_GET_STATE_STRING)
METHODS(FORWARD)
#define ENTRY(id) {id, forward_##id},
static MSFilterMethod methods[] = { METHODS(ENTRY) {0, NULL} };

static MSFilterDesc descriptor = {
    MS_FILTER_PLUGIN_ID, NAME, "Independent playback with WebRTC echo cancellation",
    MS_FILTER_OTHER, NULL, 2, 2, init, start, process, stop, finish, methods, 0
};

// Called at core creation. The process-wide symbol table is immutable once published.
static pthread_mutex_t install_lock = PTHREAD_MUTEX_INITIALIZER;
static bool configure(void *sdk, MSFilterDesc *original) {
    if (!original || strcmp(original->name, STOCK) || original->ninputs != 2 || original->noutputs != 2 ||
        !original->init || !original->preprocess || !original->process || !original->postprocess || !original->methods)
        return false;
    if (stock) return stock == original;
    for (MSFilterMethod *m = methods; m->id; ++m) {
        MSFilterMethod *it = original->methods;
        while (it->id && it->id != m->id) ++it;
        if (!it->id) return false;
    }
#define LOAD(field, symbol) if (!(api.field = dlsym(sdk, #symbol))) return false
    LOAD(create, ms_factory_create_filter_from_desc);
    LOAD(destroy, ms_filter_destroy);
    LOAD(method, ms_filter_call_method);
    LOAD(init_queue, qinit);
    LOAD(take, getq);
    LOAD(put, putq);
    LOAD(allocate, allocb);
    LOAD(size, msgdsize);
    LOAD(release, freemsg);
    stock = original;
    return true;
}

MSFilterDesc *route_aec_descriptor(void *sdk, MSFilterDesc *original) {
    pthread_mutex_lock(&install_lock);
    bool ready = configure(sdk, original);
    pthread_mutex_unlock(&install_lock);
    return ready ? &descriptor : NULL;
}
