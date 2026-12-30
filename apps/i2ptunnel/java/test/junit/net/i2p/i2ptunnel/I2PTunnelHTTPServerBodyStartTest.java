package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Server-side I/O transfer pool sizing and async body-handoff behaviour for
 * {@link I2PTunnelHTTPServer}.
 *
 * <p>Regression guards for the body-stall bug: CompressedRequestor used to block
 * a runner/executor thread on {@code runOnIO} for the entire Server→Client
 * transfer while each tunnel's I/O pool was floored at 2 threads. Concurrent
 * eepsite downloads then queued behind each other, so response headers reached
 * the browser while the body never started within the client's 20s body-stall
 * window — downloads died with 0 body bytes.
 */
public class I2PTunnelHTTPServerBodyStartTest {

    private int _origBudget;
    private ThreadPoolExecutor _pool;

    @Before
    public void setUp() {
        _origBudget = I2PTunnelHTTPServer.ioTransferThreads;
        _pool = null;
    }

    @After
    public void tearDown() {
        I2PTunnelHTTPServer.ioTransferThreads = _origBudget;
        if (_pool != null) {
            _pool.shutdownNow();
        }
    }

    /**
     * <p>The per-tunnel reservation is one worker, and a pool is never built below
     * it. Concurrency does not come from the reservation — it is taken on demand
     * at submit by {@link I2PTunnelHTTPServer#growIOExecutorForDemand}, pinned
     * down in {@link IOPoolElasticTest}. The old contract here demanded a floor
     * of 8, but the floor was a share of the global budget, and the budget was
     * tuned from a ratio of that share to itself, so the pair parked at 2 and
     * one bulk download filled a tunnel's whole pool.
     */
    @Test
    public void testIOPoolFloorReservesOneWorker() {
        assertEquals("reservation must be one worker per tunnel",
                     1, I2PTunnelHTTPServer.ioPoolFloor());
        _pool = I2PTunnelHTTPServer.createIOExecutor(1);
        assertTrue("pool must respect the reservation",
                   _pool.getCorePoolSize() >= I2PTunnelHTTPServer.ioPoolFloor());
        assertTrue("core == max for fixed pool",
                   _pool.getCorePoolSize() == _pool.getMaximumPoolSize());
    }

    /** <p>Global budget clamp must not collapse to a 2-thread regime. */
    @Test
    public void testSetIOTransferThreadsClamp() {
        I2PTunnelHTTPServer.setIOTransferThreads(1);
        assertTrue("minimum budget too low: " + I2PTunnelHTTPServer.getIOTransferThreads(),
                   I2PTunnelHTTPServer.getIOTransferThreads() >= I2PTunnelHTTPServer.ioPoolFloor());
        I2PTunnelHTTPServer.setIOTransferThreads(10_000);
        assertTrue("maximum budget wrong: " + I2PTunnelHTTPServer.getIOTransferThreads(),
                   I2PTunnelHTTPServer.getIOTransferThreads() <= I2PTunnelHTTPServer.IO_THREADS_MAX);
    }

    /**
     * <p>Allocation with many tunnels must still honour the floor so a busy
     * router cannot starve an eepsite down to 2 body threads.
     */
    @Test
    public void testAllocateRespectsIOPoolFloor() {
        int floor = I2PTunnelHTTPServer.ioPoolFloor();
        int n = 10;
        int budget = n * floor;
        int[] desired = new int[n];
        Arrays.fill(desired, budget);
        int[] alloc = TunnelControllerGroup.allocateServerThreads(budget, desired, floor);
        assertEquals(n, alloc.length);
        for (int x : alloc) {
            assertTrue("allocation below floor: " + x, x >= floor);
        }
    }

    /**
     * <p>Body phase must start the Sender on a worker and release the submitting
     * thread without waiting for the transfer to finish.
     *
     * @throws Exception if the test thread is interrupted while awaiting the caller-released or
     *                   body-started latches, or during the sleep that waits for the copy
     */
    @Test
    public void testHandOffReleasesCallerBeforeTransferCompletes() throws Exception {
        final CountDownLatch blockBody = new CountDownLatch(1);
        final CountDownLatch bodyStarted = new CountDownLatch(1);
        final CountDownLatch callerReleased = new CountDownLatch(1);
        final AtomicInteger bytes = new AtomicInteger();

        InputStream in = new InputStream() {
            private boolean _done;
            @Override
            public int read() throws IOException {
                try {
                    if (!_done) {
                        _done = true;
                        bodyStarted.countDown();
                        if (!blockBody.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("body never released");
                        }
                        return 0x42;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ie);
                }
                return -1;
            }
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int v = read();
                if (v < 0) {return -1;}
                b[off] = (byte) v;
                bytes.incrementAndGet();
                return 1;
            }
        };
        OutputStream out = new ByteArrayOutputStream();

        _pool = I2PTunnelHTTPServer.createIOExecutor(I2PTunnelHTTPServer.ioPoolFloor());
        final I2PTunnelHTTPServer.Sender sender =
                new I2PTunnelHTTPServer.Sender(out, in, "test Server -> Client", null);

