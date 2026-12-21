/*
 * EvenSteven #834 - host test for the SPSC sample ring.
 *
 * Runs on a normal Linux host (never on a device):
 *   scripts/test-tap-ring.sh
 *
 * Covers: FIFO order, wraparound, drop-oldest overflow accounting, and a
 * two-thread producer/consumer stress where every sample read must be either
 * the expected next value or a counted drop.
 */

#include "../tap_ring.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int failures = 0;

#define CHECK(cond, msg)                                                                                           \
	do {                                                                                                       \
		if (!(cond)) {                                                                                     \
			fprintf(stderr, "FAIL %s:%d %s\n", __FILE__, __LINE__, msg);                                \
			failures++;                                                                                \
		}                                                                                                  \
	} while (0)

static void test_fifo_and_wrap(void) {
	TapRing ring;
	CHECK(tap_ring_init(&ring, 8) == 0, "init");
	CHECK(ring.capacity == 8, "capacity rounded to 8");
	int16_t out[16];

	for (int round = 0; round < 5; round++) {
		int16_t in[8];
		for (int i = 0; i < 8; i++) in[i] = (int16_t)(round * 100 + i);
		CHECK(tap_ring_write(&ring, in, 8) == 8, "write 8");
		CHECK(tap_ring_read(&ring, out, 16) == 8, "read 8");
		for (int i = 0; i < 8; i++) CHECK(out[i] == in[i], "FIFO order across wrap");
	}
	CHECK(tap_ring_read(&ring, out, 16) == 0, "empty after drain");
	CHECK(tap_ring_take_dropped(&ring) == 0, "no drops");
	tap_ring_destroy(&ring);
}

static void test_drop_oldest(void) {
	TapRing ring;
	CHECK(tap_ring_init(&ring, 4) == 0, "init");
	int16_t in[6] = {1, 2, 3, 4, 5, 6};
	CHECK(tap_ring_write(&ring, in, 6) == 6, "write 6 into capacity 4");
	CHECK(tap_ring_take_dropped(&ring) == 2, "oldest two dropped");
	int16_t out[8];
	CHECK(tap_ring_read(&ring, out, 8) == 4, "four remain");
	CHECK(out[0] == 3 && out[1] == 4 && out[2] == 5 && out[3] == 6, "newest four kept");
	tap_ring_destroy(&ring);
}

typedef struct {
	TapRing *ring;
	int count;
	_Atomic int done;
} worker_arg;

static void *producer(void *arg) {
	worker_arg *w = (worker_arg *)arg;
	int16_t block[64];
	for (int i = 0; i < w->count; i += 64) {
		int n = (w->count - i) < 64 ? (w->count - i) : 64;
		for (int j = 0; j < n; j++) block[j] = (int16_t)(i + j);
		tap_ring_write(w->ring, block, (uint32_t)n);
	}
	atomic_store(&w->done, 1);
	return NULL;
}

static void *consumer(void *arg) {
	worker_arg *w = (worker_arg *)arg;
	int16_t out[64];
	int expected = 0;
	for (;;) {
		uint32_t n = tap_ring_read(w->ring, out, 64);
		for (uint32_t i = 0; i < n; i++) {
			/* Values are consecutive; drop-oldest only skips forward, so
			 * every delivered sample is >= the last one seen + 1. */
			if (out[i] < expected) {
				fprintf(stderr, "FAIL out of order: %d < %d\n", out[i], expected);
				failures++;
				return NULL;
			}
			expected = out[i] + 1;
		}
		if (n == 0 && atomic_load(&w->done)) return NULL;
	}
}

static void test_threaded_stress(void) {
	TapRing ring;
	CHECK(tap_ring_init(&ring, 256) == 0, "init");
	worker_arg w = {&ring, 30000, 0}; /* stays inside int16 range: no wrap in the check */
	pthread_t p;
	pthread_t c;
	pthread_create(&p, NULL, producer, &w);
	pthread_create(&c, NULL, consumer, &w);
	pthread_join(p, NULL);
	pthread_join(c, NULL);
	/* Every produced sample is either delivered or counted as dropped -
	 * never silent. */
	uint64_t dropped = tap_ring_take_dropped(&ring);
	uint64_t delivered = atomic_load(&ring.delivered);
	CHECK(dropped + delivered == (uint64_t)w.count, "delivered + dropped == produced");
	tap_ring_destroy(&ring);
}

int main(void) {
	test_fifo_and_wrap();
	test_drop_oldest();
	test_threaded_stress();
	if (failures != 0) {
		fprintf(stderr, "%d failure(s)\n", failures);
		return 1;
	}
	printf("tap_ring_test: PASS\n");
	return 0;
}
