package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * <p>{@link TunnelControllerGroup#createServerExecutor(int, AtomicLong)} overflow
 * semantics.
 *
 * <p>Regression guard for the accept-loop starvation bug: the shared server
 * handler executor must NOT run a handler inline on the submitting thread when
 * the fixed pool and its bounded queue are saturated. The former
 * {@code CallerRunsPolicy} did exactly that: a write-blocked handler executed
 * on the {@code I2PTunnelServer.run()} accept thread, pinning {@code accept()},
 * stopping the streaming SYN queue from draining, and leading to every fresh
 * connection expiring and being RESET under load.
 *
 * @since 0.9.71+
 */
public class ServerExecutorOverflowTest {

    /**
     * <p>The bounded queue (1024) must be FULL before a submission is rejected; a
     * rejection must surface as a {@link RejectedExecutionException} rather than
     * running the handler inline on the submitting (accept-loop) thread.
     *
     * @throws InterruptedException if the wait for the pool workers is interrupted
     */
    @Test
    public void testSaturatedPoolRejectsNotInlines() throws InterruptedException {
        int threads = 1;
        ThreadPoolExecutor exec = TunnelControllerGroup.createServerExecutor(threads, new AtomicLong());
        CountDownLatch release = new CountDownLatch(1);
        try {
            // Occupy the single worker plus the full bounded queue so the
            // pool is genuinely saturated: 1 running + queueCapacity queued.
            int queueCapacity = TunnelControllerGroup.getServerBacklogQueueCapacity();
            int toSubmit = threads + queueCapacity;
            CountDownLatch entered = new CountDownLatch(threads);
            for (int i = 0; i < toSubmit; i++) {
                exec.execute(() -> {
                    entered.countDown();
                    await(release);
                });
            }
            entered.await(); // first `threads` tasks are running on workers
            // Queue is now full; the next submission must be REJECTED (AbortPolicy),
            // not executed inline on THIS thread (the former CallerRunsPolicy bug).
            AtomicBoolean rejectedTaskRan = new AtomicBoolean(false);
            try {
                exec.execute(() -> rejectedTaskRan.set(true));
                fail("expected RejectedExecutionException from a saturated pool");
            } catch (RejectedExecutionException expected) {
                // correct behavior
            }
            assertFalse("rejected task must NOT run inline on the submitting (accept-loop) thread",
                        rejectedTaskRan.get());
        } finally {
            release.countDown();
            exec.shutdownNow();
        }
    }

    /**
     * <p>A pool with free capacity still accepts and runs the task (no regression of
     * normal dispatching).
     */
    @Test
    public void testUnderLoadedPoolRunsTask() {
        int threads = 1;
        ThreadPoolExecutor exec = TunnelControllerGroup.createServerExecutor(threads, new AtomicLong());
        try {
            AtomicBoolean ran = new AtomicBoolean(false);
            exec.execute(() -> ran.set(true));
            // wait for completion
            for (int i = 0; i < 1000 && !ran.get(); i++) {
                try { Thread.sleep(2); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
            assertTrue("task should run on a non-saturated pool", ran.get());
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * <p>Worker threads are daemon (verified across normal test runs) and named.
     *
     * @throws InterruptedException if the wait for the task to report its thread is
     *                              interrupted
     */
    @Test
    public void testWorkerThreadsAreDaemonAndNamed() throws InterruptedException {
        ThreadPoolExecutor exec = TunnelControllerGroup.createServerExecutor(1, new AtomicLong());
        try {
            Object[] holder = new Object[1];
            CountDownLatch done = new CountDownLatch(1);
            exec.execute(() -> { holder[0] = Thread.currentThread(); done.countDown(); });
            done.await();
            Thread t = (Thread) holder[0];
            assertTrue("server handler threads must be daemon", t.isDaemon());
            assertTrue("server handler thread should be named TunSvEx.*: " + t.getName(),
                       t.getName().startsWith("TunSvEx"));
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * <p>Idle core threads must expire after the keepalive period, not live
     * forever.  Without {@code allowCoreThreadTimeOut(true)}, the
     * core==max pool with LinkedBlockingQueue never reclaims threads,
     * causing unbounded growth (1200+ TunSvEx threads under load).
     *
     * @throws InterruptedException if the poll for reclaimed threads is interrupted
     */
    @Test
    public void testIdleCoreThreadsExpireAfterKeepalive() throws InterruptedException {
        int threads = 4;
        // Inject a short keepalive rather than waiting out the production 30s:
        // the suite runs with a 15s per-test timeout, so a test that sleeps past
        // it fails on the clock instead of on the behaviour. This asserts the
        // reclaim mechanism, not the constant.
        long keepAliveMs = 100;
        ThreadPoolExecutor exec =
            TunnelControllerGroup.createServerExecutor(threads, new AtomicLong(), keepAliveMs);
        try {
            // Allowing core timeout: the pool should report it.
            assertTrue("core threads must be allowed to time out",
                       exec.allowsCoreThreadTimeOut());
            // Submit a task to create core threads, then let them idle.
            CountDownLatch done = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                exec.execute(done::countDown);
            }
            assertTrue("workers did not start", done.await(5, TimeUnit.SECONDS));
            // Poll instead of sleeping a fixed interval: reclamation happens on
            // the pool's own timer, so any fixed wait is either too short or
            // spends the whole timeout budget.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (exec.getPoolSize() >= threads && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue("idle core threads should have expired, but pool size is " + exec.getPoolSize(),
                       exec.getPoolSize() < threads);
        } finally {
            exec.shutdownNow();
        }
    }

    /**
     * <p>Blocks a pool worker until the test releases it, restoring the interrupt flag
     * rather than letting an interrupt escape the task.
     *
     * @param l the latch the worker waits on until the test counts it down
     */
    private static void await(CountDownLatch l) {
        try { l.await(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
