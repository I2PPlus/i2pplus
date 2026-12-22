package net.i2p.router.transport.ntcp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

import net.i2p.router.transport.ntcp.NTCPConnection;

/**
 * <p>Unit tests for the failsafe-scan decisions extracted from
 * {@link EventPumper#doFailsafeCheck}:
 * {@link EventPumper#getIdleExpire(NTCPConnection, boolean, long)},
 * {@link EventPumper#isIdleExpired(NTCPConnection, long, long)},
 * {@link EventPumper#holdsIdleHop(boolean, int)} and
 * {@link EventPumper#closeIdleOrSendRouterInfo(NTCPConnection, long, long, long, boolean)}.
 * Pins the exact timeout branching (disposable handshakes get the short
 * MAY_DISCON_TIMEOUT when the router is at capacity, everything else the
 * capacity-adjusted window), the idle-close vs. RouterInfo re-announce split, and the
 * guard that keeps an idle connection to a peer carrying one of our tunnels while the
 * transport has a slot free - so capacity pressure drains dead handshakes and idle
 * strangers without taking our own tunnels down with them.
 *
 * @since 0.9.71+
 */
public class EventPumperDecisionTest {

    private static final long MAY_DISCON_TIMEOUT = 10 * 1000L;
    private static final long RI_STORE_INTERVAL = 29 * 60 * 1000L;
    private static final long NOW = 1000 * 60 * 1000L;

