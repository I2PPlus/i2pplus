package net.i2p.client.streaming.impl;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <p>Pins the smoothing of SYN accept-queue residence samples, the only RTT
 * evidence a hosted destination has before any connection exists.
 * <p>The value feeds the RTT-aware floor of {@link
 * ConnectionHandler#getAdaptiveSynTimeout(int, double, int, int)}: a sample that
 * comes back zero keeps that floor at its fixed minimum however deep the queue
 * grows, which is the failure these tests exist to catch.
 */
public class ConnectionHandlerSynResidenceTest {

    /**
     * <p>The first sample is not the residence itself and is not zero: it is
     * smoothed halfway from the initial 0, so a deep queue moves the floor at
     * once instead of after several samples.
     */
    @Test
    public void theFirstSampleMovesTheValueOffZero() {
        assertEquals(15_000, ConnectionHandler.synResidenceEwma(0, 30_000));
    }

    /**
     * <p>A steady residence converges on itself, so a queue that is consistently
     * slow ends up quoted at its actual delay. Integer halving settles one
     * millisecond short of the sample and never overshoots it, so the contract is
     * "within a millisecond, from below" rather than equality.
     */
    @Test
    public void aSteadyResidenceConverges() {
        int v = ConnectionHandler.synResidenceEwma(0, 30_000);
        for (int i = 0; i < 20; i++) {
            v = ConnectionHandler.synResidenceEwma(v, 30_000);
            assertTrue("overshot the sample: " + v, v <= 30_000);
        }
        assertTrue("stuck at " + v, v >= 29_999);
    }

    /**
     * <p>A clock reading from the future, or a record already removed, cannot drag
     * the sample negative: a negative residence reads to the adaptive clamp as no
     * data at all.
     */
    @Test
    public void negativeInputsAreClamped() {
        assertEquals(0, ConnectionHandler.synResidenceEwma(0, -1));
        assertEquals(5_000, ConnectionHandler.synResidenceEwma(-10_000, 10_000));
    }

    /**
     * <p>Two maximum-length samples must not overflow the sum. The arithmetic used
     * to be int-only, and an overflow produced a negative residence that the
     * adaptive floor then ignored.
     */
    @Test
    public void maximumSamplesDoNotOverflow() {
        int v = ConnectionHandler.synResidenceEwma(Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE, v);
    }
}
