package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * <p>Pins the three accept-path targets the Tuner drives now that the knobs are
 * reachable from the tuning page: the SYN accept queue, its worker pool, and the
 * per-destination inbound SYN rate cap.
 * <p>None of them had a Tuner parameter before, so the queue cap and the worker
 * pool were governed only by {@code router.config}, and the per-destination guard
 * had no writer at all and had never shed a SYN - while the shared queue refused
 * 203,050 handshakes in 12.7 hours and the expire rate reached 29%. The
 * boundaries below are what keep the auto-tuner from enlarging a queue that is
 * already draining, or capping a destination that has not flooded anyone.
 */
public class TunerSynAcceptTargetsTest {

    /** <p>The shipped accept-queue cap. */
    private static final int QUEUE_DEFAULT = 4096;

    /** <p>The band the queue parameter offers. */
    private static final int QUEUE_MIN = 256;

    /** <p>The accept deque's own capacity, the band's ceiling. */
    private static final int QUEUE_MAX = 16384;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public TunerSynAcceptTargetsTest() {}

    /**
     * <p>No queue observation and no expiry sample is not evidence of an empty
     * queue: the cap stays where it is rather than drifting to the floor on a
     * router that has not been offered handshakes this cycle.
     */
    @Test
    public void theQueueStaysPutWithoutEvidence() {
        assertEquals(QUEUE_DEFAULT, Tuner.synQueueSizeTarget(QUEUE_DEFAULT, QUEUE_MIN, QUEUE_MAX,
                                                             Double.NaN, Double.NaN, Double.NaN));
    }

    /**
     * <p>A queue running three quarters full is the queue refusing handshakes, and
     * it doubles toward the ceiling.
     */
    @Test
    public void aNearFullQueueDoubles() {
        assertEquals(8192, Tuner.synQueueSizeTarget(QUEUE_DEFAULT, QUEUE_MIN, QUEUE_MAX,
                                                    3072d, 0d, 10d));
    }

    /**
     * <p>Expiring SYNs are the event, not a forecast: an expire rate at or over
     * the threshold grows the queue even when its depth looks shallow, which is
     * the case the depth rule alone missed when one destination's queue climbed
     * from 47 to 1,039 and 887 handshakes were reset.
     */
    @Test
    public void expiringSynsGrowTheQueue() {
        assertEquals(8192, Tuner.synQueueSizeTarget(QUEUE_DEFAULT, QUEUE_MIN, QUEUE_MAX,
                                                    120d, 29d, 4_000d));
    }

    /**
     * <p>Growth stops at the ceiling: past the deque's capacity a bigger number is
     * the same queue with a cap it can never reach.
     */
    @Test
    public void theQueueStopsAtTheCeiling() {
        assertEquals(QUEUE_MAX, Tuner.synQueueSizeTarget(QUEUE_MAX, QUEUE_MIN, QUEUE_MAX,
                                                         QUEUE_MAX * 0.9d, 40d, 5_000d));
    }

    /**
     * <p>A drained queue eases back by halving, and stops at the shipped default -
     * never below it, so a router that has stopped flooding is not left with a
     * queue smaller than the one it shipped with.
     */
    @Test
    public void aDrainedQueueEasesBackToTheDefault() {
        assertEquals(8192, Tuner.synQueueSizeTarget(QUEUE_MAX, QUEUE_MIN, QUEUE_MAX,
                                                    100d, 0d, 10d));
        assertEquals(QUEUE_DEFAULT, Tuner.synQueueSizeTarget(8192, QUEUE_MIN, QUEUE_MAX,
                                                             100d, 0d, 10d));
        assertEquals(QUEUE_DEFAULT, Tuner.synQueueSizeTarget(QUEUE_DEFAULT, QUEUE_MIN, QUEUE_MAX,
                                                             10d, 0d, 5d));
    }

    /**
     * <p>A second of queue residence is the accept path holding the handshake, not
     * the network: one worker more.
     */
    @Test
    public void slowResidenceAddsAWorker() {
        assertEquals(5, Tuner.acceptWorkersTarget(4, 2, 16, 1_500d, 0d));
    }

    /**
     * <p>A deep queue with a quarter-second residence is one worker behind, even
     * though no single SYN has waited a second yet.
     */
    @Test
    public void aDeepQueueWithSomeResidenceAddsAWorker() {
        assertEquals(5, Tuner.acceptWorkersTarget(4, 2, 16, 300d, 20d));
    }

    /**
     * <p>A shallow queue with a moderate residence is being drained as it fills;
     * a thread more changes nothing, so the pool holds.
     */
    @Test
    public void aShallowQueueWithModerateResidenceHolds() {
        assertEquals(4, Tuner.acceptWorkersTarget(4, 2, 16, 300d, 2d));
    }

    /**
     * <p>An empty queue picked up at once is a worker with nothing to do, so the pool
     * gives one back - and stops at the shipped default, not at the band's floor. A
     * pool below the default was put there by hand and is left alone, never raised.
     */
    @Test
    public void anIdleQueueGivesAWorkerBack() {
        assertEquals(4, Tuner.acceptWorkersTarget(5, 2, 16, 10d, 0d));
        assertEquals(4, Tuner.acceptWorkersTarget(4, 2, 16, 10d, 0d));
        assertEquals(2, Tuner.acceptWorkersTarget(2, 2, 16, 10d, 0d));
        assertEquals(16, Tuner.acceptWorkersTarget(16, 2, 16, 5_000d, 400d));
    }

