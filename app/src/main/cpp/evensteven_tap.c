/*
 * EvenSteven #834 - native PCM tap filter for the Linphone engine.
 *
 * Seam (DESIGN-A section 5): the filter is registered on the SDK's MSFactory
 * and installed in the software echo-canceller slot `stream->ec` by setting
 * the factory echo-canceller name before the AudioStream exists. It is a
 * 2-in/2-out filter: pin 1 is NEAR (mic -> encoder), pin 0 is FAR (playback).
 * The stock MSWebRTCAEC is chained inside so echo cancellation is preserved:
 *
 *   graph -> [ tap: run inner AEC, copy its NEAR output and the FAR reference ] -> graph
 *
 * The outputs carry the inner AEC's output (plain pass-through only when the
 * inner AEC could not be created), so echo cancellation is preserved.
 *
 * NEAR is copied AFTER the inner AEC ran (K7): what the peer hears is the
 * echo-cancelled uplink, so speaker echo is not captioned as Speaker 1.
 * FAR stays on pin 0 pre-AEC: it is the decoder reference.
 *
 * The audio thread only does memcpy + atomics: no JNI, no allocation, no
 * locks, no logging per frame. Filter state lives in a static pool that is
 * never freed (K9): JNI threads cannot hit a use-after-free, and ring resets
 * wait until both the producer and the consumer are quiesced.
 */

#include "tap_internal.h"

#include <pthread.h>
#include <sched.h>
#include <stdlib.h>
#include <string.h>

/* Static pool of filter states: process-lifetime, never freed (K9). */
TapFilterState g_tap_states[TAP_MAX_FILTERS];
TapSlot g_tap_slots[TAP_MAX_SLOTS];
MSFactory *g_tap_factory;
_Atomic int g_tap_registered;

static pthread_mutex_t g_registry_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_slots_lock = PTHREAD_MUTEX_INITIALIZER;

TapCallMethodFn g_tap_call_method;
TapLookupDescFn g_tap_lookup_desc;
TapCreateFromDescFn g_tap_create_from_desc;
TapFilterDestroyFn g_tap_destroy_filter;
TapGetqFn g_tap_getq;
TapPutqFn g_tap_putq;
TapAddNotifyFn g_tap_add_notify;
TapNotifyFn g_tap_notify;
TapQueueNewFn g_tap_queue_new;
TapQueueDestroyFn g_tap_queue_destroy;

/* ---------------------------------------------------------------------- */
/* Registry                                                                */
/* ---------------------------------------------------------------------- */

/* Bounded wait for an in-flight audio copy / drain pop. The critical
 * sections are one memcpy, so this returns immediately in practice. */
static int slot_wait_quiesced(TapSlot *slot) {
	int spins = 1 << 20;
	while (spins-- > 0) {
		if (atomic_load_explicit(&slot->pushing, memory_order_seq_cst) == 0 &&
		    atomic_load_explicit(&slot->draining, memory_order_seq_cst) == 0)
			return 1;
		sched_yield();
	}
	return 0;
}

/* Seqlock write of the call key: readers never see a torn key. */
static void slot_set_key(TapSlot *slot, const char *key) {
	uint32_t e = atomic_load_explicit(&slot->key_epoch, memory_order_relaxed);
	atomic_store_explicit(&slot->key_epoch, e + 1, memory_order_release);
	if (key == NULL) {
		memset(slot->call_key, 0, sizeof(slot->call_key));
	} else {
		strncpy(slot->call_key, key, TAP_CALL_KEY_MAX - 1);
		slot->call_key[TAP_CALL_KEY_MAX - 1] = '\0';
	}
	atomic_store_explicit(&slot->key_epoch, e + 2, memory_order_release);
}

/* Seqlock read of the call key. Caller must hold g_slots_lock or accept a
 * concurrent rewrite (retried). Returns 1 when it matches [key]. */
