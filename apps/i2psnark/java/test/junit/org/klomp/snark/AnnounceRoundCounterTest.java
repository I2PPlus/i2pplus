package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.I2PAppContext;

import org.junit.Test;

/**
 * <p>Concurrency pin for the announce-round counter that drives a torrent's
 * tracker backoff.
 *
 * <p>The count decides the cadence: {@code loop()} compares it against
 * {@link TrackerClient#MAX_CONSEC_FAILS} and passes the result to
 * {@link TrackerClient#nextRoundDelay}, which chooses between waking in 90
 * seconds and parking the torrent for an hour. Three threads touch it. The bump
 * happens on the shared SimpleTimer2 thread as a round is handed to the announce
 * pool; the resets happen on a {@code SnarkAnn} worker after a successful
 * announce and on a {@code SnarkDHT} worker after a DHT announce. The
 * per-round {@code _roundQueued} CAS serialises rounds, not those pool paths, so
 * a {@code volatile int} read-modify-write races the resets: a lost reset leaves
 * a torrent that started working parked for an hour, and a lost bump lets a
 * failing torrent be retried as if it were healthy.
 */
public class AnnounceRoundCounterTest {

    private static final int THREADS = 8;
    private static final int BUMPS = 2000;
    private static final long TIMEOUT_MS = 30000;

    /** <p>Runs the contention cases; each builds its own tracker client. */
    public AnnounceRoundCounterTest() {}

    /**
     * <p>Every concurrent round is counted, so the backoff budget the cadence
     * decision reads is the number of rounds actually dispatched.
     *
     * @throws Exception if a worker never finishes
     */
    @Test
    public void testEveryRoundIsCountedUnderContention() throws Exception {
        TrackerClient tc = newTrackerClient();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < THREADS; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < BUMPS; n++)
                        tc.noteRoundStarted();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }, "AnnounceRound" + i).start();
        }
        start.countDown();
        assertTrue("workers did not finish", done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        if (failure.get() != null)
            throw new AssertionError(failure.get());
        assertEquals(THREADS * BUMPS, tc.runCount());
    }

    /**
     * <p>One thread's rounds each advance the run the backoff counts.
     */
    @Test
    public void testRoundsAreCountedOnOneThread() {
        TrackerClient tc = newTrackerClient();
        for (int n = 1; n <= 25; n++) {
            tc.noteRoundStarted();
            assertEquals(n, tc.runCount());
        }
    }

    /**
     * <p>A tracker client over mocked plumbing - the counter needs no announce to
     * run, only the object that holds it.
     *
     * @return a client that has never been started
     */
    private static TrackerClient newTrackerClient() {
        I2PSnarkUtil util = mock(I2PSnarkUtil.class);
        when(util.getContext()).thenReturn(I2PAppContext.getGlobalContext());
        Snark snark = mock(Snark.class);
        when(snark.getInfoHash()).thenReturn(new byte[20]);
        when(snark.getID()).thenReturn(new byte[20]);
        return new TrackerClient(util, null, null, mock(PeerCoordinator.class), snark);
    }
}
