package net.i2p.client.streaming.impl;

import net.i2p.data.Destination;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>Pins which inbound SYN the accept path may drop at the door rather than
 * queue it.
 * <p>A hosted destination has one accept queue, shared by every peer connecting to
 * it, and the queue was being filled by SYNs an accept worker would have thrown
 * away anyway: 203,050 SYNs
 * were refused as "queue full" in 12.7 hours while retransmitted duplicates sat
 * in that queue. Dropping one at the door is only safe when the worker would
 * have dropped it too, so the conditions that make a SYN provably redundant
 * are the contract under test - and the cases where they fail are the ones that
 * must still be queued, because a peer waiting on a SYN-ACK cannot be made to
 * wait for the queue to drain.
 */
public class ConnectionHandlerSynRedundancyTest {

    /** <p>Clock used for every case; the throttle decision is relative to it. */
    private static final long NOW = 1_764_000_000_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public ConnectionHandlerSynRedundancyTest() {}

    /**
     * <p>A SYN that names no handshake in the dispatch table is a fresh
     * handshake: it has to be queued and accepted.
     */
    @Test
    public void aSynForNoExistingConnectionIsQueued() {
        assertFalse(ConnectionHandler.synIsRedundant(null, mock(Destination.class), NOW));
    }

    /**
     * <p>A SYN naming someone else's handshake is not this one's duplicate - the
     * stream ids collide, the peers do not - and the worker's own check requires
     * the peer to match before it treats a SYN as a retransmit.
     */
    @Test
    public void aSynFromAnotherPeerIsQueued() {
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(mock(Destination.class));
        when(existing.shouldResendSynAck(NOW)).thenReturn(false);
        assertFalse(ConnectionHandler.synIsRedundant(existing, mock(Destination.class), NOW));
    }

    /**
     * <p>The peer owns the handshake but is owed another SYN-ACK: queue the SYN,
     * because dropping it here would stall a handshake that the throttle says is
     * still being answered.
     */
    @Test
    public void aSynOwningASendIsQueued() {
        Destination peer = mock(Destination.class);
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(peer);
        when(existing.shouldResendSynAck(NOW)).thenReturn(true);
        assertFalse(ConnectionHandler.synIsRedundant(existing, peer, NOW));
    }

    /**
     * <p>The case the door guard exists for: the handshake is already answered,
     * the throttle says no re-send is due, and an accept worker would reach that
     * same conclusion after dequeuing it.
     */
    @Test
    public void aDuplicateWithNoSendDueIsDropped() {
        Destination peer = mock(Destination.class);
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(peer);
        when(existing.shouldResendSynAck(NOW)).thenReturn(false);
        when(existing.handshakeAbandoned(NOW)).thenReturn(false);
        assertTrue(ConnectionHandler.synIsRedundant(existing, peer, NOW));
    }

    /**
     * <p>The re-send cap is spent and the peer has sent nothing but SYNs for its
     * whole connect window, so the worker's job on this SYN is not to answer it but
     * to close the handshake and free the dispatch-table entry and stream id it
     * holds. Dropping it at the door would keep that entry alive until the
     * inactivity action sent a keepalive and re-armed the timer - the cost the
     * close exists to avoid.
     */
    @Test
    public void anAbandonedHandshakeIsQueuedToBeClosed() {
        Destination peer = mock(Destination.class);
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(peer);
        when(existing.shouldResendSynAck(NOW)).thenReturn(false);
        when(existing.handshakeAbandoned(NOW)).thenReturn(true);
        assertFalse(ConnectionHandler.synIsRedundant(existing, peer, NOW));
    }

    /**
     * <p>A SYN naming no sender cannot be matched to a handshake at all, so it is
     * never called redundant here - it is dropped for that reason elsewhere, and
     * counted there.
     */
    @Test
    public void aSynNamingNoSenderIsQueued() {
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(mock(Destination.class));
        assertFalse(ConnectionHandler.synIsRedundant(existing, null, NOW));
    }

    /**
     * <p>A half-torn-down handshake has no remote peer to compare against; a SYN
     * naming it is not proven redundant and must not be dropped on identity
     * alone.
     */
    @Test
    public void aConnectionWithoutAPeerDoesNotDropTheSyn() {
        Connection existing = mock(Connection.class);
        when(existing.getRemotePeer()).thenReturn(null);
        assertFalse(ConnectionHandler.synIsRedundant(existing, mock(Destination.class), NOW));
    }
}