static int slot_key_matches(TapSlot *slot, const char *key) {
	for (int tries = 0; tries < 64; tries++) {
		uint32_t e1 = atomic_load_explicit(&slot->key_epoch, memory_order_acquire);
		if (e1 & 1u) continue;
		char local[TAP_CALL_KEY_MAX];
		memcpy(local, slot->call_key, sizeof(local));
		atomic_thread_fence(memory_order_acquire);
		uint32_t e2 = atomic_load_explicit(&slot->key_epoch, memory_order_acquire);
		if (e1 != e2) continue;
		return key != NULL && strncmp(local, key, TAP_CALL_KEY_MAX - 1) == 0;
	}
	return 0;
}

/* Resets a slot for reuse: only after the producer and consumer quiesced. */
static void slot_clear(TapSlot *slot) {
	/* seq_cst pairs with the audio thread's seq_cst pushing counter: either
	 * the producer sees active == 0, or the reset sees pushing > 0 and waits
	 * (Dekker-style mutual exclusion, never reset under a live copy). */
	atomic_store_explicit(&slot->active, 0, memory_order_seq_cst);
	slot_set_key(slot, NULL);
	atomic_store_explicit(&slot->near_muted, 0, memory_order_relaxed);
	atomic_store_explicit(&slot->paused, 0, memory_order_relaxed);
	atomic_fetch_add_explicit(&slot->generation, 1, memory_order_acq_rel);
	atomic_store_explicit(&slot->rate, 0, memory_order_relaxed);
	/* Rings stay allocated for the life of the process: a stale drain pass
	 * may still hold old indices, and resetting (never freeing) them removes
	 * any use-after-free window. Reset only when nothing can touch them. */
	if (slot_wait_quiesced(slot)) {
		pcm_tap_ring_reset(&slot->near_ring);
		pcm_tap_ring_reset(&slot->far_ring);
	}
}

int tap_slot_find(const char *call_key) {
	if (call_key == NULL) return -1;
	pthread_mutex_lock(&g_slots_lock);
	int found = -1;
	for (int i = 0; i < TAP_MAX_SLOTS; i++) {
		if (atomic_load_explicit(&g_tap_slots[i].active, memory_order_acquire) &&
		    slot_key_matches(&g_tap_slots[i], call_key)) {
			found = i;
			break;
		}
	}
	pthread_mutex_unlock(&g_slots_lock);
	return found;
}

int tap_slot_acquire(const char *call_key, int rate, uint32_t *generation_out) {
	if (call_key == NULL || call_key[0] == '\0' || rate <= 0) return -1;
	pthread_mutex_lock(&g_slots_lock);
	int index = -1;
	for (int i = 0; i < TAP_MAX_SLOTS; i++) {
		if (atomic_load_explicit(&g_tap_slots[i].active, memory_order_acquire) &&
		    slot_key_matches(&g_tap_slots[i], call_key)) {
			index = i;
			break;
		}
	}
	if (index >= 0) {
		/* Idempotent rebind (e.g. a re-INVITE or a new EC instance for the
		 * same call): keep the rings and their buffered audio. */
		atomic_store_explicit(&g_tap_slots[index].rate, rate, memory_order_relaxed);
		uint32_t gen = atomic_load_explicit(&g_tap_slots[index].generation, memory_order_acquire);
		pthread_mutex_unlock(&g_slots_lock);
		if (generation_out != NULL) *generation_out = gen;
		return index;
	}
	/* Prefer a free slot; reuse the oldest inactive one when full. */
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
	if (index < 0) {
		pthread_mutex_unlock(&g_slots_lock);
		return -1;
	}
	TapSlot *slot = &g_tap_slots[index];
	/* First use allocates the ring buffers; later reuses only reset them.
	 * Runs on the bind thread, never on the audio thread; the slot is
	 * inactive until `active` is set. */
	slot_clear(slot);
	if (!pcm_tap_ring_allocated(&slot->near_ring) &&
	    pcm_tap_ring_alloc_samples(&slot->near_ring, TAP_RING_SAMPLES) != 0) {
		pthread_mutex_unlock(&g_slots_lock);
		return -1;
	}
	if (!pcm_tap_ring_allocated(&slot->far_ring) &&
	    pcm_tap_ring_alloc_samples(&slot->far_ring, TAP_RING_SAMPLES) != 0) {
		pthread_mutex_unlock(&g_slots_lock);
		return -1;
	}
	atomic_store_explicit(&slot->rate, rate, memory_order_relaxed);
	slot_set_key(slot, call_key);
	uint32_t generation = atomic_load_explicit(&slot->generation, memory_order_relaxed);
	atomic_store_explicit(&slot->active, 1, memory_order_release);
	pthread_mutex_unlock(&g_slots_lock);
	if (generation_out != NULL) *generation_out = generation;
	return index;
}

