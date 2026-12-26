/*
 * Host test for the event-loop lifecycle
 * (engine-baresip/src/main/cpp/engine_loop.h), linked against the pinned
 * libre: the defect lived in how re_cancel() behaves on an idle loop, which
 * a fake would hide. Built and run by scripts/build-baresip.sh.
 */
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>

#include "../../main/cpp/engine_loop.h"

#define CHECK(c)                                                              \
    do {                                                                      \
        if (!(c)) {                                                           \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);      \
            exit(1);                                                          \
        }                                                                     \
    } while (0)

static struct engine_loop loop;
static _Atomic int teardowns;
static _Atomic int teardown_ms;
static pthread_t teardown_thread;

static void teardown(void)
{
    teardown_thread = pthread_self();
    usleep((useconds_t)atomic_load(&teardown_ms) * 1000);
    re_thread_async_close();
    re_fhs_flush();
    atomic_fetch_add(&teardowns, 1);
}

static long now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

static int reap_within(int ms)
{
    long end = now_ms() + ms;
    int err;
    while ((err = engine_loop_reap(&loop)) == EBUSY && now_ms() < end)
        usleep(1000);
    return err;
}

static int slow_work(void *arg)
{
    (void)arg;
    usleep(700 * 1000);
    return 0;
}

static void slow_done(int err, void *arg)
{
    (void)err;
    (void)arg;
}

int main(void)
{
    alarm(60); /* a hang is the defect: fail, never spin */
    CHECK(libre_init() == 0);
    CHECK(engine_loop_reap(&loop) == 0);
    engine_loop_request_stop(&loop); /* never started: no effect */

    /* The S25 case: idle loop, no timer, no socket traffic. */
    CHECK(engine_loop_start(&loop, teardown) == 0);
    usleep(200 * 1000);
    CHECK(engine_loop_reap(&loop) == EBUSY);
    engine_loop_request_stop(&loop);
    CHECK(reap_within(5000) == 0);
    CHECK(atomic_load(&teardowns) == 1);
    CHECK(!pthread_equal(teardown_thread, pthread_self()));

    /* Stop right after start: the request must not be lost before re_main(),
     * and the same libre context must serve every restart. */
    for (int i = 0; i < 300; i++) {
        CHECK(engine_loop_start(&loop, teardown) == 0);
        engine_loop_request_stop(&loop);
        engine_loop_request_stop(&loop); /* repeat is harmless */
        CHECK(reap_within(5000) == 0);
    }
    CHECK(atomic_load(&teardowns) == 301);

    /* Slow teardown: the caller does not wait, and a restart is refused
     * until the old engine is gone. */
    atomic_store(&teardown_ms, 500);
    CHECK(engine_loop_start(&loop, teardown) == 0);
    long t = now_ms();
    engine_loop_request_stop(&loop);
    CHECK(now_ms() - t < 250);
    CHECK(engine_loop_reap(&loop) == EBUSY);
    CHECK(reap_within(5000) == 0);
    atomic_store(&teardown_ms, 0);

    /* A blocking lookup in flight (libre runs getaddrinfo on an async
     * worker that has to be joined) must not hold the caller either. */
    CHECK(engine_loop_start(&loop, teardown) == 0);
    CHECK(re_thread_async(slow_work, slow_done, NULL) == 0);
    usleep(100 * 1000);
    t = now_ms();
    engine_loop_request_stop(&loop);
    CHECK(now_ms() - t < 250);
    CHECK(engine_loop_reap(&loop) == EBUSY);
    CHECK(reap_within(5000) == 0);
    CHECK(atomic_load(&teardowns) == 303);

    libre_close();
    printf("test_engine_loop: PASS\n");
    return 0;
}
