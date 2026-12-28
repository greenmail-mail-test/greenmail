package com.icegreen.greenmail.test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bounded barrier-synchronized concurrency runner for multi-threaded unit tests.
 * Always bounds {@link CyclicBarrier#await} and {@link Thread#join} with timeouts,
 * verifies all worker threads terminate, and propagates unexpected failures to the test thread.
 */
public final class ConcurrencyTestSupport {
    public static final long DEFAULT_TIMEOUT_MS = 10_000L;

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    private ConcurrencyTestSupport() {
    }

    public static void runConcurrently(int threadCount, ThrowingRunnable task) throws Exception {
        runConcurrently(threadCount, DEFAULT_TIMEOUT_MS, task);
    }

    public static void runConcurrently(int threadCount, long timeoutMs, ThrowingRunnable task) throws Exception {
        List<Throwable> failures = runConcurrentlyCollectingFailures(threadCount, timeoutMs, task);
        assertThat(failures).as("Unexpected worker failures").isEmpty();
    }

    public static void runConcurrently(ThrowingRunnable... tasks) throws Exception {
        runConcurrently(1, DEFAULT_TIMEOUT_MS, tasks);
    }

    public static void runConcurrently(List<ThrowingRunnable> tasks) throws Exception {
        runConcurrently(1, DEFAULT_TIMEOUT_MS, tasks);
    }

    public static void runConcurrently(int rounds, long timeoutMs, ThrowingRunnable... tasks) throws Exception {
        runConcurrently(rounds, timeoutMs, Arrays.asList(tasks));
    }

    public static void runConcurrently(int rounds, long timeoutMs, List<ThrowingRunnable> tasks) throws Exception {
        for (int round = 0; round < rounds; round++) {
            List<Throwable> failures = runConcurrentlyCollectingFailures(timeoutMs, tasks);
            assertThat(failures).as("Unexpected worker failures in round %d", round).isEmpty();
        }
    }

    public static List<Throwable> runConcurrentlyCollectingFailures(int threadCount, ThrowingRunnable task)
        throws Exception {
        return runConcurrentlyCollectingFailures(threadCount, DEFAULT_TIMEOUT_MS, task);
    }

    public static List<Throwable> runConcurrentlyCollectingFailures(int threadCount, long timeoutMs,
                                                                    ThrowingRunnable task) throws Exception {
        List<ThrowingRunnable> tasks = Collections.nCopies(threadCount, task);
        return runConcurrentlyCollectingFailures(timeoutMs, tasks);
    }

    public static List<Throwable> runConcurrentlyCollectingFailures(ThrowingRunnable... tasks) throws Exception {
        return runConcurrentlyCollectingFailures(DEFAULT_TIMEOUT_MS, Arrays.asList(tasks));
    }

    public static List<Throwable> runConcurrentlyCollectingFailures(List<ThrowingRunnable> tasks) throws Exception {
        return runConcurrentlyCollectingFailures(DEFAULT_TIMEOUT_MS, tasks);
    }

    public static List<Throwable> runConcurrentlyCollectingFailures(long timeoutMs, List<ThrowingRunnable> tasks)
        throws Exception {
        if (tasks.isEmpty()) {
            return Collections.emptyList();
        }

        List<Throwable> barrierErrors = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> taskFailures = Collections.synchronizedList(new ArrayList<>());
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        Thread[] threads = new Thread[tasks.size()];

        for (int i = 0; i < tasks.size(); i++) {
            ThrowingRunnable task = tasks.get(i);
            threads[i] = new Thread(() -> {
                try {
                    barrier.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (Throwable t) {
                    barrierErrors.add(t);
                    return;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    taskFailures.add(t);
                }
            }, "concurrency-worker-" + i);
            threads[i].setDaemon(true);
            threads[i].start();
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (Thread thread : threads) {
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            thread.join(remainingMs);
        }

        for (Thread thread : threads) {
            if (thread.isAlive()) {
                thread.interrupt();
            }
            assertThat(thread.isAlive())
                .as("Worker thread %s did not finish within %d ms", thread.getName(), timeoutMs)
                .isFalse();
        }

        assertThat(barrierErrors).as("Barrier synchronization failures").isEmpty();
        return taskFailures;
    }
}
