/*
 * EvenSteven PCM tap staging ring (#834, slice G1).
 *
 * Lock-free SPSC ring between one baresip audio thread (producer) and the
 * Kotlin drain thread (consumer, through JNI). Pure C with no JNI or
 * baresip dependencies so the host-side unit test
 * (engine-baresip/src/test/cpp/test_pcm_tap_ring.c, compiled by
 * scripts/build-baresip.sh with the host compiler) exercises exactly the
 * code the shim ships.
 *
 * Threading contract:
 *  - exactly one producer and one consumer per ring;
 *  - pcm_tap_ring_alloc is called from a non-audio thread (audio setup
 *    callback or the JNI enable call), serialized by the caller;
 *  - after allocation the buffer never moves or shrinks until the owning
 *    tap entry is destroyed, and destruction only happens after both
 *    sides are quiesced (external refcount);
 *  - the frame hooks (push) never block, allocate or log.
 *
 * Counters are 32-bit on purpose: they are diagnostics that may wrap,
 * and 32-bit atomics are lock-free on every supported ABI (64-bit adds
 * can fall back to a libatomic lock on armeabi-v7a, which has no place
 * on an audio thread).
 */
#ifndef EVENSTEVEN_PCM_TAP_RING_H
#define EVENSTEVEN_PCM_TAP_RING_H

#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum {
    TAP_RING_NEAR = 0,
    TAP_RING_FAR = 1,
    TAP_RING_DIRS = 2,
};

struct pcm_tap_ring {
    int16_t *buf;              /* stable after capacity publish */
    uint32_t mask;             /* cap - 1; valid once capacity != 0 */
    _Atomic uint32_t capacity;  /* 0 = not allocated; published with release */
    _Atomic uint32_t head;      /* consumer-owned, monotonic */
    _Atomic uint32_t tail;      /* producer-owned, monotonic */
    _Atomic uint32_t rate;      /* last observed frame rate [Hz] */
    _Atomic uint32_t enqueued;  /* samples written by the producer */
    _Atomic uint32_t delivered; /* samples copied out by the consumer */
    _Atomic uint32_t dropped;   /* samples dropped on overflow */
    _Atomic uint32_t overflows;
    _Atomic uint32_t pending_gap; /* dropped samples not yet consumed */
    /*
     * Producer tail at the FIRST overflow of the pending-gap episode. The
     * ring drops the newest whole frame, so the staged audio is split
     * exactly here: [head, gap_boundary) was captured BEFORE the loss and
     * [gap_boundary, tail) after it. Only the producer advances it (when it
     * starts a new episode); the consumer never clears it - a stale value is
     * ignored while pending_gap == 0, and a new episode overwrites it
     * before adding to pending_gap (release ordering).
     */
    _Atomic uint32_t gap_boundary;
    _Atomic uint32_t rejected;  /* frames refused (format/channels) */
};

static inline uint32_t pcm_tap_next_pow2(uint32_t v)
{
    if (v > (1u << 31))
        return 0; /* not representable in uint32_t: caller must treat 0 as failure */
    uint32_t p = 1;
    while (p < v)
        p <<= 1;
    return p;
}

/* True once a buffer has been published. */
static inline int pcm_tap_ring_allocated(struct pcm_tap_ring *r)
{
    return atomic_load_explicit(&r->capacity, memory_order_acquire) != 0;
}

/*
 * Allocates for a minimum sample count, for callers that have no frame rate
 * yet (a filter whose rate arrives with every frame). Same idempotence and
 * external-serialization contract as pcm_tap_ring_alloc.
 */
static inline int pcm_tap_ring_alloc_samples(struct pcm_tap_ring *r,
                                             uint32_t min_samples)
{
    if (atomic_load_explicit(&r->capacity, memory_order_acquire) != 0)
        return 0;
    if (min_samples == 0)
        return -1;
    if (min_samples > (1u << 20))
        min_samples = 1u << 20; /* sanity ceiling: 1M samples = 2 MiB */
    uint32_t cap = pcm_tap_next_pow2(min_samples);
    if (cap == 0 || cap > (1u << 20))
        cap = 1u << 20;
    int16_t *buf = malloc((size_t)cap * sizeof(int16_t));
    if (!buf)
        return -1;
    r->buf = buf;
    r->mask = cap - 1;
    atomic_store_explicit(&r->capacity, cap, memory_order_release);
    return 0;
}

