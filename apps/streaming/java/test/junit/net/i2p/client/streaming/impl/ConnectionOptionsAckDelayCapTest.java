package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The ceiling a stream's own measured RTT puts on its ACK wait.
 *
 * <p>The configured ACK wait is one global number serving every stream, so it cannot
 * fit them all: 500 ms costs nothing on a 6s path and adds half a second of latency
 * to a 400ms one. The stream's smoothed RTT is the only value that knows which case
 * applies, so the wait is capped at RTT divided by a divisor the Tuner owns. What
 * this pins down is that the cap only ever lowers the wait, and that it steps aside
 * when there is no RTT to divide or the divisor says no cap at all.
 *
 * @since 0.9.72+
 */
public class ConnectionOptionsAckDelayCapTest {

    /** <p>Runs the cap cases; it holds no state. */
    public ConnectionOptionsAckDelayCapTest() {}

    /**
     * <p>The cap binds on an ordinary stream: the live router's streams average
     * 1,373 ms of smoothed RTT, so a divisor of 8 waits 171 ms rather than the
     * configured 500.
     */
    @Test
    public void theCapBindsOnAnOrdinaryStream() {
        assertEquals(171, ConnectionOptions.cappedAckDelay(500, 1373, 8));
        assertEquals(50, ConnectionOptions.cappedAckDelay(500, 400, 8));
    }

    /**
     * <p>The cap never lengthens a wait that is already shorter than it - a stream
     * tuned to 25 ms keeps 25 ms on a 4s path.
     */
    @Test
    public void theCapNeverRaisesTheWait() {
        assertEquals(25, ConnectionOptions.cappedAckDelay(25, 4000, 2));
        assertEquals(10, ConnectionOptions.cappedAckDelay(10, 1373, 8));
    }

    /**
     * <p>A divisor of 0 means no ceiling, which is how the Tuner's floor turns the
     * feature off without touching the configured wait.
     */
    @Test
    public void aDivisorOfZeroLeavesTheWaitAlone() {
        assertEquals(500, ConnectionOptions.cappedAckDelay(500, 400, 0));
        assertEquals(500, ConnectionOptions.cappedAckDelay(500, 400, -1));
    }

    /**
     * <p>No RTT to divide means no cap: a stream that has never measured one reports
     * 0 here, and inventing a ceiling from that would set the wait on a stream whose
     * path we know nothing about.
     */
    @Test
    public void anUnmeasuredStreamIsNotCapped() {
        assertEquals(500, ConnectionOptions.cappedAckDelay(500, 0, 8));
        assertEquals(500, ConnectionOptions.cappedAckDelay(500, -1, 8));
    }

    /**
     * <p>A divisor outside the range the setter allows is clamped rather than
     * rejected, and 0 survives as the "no ceiling" value.
     */
    @Test
    public void theDivisorSetterClampsItsRange() {
        int saved = ConnectionOptions.getAckDelayRttDivisorStatic();
        try {
            ConnectionOptions.setAckDelayRttDivisor(200);
            assertEquals(64, ConnectionOptions.getAckDelayRttDivisorStatic());
            ConnectionOptions.setAckDelayRttDivisor(-3);
            assertEquals(0, ConnectionOptions.getAckDelayRttDivisorStatic());
            ConnectionOptions.setAckDelayRttDivisor(16);
            assertEquals(16, ConnectionOptions.getAckDelayRttDivisorStatic());
        } finally {
            ConnectionOptions.setAckDelayRttDivisor(saved);
        }
    }

    /**
     * <p>The shipped divisor is 8, the value the Tuner treats as this parameter's
     * factory default and reverts toward.
     */
    @Test
    public void theShippedDivisorIsEight() {
        assertEquals(8, ConnectionOptions.getAckDelayRttDivisorStatic());
    }
}
