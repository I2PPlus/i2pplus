package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;

/**
 * <p>Contract tests for the elastic per-tunnel I/O transfer pool: the one-worker
 * reservation, growth at submit time, and the bounds that keep one tunnel from
 * committing every worker the router is willing to spend.
 *
 * <p>What this pins down is the defect that stalled a 347 MB download on a live
 * router. The pool was created at a floor derived from the global budget, the
 * budget was tuned from a utilisation ratio whose denominator was that same
 * floor, and nothing ever grew the pool at submit — so the budget parked at 8,
 * the floor came to 2, one bulk transfer filled the pool, and the next body
 * queued behind a multi-minute copy that could not free its worker.
 *
 * <p>Headless — no RouterContext required. The global budget is process-wide, so
 * every test that changes it restores it afterwards.
 *
 * @since 0.9.72+
 */
public class IOPoolElasticTest {

    /** <p>Saved so a budget change in one test cannot leak into the next. */
    private final int _savedBudget = I2PTunnelHTTPServer.getIOTransferThreads();

    /** <p>Restore the process-wide I/O budget after each test. */
    @After
    public void restoreBudget() {
        I2PTunnelHTTPServer.setIOTransferThreads(_savedBudget);
    }

    /**
     * <p>Park every worker of a pool so the pool is observably full, which is the
     * state a submit sees when a tunnel has run out of reserved workers.
     *
     * @param pool the pool to fill
     * @param latch released by the caller to let the parked workers finish
     * @throws InterruptedException not expected from the wait loop
     */
    private static void fillPool(ThreadPoolExecutor pool, CountDownLatch latch)
            throws InterruptedException {
        for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
            pool.execute(() -> {
                try {latch.await(5, TimeUnit.SECONDS);}
                catch (InterruptedException ie) { /* falling through */ }
            });
        }
        long deadline = System.currentTimeMillis() + 5000;
        while (pool.getActiveCount() < pool.getMaximumPoolSize()
               && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    /**
     * <p>The reservation is one worker per tunnel, not a share of the budget. A
     * share of the budget is a function of the budget, so at the tuner's floor
     * it collapses to a number too small to serve a tunnel and its downloads;
     * one worker per tunnel is affordable at any tunnel count and is all a
     * forward-progress guarantee requires.
     */
    @Test
    public void floorIsOneWorkerNotAshareOfTheBudget() {
        I2PTunnelHTTPServer.setIOTransferThreads(8);
        assertEquals("floor must not move with the budget", 1, I2PTunnelHTTPServer.ioPoolFloor());
        I2PTunnelHTTPServer.setIOTransferThreads(4096);
        assertEquals("floor must not move with the budget", 1, I2PTunnelHTTPServer.ioPoolFloor());
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(0);
        try {
            assertTrue("a pool must never be built below the reservation",
                       pool.getMaximumPoolSize() >= 1);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * <p>A submit that can be served by an idle worker must not touch the pool's
     * size — the quiet path is a lock-free queue read and an active-count read,
     * and a busy tracker exercises it hundreds of times a second.
     */
    @Test
    public void idlePoolDoesNotGrow() {
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(4);
        try {
            I2PTunnelHTTPServer.setIOTransferThreads(1024);
            assertEquals("an idle pool must stay at its size",
                         4, I2PTunnelHTTPServer.growIOExecutorForDemand(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * <p>Every worker busy is the instant a tunnel needs more than its reservation,
     * and the grow must happen before the submit — a body submitted to a full
     * pool queues behind a transfer that will not free until a whole body
     * finishes, which is exactly how the download stalled.
     *
     * @throws InterruptedException not expected from the wait loop
     */
    @Test
    public void growsWhenEveryWorkerIsBusy() throws InterruptedException {
        I2PTunnelHTTPServer.setIOTransferThreads(1024);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(2);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            fillPool(pool, hold);
            assertEquals("both workers must be busy for this test to mean anything",
                         2, pool.getActiveCount());
            int grown = I2PTunnelHTTPServer.growIOExecutorForDemand(pool);
            assertTrue("a full pool must grow, got " + grown, grown > 2);
            assertEquals("growth doubles the pool", 4, grown);
        } finally {
            hold.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>A queued transfer is the other honest signal that the pool is short, even
     * before the extra workers report themselves as active.
     *
     * @throws InterruptedException not expected from the wait loop
     */
    @Test
    public void growsWhenWorkIsQueued() throws InterruptedException {
        I2PTunnelHTTPServer.setIOTransferThreads(1024);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(1);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            pool.execute(() -> {
                try {hold.await(5, TimeUnit.SECONDS);}
                catch (InterruptedException ie) { /* falling through */ }
            });
            pool.execute(() -> { /* queued behind the parked worker */ });
            int grown = I2PTunnelHTTPServer.growIOExecutorForDemand(pool);
            assertTrue("a queued transfer must grow the pool, got " + grown, grown > 1);
        } finally {
            hold.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>Growth is bounded by the global budget: one tunnel may not commit more
     * body-transfer workers than the router is willing to spend in total.
     *
     * @throws InterruptedException not expected from the wait loop
     */
    @Test
    public void growthIsBoundedByTheGlobalBudget() throws InterruptedException {
        I2PTunnelHTTPServer.setIOTransferThreads(6);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(4);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            fillPool(pool, hold);
            int grown = I2PTunnelHTTPServer.growIOExecutorForDemand(pool);
            assertTrue("must not exceed the budget, got " + grown, grown <= 6);
            assertTrue("must still grow toward the budget, got " + grown, grown > 4);
            assertEquals("clamped to the budget", 6, grown);
            // At the budget there is nothing left to give.
            assertEquals(6, I2PTunnelHTTPServer.growIOExecutorForDemand(pool));
        } finally {
            hold.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>A pool already at or above the budget is left alone rather than shrunk:
     * the budget caps what the pools may commit to, it is not a pin, and
     * shrinking between two transfers of one burst makes the pool pay the grow
     * path again on every submit.
     *
     * @throws InterruptedException not expected from the wait loop
     */
    @Test
    public void growNeverShrinks() throws InterruptedException {
        I2PTunnelHTTPServer.setIOTransferThreads(2);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(8);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            fillPool(pool, hold);
            assertEquals("a pool above the budget keeps its headroom",
                         8, I2PTunnelHTTPServer.growIOExecutorForDemand(pool));
        } finally {
            hold.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>The grow must happen on the submit path itself, not only in the helper:
     * a body handed to a pool whose only worker is parked must find a second
     * worker, not queue behind a transfer that will not free until a whole body
     * finishes. This is the exact shape of the stalled download — the tracker's
     * announce held the tunnel's reserved worker and the 347 MB body queued
     * behind it, moving 0 bytes in 16 seconds.
     *
     * @throws IOException not expected; the body copy runs between byte arrays
     * @throws InterruptedException not expected from the wait loop
     */
    @Test
    public void submittingABodyToAFullPoolGrowsIt() throws IOException, InterruptedException {
        I2PTunnelHTTPServer.setIOTransferThreads(1024);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(1);
        CountDownLatch hold = new CountDownLatch(1);
        try {
            pool.execute(() -> {
                try {hold.await(5, TimeUnit.SECONDS);}
                catch (InterruptedException ie) { /* falling through */ }
            });
            long deadline = System.currentTimeMillis() + 5000;
            while (pool.getActiveCount() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals("the reserved worker must be parked for this to mean anything",
                         1, pool.getActiveCount());
            InputStream in = new ByteArrayInputStream(new byte[] {1, 2, 3});
            OutputStream out = new ByteArrayOutputStream();
            I2PTunnelHTTPServer.Sender body =
                    new I2PTunnelHTTPServer.Sender(out, in, "Server to Client", null);
            assertTrue("the body must be handed off, not run inline",
                       I2PTunnelHTTPServer.handOffBody(pool, body, "Server to Client"));
            assertTrue("the submit must have grown the pool past its reservation",
                       pool.getMaximumPoolSize() > 1);
        } finally {
            hold.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>The committed total is what demand is compared against, so it must ignore
     * a shut-down pool — a stopped tunnel's workers are gone, and counting them
     * would deny the live tunnels headroom that is actually free.
     */
    @Test
    public void committedSumIgnoresShutdownPools() {
        int before = I2PTunnelHTTPServer.getIOSumPoolMaxima();
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(5);
        pool.shutdownNow();
        assertEquals("a shut-down pool is not committed capacity",
                     before, I2PTunnelHTTPServer.getIOSumPoolMaxima());
        assertTrue("the live pool count must not go negative",
                   I2PTunnelHTTPServer.getIOPoolCount() >= 0);
    }

    /**
     * <p>A null or shut-down pool is not an error — the headless unit path and a
     * tunnel stopped mid-transfer both hand one in — and it must not be grown.
     */
    @Test
    public void nullAndShutdownPoolsAreInert() {
        assertEquals(0, I2PTunnelHTTPServer.growIOExecutorForDemand(null));
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(4);
        pool.shutdownNow();
        assertEquals("a shut-down pool must not be resized",
                     0, I2PTunnelHTTPServer.growIOExecutorForDemand(pool));
    }
}
