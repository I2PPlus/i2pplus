package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests {@link Tuner#streamDeathSpiral} and the loss rate it reads.
 * <p>Three parameters - {@code udp.peer.minRTO}, {@code udp.peer.maxRTO} and the
 * CWIN growth branch of {@code udp.peer.maxSendWindow} - used to answer this from
 * {@code stream.rtxRatio > 1000} directly. That stat is resends per 1000 messages
 * per closed stream, so its normal value sits past the threshold: measured live it
 * read 2,205 and 6,814 per mille while the byte-weighted {@code stream.rtxRatioBytes}
 * read 1.86 and 0.98 per mille. Two of those branches return the band minimum
 * outright, so both RTO parameters sat pinned at their floors, reported by the
 * Tuner's own pinned-params row as {@code signal unmoved}.
 *
 * @since 0.9.72+
 */
public class TunerStreamDeathSpiralTest {

    /** <p>No event counts and no closed streams, so only the per-mille ratios are usable.</p> */
    private static final double NO_EVENTS = Double.NaN;

    /** <p>Resends per 1000 messages measured live on a healthy router.</p> */
    private static final double LIVE_RTX_PER_MILLE = 6814.0d;

    /** <p>Resent bytes per 1000 bytes measured live on the same router, same minute.</p> */
    private static final double LIVE_RTX_BYTES_PER_MILLE = 0.98d;

    /** <p>The severe tier is the spiral, and the tier is the one shared constant.</p> */
    @Test
    public void theSevereTierIsTheSpiral() {
        assertTrue(Tuner.streamDeathSpiral(Tuner.STREAM_SEVERE_LOSS_RATE));
        assertFalse(Tuner.streamDeathSpiral(Tuner.STREAM_SEVERE_LOSS_RATE - 0.01d));
        assertTrue(Tuner.streamDeathSpiral(1.0d));
    }

    /** <p>Nothing measured, or nothing resent, is not an emergency.</p> */
    @Test
    public void noMeasurementIsNotASpiral() {
        assertFalse(Tuner.streamDeathSpiral(Double.NaN));
        assertFalse(Tuner.streamDeathSpiral(0.0d));
    }

    /**
     * <p>The measured case. 6,814 resends per 1000 messages is 681% of the messages a
     * stream sent, which is what the old test read - but 0.98 resent bytes per 1000
     * bytes sent is 0.1% of the traffic, and the rate the tree derives from those two
     * numbers sits two orders of magnitude below the spiral tier.
     */
    @Test
    public void theMeasuredMessageRatioIsNotASpiral() {
        double loss = Tuner.streamingLossRate(NO_EVENTS, NO_EVENTS, NO_EVENTS, NO_EVENTS,
                                              LIVE_RTX_PER_MILLE, LIVE_RTX_BYTES_PER_MILLE);
        assertEquals(0.00098d, loss, 0.00001d);
        assertFalse(Tuner.streamDeathSpiral(loss));
        assertTrue("the old test would have called this a spiral",
                   LIVE_RTX_PER_MILLE > 1000.0d);
    }

    /**
     * <p>The byte-weighted ratio drives the answer when both ratios are present. Half
     * the messages resent but nine tenths of the bytes is a path carrying bulk and
     * losing it, and that is the spiral; the message count alone would not have seen it.
     */
    @Test
    public void theByteWeightedRatioDrivesTheAnswer() {
        double loss = Tuner.streamingLossRate(NO_EVENTS, NO_EVENTS, NO_EVENTS, NO_EVENTS,
                                              500.0d, 900.0d);
        assertEquals(0.9d, loss, 0.0001d);
        assertTrue(Tuner.streamDeathSpiral(loss));
    }

    /**
     * <p>Live event counts beat both ratios, because they are volume-weighted over the
     * traffic actually in flight rather than a mean of per-stream ratios: 200 duplicate
     * samples against 1,000 send samples is 20% loss - lossy, not severe.
     */
    @Test
    public void eventCountsBeatTheRatios() {
        double loss = Tuner.streamingLossRate(200.0d, 1000.0d, NO_EVENTS, NO_EVENTS,
                                              LIVE_RTX_PER_MILLE, LIVE_RTX_BYTES_PER_MILLE);
        assertEquals(0.2d, loss, 0.0001d);
        assertFalse(Tuner.streamDeathSpiral(loss));
        assertTrue("20% is the lossy tier the send-window code already uses",
                   Tuner.isStreamLossy(loss));
    }

    /** <p>Most of what was sent coming back as resends is the emergency the branch is for.</p> */
    @Test
    public void mostOfTheTrafficResentIsASpiral() {
        double loss = Tuner.streamingLossRate(700.0d, 1000.0d, NO_EVENTS, NO_EVENTS,
                                              NO_EVENTS, NO_EVENTS);
        assertEquals(0.7d, loss, 0.0001d);
        assertTrue(Tuner.streamDeathSpiral(loss));
    }
}