void tap_slot_release(int slot) {
	if (slot < 0 || slot >= TAP_MAX_SLOTS) return;
	pthread_mutex_lock(&g_slots_lock);
	/* Rings stay allocated until the slot is reused: the drain thread may
	 * still be reading the last frames after the call ended. */
	atomic_store_explicit(&g_tap_slots[slot].active, 0, memory_order_release);
	atomic_fetch_add_explicit(&g_tap_slots[slot].generation, 1, memory_order_acq_rel);
	pthread_mutex_unlock(&g_slots_lock);
}

int tap_filter_count(void) {
	int count = 0;
	pthread_mutex_lock(&g_registry_lock);
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		if (atomic_load_explicit(&g_tap_states[i].in_use, memory_order_acquire)) count++;
	}
	pthread_mutex_unlock(&g_registry_lock);
	return count;
}

/* Claims a pool entry for [f] (tap init). Returns the entry or NULL. */
static TapFilterState *filter_claim(MSFilter *f) {
	TapFilterState *claimed = NULL;
	pthread_mutex_lock(&g_registry_lock);
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		TapFilterState *state = &g_tap_states[i];
		int expected = 0;
		if (atomic_compare_exchange_strong_explicit(&state->in_use, &expected, 1,
		                                           memory_order_acq_rel,
		                                           memory_order_relaxed)) {
			state->inner_aec = NULL;
			atomic_store_explicit(&state->slot, -1, memory_order_relaxed);
			atomic_store_explicit(&state->sample_rate, 8000, memory_order_relaxed);
			atomic_store_explicit(&state->nchannels, 1, memory_order_relaxed);
			atomic_store_explicit(&state->self, f, memory_order_release);
			claimed = state;
			break;
		}
	}
	pthread_mutex_unlock(&g_registry_lock);
	return claimed;
}

/* Releases [f]'s pool entry (tap uninit). The memory stays valid forever. */
static void filter_release(MSFilter *f) {
	pthread_mutex_lock(&g_registry_lock);
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		TapFilterState *state = &g_tap_states[i];
		if (atomic_load_explicit(&state->self, memory_order_acquire) == f) {
			atomic_store_explicit(&state->slot, -1, memory_order_release);
			atomic_store_explicit(&state->self, NULL, memory_order_release);
			atomic_store_explicit(&state->in_use, 0, memory_order_release);
			break;
		}
	}
	pthread_mutex_unlock(&g_registry_lock);
}

/* Runs [fn] on the live state of [ec]; ec is only compared, never deref'd. */
static TapFilterState *filter_find(MSFilter *ec) {
	TapFilterState *found = NULL;
	if (ec == NULL) return NULL;
	pthread_mutex_lock(&g_registry_lock);
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		TapFilterState *state = &g_tap_states[i];
		if (atomic_load_explicit(&state->in_use, memory_order_acquire) &&
		    atomic_load_explicit(&state->self, memory_order_acquire) == ec) {
			found = state;
			break;
		}
	}
	pthread_mutex_unlock(&g_registry_lock);
	return found;
}

int tap_ec_known(MSFilter *ec) {
	return filter_find(ec) != NULL;
}

int tap_ec_sample_rate(MSFilter *ec) {
	TapFilterState *state = filter_find(ec);
	return state == NULL ? 0 : atomic_load_explicit(&state->sample_rate, memory_order_acquire);
}