        Thread caller = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    I2PTunnelHTTPServer.handOffBody(_pool, sender, "test");
                } catch (IOException ioe) {
                    // caller falls through; failure recorded on latch path
                }
                callerReleased.countDown();
            }
        }, "body-caller");
        caller.start();

        assertTrue("caller should release before body finishes",
                   callerReleased.await(2, TimeUnit.SECONDS));
        assertTrue("sender should have started", bodyStarted.await(2, TimeUnit.SECONDS));

        blockBody.countDown();
        caller.join(5000);
        // Wait for pool worker to finish the copy.
        long deadline = System.currentTimeMillis() + 5000;
        while (bytes.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("body should deliver bytes after release", 1, bytes.get());
    }

    /**
     * <p>When the I/O pool is saturated, handOffBody must abort the body rather
     * than run it on the calling handler thread. Running it inline pins that
     * thread for the whole transfer, which is what drives the runner pool to
     * zero free threads and stalls every other request to the service.
     *
     * <p>This previously asserted the opposite contract (an inline fallback that
     * still transferred bytes). The production behaviour was changed
     * deliberately to abort so the client fails fast and retries; this test was
     * left behind and had been failing on the stale expectation.
     *
     * <p>Saturation is established with a latch rather than a sleep, so
     * rejection is deterministic and the test costs no wall-clock time.
     *
     * <p>The budget is pinned to this pool's own maximum as well. A submit first asks
     * the server to grow the pool for the demand through {@link
     * I2PTunnelHTTPServer#growIOExecutorForDemand}, and the pool is only refused once it
     * has reached the global budget - left at its default of 32 or more, a one-worker
     * pool is simply grown to two and the body goes async. A saturated pool that cannot
     * grow is the whole precondition, so the test says so.
     *
     * @throws Exception if the test thread is interrupted while awaiting workerBusy, the latch
     *                   that waits for the pool's single worker to start
     */
    @Test
    public void testHandOffAbortsBodyWhenPoolRejects() throws Exception {
        I2PTunnelHTTPServer.ioTransferThreads = 1;
        final CountDownLatch holdWorker = new CountDownLatch(1);
        final CountDownLatch workerBusy = new CountDownLatch(1);
        ThreadPoolExecutor full = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(1));
        try {
            full.execute(new Runnable() {
                @Override
                public void run() {
                    workerBusy.countDown();
                    try { holdWorker.await(); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            });
            assertTrue("worker never started", workerBusy.await(5, TimeUnit.SECONDS));
            full.execute(new Runnable() {
                @Override
                public void run() { /* occupies the single queue slot */ }
            });
            assertEquals("queue must be full", 1, full.getQueue().size());

            final InputStream in = new InputStream() {
                private int _n;
                @Override
                public int read() {
                    return _n++ < 1 ? 0x41 : -1;
                }
            };
            OutputStream out = new ByteArrayOutputStream();
            final I2PTunnelHTTPServer.Sender sender =
                    new I2PTunnelHTTPServer.Sender(out, in, "saturated", null);
            boolean async = I2PTunnelHTTPServer.handOffBody(full, sender, "saturated");
            assertFalse("a rejected body must not be submitted asynchronously", async);
            assertEquals("a rejected body must not transfer any bytes",
                         0, ((ByteArrayOutputStream) out).size());
            assertNotNull("a rejected body must report a failure to the caller",
                          sender.getFailure());
        } finally {
            holdWorker.countDown();
            full.shutdownNow();
        }
    }

    /**
     * <p>Sender flushes every chunk so partial bodies reach the browser promptly.
     *
     * @throws Exception not expected; the streams here never fail, and the transfer run records
     *                   an error on itself instead of throwing
     */
    @Test
    public void testSenderFlushesEachChunk() throws Exception {
        final AtomicInteger flushes = new AtomicInteger();
        OutputStream out = new OutputStream() {
            @Override
            public void write(int b) { /* discard */ }
            @Override
            public void write(byte[] b, int off, int len) { /* discard */ }
            @Override
            public void flush() { flushes.incrementAndGet(); }
        };
        InputStream in = new InputStream() {
            private int _n;
            @Override
            public int read() {
                if (_n < 3) {_n++; return 0x20;}
                return -1;
            }
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int v = read();
                if (v < 0) {return -1;}
                b[off] = (byte) v;
                return 1;
            }
        };
        I2PTunnelHTTPServer.Sender s =
                new I2PTunnelHTTPServer.Sender(out, in, "flush-test", null);
        s.run();
        assertTrue("expected flushes, got " + flushes.get(), flushes.get() >= 3);
        assertEquals(3, s.getBytesTransferred());
        assertNull(s.getFailure());
    }

    /** <p>Stall timeout getter/setter stays in a sane range for live tuning. */
    @Test
    public void testStallTimeoutClamp() {
        long orig = I2PTunnelHTTPServer.getIOStallTimeoutMs();
        try {
            I2PTunnelHTTPServer.setIOStallTimeoutMs(1);
            assertTrue(I2PTunnelHTTPServer.getIOStallTimeoutMs() >= 5000);
            I2PTunnelHTTPServer.setIOStallTimeoutMs(1_000_000);
            assertTrue(I2PTunnelHTTPServer.getIOStallTimeoutMs() <= 300_000);
        } finally {
            I2PTunnelHTTPServer.setIOStallTimeoutMs(orig);
        }
    }

    /** <p>Global stall counter is monotonically increasing (Tuner signal). */
    @Test
    public void testStallCounterMonotonic() {
        long a = I2PTunnelHTTPServer.getStallEventCount();
        assertTrue(a >= 0);
        assertTrue(I2PTunnelHTTPServer.getStallEventCount() >= a);
    }

    /** <p>Unused keeps AtomicLong import honest if asserts grow. */
    @Test
    public void testActiveCountNonNegative() {
        assertTrue(I2PTunnelHTTPServer.getIOTransferActiveCount() >= 0);
        AtomicLong ignored = new AtomicLong();
        assertEquals(0, ignored.get());
    }
}
