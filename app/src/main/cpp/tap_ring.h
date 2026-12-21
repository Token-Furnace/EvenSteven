/*
 * EvenSteven #834 - lock-free single-producer/single-consumer sample ring.
 *
 * Producer: the mediastreamer2 ticker thread inside the tap filter's
 * process(). Consumer: the JNI drain thread. Both sides only use atomics and
 * a preallocated buffer: no allocation, no locks, no syscalls.
 *
 * Overflow policy is drop-oldest (DESIGN-A section 4): when the ring is full
 * the oldest unread samples are discarded and counted, so the consumer can
 * surface a gap instead of silently splicing unrelated audio together.
 *
 * Capacity is a power of two; indices are free-running 32-bit counters, so
 * unsigned wraparound is harmless and the ring lasts 2^32 samples (~24 h at
 * 48 kHz) per leg before it wraps.
 */

#ifndef EVENSTEVEN_TAP_RING_H
#define EVENSTEVEN_TAP_RING_H

#include <stdatomic.h>
#include <stdint.h>

typedef struct {
	int16_t *buffer;
	uint32_t capacity; /* power of two */
	_Atomic uint32_t head;
	_Atomic uint64_t tail_state; /* consumer position (low 32) + BUSY bit (bit 32) */
	_Atomic uint64_t enqueued;
	_Atomic uint64_t dropped;
	_Atomic uint64_t delivered;
} TapRing;

/*
 * Initializes a ring with at least `min_samples` capacity (rounded up to a
 * power of two). Returns 0 on success, -1 when the allocation fails.
 */
int tap_ring_init(TapRing *ring, uint32_t min_samples);

/* Releases the buffer. The ring must not be in use. */
void tap_ring_destroy(TapRing *ring);

/*
 * Resets indices and counters but keeps the buffer. Safe to call from the
 * control thread while a stale consumer may still hold the old indices: the
 * consumer's generation check makes it drop the data, and the buffer itself
 * is never freed, so there is no use-after-free.
 */
void tap_ring_reset(TapRing *ring);

/*
 * Producer side. Copies up to `count` samples, dropping the oldest unread
 * samples if needed. Returns the number of samples written.
 */
uint32_t tap_ring_write(TapRing *ring, const int16_t *samples, uint32_t count);

/*
 * Consumer side. Copies at most `max` samples into `out`; returns the number
 * copied (0 when empty).
 */
uint32_t tap_ring_read(TapRing *ring, int16_t *out, uint32_t max);

/* Reads and resets the drop counter (consumer side). */
uint64_t tap_ring_take_dropped(TapRing *ring);

/* Approximate fill in samples (safe from either side, diagnostic only). */
uint32_t tap_ring_fill(const TapRing *ring);

#endif /* EVENSTEVEN_TAP_RING_H */