int tap_bind_ec(MSFilter *ec, int slot, uint32_t generation) {
	(void)generation;
	pthread_mutex_lock(&g_registry_lock);
	int bound = -1;
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		TapFilterState *state = &g_tap_states[i];
		if (atomic_load_explicit(&state->in_use, memory_order_acquire) &&
		    atomic_load_explicit(&state->self, memory_order_acquire) == ec) {
			atomic_store_explicit(&state->slot, slot, memory_order_release);
			bound = 0;
			break;
		}
	}
	pthread_mutex_unlock(&g_registry_lock);
	return bound;
}

/* Clears the binding of every filter that points at [slot] (native unbind). */
void tap_unbind_slot(int slot) {
	pthread_mutex_lock(&g_registry_lock);
	for (int i = 0; i < TAP_MAX_FILTERS; i++) {
		TapFilterState *state = &g_tap_states[i];
		if (atomic_load_explicit(&state->slot, memory_order_acquire) == slot)
			atomic_store_explicit(&state->slot, -1, memory_order_release);
	}
	pthread_mutex_unlock(&g_registry_lock);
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
	MSFilter *inner = state == NULL ? NULL : state->inner_aec;
	/*
	 * D1: only run the inner AEC when its pins really exist. The inner filter
	 * is not part of the ticker graph, so its queues are the ones created in
	 * tap_init; a missing queue (symbol unavailable) means pass-through, never
	 * a call into a half-linked filter (SIGSEGV in ms_bufferizer_put_from_queue).
	 */
	int linked = inner != NULL && inner->desc != NULL && inner->desc->process != NULL &&
	             g_tap_getq != NULL && g_tap_putq != NULL;
	if (linked) {
		for (int i = 0; i < inner->desc->ninputs; i++) {
			if (inner->inputs[i] == NULL) {
				linked = 0;
				break;
			}
		}
	}
	if (linked) {
		for (int i = 0; i < inner->desc->noutputs; i++) {
			if (inner->outputs[i] == NULL) {
				linked = 0;
				break;
			}
		}
	}
	if (linked) {
		mblk_t *m;
		int nin = inner->desc->ninputs < f->desc->ninputs ? inner->desc->ninputs : f->desc->ninputs;
		int nout = inner->desc->noutputs < f->desc->noutputs ? inner->desc->noutputs : f->desc->noutputs;
		for (int i = 0; i < nin; i++)
			while ((m = tap_queue_get(f->inputs[i])) != NULL) tap_queue_put(inner->inputs[i], m);
		inner->desc->process(inner);
		for (int i = 0; i < nout; i++)
			while ((m = tap_queue_get(inner->outputs[i])) != NULL) tap_queue_put(f->outputs[i], m);
		return;
	}
	/* No inner AEC (or not linked): plain pass-through, same pin mapping. */
	mblk_t *m;
	while ((m = tap_queue_get(f->inputs[0])) != NULL) tap_queue_put(f->outputs[0], m);
	while ((m = tap_queue_get(f->inputs[1])) != NULL) tap_queue_put(f->outputs[1], m);
}

static void tap_process(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	TapSlot *slot = NULL;
	if (state != NULL) {
		int slot_index = atomic_load_explicit(&state->slot, memory_order_acquire);
		if (slot_index >= 0 && slot_index < TAP_MAX_SLOTS) {
			TapSlot *candidate = &g_tap_slots[slot_index];
			if (atomic_load_explicit(&candidate->active, memory_order_acquire) &&
			    !atomic_load_explicit(&candidate->paused, memory_order_acquire))
				slot = candidate;
		}
	}
	if (slot != NULL) {
		/* Quiesce protocol (K9): slot reuse waits for this counter to
		 * drop before it resets the rings. */
		atomic_fetch_add_explicit(&slot->pushing, 1, memory_order_seq_cst);
		if (atomic_load_explicit(&slot->active, memory_order_seq_cst)) {
			/* FAR: pin 0 is the decoder reference (pre-AEC by design). */
			tap_copy_queue_to_ring(f->inputs[0], &slot->far_ring);
		}
		tap_chain_inner(f);
		if (atomic_load_explicit(&slot->active, memory_order_seq_cst) &&
		    !atomic_load_explicit(&slot->near_muted, memory_order_acquire)) {
			/* NEAR: pin 1 AFTER the inner AEC - the uplink the peer hears. */
			tap_copy_queue_to_ring(f->outputs[1], &slot->near_ring);
		}
		atomic_fetch_sub_explicit(&slot->pushing, 1, memory_order_seq_cst);
		return;
	}
	tap_chain_inner(f);
}

