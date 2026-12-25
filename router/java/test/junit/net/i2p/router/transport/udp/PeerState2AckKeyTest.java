package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the key that identifies a received ACK block, so a repeat of the
 * same block is skipped and a different block never is.
 */
public class PeerState2AckKeyTest {

    /**
     * <p>Holds the key cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public PeerState2AckKeyTest() {
    }

    /**
     * <p>The same block keys the same, so the duplicate check in gotACK() can
     * skip it. A retransmitted packet carries its ACK block again unchanged, and
     * that is the repeat the check exists for.
     */
    @Test
    public void testSameBlockKeysTheSame() {
        byte[] ranges = {0, 3, 5, 1};
        long k1 = PeerState2.ackKey(1000, 4, ranges);
        long k2 = PeerState2.ackKey(1000, 4, ranges);
        assertEquals(k1, k2);
        // an equal array, as it arrives again in a fresh packet
        assertEquals(k1, PeerState2.ackKey(1000, 4, new byte[] {0, 3, 5, 1}));
    }

    /**
     * <p>Two blocks differing only past byte 31 of the ranges are different
     * blocks. The key this replaces hashed the ranges with a helper that reads
     * only the first 32 bytes of a longer array, so the second of these looked
     * like the first and its acknowledgements were thrown away.
     */
    @Test
    public void testRangesDifferingPastTheFirst32BytesDiffer() {
        byte[] one = new byte[40];
        one[0] = 1;
        byte[] two = new byte[40];
        two[0] = 1;
        two[39] = 9;
        assertNotEquals(PeerState2.ackKey(7, 20, one), PeerState2.ackKey(7, 20, two));
        // and at every other position past the truncation point
        for (int i = 32; i < 40; i++) {
            byte[] mod = new byte[40];
            mod[i] = 1;
            assertNotEquals("byte " + i, PeerState2.ackKey(7, 20, new byte[40]),
                            PeerState2.ackKey(7, 20, mod));
        }
    }

    /**
     * <p>Every range byte counts, including the first ones - a range list is a
     * sequence of ack/nack lengths, so one byte changed is a different set of
     * acknowledgements.
     */
    @Test
    public void testEveryRangeByteCounts() {
        for (int i = 0; i < 40; i++) {
            byte[] mod = new byte[40];
            mod[i] = 1;
            assertNotEquals("byte " + i, PeerState2.ackKey(7, 20, new byte[40]),
                            PeerState2.ackKey(7, 20, mod));
        }
    }

    /**
     * <p>The through count is part of the block: it says which packet number the
     * ranges start from, so two blocks with the same ranges but different
     * through counts acknowledge different packets. The key this replaces kept
     * only the low eight bits of it.
     */
    @Test
    public void testThroughCountCountsInFull() {
        byte[] ranges = {2, 2};
        assertNotEquals(PeerState2.ackKey(100, 4, ranges), PeerState2.ackKey(101, 4, ranges));
        assertNotEquals(PeerState2.ackKey(100, 4, ranges), PeerState2.ackKey(356, 4, ranges));
        assertNotEquals(PeerState2.ackKey(100, 4, ranges), PeerState2.ackKey(100 + 256, 4, ranges));
        assertNotEquals(PeerState2.ackKey(1, 4, ranges), PeerState2.ackKey(0x1_0000_0000L, 4, ranges));
        assertNotEquals(PeerState2.ackKey(0, 4, ranges), PeerState2.ackKey(0xFFFFFF00L, 4, ranges));
    }

    /**
     * <p>The ACK count below the through count is part of the block as well, and
     * so is the presence of any ranges at all.
     */
    @Test
    public void testAckCountAndRangesPresenceCount() {
        assertNotEquals(PeerState2.ackKey(500, 3, null), PeerState2.ackKey(500, 4, null));
        assertNotEquals(PeerState2.ackKey(500, 3, new byte[] {1, 1}), PeerState2.ackKey(500, 3, null));
        // a longer range list with the same prefix is a different block
        assertNotEquals(PeerState2.ackKey(500, 3, new byte[] {1, 1}),
                        PeerState2.ackKey(500, 3, new byte[] {1, 1, 0, 0}));
    }

    /**
     * <p>Blocks a peer might really send us in one session - a sliding through
     * count over a fixed range pattern - must not collide, or the check drops a
     * live block and retransmits packets for nothing.
     */
    @Test
    public void testSlidingWindowDoesNotCollide() {
        long prev = -1;
        for (long thru = 1; thru <= 20000; thru++) {
            byte[] ranges = new byte[64];
            ranges[0] = (byte) (thru & 0xff);
            long key = PeerState2.ackKey(thru, 12, ranges);
            assertNotEquals("collision at " + thru, prev, key);
            prev = key;
        }
    }
}
