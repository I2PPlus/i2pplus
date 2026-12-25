package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks where {@code SSU2Bitfield.ackRangeLimit} cuts a received ACK block's
 * range list. A block whose ranges reach far below the through count is applied up
 * to the pair that crosses {@code SSU2Bitfield.ACK_BLOCK_SOFT_LIMIT} and dropped
 * beyond it, so the acks a peer needs are kept while the allocation stays bounded.
 * <p>The cut is what keeps a wide block from being refused outright: one of 249
 * ranges spanning 63,241 bits, seen live on 2026-12-25, acks nothing at all if it
 * is dropped whole.
 */
public class AckRangeLimitTest {

    /**
     * <p>Holds the range cases - JUnit builds one instance per test method, and the
     * cases read no state from it.
     */
    public AckRangeLimitTest() {
    }

    /**
     * <p>A block that stays inside the limit is applied in full. Each
     * (255 nacked, 1 acked) pair adds 256 bits to the span, so three pairs reach
     * 1,023 bits below the through count and stop short of the limit.
     */
    @Test
    public void testRangesInsideTheLimitAreAllApplied() {
        assertEquals(3, SSU2Bitfield.ackRangeLimit(100000, 255, pairs(3, 255, 1), 3));
    }

    /**
     * <p>The pair that crosses the limit is kept, so the applied span may overshoot
     * it by one range. Four (255, 1) pairs reach 1,279 bits below the through
     * count, and the fifth is the one that is dropped.
     */
    @Test
    public void testThePairThatCrossesTheLimitIsKept() {
        assertEquals(4, SSU2Bitfield.ackRangeLimit(100000, 255, pairs(5, 255, 1), 5));
    }

    /**
     * <p>Ack-free ranges still count towards the span - a peer that nacks a long
     * run describes it as (255 nacked, 0 acked) pairs, and five of them are 1,275
     * bits, past the limit.
     */
    @Test
    public void testNackOnlyRangesCountTowardsTheLimit() {
        assertEquals(5, SSU2Bitfield.ackRangeLimit(100000, 0, pairs(40, 255, 0), 40));
    }

    /**
     * <p>At least one pair is always applied: a single pair spans at most 255 nacks
     * plus 255 acks, which cannot cross the limit on its own, so a block never
     * decodes to an empty range list.
     */
    @Test
    public void testASinglePairIsAlwaysApplied() {
        assertEquals(1, SSU2Bitfield.ackRangeLimit(100000, 0, pairs(1, 255, 255), 1));
        assertEquals(1, SSU2Bitfield.ackRangeLimit(100000, 255, pairs(1, 255, 255), 1));
    }

    /**
     * <p>A range array of rangeCount pairs of (nack, ack).
     *
     * @param rangeCount the number of pairs to emit, 1 or more
     * @param nacks the nack count of each pair, 0-255
     * @param acks the ack count of each pair, 0-255
     * @return a two-byte-per-pair ACK block body
     */
    private static byte[] pairs(int rangeCount, int nacks, int acks) {
        byte[] rv = new byte[rangeCount * 2];
        for (int i = 0; i < rv.length; i += 2) {
            rv[i] = (byte) nacks;
            rv[i + 1] = (byte) acks;
        }
        return rv;
    }
}
