/* Host unit test for the PCM tap staging ring (#834 G1).
 * Compiled and run by scripts/build-baresip.sh with the host compiler, so
 * the tested code is exactly the code the shim ships
 * (engine-baresip/src/main/cpp/pcm_tap_ring.h).
 *
 * Covers: basic push/pop, wrap-around copies, partial pops, whole-frame
 * drop-newest overflow + pending gap, counter identities, and a two-thread
 * SPSC stress run where a monotonic sequence must arrive gapless or with a
 * gap exactly where the producer dropped. */
#include <assert.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>

#include "../../main/cpp/pcm_tap_ring.h"

static void test_basic(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc(&r, 8000, 1500) == 0);
    /* 8000 Hz * 1.5 s = 12000 -> next pow2 = 16384. */
    assert(atomic_load(&r.capacity) == 16384u);
    /* Idempotent: a second alloc keeps the published buffer. */
    int16_t *published = r.buf;
    assert(pcm_tap_ring_alloc(&r, 16000, 1500) == 0);
    assert(r.buf == published);
    assert(atomic_load(&r.capacity) == 16384u);

    int16_t in[100];
    for (int i = 0; i < 100; i++)
        in[i] = (int16_t)(i * 3);
    assert(pcm_tap_ring_push(&r, in, 100) == 100);
    assert(pcm_tap_ring_filled(&r) == 100);

    int16_t out[64];
    assert(pcm_tap_ring_pop(&r, out, 64) == 64);
    for (int i = 0; i < 64; i++)
        assert(out[i] == (int16_t)(i * 3));
    assert(pcm_tap_ring_pop(&r, out, 64) == 36);
    for (int i = 0; i < 36; i++)
        assert(out[i] == (int16_t)((64 + i) * 3));
    assert(pcm_tap_ring_pop(&r, out, 64) == 0);
    assert(pcm_tap_ring_filled(&r) == 0);
    assert(atomic_load(&r.enqueued) == 100);
    assert(atomic_load(&r.dropped) == 0);
    assert(atomic_load(&r.overflows) == 0);
    pcm_tap_ring_free(&r);
    printf("basic: PASS\n");
}

static void test_wrap(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc(&r, 8000, 1000) == 0); /* 8000 -> cap 8192 */

    int16_t buf[512];
    int16_t out[512];
    uint32_t written = 0;
    /* Odd transfer sizes so the indices walk across the buffer wrap many
     * times (512 == 8192/16 would never wrap). */
    for (int round = 0; round < 40; round++) {
        for (int i = 0; i < 500; i++)
            buf[i] = (int16_t)(written + i);
        assert(pcm_tap_ring_push(&r, buf, 500) == 500);
        written += 500;
        uint32_t got = 0;
        while (got < 500) {
            uint32_t n = pcm_tap_ring_pop(&r, out, 300);
            assert(n > 0);
            for (uint32_t i = 0; i < n; i++)
                assert(out[i] == (int16_t)(written - 500 + got + i));
            got += n;
        }
    }
    pcm_tap_ring_free(&r);
    printf("wrap: PASS\n");
}

static void test_overflow(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc(&r, 8000, 1000) == 0); /* cap 8192 */

    int16_t buf[8192];
    int16_t out[8192];
    for (int i = 0; i < 8192; i++)
        buf[i] = (int16_t)i;
    assert(pcm_tap_ring_push(&r, buf, 8192) == 8192);
    /* Full ring: the whole next frame is dropped (drop newest), counted,
     * and staged as a pending gap. */
    assert(pcm_tap_ring_push(&r, buf, 160) == 0);
    assert(atomic_load(&r.dropped) == 160);
    assert(atomic_load(&r.overflows) == 1);
    assert(pcm_tap_ring_take_gap(&r) == 160);
    assert(pcm_tap_ring_take_gap(&r) == 0);
    /* The staged audio is intact and in order. */
    assert(pcm_tap_ring_pop(&r, out, 8192) == 8192);
    for (int i = 0; i < 8192; i++)
        assert(out[i] == (int16_t)i);
    /* Space after the pop: pushes work again. */
    assert(pcm_tap_ring_push(&r, buf, 100) == 100);
    pcm_tap_ring_free(&r);
    printf("overflow: PASS\n");
}

