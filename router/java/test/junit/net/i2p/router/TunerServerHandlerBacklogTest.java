package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How a backlogged I2PTunnel server-handler queue moves the pool, and how the
 * two readings of that queue are combined.
 *
 * <p>The defect this pins: the backlog threshold was an absolute 32, which a small
 * pool cannot reach. A live router ran the per-tunnel handler cap at 9 threads with
 * {@code i2ptunnel.serverHandler.queueDepth} peaking at 18.2 - twice the pool - and
 * no branch of the policy fired: the saturation branch also demanded the active count
 * at 90% of the pool, which is sampled twice a minute and peaked at 3.5, and the
 * backlog branch demanded 32. The 60s average of the same queue was 0.8, so the
 * reclaim branch kept cutting the cap toward its floor while the global budget, which
 * reads the live depth, grew to 2,028 threads in the same cycle.
 *
 * @since 0.9.72+
 */
public class TunerServerHandlerBacklogTest {

    private static final int MIN = 2;
    private static final int MAX = 512;

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * router context is needed.
     */
    public TunerServerHandlerBacklogTest() {
    }

    /**
     * <p>A queue deeper than the pool is the clearest evidence there are more tasks
     * waiting than threads can run, whatever the sparse active-count sample says.
     */
    @Test
    public void aQueueDeeperThanThePoolGrowsThePool() {
        int grown = Tuner.computeServerHandlerThreads(9, MIN, MAX,
                                                      18.2,      // queueDepth, twice the pool
                                                      3.5,       // active, sampled low, not saturated
                                                      180,       // local connect fast
                                                      20,        // jobLag, no CPU pressure
                                                      Double.NaN);
        assertEquals(9 + 8, grown);
    }

    /**
     * <p>The same reading under the old absolute floor of 32 would have been ignored
     * outright. Pinned so the threshold cannot drift back to an absolute number a
     * small pool cannot reach.
     */
    @Test
    public void theBacklogFloorIsReachableForASmallPool() {
        assertTrue("floor " + Tuner.SERVER_HANDLER_BACKLOG_FLOOR + " must be reachable by a 9-thread pool",
                   Tuner.SERVER_HANDLER_BACKLOG_FLOOR < 9);
        assertTrue("the saturation branch and the backlog branch must agree on what a backlog is",
                   Tuner.SERVER_HANDLER_BACKLOG_FLOOR <= 8);
    }

    /**
     * <p>A backlog under the pool-relative threshold, with handlers not blocking and
     * no CPU pressure, is not evidence to grow on - and is too deep to reclaim either,
     * so the pool holds.
     */
    @Test
    public void aShallowBacklogOnALargePoolHolds() {
        assertEquals(200, Tuner.computeServerHandlerThreads(200, MIN, MAX,
                                                            50,        // under max(8, 200/2)
                                                            Double.NaN,
                                                            180,
                                                            20,
                                                            Double.NaN));
    }

    /**
     * <p>CPU pressure still vetoes the growth: a queue that backs up on a swap-bound
     * box is not fixed by more threads waiting on the same CPU.
     */
    @Test
    public void cpuPressureStillVetoesBacklogGrowth() {
        assertEquals(9, Tuner.computeServerHandlerThreads(9, MIN, MAX, 18.2, 3.5, 180, 500, Double.NaN));
    }

    /**
     * <p>The cap is sized from whichever reading is worse right now: the 60s average
     * describes a sustained load, the live depth describes a burst, and a burst is
     * what starves a connection.
     */
    @Test
    public void theWorseReadingWins() {
        assertEquals(18.2, Tuner.worstQueueDepth(0.8, 18.2), 0.001);
        assertEquals(40.0, Tuner.worstQueueDepth(40.0, 3.0), 0.001);
    }

    /**
     * <p>Either reading alone still works. The 60s window reports NaN when it holds no
     * events, and the live read returns a negative value when the pools cannot be
     * reached; neither may turn into a zero that reclaims the pool.
     */
    @Test
    public void oneMissingReadingDoesNotBecomeAZero() {
        assertEquals(18.2, Tuner.worstQueueDepth(Double.NaN, 18.2), 0.001);
        assertEquals(0.8, Tuner.worstQueueDepth(0.8, -1), 0.001);
        assertTrue(Double.isNaN(Tuner.worstQueueDepth(Double.NaN, -1)));
    }
}