    /**
     * <p>A barely-communicative disposable inbound connection (may disconnect, no
     * traffic) under no spare capacity is the archetypal dead handshake: it gets
     * the short timeout so a flood of broken connections frees capacity quickly.
     */
    @Test
    public void testDisposableInboundNoCapacityGetsShortTimeout() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.isInbound()).thenReturn(true);
        when(con.getMayDisconnect()).thenReturn(true);
        when(con.getMessagesReceived()).thenReturn(0);
        when(con.getMessagesSent()).thenReturn(0);
        assertEquals(MAY_DISCON_TIMEOUT, EventPumper.getIdleExpire(con, false, 11 * 60 * 1000L));
    }

    /**
     * <p>An outbound connection with no traffic is disposable regardless of capacity
     * pressure - the outbound side was an orphaned attempt and can always go.
     */
    @Test
    public void testDisposableOutboundAlwaysShort() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.isInbound()).thenReturn(false);
        when(con.getMayDisconnect()).thenReturn(true);
        when(con.getMessagesReceived()).thenReturn(0);
        when(con.getMessagesSent()).thenReturn(1);
        assertEquals(MAY_DISCON_TIMEOUT, EventPumper.getIdleExpire(con, true, 11 * 60 * 1000L));
    }

    /**
     * <p>Inbound under spare capacity, or any connection that has actually exchanged
     * messages, is NOT disposable and keeps the capacity-adjusted window.
     */
    @Test
    public void testEstablishedConnectionKeepsWindow() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.isInbound()).thenReturn(true);
        when(con.getMayDisconnect()).thenReturn(true);
        when(con.getMessagesReceived()).thenReturn(3);
        when(con.getMessagesSent()).thenReturn(2);
        assertEquals(9 * 60 * 1000L, EventPumper.getIdleExpire(con, false, 9 * 60 * 1000L));
    }

    /**
     * <p>An inbound disposable connection under spare capacity is given the benefit
     * of the doubt and keeps the normal window instead of the short timeout.
     */
    @Test
    public void testDisposableInboundWithCapacityKeepsWindow() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.isInbound()).thenReturn(true);
        when(con.getMayDisconnect()).thenReturn(true);
        when(con.getMessagesReceived()).thenReturn(0);
        when(con.getMessagesSent()).thenReturn(0);
        long expireWindow = 11 * 60 * 1000L;
        assertEquals(expireWindow, EventPumper.getIdleExpire(con, true, expireWindow));
    }

    /**
     * <p>A connection idle past its timeout is terminated; the closure is reported
     * so the failsafe scan can count it.
     */
    @Test
    public void testIdleConnectionClosed() {
        NTCPConnection con = mock(NTCPConnection.class);
        long lastActive = NOW - 60 * 1000L;
        when(con.getLastActiveTime()).thenReturn(lastActive);
        when(con.getEstablishedOn()).thenReturn(0L);
        assertTrue(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L, 5 * 1000L));
        verify(con).sendTerminationAndClose();
        verify(con, never()).sendOurRouterInfo(anyBoolean());
    }

    /**
     * <p>A still-active connection with no established-on timestamp stays open and
     * does nothing else.
     */
    @Test
    public void testActiveUnestablishedStaysOpen() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW - 1);
        when(con.getEstablishedOn()).thenReturn(0L);
        assertFalse(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L, 5 * 1000L));
        verify(con, never()).sendTerminationAndClose();
        verify(con, never()).sendOurRouterInfo(anyBoolean());
    }

    /**
     * <p>An established connection whose uptime has just crossed the re-announce
     * interval gets its RouterInfo pushed (the band is one failsafe slab wide,
     * so re-announce happens roughly once per interval per connection).
     */
    @Test
    public void testEstablishedRouterInfoDue() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW);
        long estab = NOW - RI_STORE_INTERVAL;
        when(con.getEstablishedOn()).thenReturn(estab);
        assertFalse(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L, 5 * 1000L));
        verify(con, never()).sendTerminationAndClose();
        verify(con).sendOurRouterInfo(false);
    }

    /**
     * <p>An established connection that is past the interval but inside the gap
     * between announce bands is left alone: no close, no re-announce.
     */
    @Test
    public void testEstablishedRouterInfoGapSkipped() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW);
        long estab = NOW - RI_STORE_INTERVAL - (10 * 60 * 1000L);
        when(con.getEstablishedOn()).thenReturn(estab);
        assertFalse(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L, 5 * 1000L));
        verify(con, never()).sendTerminationAndClose();
        verify(con, never()).sendOurRouterInfo(anyBoolean());
    }

    /**
     * <p>An idle connection to a peer carrying one of our tunnels is kept while the
     * transport still has a slot free. Closing it does not end the tunnel - a tunnel is
     * a crypto path above the transport - it leaves a tunnel the pool still counts and
     * can no longer send through, with no way to repair it but a replacement build.
     */
    @Test
    public void testIdleHopHeldWhileSlotsFree() {
        assertTrue(EventPumper.holdsIdleHop(true, 1));
        assertTrue(EventPumper.holdsIdleHop(true, 500));
    }

    /**
     * <p>At or past the transport's own connection limit the guard gives up and the idle
     * rule runs unchanged, so keeping hops can never overrun the cap. Zero free slots
     * and a negative count (the limit moved under the pass) both close.
     */
    @Test
    public void testIdleHopClosedAtTheConnectionLimit() {
        assertFalse(EventPumper.holdsIdleHop(true, 0));
        assertFalse(EventPumper.holdsIdleHop(true, -1));
    }

    /**
     * <p>A peer we hold no tunnel through is ordinary housekeeping and is closed as
     * before, however much capacity is spare.
     */
    @Test
    public void testIdleStrangerStillClosed() {
        assertFalse(EventPumper.holdsIdleHop(false, 500));
        assertFalse(EventPumper.holdsIdleHop(false, 0));
    }

    /**
     * <p>The idle test is the one the caller needs before it asks the pools anything:
     * a connection exactly at its timeout is not yet expired, matching the strict
     * comparison the close path has always used.
     */
    @Test
    public void testIdleExpiryBoundary() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW - 30 * 1000L);
        assertFalse(EventPumper.isIdleExpired(con, NOW, 30 * 1000L));
        when(con.getLastActiveTime()).thenReturn(NOW - 30 * 1001L);
        assertTrue(EventPumper.isIdleExpired(con, NOW, 30 * 1000L));
    }

    /**
     * <p>A held idle connection is not terminated, and it is not skipped either: the
     * RouterInfo re-announce is due on the connection's uptime, not on its last
     * activity, and the peers kept open for the sake of our tunnels are exactly the
     * peers routing our traffic.
     */
    @Test
    public void testHeldIdleConnectionStillReAnnounces() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW - 60 * 1000L);
        when(con.getEstablishedOn()).thenReturn(NOW - RI_STORE_INTERVAL);
        assertFalse(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L,
                                                          5 * 1000L, true));
        verify(con, never()).sendTerminationAndClose();
        verify(con).sendOurRouterInfo(false);
    }

    /**
     * <p>Holding is not a licence to keep an idle connection past the transport's
     * limit: with the guard off the same connection is terminated, which is the
     * behaviour every pre-existing case above pins.
     */
    @Test
    public void testIdleConnectionClosedWhenNotHeld() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getLastActiveTime()).thenReturn(NOW - 60 * 1000L);
        when(con.getEstablishedOn()).thenReturn(NOW - RI_STORE_INTERVAL);
        assertTrue(EventPumper.closeIdleOrSendRouterInfo(con, NOW, 30 * 1000L,
                                                         5 * 1000L, false));
        verify(con).sendTerminationAndClose();
        verify(con, never()).sendOurRouterInfo(anyBoolean());
    }

    /**
     * <p>A half-open connection has no RouterIdentity yet, so there is no peer to look
     * for in the pools' hop set and nothing to hold: it is never a hop.
     */
    @Test
    public void testUnknownPeerHasNoHash() {
        NTCPConnection con = mock(NTCPConnection.class);
        when(con.getRemotePeer()).thenReturn(null);
        assertNull(EventPumper.remoteHash(con));
    }
}