/* Re-emit the inner AEC's events (flow-control drops) on the outer filter:
 * the audio stream registers its handler on stream->ec, i.e. on us. */
static void tap_notify_bridge(void *userdata, MSFilter *inner, unsigned int id, void *arg) {
	(void)inner;
	if (g_tap_notify != NULL) g_tap_notify((MSFilter *)userdata, id, arg);
}

/*
 * D1: the inner AEC is created standalone (tap_init), so it is not part of the
 * ticker graph and nobody links its pins. Give it private queues on every pin:
 * without them its process() dereferences NULL (SIGSEGV in
 * ms_bufferizer_put_from_queue on the audio thread). Same pin indices as the
 * outer filter - the SDK feeds the stock EC the same way in both directions
 * (send pin 1, recv pin 0), so the inner filter sees exactly what it would see
 * as stream->ec itself.
 */
static void tap_inner_link(TapFilterState *state, MSFilter *f) {
	MSFilter *inner = state->inner_aec;
	if (inner == NULL || inner->desc == NULL || g_tap_queue_new == NULL) return;
	for (int i = 0; i < inner->desc->ninputs; i++) {
		if (inner->inputs[i] == NULL) inner->inputs[i] = g_tap_queue_new(f, i, inner, i);
	}
	for (int i = 0; i < inner->desc->noutputs; i++) {
		if (inner->outputs[i] == NULL) inner->outputs[i] = g_tap_queue_new(inner, i, f, i);
	}
	inner->n_connected_inputs = inner->desc->ninputs;
	inner->n_connected_outputs = inner->desc->noutputs;
}

/* Destroys the private pin queues (before the inner filter itself). */
static void tap_inner_unlink(TapFilterState *state) {
	MSFilter *inner = state->inner_aec;
	if (inner == NULL || inner->desc == NULL) return;
	for (int i = 0; i < inner->desc->ninputs; i++) {
		MSQueue *q = inner->inputs[i];
		inner->inputs[i] = NULL;
		if (q != NULL && g_tap_queue_destroy != NULL) g_tap_queue_destroy(q);
	}
	for (int i = 0; i < inner->desc->noutputs; i++) {
		MSQueue *q = inner->outputs[i];
		inner->outputs[i] = NULL;
		if (q != NULL && g_tap_queue_destroy != NULL) g_tap_queue_destroy(q);
	}
	inner->n_connected_inputs = 0;
	inner->n_connected_outputs = 0;
}

static void tap_init(MSFilter *f) {
	TapFilterState *state = filter_claim(f);
	if (state == NULL) {
		/* Pool exhausted: stay inert, pass audio through (never lose it). */
		f->data = NULL;
		return;
	}
	f->data = state;
	if (g_tap_factory != NULL && g_tap_lookup_desc != NULL && g_tap_create_from_desc != NULL) {
		MSFilterDesc *aec_desc = g_tap_lookup_desc(g_tap_factory, TAP_STOCK_EC_NAME);
		if (aec_desc != NULL) {
			state->inner_aec = g_tap_create_from_desc(g_tap_factory, aec_desc);
			if (state->inner_aec != NULL && g_tap_add_notify != NULL) {
				g_tap_add_notify(state->inner_aec, tap_notify_bridge, f, 0);
			}
			tap_inner_link(state, f);
		}
	}
}

static void tap_uninit(MSFilter *f) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (state == NULL) return;
	/* Destroy the inner AEC BEFORE releasing the pool entry: once released,
	 * a new filter may claim the same static state and set its own
	 * inner_aec (K9). */
	if (state->inner_aec != NULL) {
		tap_inner_unlink(state);
		if (g_tap_destroy_filter != NULL) g_tap_destroy_filter(state->inner_aec);
		state->inner_aec = NULL;
	}
	filter_release(f); /* clears the registry entry and the slot binding */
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
	if (state == NULL) return -1;
	atomic_store_explicit(&state->sample_rate, *(int *)arg, memory_order_release);
	int slot = atomic_load_explicit(&state->slot, memory_order_acquire);
	if (slot >= 0 && slot < TAP_MAX_SLOTS)
		atomic_store_explicit(&g_tap_slots[slot].rate, *(int *)arg, memory_order_relaxed);
	if (state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_FILTER_SET_SAMPLE_RATE, arg);
	return 0;
}