/*
 * Allocates the ring for [rate_hz] at [capacity_ms] of headroom.
 *
 * Idempotent when already allocated (returns 0, keeps the existing buffer:
 * a later rate change only updates the observed rate, the capacity stays a
 * fixed sample count). NOT internally synchronized: the shim serializes
 * callers with its registry lock. Returns 0 on success, -1 on bad rate or
 * out of memory.
 */
static inline int pcm_tap_ring_alloc(struct pcm_tap_ring *r, uint32_t rate_hz,
                                     uint32_t capacity_ms)
{
    if (atomic_load_explicit(&r->capacity, memory_order_acquire) != 0)
        return 0;
    if (rate_hz == 0)
        return -1;
    uint64_t want = (uint64_t)rate_hz * (uint64_t)capacity_ms / 1000u;
    if (want < 256)
        want = 256;
    if (want > (1u << 20))
        want = 1u << 20;
    return pcm_tap_ring_alloc_samples(r, (uint32_t)want);
}

/* Only when neither side can touch the ring any more. */
static inline void pcm_tap_ring_free(struct pcm_tap_ring *r)
{
    int16_t *buf = r->buf;
    atomic_store_explicit(&r->capacity, 0, memory_order_release);
    r->buf = NULL;
    r->mask = 0;
    free(buf);
}

/*
 * Producer side (audio thread): copies up to [n] mono samples.
 *
 * Whole-frame drop on overflow (drop newest): the consumer treats
 * `pending_gap` as a discontinuity and resets, so the oldest staged audio
 * is never overwritten underneath a consumer copy - that is the only
 * drop policy that is safe in a pure SPSC ring, where the producer must
 * not write the consumer-owned head.
 *
 * Ordering contract (the bridges rely on it): a consumer that respects
 * `pcm_tap_ring_gap_boundary` always delivers
 *   [pre-gap backlog -> GAP -> post-gap audio]
 * and never a post-gap frame before its gap.
 *
 * Returns the number of samples accepted (0 when full or not allocated).
 */
static inline uint32_t pcm_tap_ring_push(struct pcm_tap_ring *r,
                                        const int16_t *src, uint32_t n)
{
    uint32_t cap = atomic_load_explicit(&r->capacity, memory_order_acquire);
    if (cap == 0 || n == 0 || !src)
        return 0;
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_relaxed);
    uint32_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    uint32_t free_samples = cap - (tail - head);
    if (n > free_samples) {
        /*
         * Start of a new episode: snapshot the boundary before publishing
         * the pending count. The consumer only reads the boundary after it
         * sees pending_gap != 0 (acquire), so the release CAS publishes
         * both. The CAS loop closes the race with a concurrent take_gap:
         * if the consumer just cleared the counter, this drop starts a new
         * episode with a fresh boundary instead of merging into a stale one.
         */
        uint32_t pg = atomic_load_explicit(&r->pending_gap, memory_order_relaxed);
        for (;;) {
            if (pg != 0) {
                if (atomic_compare_exchange_strong_explicit(
                        &r->pending_gap, &pg, pg + n,
                        memory_order_release, memory_order_relaxed))
                    break;
            } else {
                atomic_store_explicit(&r->gap_boundary, tail, memory_order_release);
                if (atomic_compare_exchange_strong_explicit(
                        &r->pending_gap, &pg, n,
                        memory_order_release, memory_order_relaxed))
                    break;
            }
        }
        atomic_fetch_add_explicit(&r->dropped, n, memory_order_relaxed);
        atomic_fetch_add_explicit(&r->overflows, 1, memory_order_relaxed);
        return 0;
    }
    uint32_t mask = r->mask;
    uint32_t idx = tail & mask;
    uint32_t first = cap - idx;
    if (first > n)
        first = n;
    memcpy(r->buf + idx, src, (size_t)first * sizeof(int16_t));
    if (n > first)
        memcpy(r->buf, src + first, (size_t)(n - first) * sizeof(int16_t));
    atomic_store_explicit(&r->tail, tail + n, memory_order_release);
    atomic_fetch_add_explicit(&r->enqueued, n, memory_order_relaxed);
    return n;
}

/*
 * Consumer side (drain thread): copies up to [max] samples into [dst].
 * Returns the number of samples copied (0 when empty or not allocated).
 */