static void test_gap_boundary(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc(&r, 8000, 1000) == 0); /* cap 8192 */

    int16_t pre[8192];
    int16_t post[64];
    int16_t out[8192];
    for (int i = 0; i < 8192; i++)
        pre[i] = (int16_t)(1000 + i);
    for (int i = 0; i < 64; i++)
        post[i] = (int16_t)(-1 - i);

    assert(pcm_tap_ring_push(&r, pre, 8192) == 8192);
    assert(pcm_tap_ring_gap_boundary(&r) == UINT32_MAX); /* no gap yet */
    /* Full: the frame is dropped, the boundary is the tail at the drop. */
    assert(pcm_tap_ring_push(&r, post, 64) == 0);
    uint32_t boundary = pcm_tap_ring_gap_boundary(&r);
    assert(boundary == 8192u);
    /* Clamped pop delivers ONLY the pre-gap backlog, never past the gap. */
    uint32_t n = pcm_tap_ring_pop_gap_clamped(&r, out, 8192);
    assert(n == 8192u);
    for (uint32_t i = 0; i < n; i++)
        assert(out[i] == (int16_t)(1000 + i));
    assert(pcm_tap_ring_pop_gap_clamped(&r, out, 8192) == 0);
    /* The gap is due now; taking it clears the pending state. */
    assert(pcm_tap_ring_take_gap(&r) == 64u);
    assert(pcm_tap_ring_gap_boundary(&r) == UINT32_MAX);
    /* Post-gap audio is pushed at the same tail and delivered after. */
    assert(pcm_tap_ring_push(&r, post, 64) == 64);
    n = pcm_tap_ring_pop_gap_clamped(&r, out, 8192);
    assert(n == 64u);
    for (uint32_t i = 0; i < n; i++)
        assert(out[i] == (int16_t)(-1 - (int)i));

    /* Second episode: boundary moves with the producer tail. */
    assert(pcm_tap_ring_push(&r, pre, 8192) == 8192);
    assert(pcm_tap_ring_push(&r, post, 64) == 0);
    assert(pcm_tap_ring_gap_boundary(&r) == 8192u + 64u + 8192u);
    pcm_tap_ring_free(&r);
    printf("gap-boundary: PASS\n");
}

static void test_filled_clamp(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc(&r, 8000, 1000) == 0);
    /* White-box: the old tail-then-head read underflowed when head passed
     * the stale tail. Head-first loading (and the capacity clamp) keeps
     * telemetry sane even with impossible indices. */
    atomic_store(&r.tail, 0u);
    atomic_store(&r.head, 10u);
    assert(pcm_tap_ring_filled(&r) <= atomic_load(&r.capacity));
    atomic_store(&r.head, 0u);
    atomic_store(&r.tail, 0u);
    pcm_tap_ring_free(&r);
    printf("filled-clamp: PASS\n");
}

static void test_pow2_guard(void)
{
    /* Old code looped forever once p wrapped to 0. */
    assert(pcm_tap_next_pow2(0x80000001u) == 0);
    assert(pcm_tap_next_pow2(0x80000000u) == 0x80000000u);
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(pcm_tap_ring_alloc_samples(&r, 0xFFFFFFFFu) == 0);
    assert(atomic_load(&r.capacity) == (1u << 20));
    pcm_tap_ring_free(&r);
    printf("pow2-guard: PASS\n");
}

/* Two-thread SPSC stress: producer pushes consecutive values, consumer
 * verifies that every delivered run is consecutive and that a jump is
 * explained by the gap counter. */
struct stress_ctx {
    struct pcm_tap_ring ring;
    _Atomic int done;
    uint32_t produced;
};

