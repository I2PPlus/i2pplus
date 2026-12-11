package net.i2p.router.peermanager;

import static org.junit.Assert.*;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;

/**
 * <p>Scoring a peer's build record: the raw acceptance ratio says what share of
 * the asks a peer answered, the answer score says how much we should believe
 * that share will keep holding. A peer we have never asked has no record at
 * all, and must not read as a perfect one.
 *
 * @since 0.9.72+
 */
public class TunnelHistoryAnswerScoreTest {

    /**
     * <p>Mirrors {@code TunnelPeerSelector.PROVEN_ANSWER_SCORE_FLOOR} - the score
     * a peer must hold to count as proven from its build record alone. Kept as
     * a literal so a change to the floor has to move this arithmetic too.
     */
    private static final double PROVEN_FLOOR = 0.4;

    private static RouterContext _ctx;

    /**
     * <p>A {@code TunnelHistory} needs a context for its clock and its rate stats.
     * A context that cannot be built skips the record-backed checks rather than
     * failing them; the arithmetic checks never need one.
     */
    @BeforeClass
    public static void checkContext() {
        try {
            _ctx = new RouterContext(null);
        } catch (Exception e) {
            _ctx = null;
        }
    }

    /** <p>A record with nothing in it: no sample, and a score of unknown, not of perfect. */
    @Test
    public void testEmptyRecordIsUnknown() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "answer.score.test");
        assertEquals(0, th.getBuildSampleCount());
        assertEquals(0.0, th.getAnswerScore(), 0.0001);
        // The negative control for the whole change: the ratio still calls an
        // empty record perfect, which is exactly why the gates moved to the score.
        assertEquals(1.0, th.getAcceptanceRatio(), 0.0001);
    }

    /** <p>Every outcome counts toward the sample, including the ones that say no. */
    @Test
    public void testSampleCountsEveryOutcome() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "answer.score.test");
        th.incrementAgreedTo();
        th.incrementAgreedTo();
        th.incrementRejected(TunnelHistory.TUNNEL_REJECT_BANDWIDTH);
        th.incrementTimedOut();
        assertEquals(4, th.getBuildSampleCount());
        assertEquals(0.5, th.getAcceptanceRatio(), 0.0001);
        // 2 of 4 is a coin flip on four asks - not enough evidence to be proven
        assertTrue(th.getAnswerScore() < PROVEN_FLOOR);
    }

    /**
     * <p>A peer that answers every ask earns more credit the more it answers, so a
     * long good record cannot be beaten by a short lucky one.
     */
    @Test
    public void testScoreGrowsWithTheSample() {
        assertTrue(TunnelHistory.wilsonLowerBound(1, 1) <
                   TunnelHistory.wilsonLowerBound(2, 2));
        assertTrue(TunnelHistory.wilsonLowerBound(2, 2) <
                   TunnelHistory.wilsonLowerBound(3, 3));
        assertTrue(TunnelHistory.wilsonLowerBound(3, 3) <
                   TunnelHistory.wilsonLowerBound(30, 30));
        assertTrue(TunnelHistory.wilsonLowerBound(30, 30) <
                   TunnelHistory.wilsonLowerBound(300, 300));
    }

    /**
     * <p>Same ratio, bigger sample, higher score: 70% over 200 asks beats 70% over
     * ten, and 100% over one ask is the weakest claim there is.
     */
    @Test
    public void testLargerSampleBeatsSmallerAtSameRatio() {
        double small = TunnelHistory.wilsonLowerBound(7, 10);
        double large = TunnelHistory.wilsonLowerBound(140, 200);
        assertTrue(large > small);
        // pinned to the arithmetic, not just the ordering
        assertEquals(0.442, small, 0.002);
        assertEquals(0.644, large, 0.002);
        assertTrue(TunnelHistory.wilsonLowerBound(1, 1) < small);
    }

    /**
     * <p>The proven-peer floor sits above what one lucky build can reach: two
     * agreements in two asks clear it, one does not, and neither does a peer
     * that answers half its asks.
     */
    @Test
    public void testProvenFloor() {
        double one = TunnelHistory.wilsonLowerBound(1, 1);
        double two = TunnelHistory.wilsonLowerBound(2, 2);
        double three = TunnelHistory.wilsonLowerBound(3, 3);
        double half = TunnelHistory.wilsonLowerBound(5, 10);
        assertTrue(one < PROVEN_FLOOR);
        assertTrue(two >= PROVEN_FLOOR);
        assertTrue(three >= PROVEN_FLOOR);
        assertTrue(half < PROVEN_FLOOR);
        assertEquals(0.270, one, 0.002);
        assertEquals(0.425, two, 0.002);
    }

    /** <p>No trials, or a nonsense success count, is no evidence at all. */
    @Test
    public void testDegenerateInputs() {
        assertEquals(0.0, TunnelHistory.wilsonLowerBound(0, 0), 0.0001);
        assertEquals(0.0, TunnelHistory.wilsonLowerBound(3, 0), 0.0001);
        assertEquals(0.0, TunnelHistory.wilsonLowerBound(3, -5), 0.0001);
        assertEquals(0.0, TunnelHistory.wilsonLowerBound(-1, 5), 0.0001);
    }

    /**
     * <p>The score is a discount, never a bonus: it stays inside [0, 1] and can
     * only ever sit at or below the ratio it was computed from, so ranking on
     * it cannot invent quality the record does not show.
     */
    @Test
    public void testNeverAboveTheRatio() {
        for (long total = 1; total <= 400; total += 7) {
            for (long ok = 0; ok <= total; ok += 5) {
                double score = TunnelHistory.wilsonLowerBound(ok, total);
                double ratio = (double) ok / total;
                assertTrue("score " + score + " out of range", score >= 0.0 && score <= 1.0);
                assertTrue("score " + score + " above ratio " + ratio, score <= ratio + 0.0001);
            }
        }
    }

    /**
     * <p>A record decayed away is unknown again, not proven: the score follows the
     * counters, so a peer whose history has aged out has to answer builds again
     * to earn its standing back.
     */
    @Test
    public void testDecayedRecordIsUnknownAgain() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "answer.score.test");
        for (int i = 0; i < 20; i++) {
            th.incrementAgreedTo();
        }
        assertEquals(20, th.getBuildSampleCount());
        assertTrue(th.getAnswerScore() >= PROVEN_FLOOR);
        long now = _ctx.clock().now();
        for (int i = 1; i <= 12; i++) {
            th.decayLifetimeCounters(now + i * TunnelHistory.DECAY_INTERVAL_MS);
        }
        assertEquals(0, th.getBuildSampleCount());
        assertEquals(0.0, th.getAnswerScore(), 0.0001);
    }
}
