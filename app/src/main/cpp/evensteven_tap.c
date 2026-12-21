/*
 * EvenSteven #834 - native PCM tap filter for the Linphone engine.
 *
 * Seam (DESIGN-A section 5): the filter is registered on the SDK's MSFactory
 * and installed in the software echo-canceller slot `stream->ec` by setting
 * the factory echo-canceller name before the AudioStream exists. It is a
 * 2-in/2-out filter: pin 1 is NEAR (mic -> encoder), pin 0 is FAR (playback).
 * The stock MSWebRTCAEC is chained inside so echo cancellation is preserved:
 *
 *   graph -> [ tap: copy pins -> rings, then run inner AEC ] -> graph
 *
 * The outputs carry the inner AEC's output (plain pass-through only when the
 * inner AEC could not be created), so echo cancellation is preserved.
 *
 * The audio thread only does memcpy + atomics: no JNI, no allocation, no
 * locks, no logging per frame.
 */

#include "tap_internal.h"

#include <stdlib.h>
#include <string.h>

_Atomic(MSFilter *) g_tap_filters[TAP_MAX_FILTERS];
TapCallMethodFn g_tap_call_method;
TapLookupDescFn g_tap_lookup_desc;
TapCreateFromDescFn g_tap_create_from_desc;
TapFilterDestroyFn g_tap_destroy_filter;
TapGetqFn g_tap_getq;
TapPutqFn g_tap_putq;
TapAddNotifyFn g_tap_add_notify;
TapNotifyFn g_tap_notify;
TapSlot g_tap_slots[TAP_MAX_SLOTS];
MSFactory *g_tap_factory;
_Atomic int g_tap_registered;

/* ---------------------------------------------------------------------- */
/* Registry                                                                */
/* ---------------------------------------------------------------------- */

static void slot_clear(TapSlot *slot) {
	memset(slot->call_key, 0, sizeof(slot->call_key));
	atomic_store_explicit(&slot->active, 0, memory_order_release);
	atomic_store_explicit(&slot->near_muted, 0, memory_order_relaxed);
	atomic_store_explicit(&slot->paused, 0, memory_order_relaxed);
	atomic_fetch_add_explicit(&slot->generation, 1, memory_order_acq_rel);
	slot->rate = 0;
	/* Keep the ring buffers allocated for the life of the process: a stale
	 * drain pass may still hold the old indices, and resetting (never
	 * freeing) them removes any use-after-free window. The generation
	 * check makes that pass return 0 without reading new data. */
	pcm_tap_ring_reset(&slot->near_ring);
	pcm_tap_ring_reset(&slot->far_ring);
}

int tap_slot_find(const char *call_key) {
	if (call_key == NULL) return -1;
	for (int i = 0; i < TAP_MAX_SLOTS; i++) {
		if (atomic_load_explicit(&g_tap_slots[i].active, memory_order_acquire) &&
		    strncmp(g_tap_slots[i].call_key, call_key, TAP_CALL_KEY_MAX - 1) == 0) {
			return i;
		}
	}
	return -1;
}

int tap_slot_acquire(const char *call_key, int rate, uint32_t *generation_out) {
	if (call_key == NULL || call_key[0] == '\0' || rate <= 0) return -1;
	int index = tap_slot_find(call_key);
	if (index >= 0) {
		/* Idempotent rebind (e.g. a re-INVITE or a new EC instance for the
		 * same call): keep the rings and their buffered audio. */
		g_tap_slots[index].rate = rate;
		if (generation_out != NULL) *generation_out = atomic_load_explicit(&g_tap_slots[index].generation,
		                                                                  memory_order_relaxed);
		return index;
	}
	/* Prefer a free slot; reuse the oldest inactive one when full. */
	index = -1;
	uint32_t oldest_gen = UINT32_MAX;
	for (int i = 0; i < TAP_MAX_SLOTS; i++) {
		if (!atomic_load_explicit(&g_tap_slots[i].active, memory_order_acquire)) {
			uint32_t gen = atomic_load_explicit(&g_tap_slots[i].generation, memory_order_relaxed);
			if (index < 0 || gen < oldest_gen) {
				index = i;
				oldest_gen = gen;
			}
		}
	}
	if (index < 0) return -1;
	TapSlot *slot = &g_tap_slots[index];
	/* First use allocates the ring buffers; later reuses only reset them.
	 * Runs on the bind thread, never on the audio thread; the slot is
	 * inactive until `active` is set. */
	slot_clear(slot);
	if (!pcm_tap_ring_allocated(&slot->near_ring) &&
	    pcm_tap_ring_alloc_samples(&slot->near_ring, TAP_RING_SAMPLES) != 0) return -1;
	if (!pcm_tap_ring_allocated(&slot->far_ring) &&
	    pcm_tap_ring_alloc_samples(&slot->far_ring, TAP_RING_SAMPLES) != 0) return -1;
	slot->rate = rate;
	strncpy(slot->call_key, call_key, TAP_CALL_KEY_MAX - 1);
	slot->call_key[TAP_CALL_KEY_MAX - 1] = '\0';
	uint32_t generation = atomic_load_explicit(&slot->generation, memory_order_relaxed);
	atomic_store_explicit(&slot->active, 1, memory_order_release);
	if (generation_out != NULL) *generation_out = generation;
	return index;
}