    /**
     * <p>No residence sample means no accept traffic at all, which is not evidence
     * that the pool is idle: it stays put.
     */
    @Test
    public void noResidenceSampleChangesNothing() {
        assertEquals(4, Tuner.acceptWorkersTarget(4, 2, 16, Double.NaN, 900d));
    }

    /**
     * <p>The per-destination guard stays off while the shared queue is absorbing
     * everything offered: a cap that sheds nothing but adds resets of its own is
     * worse than no cap.
     */
    @Test
    public void theGuardStaysOffWhileTheQueueIsShallow() {
        assertEquals(0, Tuner.inboundSynRateTarget(0, 0, 2000, 50, 17.6d, 20d, 0d, 0d, 10));
    }

    /**
     * <p>Once the queue is filling, the cap is headroom over the SYNs arriving in one
     * enforcement window, not over one second of them - a flood is one peer, and a
     * busy legitimate destination must not be capped by its own traffic. 20 handshakes
     * a second at a 10s window needs 800; a cap of 80 resets three quarters of it.
     */
    @Test
    public void aFillingQueueTurnsTheGuardOnWithHeadroom() {
        assertEquals(800, Tuner.inboundSynRateTarget(0, 0, 2000, 50, 20d, 200d, 0d, 0d, 10));
    }

    /**
     * <p>The window belongs to the enforcement, not to the Tuner: the same arrival
     * rate needs six times the cap at a 60s window, because that is the window the
     * count is taken over. Nothing arrives, or no usable window, and no cap is needed.
     */
    @Test
    public void theCapTracksTheEnforcementWindow() {
        assertEquals(800, Tuner.neededSynRateCap(20d, 50, 10));
        assertEquals(4800, Tuner.neededSynRateCap(20d, 50, 60));
        assertEquals(0, Tuner.neededSynRateCap(0d, 50, 10));
        assertEquals(0, Tuner.neededSynRateCap(20d, 50, 0));
    }

    /**
     * <p>The refused handshakes count toward the need. A cap sized from accepts alone
     * is sized from the traffic it already destroyed, which is how one destination
     * came to be capped at 50 per 10s while 120 a second were arriving.
     */
    @Test
    public void refusedSynsCountTowardTheNeed() {
        assertEquals(200, Tuner.inboundSynRateTarget(0, 0, 2000, 50, 1d, 200d, 4d, 0d, 10));
    }

    /**
     * <p>No handshake-rate sample still means the guard is worth turning on when
     * the queue is filling, at the smallest cap that will not punish a normal
     * burst.
     */
    @Test
    public void aFillingQueueWithoutARateSamplePicksTheFloorCap() {
        assertEquals(50, Tuner.inboundSynRateTarget(0, 0, 2000, 50, Double.NaN,
                                                    200d, 0d, 0d, 10));
    }

    /**
     * <p>The cap never runs past the band: a destination taking 900 handshakes a
     * second gets the ceiling, not a number that sheds nothing.
     */
    @Test
    public void theCapStopsAtTheCeiling() {
        assertEquals(2000, Tuner.inboundSynRateTarget(0, 0, 2000, 50, 900d, 4_000d, 0d, 0d, 10));
    }

    /**
     * <p>An empty queue and neither guard having shed anything is a cycle that did
     * not need the cap, so it eases back one step per cycle toward what the arrivals
     * need - and on to off when nothing is arriving at all, which is the shipped
     * default.
     */
    @Test
    public void aQuietQueueEasesTheGuardBackOff() {
        assertEquals(450, Tuner.inboundSynRateTarget(500, 0, 2000, 50, 0.2d, 0d, 0d, 0d, 10));
        assertEquals(0, Tuner.inboundSynRateTarget(50, 0, 2000, 50, 0d, 0d, 0d, 0d, 10));
    }

    /**
     * <p>A cap that is shedding while below what the arrivals need is too tight, not
     * earning its keep, and it is raised to the need in one cycle. Measured live: 50
     * per 10s at one hosted destination shed about 1,000 handshakes in a window with
     * the accept queue sitting empty. The easing rule used to require the shed count
     * to be zero, so the cap's own resets were what kept it from ever moving again.
     */
    @Test
    public void aSheddingCapUnderItsNeedIsRaised() {
        assertEquals(2000, Tuner.inboundSynRateTarget(50, 0, 2000, 50, 20d, 0d, 100d, 0d, 10));
    }

    /**
     * <p>A cap that is shedding and already above what the arrivals need is doing its
     * job, and an empty queue alone does not wind it down.
     */
    @Test
    public void aSheddingCapOverItsNeedIsLeftAlone() {
        assertEquals(2000, Tuner.inboundSynRateTarget(2000, 0, 2000, 50, 1d, 0d, 1d, 0d, 10));
    }

    /**
     * <p>No queue observation at all leaves the cap alone: "no data" is not "no
     * traffic", and the guard must not be switched off on a gap in the stats.
     */
    @Test
    public void noQueueSampleChangesNothing() {
        assertEquals(500, Tuner.inboundSynRateTarget(500, 0, 2000, 50, 17.6d,
                                                     Double.NaN, 0d, 0d, 10));
    }
}
