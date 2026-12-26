/*
 * Lifecycle of the libre event-loop thread (S25 "app not responding").
 *
 * libre documents re_main() as returning only after re_cancel(). But
 * re_cancel() merely clears a flag, and the loop reads that flag only
 * between two waits. An idle engine (no registration, so no timer and no
 * traffic) waits in epoll_wait() without a timeout: re_cancel() from another
 * thread never wakes it, and a pthread_join() on it never returns.
 *
 * So the stop request travels through a libre mqueue (a pipe the loop
 * watches). It wakes the wait, and it is not lost when the loop thread has
 * not reached re_main() yet, because the message stays in the pipe.
 *
 * The caller of engine_loop_request_stop() is the Android main thread, so it
 * never waits. The loop thread itself runs the teardown after re_main() has
 * returned (that can take as long as a DNS lookup in flight), and
 * engine_loop_reap() tells the next start whether the old one is finished.
 *
 * Start, request_stop and reap are called by one owner at a time (Kotlin
 * serializes them). Host test: engine-baresip/src/test/cpp/test_engine_loop.c.
 */
#ifndef EVENSTEVEN_ENGINE_LOOP_H
#define EVENSTEVEN_ENGINE_LOOP_H

#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>

#include <re.h>

enum engine_loop_state {
    ENGINE_LOOP_IDLE = 0, /* no thread */
    ENGINE_LOOP_RUNNING,
    ENGINE_LOOP_STOPPING, /* stop requested, teardown not finished */
    ENGINE_LOOP_DONE,     /* teardown finished, thread not joined yet */
};

struct engine_loop {
    pthread_t thread;
    struct mqueue *stop_mq;
    void (*teardown)(void); /* on the loop thread, after re_main() */
    _Atomic int state;
};

/* Loop thread: here re_cancel() is effective, the loop is awake. */
static void engine_loop_stop_h(int id, void *data, void *arg)
{
    (void)id;
    (void)data;
    (void)arg;
    re_cancel();
}

static void *engine_loop_main(void *arg)
{
    struct engine_loop *l = arg;

    /* re_main() also returns on a poll error. Only a requested stop may
     * tear down: until then other threads still use the engine. */
    int err = re_main(NULL);
    if (err)
        (void)re_fprintf(stderr, "engine loop: re_main ended (%m)\n", err);
    while (atomic_load_explicit(&l->state, memory_order_acquire) !=
           ENGINE_LOOP_STOPPING)
        sys_msleep(20);

    l->stop_mq = mem_deref(l->stop_mq);
    if (l->teardown)
        l->teardown();
    atomic_store_explicit(&l->state, ENGINE_LOOP_DONE, memory_order_release);
    return NULL;
}

/* 0 when no loop thread is left, EBUSY while one still runs or winds down.
 * Never waits: the join happens only after the thread's last step. */
static int engine_loop_reap(struct engine_loop *l)
{
    int state = atomic_load_explicit(&l->state, memory_order_acquire);
    if (state == ENGINE_LOOP_IDLE)
        return 0;
    if (state != ENGINE_LOOP_DONE)
        return EBUSY;
    pthread_join(l->thread, NULL);
    atomic_store_explicit(&l->state, ENGINE_LOOP_IDLE, memory_order_release);
    return 0;
}

/* Call on the thread that ran libre_init(), with no loop left (reap == 0). */
static int engine_loop_start(struct engine_loop *l, void (*teardown)(void))
{
    int err = mqueue_alloc(&l->stop_mq, engine_loop_stop_h, NULL);
    if (err)
        return err;
    l->teardown = teardown;
    atomic_store_explicit(&l->state, ENGINE_LOOP_RUNNING, memory_order_release);
    err = pthread_create(&l->thread, NULL, engine_loop_main, l);
    if (err) {
        atomic_store_explicit(&l->state, ENGINE_LOOP_IDLE, memory_order_release);
        l->stop_mq = mem_deref(l->stop_mq);
    }
    return err;
}

/* Ask the loop thread to stop and tear down. Returns at once. */
static void engine_loop_request_stop(struct engine_loop *l)
{
    if (atomic_load_explicit(&l->state, memory_order_acquire) !=
        ENGINE_LOOP_RUNNING)
        return;
    /* Push first: once the state says STOPPING, a loop that ended by itself
     * may free the queue. */
    int err = mqueue_push(l->stop_mq, 0, NULL);
    if (err) {
        /* One small message in an empty pipe; not expected to fail. The flag
         * still ends the loop at its next event or timer. */
        (void)re_fprintf(stderr, "engine loop: stop push failed (%m)\n", err);
        re_cancel();
    }
    atomic_store_explicit(&l->state, ENGINE_LOOP_STOPPING, memory_order_release);
}

#endif /* EVENSTEVEN_ENGINE_LOOP_H */
