package net.i2p.i2ptunnel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import junit.framework.TestCase;

/**
 * <p>Tests for the I/O transfer pool and Sender progress tracking in
 * I2PTunnelHTTPServer.
 *
 * Headless — no RouterContext required.
 */
public class I2PTunnelHTTPServerIOTest extends TestCase {

    /**
     * <p>Test that an I/O pool factory creates a valid, non-shutdown executor.
     */
    public void testIOPoolCreation() {
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(4);
        assertNotNull("I/O pool must not be null", pool);
        assertFalse("I/O pool must not be shutdown", pool.isShutdown());
        assertTrue("I/O pool core size respects floor", pool.getCorePoolSize() >= I2PTunnelHTTPServer.ioPoolFloor());
        pool.shutdownNow();
    }

    /**
     * <p>Each tunnel gets its own I/O pool instance (isolation), not a shared singleton.
     */
    public void testIOPoolsAreIsolated() {
        ThreadPoolExecutor a = I2PTunnelHTTPServer.createIOExecutor(4);
        ThreadPoolExecutor b = I2PTunnelHTTPServer.createIOExecutor(4);
        try {
            assertNotSame("I/O pools must be per-tunnel, not a singleton", a, b);
        } finally {
            a.shutdownNow();
            b.shutdownNow();
        }
    }

    /**
     * <p>Test that Sender tracks bytes transferred correctly.
     *
     * @throws Exception not expected; the copy runs between in-memory byte arrays
     */
    public void testSenderBytesTransferred() throws Exception {
        byte[] data = "Hello, World! This is test data for the Sender.".getBytes();
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // Sender(OutputStream out, InputStream in, String name, Log log)
        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, in, "test", null);
        sender.run();