void tap_slot_release(int slot) {
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return;
	/* Rings stay allocated until the slot is reused: the drain thread may
	 * still be reading the last frames after the call ended. */
	atomic_store_explicit(&g_tap_slots[slot].active, 0, memory_order_release);
	atomic_fetch_add_explicit(&g_tap_slots[slot].generation, 1, memory_order_acq_rel);
}

int tap_filter_count(void) {
	int count = 0;
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		if (atomic_load_explicit(&g_tap_filters[i], memory_order_acquire) != NULL) count++;
	}
	return count;
}

void tap_bind_filter_slot(MSFilter *f, int slot, uint32_t generation) {
	if (f == NULL || f->data == NULL || slot < 0 || slot >= TAP_MAX_SLOTS) return;
	TapFilterState *state = (TapFilterState *)f->data;
	(void)generation;
	atomic_store_explicit(&state->slot, slot, memory_order_release);
}

void tap_unbind_filter_slot(MSFilter *f) {
	if (f == NULL || f->data == NULL) return;
	TapFilterState *state = (TapFilterState *)f->data;
	atomic_store_explicit(&state->slot, -1, memory_order_release);
}

/* ---------------------------------------------------------------------- */
/* Filter callbacks                                                        */
/* ---------------------------------------------------------------------- */

