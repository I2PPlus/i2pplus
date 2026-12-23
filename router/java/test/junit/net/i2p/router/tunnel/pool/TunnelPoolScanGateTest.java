package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;

import org.junit.Test;

/**
 * <p>Unit tests for the pure scan eligibility gates extracted from
 * {@link net.i2p.router.tunnel.pool.TunnelPool#scanPoolForTunnel}.
 *
 * @since 0.9.71+
 */
public class TunnelPoolScanGateTest {

    private static final long NOW = 1_000_000L;

    private static TunnelInfo info(boolean failed, int consecutiveFailures, long expiration, int length) {
        return info(failed, consecutiveFailures, expiration, length, TunnelTestStatus.GOOD);
    }

    private static TunnelInfo info(boolean failed, int consecutiveFailures, long expiration, int length,
                                   TunnelTestStatus status) {
        TunnelInfo info = mock(TunnelInfo.class);
        when(info.getTunnelFailed()).thenReturn(failed);
        when(info.getConsecutiveFailures()).thenReturn(consecutiveFailures);
        when(info.getExpiration()).thenReturn(expiration);
        when(info.getLength()).thenReturn(length);
        // must be stubbed: the gate dereferences it, and an unstubbed mock
        // returns null rather than a default enum constant
        when(info.getTestStatus()).thenReturn(status);
        return info;
    }

    @Test
    public void testCleanTunnelPasses() {
        assertTrue(TunnelPool.passesScanGates(info(false, 0, NOW + 1000, 3), NOW, false));
    }

    @Test
    public void testFailedTunnelRejected() {
        assertFalse(TunnelPool.passesScanGates(info(true, 0, NOW + 1000, 3), NOW, false));
    }

    @Test
    public void testAtMaxConsecutiveFailuresPasses() {
        // strict >: the cap itself is still tolerated
        assertTrue(TunnelPool.passesScanGates(info(false, 3, NOW + 1000, 3), NOW, false));
    }

    @Test
    public void testOverMaxConsecutiveFailuresRejected() {
        assertFalse(TunnelPool.passesScanGates(info(false, 4, NOW + 1000, 3), NOW, false));
    }

    @Test
    public void testExpiredTunnelRejected() {
        assertFalse(TunnelPool.passesScanGates(info(false, 0, NOW, 3), NOW, false));
    }

    @Test
    public void testExpiringTunnelPasses() {
        assertTrue(TunnelPool.passesScanGates(info(false, 0, NOW + 1, 3), NOW, false));
    }

    @Test
    public void testSingleHopRejectedOnFirstPass() {
        assertFalse(TunnelPool.passesScanGates(info(false, 0, NOW + 1000, 1), NOW, true));
    }

    @Test
    public void testSingleHopAllowedOnSecondPass() {
        assertTrue(TunnelPool.passesScanGates(info(false, 0, NOW + 1000, 1), NOW, false));
    }

    @Test
    public void testMultiHopAllowedOnFirstPass() {
        assertTrue(TunnelPool.passesScanGates(info(false, 0, NOW + 1000, 2), NOW, true));
    }

    @Test
    public void testGateOrderShortCircuits() {
        // failed + expired: the failed check wins, no exception from stale fields
        assertFalse(TunnelPool.passesScanGates(info(true, 0, NOW - 1, 3), NOW, false));
    }

    /**
     * <p>A tunnel marked by setTestFailing() can have _failures == 0, so the
     * status has to be consulted directly. Both marked states are ineligible.
     */
    @Test
    public void testMarkedTunnelsRejectedRegardlessOfFailureCount() {
        assertFalse(TunnelPool.passesScanGates(
                info(false, 0, NOW + 1000, 3, TunnelTestStatus.FAILING), NOW, false));
        assertFalse(TunnelPool.passesScanGates(
                info(false, 0, NOW + 1000, 3, TunnelTestStatus.FAILED), NOW, false));
    }

    /** <p>A dead tunnel must stay rejected even at the tolerated failure count. */
    @Test
    public void testDeadTunnelRejectedAtToleranceBoundary() {
        // 3 consecutive failures is the cap the count check still tolerates
        assertTrue(TunnelPool.passesScanGates(info(false, 3, NOW + 1000, 3), NOW, false));
        // but a FAILED status is terminal regardless of that count
        assertFalse(TunnelPool.passesScanGates(
                info(false, 3, NOW + 1000, 3, TunnelTestStatus.FAILED), NOW, false));
    }

    /** <p>Only the marked states are excluded; the rest remain scannable. */
    @Test
    public void testUnmarkedStatusesRemainEligible() {
        for (TunnelTestStatus ts : new TunnelTestStatus[] {
                TunnelTestStatus.GOOD, TunnelTestStatus.UNTESTED,
                TunnelTestStatus.TESTING, TunnelTestStatus.TOO_SLOW,
                TunnelTestStatus.OVER_BUDGET}) {
            assertTrue(ts.name(), TunnelPool.passesScanGates(
                    info(false, 0, NOW + 1000, 3, ts), NOW, false));
        }
    }

    /**
     * <p>A tunnel is held out of the scan for a lost session only when the session was
     * there at build time and is gone now. A one-hop tunnel has no local hop of ours to
     * lose, an unassigned hop slot is not a lost session, and an unknown build-time
     * snapshot cannot attribute the loss - wrongly excluding a live tunnel is worse than
     * missing a zombie.
     */
    @Test
    public void testOnlyALostSessionIsHeldAside() {
        assertTrue(TunnelPool.localHopSessionGone(3, true, true, false));
        assertFalse("session still up", TunnelPool.localHopSessionGone(3, true, true, true));
        assertFalse("zero hop", TunnelPool.localHopSessionGone(1, true, true, false));
        assertFalse("never had one", TunnelPool.localHopSessionGone(3, false, true, false));
        assertFalse("hop never assigned", TunnelPool.localHopSessionGone(3, true, false, false));
    }

    /**
     * <p>The session-gone tunnel is used only when the scan found nothing else. A
     * backlogged tunnel can carry the send as soon as the backlog drains and the backlog
     * is re-checked on every send, so it is the better draw; and a pool whose every
     * tunnel lost its session still gets one rather than reporting no tunnels at all.
     */
    @Test
    public void testSessionGoneIsOnlyUsedWhenNothingElseWasFound() {
        TunnelInfo backlogged = info(false, 0, NOW + 1000, 3);
        TunnelInfo sessionGone = info(false, 0, NOW + 1000, 4);
        assertSame(sessionGone, TunnelPool.preferSessionGone(null, sessionGone));
        assertNull("a backlogged tunnel with a live session wins",
                   TunnelPool.preferSessionGone(backlogged, sessionGone));
        assertNull("nothing held aside", TunnelPool.preferSessionGone(null, null));
        assertNull("backlogged alone", TunnelPool.preferSessionGone(backlogged, null));
    }
}
