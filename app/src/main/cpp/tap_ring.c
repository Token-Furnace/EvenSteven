/*
 * EvenSteven #834 - SPSC sample ring (see tap_ring.h).
 *
 * Protocol: the producer owns `head`; `tail_state` packs the consumer
 * position (low 32 bits) with a BUSY bit (bit 32).
 *
 *  - consumer: CAS tail_state from (t, free) to (t, BUSY) - this claim is
 *    atomic with the position, so the producer can never move the tail
 *    between "read t" and "claim t". It copies [t, t+n), then stores
 *    (t+n, free).
 *  - producer: while the ring is full it drops the oldest sample by CAS
 *    (t, free) -> (t+1, free). If the consumer holds BUSY it stops dropping
 *    and drops the newest sample instead (counted). It writes only at
 *    `head`, and head - claimed_t < capacity is guaranteed, so a busy span
 *    is never overwritten.
 *
 * The audio thread stays wait-free (at most one CAS per sample); both kinds
 * of loss are counted in `dropped`, never silent.
 */

#include "tap_ring.h"

#include <stdlib.h>
#include <string.h>

#define TAP_RING_BUSY_BIT (UINT64_C(1) << 32)
#define TAP_RING_POS_MASK UINT64_C(0xFFFFFFFF)
#define TAP_RING_FREE_STATE(pos) ((uint64_t)(pos))
#define TAP_RING_BUSY_STATE(pos) (((uint64_t)(pos)) | TAP_RING_BUSY_BIT)

static uint32_t next_power_of_two(uint32_t value) {
	uint32_t result = 1;
	while (result < value) result <<= 1;
	return result;
}

int tap_ring_init(TapRing *ring, uint32_t min_samples) {
	if (ring == NULL) return -1;
	memset(ring, 0, sizeof(*ring));
	ring->capacity = next_power_of_two(min_samples < 1 ? 1 : min_samples);
	ring->buffer = (int16_t *)calloc(ring->capacity, sizeof(int16_t));
	if (ring->buffer == NULL) {
		ring->capacity = 0;
		return -1;
	}
	atomic_init(&ring->head, 0);
	atomic_init(&ring->tail_state, TAP_RING_FREE_STATE(0));
	atomic_init(&ring->enqueued, 0);
	atomic_init(&ring->dropped, 0);
	atomic_init(&ring->delivered, 0);
	return 0;
}

void tap_ring_destroy(TapRing *ring) {
	if (ring == NULL) return;
	free(ring->buffer);
	ring->buffer = NULL;
	ring->capacity = 0;
}

void tap_ring_reset(TapRing *ring) {
	if (ring == NULL || ring->buffer == NULL) return;
	atomic_store_explicit(&ring->head, 0, memory_order_release);
	atomic_store_explicit(&ring->tail_state, TAP_RING_FREE_STATE(0), memory_order_release);
	atomic_store_explicit(&ring->enqueued, 0, memory_order_relaxed);
	atomic_store_explicit(&ring->dropped, 0, memory_order_relaxed);
	atomic_store_explicit(&ring->delivered, 0, memory_order_relaxed);
}

uint32_t tap_ring_write(TapRing *ring, const int16_t *samples, uint32_t count) {
	uint32_t written = 0;
	if (ring == NULL || ring->buffer == NULL || samples == NULL) return 0;
	const uint32_t mask = ring->capacity - 1;
	while (written < count) {
		uint32_t h = atomic_load_explicit(&ring->head, memory_order_relaxed);
		uint64_t ts = atomic_load_explicit(&ring->tail_state, memory_order_acquire);
		uint32_t t = (uint32_t)(ts & TAP_RING_POS_MASK);
		while (h - t >= ring->capacity) {
			if ((ts & TAP_RING_BUSY_BIT) != 0) break; /* consumer is copying */
			uint64_t expected = TAP_RING_FREE_STATE(t);
			if (!atomic_compare_exchange_weak_explicit(&ring->tail_state, &expected, TAP_RING_FREE_STATE(t + 1),
			                                          memory_order_acq_rel, memory_order_relaxed)) {
				ts = expected; /* refreshed by the failed CAS */
				t = (uint32_t)(ts & TAP_RING_POS_MASK);
				continue;
			}
			atomic_fetch_add_explicit(&ring->dropped, 1, memory_order_relaxed);
			ts = TAP_RING_FREE_STATE(t + 1);
			t = t + 1;
		}
		if (h - t >= ring->capacity) {
			/* Consumer is copying right now: drop the newest instead. */
			atomic_fetch_add_explicit(&ring->dropped, count - written, memory_order_relaxed);
			break;
		}
		ring->buffer[h & mask] = samples[written];
		atomic_store_explicit(&ring->head, h + 1, memory_order_release);
		written++;
	}
	atomic_fetch_add_explicit(&ring->enqueued, written, memory_order_relaxed);
	return written;
}

uint32_t tap_ring_read(TapRing *ring, int16_t *out, uint32_t max) {
	if (ring == NULL || ring->buffer == NULL || out == NULL || max == 0) return 0;
	uint64_t ts;
	uint32_t t;
	for (;;) {
		ts = atomic_load_explicit(&ring->tail_state, memory_order_relaxed);
		t = (uint32_t)(ts & TAP_RING_POS_MASK);
		if ((ts & TAP_RING_BUSY_BIT) != 0) return 0; /* previous read not finished */
		if (atomic_compare_exchange_weak_explicit(&ring->tail_state, &ts, TAP_RING_BUSY_STATE(t),
		                                          memory_order_acq_rel, memory_order_relaxed)) {
			break;
		}
	}
	uint32_t h = atomic_load_explicit(&ring->head, memory_order_acquire);
	uint32_t available = h - t;
	if (available > max) available = max;
	const uint32_t mask = ring->capacity - 1;
	for (uint32_t i = 0; i < available; i++) out[i] = ring->buffer[(t + i) & mask];
	atomic_store_explicit(&ring->tail_state, TAP_RING_FREE_STATE(t + available), memory_order_release);
	atomic_fetch_add_explicit(&ring->delivered, available, memory_order_relaxed);
	return available;
}

uint64_t tap_ring_take_dropped(TapRing *ring) {
	if (ring == NULL) return 0;
	return atomic_exchange_explicit(&ring->dropped, 0, memory_order_acq_rel);
}

uint32_t tap_ring_fill(const TapRing *ring) {
	if (ring == NULL) return 0;
	uint32_t h = atomic_load_explicit(&ring->head, memory_order_acquire);
	uint64_t ts = atomic_load_explicit(&ring->tail_state, memory_order_acquire);
	return h - (uint32_t)(ts & TAP_RING_POS_MASK);
}