        assertEquals("Bytes transferred must match input length", data.length, sender.getBytesTransferred());
        assertTrue("Output must match input", java.util.Arrays.equals(data, out.toByteArray()));
        assertNull("No failure expected", sender.getFailure());
    }

    /**
     * <p>Test that Sender sets _lastReadNanos after a successful read.
     *
     * @throws Exception not expected; the copy runs between in-memory byte arrays
     */
    public void testSenderLastReadNanos() throws Exception {
        byte[] data = "Test data".getBytes();
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, in, "test", null);
        long beforeNanos = System.nanoTime();
        sender.run();
        long afterNanos = System.nanoTime();

        assertTrue("LastReadNanos must be set", sender.getLastReadNanos() > 0);
        assertTrue("LastReadNanos must be after start",
                   sender.getLastReadNanos() >= beforeNanos);
        assertTrue("LastReadNanos must be before or at end",
                   sender.getLastReadNanos() <= afterNanos);
    }

    /**
     * <p>Test that Sender reports failure on IOException.
     */
    public void testSenderReportsFailure() {
        InputStream failIn = new InputStream() {
            public int read() throws IOException {
                throw new IOException("Test error");
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, failIn, "test-fail", null);
        sender.run();

        assertNotNull("Failure must be reported", sender.getFailure());
        assertEquals("Test error", sender.getFailure().getMessage());
        assertEquals("No bytes transferred on error", 0, sender.getBytesTransferred());
    }

    /**
     * <p>Test that Sender handles empty stream.
     *
     * @throws Exception not expected; the copy runs between in-memory byte arrays
     */
    public void testSenderEmptyStream() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(new byte[0]);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, in, "test-empty", null);
        sender.run();

        assertEquals("No bytes transferred from empty stream", 0, sender.getBytesTransferred());
        assertNull("No failure expected", sender.getFailure());
    }

    /**
     * <p>Test that Sender handles large data correctly.
     *
     * @throws Exception not expected; the 256 KB copy stays in memory end to end
     */
    public void testSenderLargeData() throws Exception {
        byte[] data = new byte[256 * 1024]; // 256KB
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xFF);
        ByteArrayInputStream in = new ByteArrayInputStream(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, in, "test-large", null);
        sender.run();

        assertEquals("All bytes must be transferred", data.length, sender.getBytesTransferred());
        assertTrue("Output must match input", java.util.Arrays.equals(data, out.toByteArray()));
    }

    /**
     * <p>Test Sender stall detection: a Sender that never provides data should
     * be interruptible via {@link java.lang.Thread#interrupt} and eventually stop.
     *
     * @throws Exception if the test thread is interrupted while pausing before the
     *                   interrupt, or while joining the sender thread
     */
    public void testSenderInterruptible() throws Exception {
        // Use a stream that blocks forever on read()
        // Blocks until interrupted rather than for a fixed span: the interrupt
        // is what ends this read, so a timeout-free wait states the intent
        // directly and cannot leave a 60s stall behind if the interrupt is ever
        // lost.
        final java.util.concurrent.CountDownLatch neverReleased = new java.util.concurrent.CountDownLatch(1);
        InputStream blockingIn = new InputStream() {
            public int read() throws IOException {
                try {
                    neverReleased.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted");
                }
                return -1;
            }
            public int read(byte[] b, int off, int len) throws IOException {
                return read();
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, blockingIn, "test-block", null);

        Thread senderThread = new Thread(sender);
        senderThread.start();

        // Wait a bit for the Sender to start, then interrupt it
        Thread.sleep(100);
        senderThread.interrupt();
        senderThread.join(5000);

        assertFalse("Sender thread must have terminated", senderThread.isAlive());
    }

    /**
     * <p>Test that the I/O pool dynamic resizing works.
     */
    public void testIOPoolResizing() {
        // Save original value
        int origThreads = I2PTunnelHTTPServer.ioTransferThreads;
        try {
            I2PTunnelHTTPServer.setIOTransferThreads(16);
            assertEquals(16, I2PTunnelHTTPServer.getIOTransferThreads());

            I2PTunnelHTTPServer.setIOTransferThreads(64);
            assertEquals(64, I2PTunnelHTTPServer.getIOTransferThreads());

            // Clamp test — the budget clamps to the absolute floor, not the
            // per-pool floor (which is derived from the budget itself)
            I2PTunnelHTTPServer.setIOTransferThreads(1);
            assertEquals("Minimum should be the I/O pool floor",
                         I2PTunnelHTTPServer.ioPoolFloor(),
                         I2PTunnelHTTPServer.getIOTransferThreads());

            I2PTunnelHTTPServer.setIOTransferThreads(10_000);
            assertEquals("Maximum should be IO_THREADS_MAX",
                         I2PTunnelHTTPServer.IO_THREADS_MAX,
                         I2PTunnelHTTPServer.getIOTransferThreads());
        } finally {
            I2PTunnelHTTPServer.ioTransferThreads = origThreads;
        }
    }

    /**
     * <p>Test that the stall timeout is configurable and clamped.
     */
    public void testStallTimeoutConfig() {
        long origTimeout = I2PTunnelHTTPServer.ioStallTimeoutMs;
        long floor = I2PTunnelHTTPServer.STALL_WINDOW_FLOOR_MS;
        try {
            I2PTunnelHTTPServer.setIOStallTimeoutMs(90_000L);
            assertEquals(90_000L, I2PTunnelHTTPServer.getIOStallTimeoutMs());

            // Clamp test: the floor, not 5s. A window shorter than any pause in
            // a bulk transfer aborts healthy downloads rather than freeing threads.
            I2PTunnelHTTPServer.setIOStallTimeoutMs(1000L);
            assertEquals("window below the floor must be raised to it",
                         floor, I2PTunnelHTTPServer.getIOStallTimeoutMs());

            // Maximum 300000ms
            I2PTunnelHTTPServer.setIOStallTimeoutMs(600_000L);
            assertEquals("Maximum should be 300000", 300_000L, I2PTunnelHTTPServer.getIOStallTimeoutMs());
        } finally {
            I2PTunnelHTTPServer.ioStallTimeoutMs = origTimeout;
        }
    }

    /**
     * <p>Test that Sender tracks throughput logging threshold (&gt;5s logs).
     * Verify getBytesTransferred is 0 before run.
     *
     * @throws Exception not expected; the sender is only built and queried here
     */
    public void testSenderInitialStats() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream("data".getBytes());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        I2PTunnelHTTPServer.Sender sender = new I2PTunnelHTTPServer.Sender(out, in, "init", null);

        assertEquals("Bytes before run", 0, sender.getBytesTransferred());
        assertEquals("LastReadNanos before run", 0, sender.getLastReadNanos());
        assertNull("No failure before run", sender.getFailure());
    }

    /**
     * <p>The I/O pool queue must be bounded so a saturated pool cannot park an
     * unbounded number of sockets with their streams open.
     */
    public void testIOQueueBounded() {
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(4);
        try {
            int cap = I2PTunnelHTTPServer.ioQueueCap(
                    Math.max(I2PTunnelHTTPServer.ioPoolFloor(), 4));
            assertTrue("queue capacity floor", cap >= 32);
            assertEquals("executor queue must match ioQueueCap",
                         cap, pool.getQueue().remainingCapacity());
            assertTrue("queue must be bounded",
                       pool.getQueue().remainingCapacity() < Integer.MAX_VALUE);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * <p>IoQueueCap must grow with the worker count while keeping a hard floor.
     */
    public void testIOQueueCapFormula() {
        assertEquals(32, I2PTunnelHTTPServer.ioQueueCap(1));
        assertEquals(32, I2PTunnelHTTPServer.ioQueueCap(4));
        assertEquals(32, I2PTunnelHTTPServer.ioQueueCap(8));
        assertEquals(40, I2PTunnelHTTPServer.ioQueueCap(10));
        assertEquals(64, I2PTunnelHTTPServer.ioQueueCap(16));
    }

    /**
     * <p>When every worker and queue slot is occupied, handOffBody must NOT run the
     * body on the calling handler thread. Doing so pins that thread for the
     * whole transfer, which is what drives the runner pool to zero free threads
     * and stalls every other request to the service. The body is aborted
     * instead, so the client fails fast and can retry.
     *
     * @throws Exception not expected; handOffBody records saturation on the Sender
     *                   rather than throwing, and the pool tasks swallow interrupts
     */
    public void testHandOffAbortsRatherThanPinningHandlerThread() throws Exception {
        final CountDownLatch blocker = new CountDownLatch(1);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(
                I2PTunnelHTTPServer.ioPoolFloor());
        try {
            int cap = I2PTunnelHTTPServer.ioQueueCap(I2PTunnelHTTPServer.ioPoolFloor());
            int accepted = fillUntilAbort(pool, blocker);
            assertTrue("the pool must fill its whole queue before it aborts, accepted "
                       + accepted, accepted > cap);
            assertEquals("queue must be full", cap, pool.getQueue().size());

            // Next submission is rejected. It must abort, transferring nothing.
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            I2PTunnelHTTPServer.Sender aborted = new I2PTunnelHTTPServer.Sender(
                    out, new ByteArrayInputStream("inline".getBytes()), "saturated", null);
            final boolean[] completed = {false};
            assertFalse("saturated handoff must not report async submission",
                        I2PTunnelHTTPServer.handOffBody(pool, aborted, "saturated",
                                                        () -> completed[0] = true));
            assertEquals("aborted body must transfer nothing", 0L, aborted.getBytesTransferred());
            assertEquals(0, out.size());
            assertTrue("abort must record a failure", aborted.getFailure() != null);
            assertTrue("abort must record the saturation cause",
                       aborted.getFailure().getMessage().contains("saturated"));
            assertTrue("completion must still run so the connection is torn down",
                       completed[0]);
        } finally {
            blocker.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>The abort must be prompt: it must not have consumed the body, so the
     * caller's handler thread is free the instant handOffBody returns.
     *
     * @throws Exception not expected; handOffBody records any failure on the Sender
     *                   rather than throwing
     */
    public void testHandOffAbortDoesNotRunTheBody() throws Exception {
        final CountDownLatch blocker = new CountDownLatch(1);
        ThreadPoolExecutor pool = I2PTunnelHTTPServer.createIOExecutor(
                I2PTunnelHTTPServer.ioPoolFloor());
        try {
            fillUntilAbort(pool, blocker);
            // A Sender whose run() would block forever if it were invoked.
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            final CountDownLatch ran = new CountDownLatch(1);
            I2PTunnelHTTPServer.Sender never = new I2PTunnelHTTPServer.Sender(
                    out, new ByteArrayInputStream(new byte[0]), "never", null) {
                        @Override
                        public void run() {
                            ran.countDown();
                            try {
                                blocker.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    };
            assertFalse("a saturated handoff must report an abort",
                        I2PTunnelHTTPServer.handOffBody(pool, never, "never"));
            assertFalse("body must not have been run on this thread",
                        ran.await(250, TimeUnit.MILLISECONDS));
        } finally {
            blocker.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * <p>Fill the pool with bodies that never finish, until handOffBody stops
     * accepting them, and report how many it took.
     *
     * <p>The count is found, not computed from the pool's creation size. A
     * handOffBody grows the pool on the way in
     * ({@link I2PTunnelHTTPServer#growIOExecutorForDemand}), so a pool created at
     * the one-worker reservation is not full at core plus queue - it is full when
     * the growth stops, at the global ioTransferThreads budget plus the queue it
     * was created with. Filling to the creation-time numbers left the last
     * submission accepted, so these cases never reached the abort path at all.
     *
     * @param pool pool to fill with blocking bodies, not shut down
     * @param blocker latch the bodies wait on, counted down by the caller
     * @return bodies accepted before the first abort, never 0
     * @throws IOException from the handoff API, not expected here
     */
    private static int fillUntilAbort(ThreadPoolExecutor pool, CountDownLatch blocker)
            throws IOException {
        // One more body than the largest pool the growth path can reach plus the
        // queue it was created with, so a pool that never rejects anything fails
        // here instead of looping.
        int limit = I2PTunnelHTTPServer.ioTransferThreads +
                    I2PTunnelHTTPServer.ioQueueCap(I2PTunnelHTTPServer.ioPoolFloor()) + 1;
        int accepted = 0;
        while (accepted < limit) {
            I2PTunnelHTTPServer.Sender block =
                    new I2PTunnelHTTPServer.Sender(
                            new ByteArrayOutputStream(),
                            new ByteArrayInputStream(new byte[0]), "block", null) {
                        @Override
                        public void run() {
                            try {
                                blocker.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    };
            if (!I2PTunnelHTTPServer.handOffBody(pool, block, "block")) {
                assertTrue("the pool must take the reservation and the queue before "
                           + "it aborts", accepted > 0);
                return accepted;
            }
            accepted++;
        }
        fail("pool never saturated after " + accepted + " bodies");
        return accepted;
    }


    /**
     * <p>Body watchdog stall decision: pure boundary, disabled, and not-started
     * cases for isBodyWatchdogStalled().
     */
    public void testIsBodyWatchdogStalled() {
        final long now = 1_000_000_000_000L;
        final long stallNs = 60_000L * 1_000_000L;

        assertFalse("task never started must not stall",
                    I2PTunnelHTTPServer.isBodyWatchdogStalled(0, now, stallNs));
        assertFalse("negative stamp must not stall",
                    I2PTunnelHTTPServer.isBodyWatchdogStalled(-1, now, stallNs));
        assertFalse("disabled window must not stall",
                    I2PTunnelHTTPServer.isBodyWatchdogStalled(now - stallNs, now, 0));
        assertFalse("read inside window must not stall",
                    I2PTunnelHTTPServer.isBodyWatchdogStalled(now - stallNs + 1, now, stallNs));
        assertTrue("read exactly at window must stall",
                   I2PTunnelHTTPServer.isBodyWatchdogStalled(now - stallNs, now, stallNs));
        assertTrue("read past window must stall",
                   I2PTunnelHTTPServer.isBodyWatchdogStalled(now - 2 * stallNs, now, stallNs));
    }
}