static inline uint32_t pcm_tap_ring_pop(struct pcm_tap_ring *r, int16_t *dst,
                                       uint32_t max)
{
    uint32_t cap = atomic_load_explicit(&r->capacity, memory_order_acquire);
    if (cap == 0 || max == 0 || !dst)
        return 0;
    uint32_t head = atomic_load_explicit(&r->head, memory_order_relaxed);
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    uint32_t avail = tail - head;
    if (avail == 0)
        return 0;
    uint32_t n = avail < max ? avail : max;
    uint32_t mask = r->mask;
    uint32_t idx = head & mask;
    uint32_t first = cap - idx;
    if (first > n)
        first = n;
    memcpy(dst, r->buf + idx, (size_t)first * sizeof(int16_t));
    if (n > first)
        memcpy(dst + first, r->buf, (size_t)(n - first) * sizeof(int16_t));
    atomic_store_explicit(&r->head, head + n, memory_order_release);
    atomic_fetch_add_explicit(&r->delivered, n, memory_order_relaxed);
    return n;
}

/* Takes and clears the overflow count staged for the next gap. The gap
 * boundary is deliberately NOT cleared: it is a producer-owned high-water
 * mark that a new episode overwrites before publishing its own pending
 * count (see pcm_tap_ring_gap_boundary). */
static inline uint32_t pcm_tap_ring_take_gap(struct pcm_tap_ring *r)
{
    return atomic_exchange_explicit(&r->pending_gap, 0, memory_order_acq_rel);
}

/*
 * Consumer side: the tail position at the first overflow of the pending
 * episode, or UINT32_MAX when no gap is pending. Call it BEFORE popping:
 * while it returns a value, pop at most (boundary - head) samples, then
 * take the gap with pcm_tap_ring_take_gap and continue with post-gap audio.
 * The value is stable for the whole episode (the producer only advances it
 * when pending_gap is 0).
 */
static inline uint32_t pcm_tap_ring_gap_boundary(struct pcm_tap_ring *r)
{
    uint32_t pending = atomic_load_explicit(&r->pending_gap, memory_order_acquire);
    if (pending == 0)
        return UINT32_MAX;
    return atomic_load_explicit(&r->gap_boundary, memory_order_acquire);
}

/*
 * Convenience for both bridge consumers: pop at most [max] samples, never
 * crossing a pending gap boundary, so a post-gap frame can never be
 * delivered before its gap. Returns the number of samples copied.
 */
static inline uint32_t pcm_tap_ring_pop_gap_clamped(struct pcm_tap_ring *r,
                                                   int16_t *dst, uint32_t max)
{
    uint32_t boundary = pcm_tap_ring_gap_boundary(r);
    if (boundary != UINT32_MAX) {
        uint32_t head = atomic_load_explicit(&r->head, memory_order_acquire);
        uint32_t room = boundary - head;
        if (room < max)
            max = room;
        if (max == 0)
            return 0;
    }
    return pcm_tap_ring_pop(r, dst, max);
}

/*
 * Discards staged audio and clears the diagnostic counters, keeping the
 * buffer. The control thread calls it only while the ring is quiesced (no
 * producer push and no consumer pass can touch it, enforced externally by
 * the owning registry's generation/active protocol); the buffer is never
 * freed here, so there is no use-after-free window.
 */
static inline void pcm_tap_ring_reset(struct pcm_tap_ring *r)
{
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    atomic_store_explicit(&r->pending_gap, 0, memory_order_relaxed);
    atomic_store_explicit(&r->gap_boundary, tail, memory_order_relaxed);
    atomic_store_explicit(&r->head, tail, memory_order_release);
    atomic_store_explicit(&r->enqueued, 0, memory_order_relaxed);
    atomic_store_explicit(&r->delivered, 0, memory_order_relaxed);
    atomic_store_explicit(&r->dropped, 0, memory_order_relaxed);
    atomic_store_explicit(&r->overflows, 0, memory_order_relaxed);
    atomic_store_explicit(&r->rejected, 0, memory_order_relaxed);
}

/* Samples staged and not yet consumed (racy snapshot, for telemetry).
 * Head is read FIRST: it is consumer-owned and monotonic, tail is
 * producer-owned and never behind a previously observed head, so the
 * subtraction cannot underflow (~2^32 before the fix). Clamped to capacity
 * against a concurrent allocation change. */
static inline uint32_t pcm_tap_ring_filled(struct pcm_tap_ring *r)
{
    uint32_t cap = atomic_load_explicit(&r->capacity, memory_order_acquire);
    uint32_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    uint32_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    uint32_t filled = tail - head;
    return filled > cap ? cap : filled;
}

#endif /* EVENSTEVEN_PCM_TAP_RING_H */
