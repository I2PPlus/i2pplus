package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests which retransmission counts feed the streaming loss signal.
 *
 * <p>{@code Tuner.getStreamingLossRate()} divides duplicate send events by send
 * events, and the result gates 16 streaming parameters through
 * {@code isStreamLossy()}. Until now it divided one pair: every send by every
 * connection open in the window. Measured on a live router 2026-12-21 that pair
 * read 134 / 604 = 0.222 against a {@code STREAM_LOSSY_RATE} of 0.20, so lossy
 * mode was on continuously - while the router closed 1,484 connections a minute
 * having sent 2.412 messages each, retransmitting 57 % of those handshakes, and
 * the streams actually carrying data retransmitted 312 of 6,561 sends, 4.8 %.
 *
 * <p>The helpers are static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class TunerLossPairChoiceTest {

    /** <p>Runs the pair-choice cases; it holds no state. */
    public TunerLossPairChoiceTest() {}

    /** <p>No measurement at all, as an unset stat reads back.</p> */
    private static final double NONE = Double.NaN;

    /**
     * <p>A data-phase pair with events wins, even when the all-traffic pair is
     * much larger. The measured case: 12 resends of 240 sampled sends from
     * transfers, against 134 of 604 from everything.
     */
    @Test
    public void dataPhasePairWinsWhenItHasEvents() {
        double[] pair = Tuner.chooseLossPair(12, 240, 134, 604);
        assertEquals(12, pair[0], 0.0001);
        assertEquals(240, pair[1], 0.0001);
    }

    /**
     * <p>No data-phase events means the router carried nothing big enough to
     * sample, and the signal it has always had is better than none: the all-traffic
     * pair is used, so a quiet router does not lose its loss signal and a router
     * mid-startup keeps the tier it had.
     */
    @Test
    public void noDataPhaseEventsFallsBackToAllTraffic() {
        double[] pair = Tuner.chooseLossPair(0, NONE, 134, 604);
        assertEquals(134, pair[0], 0.0001);
        assertEquals(604, pair[1], 0.0001);

        pair = Tuner.chooseLossPair(0, 0, 134, 604);
        assertEquals("zero send events is no signal, not a clean path",
                     134, pair[0], 0.0001);

        pair = Tuner.chooseLossPair(NONE, 240, 134, 604);
        assertEquals("a missing duplicate count cannot be divided",
                     134, pair[0], 0.0001);
    }

    /**
     * <p>With neither pair populated the choice returns the all-traffic pair as it
     * is, NaN and all, so the tiers behind it - the closed-stream aggregates and the
     * per-mille ratios - stay reachable instead of being read as zero loss.
     */
    @Test
    public void noPairAtAllLeavesTheRateToTheFallbackTiers() {
        double[] pair = Tuner.chooseLossPair(NONE, NONE, NONE, NONE);
        assertTrue(Double.isNaN(pair[0]));
        assertTrue(Double.isNaN(pair[1]));
        assertTrue("no signal must stay no signal",
                   Double.isNaN(Tuner.streamingLossRate(pair[0], pair[1],
                                                        NONE, NONE, NONE, NONE)));
    }

    /**
     * <p>The measured consequence. The all-traffic pair put the router over its own
     * lossy threshold continuously; the same router's transfers retransmitted under
     * a twentieth of that. The threshold is not retuned here - only the population
     * being measured changes.
     */
    @Test
    public void measuredRouterCrossesTheThresholdEitherWay() {
        double allTraffic = Tuner.streamingLossRate(134, 604, NONE, NONE, NONE, NONE);
        double dataPhase = Tuner.streamingLossRate(312, 6561, NONE, NONE, NONE, NONE);
        assertTrue("all-traffic loss " + allTraffic,
                   Tuner.isStreamLossy(allTraffic));
        assertFalse("data-phase loss " + dataPhase, Tuner.isStreamLossy(dataPhase));
        assertEquals(0.222, allTraffic, 0.001);
        assertEquals(0.048, dataPhase, 0.001);
    }

    /**
     * <p>A pair carries a signal only when sends were observed and the duplicate
     * count exists. Zero sends is not a clean path, and a NaN is not a number to
     * divide by - both have to fall through, which is what keeps the fallback tiers
     * reachable.
     */
    @Test
    public void pairNeedsSendsAndDuplicates() {
        assertTrue(Tuner.hasLossEvents(0, 16));
        assertFalse(Tuner.hasLossEvents(0, 0));
        assertFalse(Tuner.hasLossEvents(4, 0));
        assertFalse(Tuner.hasLossEvents(NONE, 604));
        assertFalse(Tuner.hasLossEvents(134, NONE));
        assertFalse(Tuner.hasLossEvents(NONE, NONE));
    }

    /**
     * <p>The all-traffic pair is still usable on its own when the data-phase stats
     * exist but the router carried only small streams: the gate excludes those
     * streams from the data pair, it does not delete the old one.
     */
    @Test
    public void smallStreamRouterKeepsTheOldSignal() {
        // every sampled send came from a stream under the data-phase floor
        double[] pair = Tuner.chooseLossPair(0, 0, 134, 604);
        double rate = Tuner.streamingLossRate(pair[0], pair[1], NONE, NONE, NONE, NONE);
        assertEquals(0.222, rate, 0.001);
    }
}
