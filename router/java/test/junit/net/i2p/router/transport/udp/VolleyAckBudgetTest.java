package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

/**
 * <p>Checks how much of a volley packet the fragment packer is allowed to fill,
 * and that what it leaves over is enough for the builder to add an ACK block.
 * <p>A packet with no room left after its fragments carries no acknowledgements,
 * and volley packets are most of what this router sends, so the peer retransmits
 * messages that were already received.
 */
public class VolleyAckBudgetTest {

    /** <p>Payload of one SSU2 data packet at MTU 1484 over IPv4. */
    private static final int DATA_V4_1484 = 1484 - 20 - 8 - 16;

    /** <p>Payload of one SSU2 data packet at the smallest MTU, over IPv4. */
    private static final int DATA_MIN = PeerState2.MIN_MTU - 20 - 8 - 16;

    /**
     * <p>Holds the budget cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public VolleyAckBudgetTest() {
    }

    /**
     * <p>With acknowledgements owed, the packer keeps back exactly the smallest
     * ACK block, so the builder's own room test passes on what is left over.
     */
    @Test
    public void testRoomIsLeftForTheSmallestAckBlock() {
        PeerState2 peer = peerWithAcks(true);
        int budget = OutboundMessageFragments.volleyBudget(DATA_V4_1484, peer);
        assertEquals(SSU2Payload.BLOCK_HEADER_SIZE + 5, DATA_V4_1484 - budget);
        assertTrue(PacketBuilder2.hasRoomForAckBlock(DATA_V4_1484 - budget));
    }

    /**
     * <p>With nothing to acknowledge, the whole packet is payload - the
     * reservation is not taken from a packet that would carry no ACK block anyway.
     */
    @Test
    public void testNoRoomIsKeptWhenNothingIsToAcknowledge() {
        PeerState2 peer = peerWithAcks(false);
        assertEquals(DATA_V4_1484, OutboundMessageFragments.volleyBudget(DATA_V4_1484, peer));
    }

    /**
     * <p>An SSU v1 peer has no SSU2 ACK blocks to send, so its packets are not
     * shortened for them.
     */
    @Test
    public void testNoRoomIsKeptForAV1Peer() {
        PeerState v1 = mock(PeerState.class);
        assertEquals(DATA_V4_1484, OutboundMessageFragments.volleyBudget(DATA_V4_1484, v1));
    }

    /**
     * <p>At the smallest MTU the reservation still leaves a packet worth sending,
     * and still leaves the builder able to append the block.
     */
    @Test
    public void testTheBudgetHoldsAtTheSmallestMtu() {
        PeerState2 peer = peerWithAcks(true);
        int budget = OutboundMessageFragments.volleyBudget(DATA_MIN, peer);
        assertTrue(budget > 0);
        assertTrue(PacketBuilder2.hasRoomForAckBlock(DATA_MIN - budget));
    }

    /**
     * <p>A session that does or does not owe the peer an ACK block.
     *
     * @param owed whether an ACK block is waiting
     * @return a session state reporting that
     */
    private static PeerState2 peerWithAcks(boolean owed) {
        PeerState2 peer = mock(PeerState2.class);
        when(peer.hasAcksToSend()).thenReturn(Boolean.valueOf(owed));
        return peer;
    }
}
