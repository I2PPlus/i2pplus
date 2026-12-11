package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the gate in front of the RetransmitEvent window cut,
 * {@link Connection#cutsWindowOnLoss(boolean)}.
 *
 * <p>The cut is a congestion response, so it needs a measured congestion. A
 * connection that has never had a packet acknowledged has completed no round
 * trip, still holds its configured initial window, and has an empty bandwidth
 * estimate — cutting it because a SYN went unacked throws away a ramp that has
 * not started. The live symptom was an eepsite asset fetch whose connection
 * logged "Cutting SlowStartThreshold and Window" 1.8 s before
 * "Connection opened while waiting ... Took: 3117ms", so the stream began its
 * data phase below its initial window and, with ssthresh pinned to that cut
 * window, in congestion avoidance from the first byte.
 *
 * <p>The second half of the defect is the strike the cut records: a connect
 * that retried its SYN once entered the loss pass with
 * {@code _lossStrikes} already raised, so the first genuine data loss took the
 * 3/4 tier instead of the intended 7/8 one. The tier pair below pins what that
 * spurious strike costs, and the gate is what prevents it being recorded.
 *
 * <p>The third is the opposite failure, and it is why the gate is one argument
 * now: a send-count bound in front of the cut froze the window at whatever it
 * was after two sends, so a stream whose head of line would not be acknowledged
 * kept its pre-loss window through 90-310 resends and never recorded the strike
 * that would have made it concede a tier. The escalation cases below pin the
 * tiers a repeated timeout is supposed to walk.
 *
 * <p>{@link Connection#cutsWindowOnLoss(boolean)} is static and stateless:
 * testable without a running router.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowCutDecisionTest {

    /**
     * <p>Test case carrying the window-cut gate cases for one streaming
     * connection. Every case calls a static helper, so the instance itself
     * holds no state and needs no router.
     */
    public ConnectionWindowCutDecisionTest() {
    }

    /** <p>Connect phase: nothing acknowledged yet, so there is no congestion to cut. */
    @Test
    public void testConnectPhaseNeverCuts() {
        assertFalse(Connection.cutsWindowOnLoss(false));
    }

    /**
     * <p>Established connection: every retransmit timeout cuts, whatever the head of
     * line has been sent. The send count used to gate this at two, to discount a
     * tail loss probe that re-sends the head of line and bumps the count, but the
     * count does not say which of its sends were probes - so after one probe the
     * window was never cut again. A stream stuck on one unacknowledged packet kept
     * its pre-loss window through 90-310 resends (measured live on 2026-12-06:
     * p90 90, max 310, 294 events at ten or more), and the strike that drives the
     * graduated backoff was never recorded, so the next real loss cut one tier too
     * gently.
     */
    @Test
    public void testEveryTimeoutOnALiveConnectionCuts() {
        assertTrue(Connection.cutsWindowOnLoss(true));
    }

    /**
     * <p>The gate must agree with the connect-phase test the same pass uses for
     * RTO backoff, or a pass could halve the RTO while declining to treat the
     * event as congestion. Both read {@code _highestAckedThrough >= 0}, which
     * is false while the counter holds its -1 initial value and true from the
     * first acknowledged sequence number 0 onward. Pin that boundary.
     */
    @Test
    public void testGateMatchesForwardProgressBoundary() {
        long initial = -1L;      // Connection._highestAckedThrough initial value
        long firstAck = 0L;      // sequence number of the first ACKed packet
        assertFalse(Connection.cutsWindowOnLoss(initial >= 0));
        assertTrue(Connection.cutsWindowOnLoss(firstAck >= 0));
    }

    /**
     * <p>What escalating while one packet stays head of line buys: each timeout
     * records a strike and the graduated profile concedes another tier, so a
     * stream that has retransmitted the same packet repeatedly ends up sending a
     * half window instead of the pre-loss one it was holding at resend 310.
     */
    @Test
    public void testRepeatedTimeoutsConcedeTierAfterTier() {
        int window = 128;
        assertEquals(112, Connection.graduatedLossWindow(1, window));
        assertEquals(96, Connection.graduatedLossWindow(2, window));
        assertEquals(64, Connection.graduatedLossWindow(3, window));
        assertEquals(64, Connection.graduatedLossWindow(9, window));
    }

    /**
     * <p>The escalation is floored, not open-ended: a window never goes below four
     * packets, so a stream that has timed out many times still sends a usable
     * amount per round trip.
     */
    @Test
    public void testEscalationIsFlooredAtFourPackets() {
        assertEquals(4, Connection.graduatedLossWindow(3, 8));
        assertEquals(4, Connection.graduatedLossWindow(99, 4));
    }

    /**
     * <p>What a spurious connect-phase strike costs: the second tier gives up a
     * further eighth of a window that was never used. This is the regression
     * the gate removes, measured through the graduated profile rather than
     * through the connection's private counter.
     */
    @Test
    public void testSpuriousStrikeCostsAnEighthOfTheWindow() {
        int initial = 128;
        int firstRealLoss = Connection.graduatedLossWindow(1, initial);
        int lossAfterASynRetry = Connection.graduatedLossWindow(2, initial);
        assertEquals(112, firstRealLoss);
        assertEquals(96, lossAfterASynRetry);
        assertEquals(16, firstRealLoss - lossAfterASynRetry);
    }

    /**
     * <p>A connect that retried its SYN must not be pushed into the halving tier
     * either: two spurious strikes would open the stream at half its initial
     * window before a byte of data has been exchanged.
     */
    @Test
    public void testTwoSpuriousStrikesWouldHalveTheWindow() {
        assertEquals(64, Connection.graduatedLossWindow(3, 128));
    }
}