static void tap_copy_queue_to_ring(MSQueue *queue, struct pcm_tap_ring *ring) {
	if (queue == NULL || ring == NULL || !pcm_tap_ring_allocated(ring)) return;
	mblk_t *stopper = &queue->q._q_stopper;
	for (mblk_t *m = stopper->b_next; m != NULL && m != stopper; m = m->b_next) {
		const uint8_t *rptr = m->b_rptr;
		const uint8_t *wptr = m->b_wptr;
		if (rptr == NULL || wptr <= rptr) continue;
		uint32_t samples = (uint32_t)(wptr - rptr) / 2;
		if (samples == 0) continue;
		if (((uintptr_t)rptr & 1u) == 0u) {
			pcm_tap_ring_push(ring, (const int16_t *)rptr, samples);
		} else {
			/* Defensive: unaligned payload - copy through a small window. */
			int16_t window[128];
			uint32_t done = 0;
			while (done < samples) {
				uint32_t n = samples - done;
				if (n > 128) n = 128;
				for (uint32_t i = 0; i < n; i++) {
					const uint8_t *p = rptr + 2 * (done + i);
					window[i] = (int16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
				}
				pcm_tap_ring_push(ring, window, n);
				done += n;
			}
		}
	}
}

static mblk_t *tap_queue_get(MSQueue *queue) {
	if (queue == NULL || g_tap_getq == NULL) return NULL;
	return g_tap_getq(&queue->q);
}

static void tap_queue_put(MSQueue *queue, mblk_t *m) {
	if (queue == NULL || g_tap_putq == NULL) return;
	g_tap_putq(&queue->q, m);
}

static void tap_chain_inner(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	MSFilter *inner = state->inner_aec;
	if (inner != NULL) {
		mblk_t *m;
		while ((m = tap_queue_get(f->inputs[0])) != NULL) tap_queue_put(inner->inputs[0], m);
		while ((m = tap_queue_get(f->inputs[1])) != NULL) tap_queue_put(inner->inputs[1], m);
		if (inner->desc != NULL && inner->desc->process != NULL) inner->desc->process(inner);
		while ((m = tap_queue_get(inner->outputs[0])) != NULL) tap_queue_put(f->outputs[0], m);
		while ((m = tap_queue_get(inner->outputs[1])) != NULL) tap_queue_put(f->outputs[1], m);
		return;
	}
	/* No inner AEC: plain pass-through, same pin mapping. */
	mblk_t *m;
	while ((m = tap_queue_get(f->inputs[0])) != NULL) tap_queue_put(f->outputs[0], m);
	while ((m = tap_queue_get(f->inputs[1])) != NULL) tap_queue_put(f->outputs[1], m);
}

static void tap_process(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	int slot_index = atomic_load_explicit(&state->slot, memory_order_acquire);
	if (slot_index >= 0 && slot_index < TAP_MAX_SLOTS) {
		TapSlot *slot = &g_tap_slots[slot_index];
		if (atomic_load_explicit(&slot->active, memory_order_acquire) &&
		    !atomic_load_explicit(&slot->paused, memory_order_acquire)) {
			/* NEAR: pin 1 (mic). Mute gate BEFORE the ring (privacy). */
			if (!atomic_load_explicit(&slot->near_muted, memory_order_acquire)) {
				tap_copy_queue_to_ring(f->inputs[1], &slot->near_ring);
			}
			/* FAR: pin 0 (playback reference). Never gated by mute. */
			tap_copy_queue_to_ring(f->inputs[0], &slot->far_ring);
		}
	}
	tap_chain_inner(f);
}

/* Re-emit the inner AEC's events (flow-control drops) on the outer filter:
 * the audio stream registers its handler on stream->ec, i.e. on us. */
static void tap_notify_bridge(void *userdata, MSFilter *inner, unsigned int id, void *arg) {
	(void)inner;
	if (g_tap_notify != NULL) g_tap_notify((MSFilter *)userdata, id, arg);
}

static void tap_init(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)calloc(1, sizeof(TapFilterState));
	if (state == NULL) return;
	state->self = f;
	atomic_init(&state->slot, -1);
	state->sample_rate = 8000;
	state->nchannels = 1;
	f->data = state;
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		MSFilter *expected = NULL;
		if (atomic_compare_exchange_strong_explicit(&g_tap_filters[i], &expected, f, memory_order_acq_rel,
		                                           memory_order_relaxed)) {
			break;
		}
	}
	if (g_tap_factory != NULL && g_tap_lookup_desc != NULL && g_tap_create_from_desc != NULL) {
		MSFilterDesc *aec_desc = g_tap_lookup_desc(g_tap_factory, TAP_STOCK_EC_NAME);
		if (aec_desc != NULL) {
			state->inner_aec = g_tap_create_from_desc(g_tap_factory, aec_desc);
			if (state->inner_aec != NULL && g_tap_add_notify != NULL) {
				g_tap_add_notify(state->inner_aec, tap_notify_bridge, f, 0);
			}
		}
	}
}

static void tap_uninit(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (state == NULL) return;
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		MSFilter *expected = f;
		atomic_compare_exchange_strong_explicit(&g_tap_filters[i], &expected, NULL, memory_order_acq_rel,
		                                       memory_order_relaxed);
	}
	if (state->inner_aec != NULL) {
		if (g_tap_destroy_filter != NULL) g_tap_destroy_filter(state->inner_aec);
		state->inner_aec = NULL;
	}
	free(state);
	f->data = NULL;
}

static void tap_preprocess(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (state != NULL && state->inner_aec != NULL) {
		/* The inner filter is not attached to the ticker, but the WebRTC AEC's
		 * flow-controlled bufferizer reads filter->ticker->time - give it the
		 * outer filter's ticker (same thread, same stream). */
		state->inner_aec->ticker = f->ticker;
		if (state->inner_aec->desc != NULL && state->inner_aec->desc->preprocess != NULL) {
			state->inner_aec->desc->preprocess(state->inner_aec);
		}
	}
}

static void tap_postprocess(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (state != NULL && state->inner_aec != NULL && state->inner_aec->desc != NULL &&
	    state->inner_aec->desc->postprocess != NULL) {
		state->inner_aec->desc->postprocess(state->inner_aec);
	}
}

/* ---------------------------------------------------------------------- */
/* Methods: our own, and the echo-canceller interface forwarded to the     */
/* inner stock AEC so the SDK sees stock behavior.                         */
/* ---------------------------------------------------------------------- */

