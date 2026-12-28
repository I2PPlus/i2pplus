package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Where the Tuner moves the divisor that caps a stream's ACK wait at its own RTT.
 *
 * <p>Only the middle RTT band is a trade-off. Below it the cap already sits far under
 * the configured wait, above it the cap lands past the wait and constrains nothing,
 * and in both of those the divisor relaxes instead of paying for ACKs that change
 * nothing. Inside the band a stream that is resending gets a tighter cap for faster
 * feedback, and one carrying large messages gets a looser cap because its ACKs ride
 * along with data.
 *
 * @since 0.9.72+
 */
public class TunerAckDelayDivisorTest {

    /** <p>Range floor used by the parameter. */
    private static final int MIN = 2;

    /** <p>Range ceiling used by the parameter. */
    private static final int MAX = 32;

    /** <p>Largest change one cycle may apply. */
    private static final int STEP = 2;

    /** <p>Runs the decision cases; it holds no state. */
    public TunerAckDelayDivisorTest() {}

    /**
     * <p>A stream that is resending needs its ACK sooner, so the divisor rises and
     * the cap tightens.
     */
    @Test
    public void aResendingStreamGetsATighterCap() {
        assertEquals(10, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 1373, true, false));
    }

    /**
     * <p>A clean stream carrying large messages has its ACKs riding along already, so
     * a looser cap costs nothing.
     */
    @Test
    public void aCleanStreamWithLargeMessagesGetsALooserCap() {
        assertEquals(6, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 1373, false, true));
    }

    /**
     * <p>Clean, small messages, nothing to act on: the divisor holds where it is.
     */
    @Test
    public void nothingToActOnHoldsTheDivisor() {
        assertEquals(8, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 1373, false, false));
    }

    /**
     * <p>On a fast path the cap is already a few tens of ms, so even a resending
     * stream relaxes the divisor rather than tightening a cap that is not what is
     * holding its ACK back.
     */
    @Test
    public void aFastPathRelaxesEvenWhenResending() {
        double justUnderFast = Tuner.ACK_DIVISOR_FAST_RTT_MS - 1;
        assertEquals(6, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 150, true, false));
        assertEquals(6, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, justUnderFast, true, false));
    }

    /**
     * <p>Above the slow threshold the cap lands at or past the configured wait, so it
     * constrains nothing and the divisor relaxes rather than spending ACKs on a cap
     * that never fires.
     */
    @Test
    public void aSlowPathRelaxesBecauseTheCapNeverFires() {
        double justOverSlow = Tuner.ACK_DIVISOR_SLOW_RTT_MS + 1;
        assertEquals(6, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 5000, true, false));
        assertEquals(6, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, justOverSlow, false, true));
    }

    /**
     * <p>The band edges belong to the band: at exactly the fast threshold the RTT is
     * still worth a trade-off, and at exactly the slow one as well.
     */
    @Test
    public void theBandEdgesStayInTheBand() {
        assertEquals(10, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP,
                                                     Tuner.ACK_DIVISOR_FAST_RTT_MS, true, false));
        assertEquals(10, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP,
                                                     Tuner.ACK_DIVISOR_SLOW_RTT_MS, true, false));
    }

    /**
     * <p>No measurement yet means no move: an average over an empty window arrives as
     * NaN, and moving the divisor on that would chase a number that does not exist.
     */
    @Test
    public void noMeasurementLeavesTheDivisorAlone() {
        assertEquals(8, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, Double.NaN, true, false));
        assertEquals(8, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, 0, true, false));
        assertEquals(8, Tuner.ackDelayDivisorTarget(8, MIN, MAX, STEP, -1, false, true));
    }

    /**
     * <p>The result stays inside the parameter's range at both ends, so a long run of
     * one condition cannot walk the divisor past what the streaming module accepts.
     */
    @Test
    public void theResultStaysInsideTheRange() {
        assertEquals(MAX, Tuner.ackDelayDivisorTarget(MAX, MIN, MAX, STEP, 1373, true, false));
        assertEquals(MAX, Tuner.ackDelayDivisorTarget(31, MIN, MAX, STEP, 1373, true, false));
        assertEquals(MIN, Tuner.ackDelayDivisorTarget(MIN, MIN, MAX, STEP, 100, false, false));
        assertEquals(MIN, Tuner.ackDelayDivisorTarget(3, MIN, MAX, STEP, 100, false, false));
    }
}
