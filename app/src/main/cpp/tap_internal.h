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
 */

#ifndef EVENSTEVEN_TAP_INTERNAL_H
#define EVENSTEVEN_TAP_INTERNAL_H

#include "ms_abi.h"
#include "pcm_tap_ring.h"

#include <stdatomic.h>

#define TAP_FILTER_NAME "EvenStevenTap"
#define TAP_STOCK_EC_NAME "MSWebRTCAEC"

/* Bounded registries: no allocation on the audio thread, ever. */
#define TAP_MAX_FILTERS 8
#define TAP_MAX_SLOTS 32
#define TAP_CALL_KEY_MAX 64

/* Ring capacity per leg: 1 s at the 48 kHz maximum codec rate (6 s at 8 kHz). */
#define TAP_RING_SAMPLES 48000

typedef struct {
	char call_key[TAP_CALL_KEY_MAX];
	_Atomic uint32_t generation;
	_Atomic int active;
	_Atomic int near_muted;
	_Atomic int paused;
	int rate;
	struct pcm_tap_ring near_ring;
	struct pcm_tap_ring far_ring;
} TapSlot;

typedef struct {
	MSFilter *self;
	MSFilter *inner_aec; /* stock MSWebRTCAEC chained inside the tap */
	_Atomic int slot;    /* index into g_tap_slots, -1 when unbound */
	int sample_rate;
	int nchannels;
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

extern TapCallMethodFn g_tap_call_method;
extern TapLookupDescFn g_tap_lookup_desc;
extern TapCreateFromDescFn g_tap_create_from_desc;
extern TapFilterDestroyFn g_tap_destroy_filter;
extern TapGetqFn g_tap_getq;
extern TapPutqFn g_tap_putq;
extern TapAddNotifyFn g_tap_add_notify;
extern TapNotifyFn g_tap_notify;

extern _Atomic(MSFilter *) g_tap_filters[TAP_MAX_FILTERS];
extern TapSlot g_tap_slots[TAP_MAX_SLOTS];
extern MSFactory *g_tap_factory;
extern MSFilterDesc g_tap_desc;
extern _Atomic int g_tap_registered;

/* Registry helpers (evensteven_tap.c). Safe from any thread. */
void tap_bind_filter_slot(MSFilter *f, int slot, uint32_t generation);
void tap_unbind_filter_slot(MSFilter *f);
int tap_slot_acquire(const char *call_key, int rate, uint32_t *generation_out);
void tap_slot_release(int slot);
int tap_filter_count(void);
int tap_slot_find(const char *call_key);

#endif /* EVENSTEVEN_TAP_INTERNAL_H */