static int tap_set_sample_rate(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	state->sample_rate = *(int *)arg;
	int slot = atomic_load_explicit(&state->slot, memory_order_acquire);
	if (slot >= 0 && slot < TAP_MAX_SLOTS) g_tap_slots[slot].rate = *(int *)arg;
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_FILTER_SET_SAMPLE_RATE, arg);
	return 0;
}

static int tap_get_sample_rate(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	/*
	 * Deliberately the inner AEC's answer, exactly like the stock filter:
	 * audiostream compares SET vs GET and disables the EC (or forces the
	 * stream to the EC rate for Opus) on a mismatch. Echoing the requested
	 * rate instead would keep the filter alive while the inner AEC runs at
	 * a different rate than the graph - worse than the SDK's own decision.
	 */
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_FILTER_GET_SAMPLE_RATE, arg);
	*(int *)arg = state->sample_rate;
	return 0;
}

static int tap_set_nchannels(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	state->nchannels = *(int *)arg;
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_FILTER_SET_NCHANNELS, arg);
	return 0;
}

static int tap_get_nchannels(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_FILTER_GET_NCHANNELS, arg);
	*(int *)arg = state->nchannels;
	return 0;
}

#define TAP_FORWARD_METHOD(fn_name, method_id)                                                                     \
	static int fn_name(MSFilter *f, void *arg) {                                                               \
		TapFilterState *state = (TapFilterState *)f->data;                                                 \
		if (state->inner_aec != NULL && g_tap_call_method != NULL)                                     \
			return g_tap_call_method(state->inner_aec, method_id, arg);                            \
		return -1;                                                                                         \
	}

TAP_FORWARD_METHOD(tap_set_delay, MS_ECHO_CANCELLER_SET_DELAY)
TAP_FORWARD_METHOD(tap_set_framesize, MS_ECHO_CANCELLER_SET_FRAMESIZE)
TAP_FORWARD_METHOD(tap_set_tail_length, MS_ECHO_CANCELLER_SET_TAIL_LENGTH)
TAP_FORWARD_METHOD(tap_set_bypass_mode, MS_ECHO_CANCELLER_SET_BYPASS_MODE)
TAP_FORWARD_METHOD(tap_set_state_string, MS_ECHO_CANCELLER_SET_STATE_STRING)

static int tap_get_bypass_mode(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_ECHO_CANCELLER_GET_BYPASS_MODE, arg);
	*(bool_t *)arg = 0; /* answer, never leave the caller's value uninitialized */
	return 0;
}

static int tap_get_state_string(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state->inner_aec != NULL && g_tap_call_method != NULL) return g_tap_call_method(state->inner_aec, MS_ECHO_CANCELLER_GET_STATE_STRING, arg);
	*(char **)arg = NULL;
	return 0;
}

static MSFilterMethod tap_methods[] = {
	{MS_FILTER_SET_SAMPLE_RATE, tap_set_sample_rate},
	{MS_FILTER_GET_SAMPLE_RATE, tap_get_sample_rate},
	{MS_FILTER_SET_NCHANNELS, tap_set_nchannels},
	{MS_FILTER_GET_NCHANNELS, tap_get_nchannels},
	{MS_ECHO_CANCELLER_SET_DELAY, tap_set_delay},
	{MS_ECHO_CANCELLER_SET_FRAMESIZE, tap_set_framesize},
	{MS_ECHO_CANCELLER_SET_TAIL_LENGTH, tap_set_tail_length},
	{MS_ECHO_CANCELLER_SET_BYPASS_MODE, tap_set_bypass_mode},
	{MS_ECHO_CANCELLER_GET_BYPASS_MODE, tap_get_bypass_mode},
	{MS_ECHO_CANCELLER_GET_STATE_STRING, tap_get_state_string},
	{MS_ECHO_CANCELLER_SET_STATE_STRING, tap_set_state_string},
	{0, NULL},
};

MSFilterDesc g_tap_desc = {
	.id = MS_FILTER_PLUGIN_ID,
	.name = TAP_FILTER_NAME,
	.text = "EvenSteven #834 PCM tap (pin 1 = NEAR, pin 0 = FAR)",
	.category = MS_FILTER_OTHER,
	.enc_fmt = NULL,
	.ninputs = 2,
	.noutputs = 2,
	.init = tap_init,
	.preprocess = tap_preprocess,
	.process = tap_process,
	.postprocess = tap_postprocess,
	.uninit = tap_uninit,
	.methods = tap_methods,
	.flags = 0,
};
