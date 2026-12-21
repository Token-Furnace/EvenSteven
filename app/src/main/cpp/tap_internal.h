/*
 * EvenSteven #834 - shared state of the Linphone PCM tap filter
 * (evensteven_tap.c) and its JNI bridge (tap_jni.c).
 *
 * One native library instance serves one Linphone Core. The SDK creates one
 * MSFilter from our MSFilterDesc per AudioStream (one per call, recreated on
 * stream stop), and the app tags the filter of a given call with a slot
 * through Call.getNativePointer() -> linphone_call_get_stream() ->
 * AudioStream.ec (see tap_jni.c). The filter's process() then copies pin 1
 * (NEAR) and pin 0 (FAR) into the slot's rings.
 *
 * Lifetime (K9 fix): filter states live in a static, process-lifetime pool
 * (g_tap_states) guarded by g_tap_registry_lock. They are never freed, so a
 * JNI thread that resolved a filter can never dereference freed memory; the
 * lock serializes claim/release/bind/unbind against the SDK's init/uninit.
 */

#ifndef EVENSTEVEN_TAP_INTERNAL_H
#define EVENSTEVEN_TAP_INTERNAL_H

#include "ms_abi.h"
#include "pcm_tap_ring.h"

#include <stdatomic.h>

#define TAP_FILTER_NAME "EvenStevenTap"
#define TAP_STOCK_EC_NAME "MSWebRTCAEC"

/*
 * Our own filter method: put the instance in graph-surgery mode. On a device
 * whose sound card runs a hardware AEC the SDK destroys the software EC slot,
 * so the tap is spliced directly into the live graph instead (tap_jni.c) and
 * must stay a pure pass-through: the chained software AEC is dropped, because
 * the hardware AEC is already cancelling echo and the SDK only disables the
 * hardware AEC when a software EC is present (audiostream.c 5.4.129:1569-1576),
 * which is not our case. Called once, right after creation, before any link.
 */
#define MS_TAP_SET_SURGERY_MODE MS_FILTER_METHOD_ID(MS_FILTER_PLUGIN_ID, 1, 0)

/* Bounded registries: no allocation on the audio thread, ever. */
#define TAP_MAX_FILTERS 8
#define TAP_MAX_SLOTS 32
#define TAP_CALL_KEY_MAX 64

/* Ring capacity per leg: 1 s at the 48 kHz maximum codec rate (6 s at 8 kHz). */
#define TAP_RING_SAMPLES 48000

typedef struct {
    char call_key[TAP_CALL_KEY_MAX];
    _Atomic uint32_t key_epoch;   /* seqlock: odd while call_key is rewritten */
    _Atomic uint32_t generation;
    _Atomic int active;
    _Atomic int near_muted;
    _Atomic int paused;
    _Atomic int rate;            /* last sample rate set on the EC filter */
    /*
     * Quiesce counters (K9): the audio thread wraps its copy in pushing,
     * the drain thread wraps its pop in draining. Slot reuse resets the
     * rings only after both are zero, so reset can never clobber an
     * in-flight producer or consumer.
     */
    _Atomic int pushing;
    _Atomic int draining;
    struct pcm_tap_ring near_ring;
    struct pcm_tap_ring far_ring;
} TapSlot;

typedef struct {
    _Atomic(MSFilter *) self; /* owning filter; NULL while the entry is dead */
    MSFilter *inner_aec;      /* stock MSWebRTCAEC chained inside the tap */
    _Atomic int slot;         /* index into g_tap_slots, -1 when unbound */
    _Atomic int sample_rate;
    _Atomic int nchannels;
    _Atomic int in_use;
} TapFilterState;

/*
 * SDK entry points resolved with dlsym by tap_jni.c (the tap library has no
 * link-time dependency on the Linphone .so files). NULL until registration.
 */
typedef int (*TapCallMethodFn)(MSFilter *, unsigned int, void *);
typedef MSFilterDesc *(*TapLookupDescFn)(MSFactory *, const char *);
typedef MSFilter *(*TapCreateFromDescFn)(MSFactory *, MSFilterDesc *);
typedef void (*TapFilterDestroyFn)(MSFilter *);
typedef mblk_t *(*TapGetqFn)(queue_t *);
typedef void (*TapPutqFn)(queue_t *, mblk_t *);
typedef void (*TapAddNotifyFn)(MSFilter *, MSFilterNotifyFunc, void *, bool_t);
typedef void (*TapNotifyFn)(MSFilter *, unsigned int, void *);
typedef MSQueue *(*TapQueueNewFn)(MSFilter *, int, MSFilter *, int);
typedef void (*TapQueueDestroyFn)(MSQueue *);

extern TapCallMethodFn g_tap_call_method;
extern TapLookupDescFn g_tap_lookup_desc;
extern TapCreateFromDescFn g_tap_create_from_desc;
extern TapFilterDestroyFn g_tap_destroy_filter;
extern TapGetqFn g_tap_getq;
extern TapPutqFn g_tap_putq;
extern TapAddNotifyFn g_tap_add_notify;
extern TapNotifyFn g_tap_notify;
extern TapQueueNewFn g_tap_queue_new;
extern TapQueueDestroyFn g_tap_queue_destroy;

extern TapFilterState g_tap_states[TAP_MAX_FILTERS];
extern TapSlot g_tap_slots[TAP_MAX_SLOTS];
extern MSFactory *g_tap_factory;
extern MSFilterDesc g_tap_desc;
extern _Atomic int g_tap_registered;

/* Registry helpers (evensteven_tap.c). Safe from any thread (internal lock). */
int tap_slot_acquire(const char *call_key, int rate, uint32_t *generation_out);
void tap_slot_release(int slot);
int tap_filter_count(void);
int tap_slot_find(const char *call_key);
/* Binds [slot] to the filter that currently owns [ec], or -1 when [ec] is not
 * a live EvenSteven filter. Crash-safe: [ec] is only compared, never deref'd. */
int tap_bind_ec(MSFilter *ec, int slot, uint32_t generation);
/* True while [ec] is a live EvenSteven filter (compared, never deref'd). */
int tap_ec_known(MSFilter *ec);
/* Clears the binding of every filter that points at [slot] (native unbind). */
void tap_unbind_slot(int slot);
/* Sample rate the EC filter last reported (0 when unknown). */
int tap_ec_sample_rate(MSFilter *ec);

#endif /* EVENSTEVEN_TAP_INTERNAL_H */
