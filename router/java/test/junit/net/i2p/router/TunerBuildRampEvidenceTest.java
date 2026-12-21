package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A timeout rate says builds are being given up on; it does not say a longer
 * deadline would have produced a tunnel. Only {@code tunnel.buildClientLate} -
 * replies that arrived after their own build had expired - shows that a longer
 * deadline converts an expiry into a build, so the build budget's timeout-rate
 * ramps are gated on that tail.
 *
 * <p>Measured live on 2026-12-15 over a 55-minute window: the timeout rate sat at
 * 33% throughout, 75 client builds expired per minute, {@code
 * tunnel.buildClientLate} recorded no events at all, and the "open session, no
 * answer" tally spread 200 credits across 195 peers - the fabric not answering, not
 * a deadline cutting answers off. Through the ramp alone the budget walked 5,000 to
 * 7,000 ms and back inside fifteen minutes, each raise undone by the measured-floor
 * decrease on the next pass, and no build was ever answered by the extra time.
 *
 * <p>The same gate has to stay open when the tail is real. The 2h window behind
 * {@code TunerBuildBudgetFloorTest} held 2,427 client expiries of which 230 (9.5%)
 * were answered afterwards at 23-64s, and there the ramp is exactly what the
 * measurements ask for.
 *
 * <p>The tail decides a second question: whether the aggressive ramp may lift the
 * budget off the floor the measurements support. There the absence of a measurement
 * is not enough, because the absence is what the first hour of every router run
 * looks like - see {@link Tuner#rampMayLeaveMeasuredFloor(double, int, int, int)}.
 *
 * @since 0.9.72+
 */
public class TunerBuildRampEvidenceTest {

    /**
     * <p>Builds nothing - the rule under test is a static of {@link Tuner} and the
     * measurements it consults are passed in as arguments.
     */
    public TunerBuildRampEvidenceTest() {
    }

    /** <p>The live window's late answers: none recorded at all. */
    private static final long NO_LATE_ANSWERS = 0;

    /** <p>The live window's expirations, one minute of them. */
    private static final long MINUTE_OF_EXPIRIES = 75;

    /** <p>Client builds that expired in the 2h window behind the floor tests. */
    private static final long TWO_HOUR_EXPIRIES = 2427;

    /** <p>Of those, the builds that were answered after their own deadline. */
    private static final long TWO_HOUR_LATE_ANSWERS = 230;

    /**
     * <p>No share data allows the ramp. A window with no expirations in it has
     * measured nothing, and a param that froze there could never be raised by its own
     * primary signal at all.
     */
    @Test
    public void noShareDataKeepsTheRamp() {
        assertTrue(Tuner.timeoutRateRampJustified(Double.NaN));
    }

    /**
     * <p>The measured window: 75 expiries, not one of them answered afterwards. The
     * deadline is not what is losing those builds, so raising it is not what fixes
     * them.
     */
    @Test
    public void anUnansweredExpiryPopulationSuppressesTheRamp() {
        double share = Tuner.lateAnswerShare(NO_LATE_ANSWERS, MINUTE_OF_EXPIRIES);
        assertFalse("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>No expirations at all is not a share of zero - it is no measurement - and the
     * ramp stays.
     */
    @Test
    public void noExpirationsIsNoDataNotAThresholdFailure() {
        assertTrue(Tuner.timeoutRateRampJustified(Tuner.lateAnswerShare(0, 0)));
    }

    /**
     * <p>The 2h window: 230 of 2,427 expiries answered late, 9.5%. A tenth of the
     * builds given up on had an answer coming, and that is what a longer deadline
     * buys.
     */
    @Test
    public void aRealLateTailKeepsTheRamp() {
        double share = Tuner.lateAnswerShare(TWO_HOUR_LATE_ANSWERS, TWO_HOUR_EXPIRIES);
        assertTrue("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>The gate opens at exactly the share the floor term already uses, so the two
     * halves of this parameter cannot disagree about when the tail counts: one raises
     * the floor, the other lets the ramps climb toward it.
     */
    @Test
    public void theGateMatchesTheFloorTermsThreshold() {
        double at = Tuner.LATE_ANSWER_SHARE_MIN;
        double justUnder = Math.nextDown(at);
        assertTrue(Tuner.timeoutRateRampJustified(at));
        assertFalse(Tuner.timeoutRateRampJustified(justUnder));
    }

    /**
     * <p>The share is a share of expirations, so one late answer in twenty is the
     * boundary case, and one in twenty-one is not.
     */
    @Test
    public void oneLateAnswerInTwentyOpensTheGate() {
        assertTrue(Tuner.timeoutRateRampJustified(Tuner.lateAnswerShare(1, 20)));
        assertFalse(Tuner.timeoutRateRampJustified(Tuner.lateAnswerShare(1, 21)));
    }

    /**
     * <p>A tail that is large but fast - answers arriving a moment late - still opens
     * the gate here; how much budget it asks for is the floor term's decision, not
     * this one's.
     */
    @Test
    public void theGateDoesNotJudgeTheTailItOnlyCountsIt() {
        double share = Tuner.lateAnswerShare(TWO_HOUR_EXPIRIES, TWO_HOUR_EXPIRIES);
        assertTrue("share " + share, Tuner.timeoutRateRampJustified(share));
    }

    /**
     * <p>The live case behind the floor guard. A Rate reports no events until its
     * period has rolled once, so through the first hour of a router run all five
     * one-hour counters the share is built from read zero, the share is NaN, and the
     * gate above answers yes for no data. The aggressive ramp then lifts the budget
     * two steps off the measured floor and the measured-floor decrease pulls it back:
     * over four starts on 2026-12-21 that was 48 raises of 2,000 ms and 54 decreases
     * of 1,000 ms, a 6,000 - 8,000 and 7,000 - 9,000 ms sawtooth every 2.5 minutes,
     * each run ending at that first hour roll.
     */
    @Test
    public void anUnmeasuredTailDoesNotLiftTheBudgetOffTheFloor() {
        assertFalse(Tuner.rampMayLeaveMeasuredFloor(Double.NaN, 7000, 7000, 2000));
        assertFalse(Tuner.rampMayLeaveMeasuredFloor(Double.NaN, 9000, 7000, 2000));
    }

    /**
     * <p>The tail as a measurement is what justifies leaving the floor: the 2h
     * window's 9.5% is a deadline cutting answers off, and the budget has to be able
     * to climb past the floor the successful-build average supports.
     */
    @Test
    public void aMeasuredTailLiftsTheBudgetOffTheFloor() {
        double share = Tuner.lateAnswerShare(TWO_HOUR_LATE_ANSWERS, TWO_HOUR_EXPIRIES);
        assertTrue("share " + share,
                   Tuner.rampMayLeaveMeasuredFloor(share, 7000, 7000, 2000));
    }

    /**
     * <p>A budget already held above the floor by something else keeps its climb -
     * the guard is about lifting the budget off the band the measurements support,
     * not about freezing it there once it is past it.
     */
    @Test
    public void aBudgetAlreadyOffTheFloorStillClimbs() {
        assertTrue(Tuner.rampMayLeaveMeasuredFloor(Double.NaN, 12000, 7000, 2000));
    }

    /**
     * <p>A measured-but-thin tail fails this guard the same way it fails the gate
     * above, so the two cannot disagree about the same window: 0 of 75 expiries
     * answered late answers no to both questions.
     */
    @Test
    public void aThinMeasuredTailDoesNotLiftItEither() {
        double share = Tuner.lateAnswerShare(NO_LATE_ANSWERS, MINUTE_OF_EXPIRIES);
        assertFalse("share " + share,
                    Tuner.rampMayLeaveMeasuredFloor(share, 7000, 7000, 2000));
    }
}