static void *stress_producer(void *arg)
{
    struct stress_ctx *c = arg;
    int16_t block[192];
    uint32_t sent = 0;
    while (sent < 400000) {
        uint32_t n = sizeof(block) / sizeof(block[0]);
        if (sent + n > 400000)
            n = 400000 - sent;
        for (uint32_t i = 0; i < n; i++)
            block[i] = (int16_t)(sent + i);
        uint32_t accepted = pcm_tap_ring_push(&c->ring, block, n);
        if (accepted)
            sent += accepted;
        else
            sent += n; /* whole frame dropped */
    }
    c->produced = sent;
    atomic_store(&c->done, 1);
    return NULL;
}

static void test_stress(void)
{
    struct stress_ctx c;
    memset(&c, 0, sizeof(c));
    assert(pcm_tap_ring_alloc(&c.ring, 16000, 20) == 0); /* tiny: forces drops */
    pthread_t th;
    assert(pthread_create(&th, NULL, stress_producer, &c) == 0);
    int16_t out[256];
    long long received = 0;
    int16_t last = -1;
    int have_last = 0;
    uint32_t gaps_seen = 0;
    while (!atomic_load(&c.done) || pcm_tap_ring_filled(&c.ring) > 0) {
        uint32_t n = pcm_tap_ring_pop(&c.ring, out, 256);
        for (uint32_t i = 0; i < n; i++) {
            if (have_last && (int16_t)(last + 1) != out[i])
                gaps_seen++;
            last = out[i];
            have_last = 1;
        }
        received += n;
        uint32_t gap = pcm_tap_ring_take_gap(&c.ring);
        if (gap)
            have_last = 0; /* consumer resets on a gap */
    }
    pthread_join(th, NULL);
    uint32_t enq = atomic_load(&c.ring.enqueued);
    uint32_t drop = atomic_load(&c.ring.dropped);
    assert((uint32_t)received == enq);
    assert(enq + drop == 400000);
    assert(atomic_load(&c.ring.overflows) >= gaps_seen);
    pcm_tap_ring_free(&c.ring);
    printf("stress: PASS (received=%lld enqueued=%u dropped=%u overflows=%u)\n",
           received, enq, drop, atomic_load(&c.ring.overflows));
}

static void test_overload_helpers(void)
{
    struct pcm_tap_ring r;
    memset(&r, 0, sizeof(r));
    assert(!pcm_tap_ring_allocated(&r));
    /* Rate-less allocation: capacity is the next power of two of the
     * requested minimum. */
    assert(pcm_tap_ring_alloc_samples(&r, 1000) == 0);
    assert(pcm_tap_ring_allocated(&r));
    assert(atomic_load(&r.capacity) == 1024u);

    int16_t in[300];
    int16_t out[300];
    for (int i = 0; i < 300; i++)
        in[i] = (int16_t)(i - 150);
    assert(pcm_tap_ring_push(&r, in, 300) == 300);
    assert(pcm_tap_ring_pop(&r, out, 300) == 300);
    for (int i = 0; i < 300; i++)
        assert(out[i] == in[i]);
    assert(atomic_load(&r.enqueued) == 300);
    assert(atomic_load(&r.delivered) == 300);

    /* Reset keeps the buffer, discards staged audio and counters. */
    assert(pcm_tap_ring_push(&r, in, 100) == 100);
    pcm_tap_ring_reset(&r);
    assert(pcm_tap_ring_filled(&r) == 0);
    assert(atomic_load(&r.enqueued) == 0);
    assert(atomic_load(&r.delivered) == 0);
    assert(pcm_tap_ring_allocated(&r));
    assert(pcm_tap_ring_pop(&r, out, 300) == 0);
    assert(pcm_tap_ring_push(&r, in, 300) == 300);
    pcm_tap_ring_free(&r);
    printf("helpers: PASS\n");
}

int main(void)
{
    test_basic();
    test_wrap();
    test_overflow();
    test_gap_boundary();
    test_filled_clamp();
    test_pow2_guard();
    test_overload_helpers();
    test_stress();
    printf("test_pcm_tap_ring: PASS\n");
    return 0;
}
