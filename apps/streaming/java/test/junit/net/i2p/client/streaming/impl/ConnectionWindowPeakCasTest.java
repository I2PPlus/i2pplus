package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;

import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests that the congestion-window high-water mark survives two writers.
 *
 * <p>The peak is the reference the pin ceiling is taken from, and it is raised from
 * two threads: every ACK cadence sample through
 * {@link Connection#noteWindowHighWater}, and the floor-check timer. It was a plain
 * volatile read-modify-write, so the two could each read the same old peak and the
 * later write would drop the earlier raise — under-reading the peak, which is the
 * exact error the per-ACK sampling was added to avoid. The raise is now a CAS loop,
 * and since the mark only ever grows the loser's value is always covered by the
 * winner's, so no raise can be lost.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowPeakCasTest {

    /** <p>Threads all raising the same connection's peak at once. */
    private static final int THREADS = 16;

    /** <p>Rounds each thread runs, to give the CAS loop real contention. */
    private static final int ROUNDS = 50_000;

    private Connection con;

    /** <p>Holds the connection these runs raise the peak of.</p> */
    public ConnectionWindowPeakCasTest() {}

    /**
     * <p>Builds a connection with no session traffic behind it — every collaborator
     * is a mock, since raising a high-water mark touches none of them.
     */
    @Before
    public void setUp() {
        con = new Connection(I2PAppContext.getGlobalContext(),
                             mock(ConnectionManager.class), mock(I2PSession.class),
                             mock(SchedulerChooser.class), mock(net.i2p.util.SimpleTimer2.class),
                             mock(PacketQueue.class), mock(ConnectionPacketHandler.class),
                             mock(ConnectionOptions.class), false);
    }

    /** <p>Before the first sample there is no peak, and 0 is the honest answer. */
    @Test
    public void testStartsUnsampled() {
        assertEquals(0, con.getWindowPeakMsgs());
    }

    /** <p>The mark only grows: a smaller window never pulls an earlier peak down. */
    @Test
    public void testSmallerSampleNeverLowersThePeak() {
        con.noteWindowHighWater(64);
        con.noteWindowHighWater(16);
        assertEquals(64, con.getWindowPeakMsgs());
    }

    /**
     * <p>Sixteen threads raising the peak from both directions at once. Every value
     * each thread raised is below the largest one, so a lost raise shows up as a
     * final peak under the maximum, or as a peak that briefly fell below a value
     * already committed - which is what the volatile read-modify-write produced.
     * <p>The race window itself is nanoseconds, so this is a regression net rather
     * than a proof: it failed the old code in about a run of five. The two cases
     * above pin the growth contract that the CAS loop has to preserve.
     *
     * @throws InterruptedException if a worker thread is interrupted while it is
     *                              being joined
     */
    @Test
    public void testConcurrentRaisesAreNeverLost() throws Exception {
        final CyclicBarrier barrier = new CyclicBarrier(THREADS);
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[THREADS];
        for (int t = 0; t < THREADS; t++) {
            // Half the threads raise high, half raise low, so every interleaving
            // order has to end at the high value.
            final int window = (t % 2 == 0) ? 1024 - t : 8 + t;
            workers[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        barrier.await();
                    } catch (Exception e) {
                        failures.incrementAndGet();
                        return;
                    }
                    for (int i = 0; i < ROUNDS; i++) {
                        con.noteWindowHighWater(window);
                        if (con.getWindowPeakMsgs() < window) {
                            failures.incrementAndGet();
                        }
                    }
                }
            });
            workers[t].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        assertEquals(0, failures.get());
        assertEquals(1024, con.getWindowPeakMsgs());
    }
}
