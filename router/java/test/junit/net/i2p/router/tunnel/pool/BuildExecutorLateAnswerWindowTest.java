package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.tunnel.pool.BuildExecutor.Result;

/**
 * <p>The timeout share of the build outcome window decides whether the concurrency ceiling
 * is cut and how many builds the next dispatch pass may start, so it has to report builds the
 * fabric did not answer - not builds whose answer arrived after we stopped waiting for them.
 * The expiry scan and the reply race, and whichever wins, the build was answered late just
 * the same: measured live on 2026-12-20 over 13h40m, 1,097 late client and 315 late
 * exploratory replies landed beside 5,034 that beat the scan and were adopted, against
 * 70,934 client and 8,323 exploratory expirations.
 *
 * <p>A {@link Result#LATE_ANSWER} entry therefore restates a build already in the window as
 * a {@link Result#TIMEOUT}: it cancels one timeout and removes one build from the sample the
 * rates are divided by, rather than becoming a third outcome.
 *
 * @since 0.9.72+
 */
public class BuildExecutorLateAnswerWindowTest {

    /**
     * <p>Builds nothing - the window arithmetic under test is static and the windows are
     * passed in as arrays.
     */
    public BuildExecutorLateAnswerWindowTest() {
    }

    /**
     * <p>A late answer survives the packed window entry, with its direction and pool bits
     * intact, so the correction can be attributed to the direction that measured it.
     */
    @Test
    public void lateAnswerRoundTripsThroughThePacking() {
        byte inbound = BuildExecutor.windowEntry(Result.LATE_ANSWER, true, false);
        byte exploratory = BuildExecutor.windowEntry(Result.LATE_ANSWER, false, true);
        assertEquals(Result.LATE_ANSWER, BuildExecutor.windowResult(inbound));
        assertEquals(Result.LATE_ANSWER, BuildExecutor.windowResult(exploratory));
        assertTrue(BuildExecutor.windowInbound(inbound));
        assertFalse(BuildExecutor.windowInbound(exploratory));
        assertTrue(BuildExecutor.windowExploratory(exploratory));
    }

    /**
     * <p>Each late answer takes one timeout out of the unanswered tally: ten timeouts and
     * three answers is seven builds the fabric never answered.
     */
    @Test
    public void aLateAnswerCancelsOneTimeout() {
        byte[] window = window(10, Result.TIMEOUT, 3, Result.LATE_ANSWER);
        assertEquals(7, BuildExecutor.unansweredTimeouts(window, window.length));
    }

    /**
     * <p>The two populations are sampled at different instants, so a burst of late answers
     * can briefly outnumber the timeouts still in the window. The tally stops at zero rather
     * than going negative and handing back a negative rate.
     */
    @Test
    public void theCorrectionNeverGoesNegative() {
        byte[] window = window(2, Result.TIMEOUT, 5, Result.LATE_ANSWER);
        assertEquals(0, BuildExecutor.unansweredTimeouts(window, window.length));
    }

    /**
     * <p>A late answer is not a second build, so the sample the rates are divided by shrinks
     * with it: ten entries of which three are late answers describe seven builds.
     */
    @Test
    public void aLateAnswerIsNotASeparateBuild() {
        byte[] window = window(4, Result.SUCCESS, 3, Result.LATE_ANSWER, 3, Result.REJECT);
        assertEquals(7, BuildExecutor.measuredBuilds(window, window.length));
    }

    /**
     * <p>The pool's own success rate ignores the restatement too - holding a pool's rate down
     * for an answer that did arrive would penalise the hop for the deadline, not for the
     * failure.
     */
    @Test
    public void thePoolRateIgnoresTheRestatement() {
        byte[] answered = window(8, Result.SUCCESS, 2, Result.LATE_ANSWER);
        byte[] plain = window(8, Result.SUCCESS, 0, Result.LATE_ANSWER);
        assertEquals(100, BuildExecutor.poolSuccessRate(answered, answered.length, false));
        assertEquals(BuildExecutor.poolSuccessRate(plain, plain.length, false),
                     BuildExecutor.poolSuccessRate(answered, answered.length, false));
    }

    /**
     * <p>The live window, scaled to the 100-entry ring: 70 expiries, 6 of the builds given up
     * on answered afterwards, 24 successes. The naive read is 70% of 100 entries; the rate
     * the throttle is allowed to act on is 64 unanswered builds out of 94.
     */
    @Test
    public void theLiveWindowReportsUnansweredBuildsNotDeadlineMisses() {
        byte[] window = window(70, Result.TIMEOUT, 6, Result.LATE_ANSWER, 24, Result.SUCCESS);
        assertEquals(64, BuildExecutor.unansweredTimeouts(window, window.length));
        assertEquals(94, BuildExecutor.measuredBuilds(window, window.length));
        assertTrue(64.0 / 94 < 0.70);
    }

    /**
     * <p>A window with no late answers is unchanged by the correction - the fix must not
     * soften the rate on a router whose builds really are unanswered.
     */
    @Test
    public void noLateAnswersLeavesTheTallyAlone() {
        byte[] window = window(60, Result.TIMEOUT, 40, Result.SUCCESS);
        assertEquals(60, BuildExecutor.unansweredTimeouts(window, window.length));
        assertEquals(100, BuildExecutor.measuredBuilds(window, window.length));
    }

    /**
     * <p>Builds a packed outcome window from two (count, result) pairs - client builds,
     * outbound, which is what the helpers under test read the direction bits for.
     *
     * @param n1 how many entries of {@code r1} to write
     * @param r1 the first outcome
     * @param n2 how many entries of {@code r2} to write
     * @param r2 the second outcome
     * @return the packed window, in the order the pairs were given
     */
    private static byte[] window(int n1, Result r1, int n2, Result r2) {
        return window(n1, r1, n2, r2, 0, Result.SUCCESS);
    }

    /**
     * <p>Three-pair form of {@link #window(int, Result, int, Result)}.
     *
     * @param n3 how many entries of {@code r3} to write
     * @param r3 the third outcome
     * @return the packed window, in the order the pairs were given
     */
    private static byte[] window(int n1, Result r1, int n2, Result r2, int n3, Result r3) {
        byte[] w = new byte[n1 + n2 + n3];
        int i = 0;
        for (int k = 0; k < n1; k++) {w[i++] = BuildExecutor.windowEntry(r1, false, false);}
        for (int k = 0; k < n2; k++) {w[i++] = BuildExecutor.windowEntry(r2, false, false);}
        for (int k = 0; k < n3; k++) {w[i++] = BuildExecutor.windowEntry(r3, false, false);}
        return w;
    }
}
