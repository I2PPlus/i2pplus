package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The late-answer share the build reply budget is gated on has to count every answer
 * that arrived after its deadline, and one race splits those answers across two counters.
 * When the expiry sweep claims a build before its reply lands, the reply is recorded as a
 * late answer and the build as an expiry; when the reply wins, the build is a success and
 * only the hop's strike is cleared ({@code tunnel.buildLateStrikeCleared}). Both are the
 * same event - a budget the network exceeded - so counting only the sweep's half reports a
 * tail far thinner than the one being measured.
 *
 * <p>Measured live on 2026-12-20 over 13h40m on a floodfill: 1,097 late client and 315
 * late exploratory answers, 5,034 late answers that were adopted anyway, 70,934 client and
 * 8,323 exploratory expirations. The sweep-only share read 1.55%, under the 5% gate, and
 * the budget sat at its hard 5,000ms floor for the whole window while the late answers it
 * was gating on averaged 27,823ms.
 *
 * @since 0.9.72+
 */
public class TunerLateAnswerAccountingTest {

    /**
     * <p>Builds nothing - the accounting under test is a static of {@link Tuner} and the
     * counters it reads are passed in as arguments.
     */
    public TunerLateAnswerAccountingTest() {
    }

    /** <p>Live window: client replies that arrived after their build had expired. */
    private static final long LIVE_LATE_CLIENT = 1097;

    /** <p>Live window: exploratory replies that arrived after their build had expired. */
    private static final long LIVE_LATE_EXPLORATORY = 315;

    /** <p>Live window: late replies that beat the expiry sweep and were adopted. */
    private static final long LIVE_LATE_ADOPTED = 5034;

    /** <p>Live window: client builds the sweep claimed before any reply. */
    private static final long LIVE_EXPIRED_CLIENT = 70934;

    /** <p>Live window: exploratory builds the sweep claimed before any reply. */
    private static final long LIVE_EXPIRED_EXPLORATORY = 8323;

    /**
     * <p>The live population, counted whole, is 7.65% - over the 5% gate - so the
     * timeout-rate ramps and the floor's late-answer term are both allowed to act.
     */
    @Test
    public void theWholePopulationClearsTheGate() {
        double share = Tuner.lateAnswerShare(LIVE_LATE_CLIENT, LIVE_LATE_EXPLORATORY,
                                             LIVE_LATE_ADOPTED, LIVE_EXPIRED_CLIENT,
                                             LIVE_EXPIRED_EXPLORATORY);
        assertEquals(0.0765d, share, 0.0001d);
        assertTrue("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>The same router under the old accounting - one direction, one half of the race -
     * reads 1.55% and every raise is gated off. That is the regression this pins: the
     * budget was pinned at its floor by a share that had left out 5,034 of its own
     * answers.
     */
    @Test
    public void theSweepOnlyAccountingSuppressesTheSameRouter() {
        double share = Tuner.lateAnswerShare(LIVE_LATE_CLIENT, LIVE_EXPIRED_CLIENT);
        assertEquals(0.0155d, share, 0.0001d);
        assertFalse("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>An adopted answer is both an answer the network gave and a budget the network
     * exceeded, so it belongs on both sides: on its own it is a share of 1.0, not of 0.
     */
    @Test
    public void anAdoptedAnswerCountsOnBothSides() {
        double share = Tuner.lateAnswerShare(0, 0, 100, 0, 0);
        assertEquals(1.0d, share, 0.0001d);
        assertTrue("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>Adding adopted answers to a population that already clears the gate cannot push
     * the share past 1.0, and adding them to a thin tail moves it up rather than down -
     * the correction never makes the measured tail look worse than it is.
     */
    @Test
    public void adoptedAnswersNeverUnderstateTheTail() {
        double without = Tuner.lateAnswerShare(10, 0, 0, 1000, 0);
        double with = Tuner.lateAnswerShare(10, 0, 500, 1000, 0);
        assertTrue("without " + without + " with " + with, with > without);
        assertTrue("with " + with, with <= 1.0d);
    }

    /**
     * <p>A tail seen in only one direction is still counted, not dropped with the empty
     * counters beside it: the exploratory population on its own reads 3.78%, and adding
     * the client population moves the total to 1.78%, so both directions are in the sum.
     */
    @Test
    public void aTailSeenInOnlyOneDirectionIsStillCounted() {
        double exploratoryOnly = Tuner.lateAnswerShare(0, LIVE_LATE_EXPLORATORY, 0, 0,
                                                       LIVE_EXPIRED_EXPLORATORY);
        assertEquals(0.0378d, exploratoryOnly, 0.0001d);
        double bothDirections = Tuner.lateAnswerShare(LIVE_LATE_CLIENT, LIVE_LATE_EXPLORATORY, 0,
                                                     LIVE_EXPIRED_CLIENT, LIVE_EXPIRED_EXPLORATORY);
        assertEquals(0.0178d, bothDirections, 0.0001d);
        double clientOnly = Tuner.lateAnswerShare(LIVE_LATE_CLIENT, 0, 0, LIVE_EXPIRED_CLIENT, 0);
        assertEquals(0.0155d, clientOnly, 0.0001d);
    }

    /**
     * <p>No build's deadline ran out at all is no measurement, not a share of zero, and
     * the ramp stays open.
     */
    @Test
    public void noDeadlinePassingIsNoDataNotAThresholdFailure() {
        double share = Tuner.lateAnswerShare(0, 0, 0, 0, 0);
        assertTrue(Double.isNaN(share));
        assertTrue(Tuner.timeoutRateRampJustified(share));
    }
}