static int tap_get_sample_rate(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL || state == NULL) return -1;
	/*
	 * Deliberately the inner AEC's answer, exactly like the stock filter:
	 * audiostream compares SET vs GET and disables the EC (or forces the
	 * stream to the EC rate for Opus) on a mismatch. Echoing the requested
	 * rate instead would keep the filter alive while the inner AEC runs at
	 * a different rate than the graph - worse than the SDK's own decision.
	 */
	if (state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_FILTER_GET_SAMPLE_RATE, arg);
	*(int *)arg = atomic_load_explicit(&state->sample_rate, memory_order_acquire);
	return 0;
}

static int tap_set_nchannels(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL || state == NULL) return -1;
	atomic_store_explicit(&state->nchannels, *(int *)arg, memory_order_release);
	if (state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_FILTER_SET_NCHANNELS, arg);
	return 0;
}

static int tap_get_nchannels(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state != NULL && state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_FILTER_GET_NCHANNELS, arg);
	if (state == NULL) return -1;
	*(int *)arg = atomic_load_explicit(&state->nchannels, memory_order_acquire);
	return 0;
}

#define TAP_FORWARD_METHOD(fn_name, method_id)                                                                     \
	static int fn_name(MSFilter *f, void *arg) {                                                               \
		TapFilterState *state = (TapFilterState *)f->data;                                                 \
		if (state != NULL && state->inner_aec != NULL && g_tap_call_method != NULL)                     \
			return g_tap_call_method(state->inner_aec, method_id, arg);                            \
		return -1;                                                                                         \
	}

TAP_FORWARD_METHOD(tap_set_delay, MS_ECHO_CANCELLER_SET_DELAY)
TAP_FORWARD_METHOD(tap_set_framesize, MS_ECHO_CANCELLER_SET_FRAMESIZE)
TAP_FORWARD_METHOD(tap_set_tail_length, MS_ECHO_CANCELLER_SET_TAIL_LENGTH)
TAP_FORWARD_METHOD(tap_set_bypass_mode, MS_ECHO_CANCELLER_SET_BYPASS_MODE)
TAP_FORWARD_METHOD(tap_set_state_string, MS_ECHO_CANCELLER_SET_STATE_STRING)

/*
 * Graph-surgery mode (see MS_TAP_SET_SURGERY_MODE in tap_internal.h): drop the
 * chained software AEC. Runs on the creating thread before the filter is
 * linked, so the inner filter is not part of any graph yet.
 */
static int tap_set_surgery_mode(MSFilter *f, void *arg) {
	(void)arg;
	TapFilterState *state = (TapFilterState *)f->data;
	if (state == NULL) return -1;
	if (state->inner_aec != NULL) {
		tap_inner_unlink(state);
		if (g_tap_destroy_filter != NULL) g_tap_destroy_filter(state->inner_aec);
		state->inner_aec = NULL;
	}
	return 0;
}

static int tap_get_bypass_mode(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state != NULL && state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_ECHO_CANCELLER_GET_BYPASS_MODE, arg);
	*(bool_t *)arg = 0; /* answer, never leave the caller's value uninitialized */
	return 0;
}

static int tap_get_state_string(MSFilter *f, void *arg) {
	TapFilterState *state = (TapFilterState *)f->data;
	if (arg == NULL) return -1;
	if (state != NULL && state->inner_aec != NULL && g_tap_call_method != NULL)
		return g_tap_call_method(state->inner_aec, MS_ECHO_CANCELLER_GET_STATE_STRING, arg);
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
	{MS_TAP_SET_SURGERY_MODE, tap_set_surgery_mode},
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
