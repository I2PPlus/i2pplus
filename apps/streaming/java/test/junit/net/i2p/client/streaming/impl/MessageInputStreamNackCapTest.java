package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import net.i2p.I2PAppContext;

import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests the NACK list cap.
 *
 * <p>The NACK count on the wire is a single byte, so a list longer than
 * {@link Packet#MAX_NACKS} wraps the count (300 becomes 44) and the receiver
 * mis-parses the remaining NACK bytes as options or payload and drops the
 * ACK. Generation ({@link MessageInputStream#getNacksLocked()}) and the
 * write path both cap at 255, keeping the lowest (head-of-line) gaps the
 * sender's recovery acts on first. Acceptance is bounded by the same number the
 * scan is: {@link MessageInputStream#canAccept(long, int)} refuses a block
 * further ahead than the receive buffer could hold blocks, a packet that carries
 * nothing included, so a peer that jumps the sequence number does not turn every
 * ACK into a full-window list in the first place.
 *
 * @since 0.9.72+
 */
public class MessageInputStreamNackCapTest {

    private MessageInputStream _in;

    /** <p>Build a stream with generous sizing; the tests only drive block ids. */
    @Before
    public void setUp() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        _in = new MessageInputStream(ctx, 1730, 2048, 1730 * 2048, 2048);
    }

    /** <p>Below the cap the list is returned whole, in ascending order. */
    @Test
    public void testUnderCapReturnsAll() {
        // block ids start at 0 (the SYN's block)
        _in.messageReceived(0, null);
        for (long id = 1; id <= 100; id++) {
            if (id == 5 || id == 50)
                continue; // the two gaps
            _in.messageReceived(id, null);
        }
        long[] nacks = _in.getNacksLocked();
        // the scan is exclusive of the highest block, so 100 is not listed
        assertEquals(2, nacks.length);
        assertEquals(5, nacks[0]);
        assertEquals(50, nacks[1]);
    }

    /** <p>Above the cap the list is truncated at MAX_NACKS, lowest gaps first. */
    @Test
    public void testOverCapKeepsLowest() {
        _in.messageReceived(0, null);
        // ids 1..1000 with every third one missing -> 332 gaps, far over the cap
        for (long id = 1; id <= 1000; id++) {
            if (id % 3 == 0)
                continue;
            _in.messageReceived(id, null);
        }
        long[] nacks = _in.getNacksLocked();
        assertEquals(Packet.MAX_NACKS, nacks.length);
        assertEquals(3, nacks[0]);
        assertEquals(6, nacks[1]);
        assertEquals(9, nacks[2]);
        for (int i = 1; i < nacks.length; i++)
            assertTrue("ascending", nacks[i] > nacks[i - 1]);
    }

    /** <p>Exactly at the cap: no truncation, full list returned. */
    @Test
    public void testExactlyAtCap() {
        // ids 0 and the odd ids 1..511 -> gaps 2,4,...,510 = 255, exactly MAX_NACKS
        _in.messageReceived(0, null);
        for (long id = 1; id <= 511; id += 2)
            _in.messageReceived(id, null);
        long[] nacks = _in.getNacksLocked();
        assertEquals(Packet.MAX_NACKS, nacks.length);
        assertEquals(2, nacks[0]);
        assertEquals(510, nacks[nacks.length - 1]);
    }

    /**
     * <p>A peer that jumps the sequence number must not turn every ACK into a
     * full-window scan under the data lock. The scan stops at the most blocks the
     * receive buffer could hold at all, so it reports the gaps in that range and
     * no more.
     */
    @Test
    public void testScanBoundedByTheReceiveBuffer() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        // a buffer that holds 16 blocks
        MessageInputStream in = new MessageInputStream(ctx, 1730, 2048, 1730 * 16, 2048);
        in.messageReceived(0, null);
        in.messageReceived(100000, null);      // a wild jump
        long[] nacks = in.getNacksLocked();
        assertEquals(17, nacks.length);
        assertEquals(1, nacks[0]);
        assertEquals(17, nacks[nacks.length - 1]);
    }

    /**
     * <p>The same bound is applied on the way in, so a wild sequence number is
     * refused with one comparison instead of being queued and then scanned for.
     */
    @Test
    public void testWildSequenceNumberRefused() {
        // this stream's buffer holds 2048 blocks
        assertTrue(_in.canAccept(100, 100));
        assertFalse(_in.canAccept(1000000, 100));
        assertTrue(_in.canAccept(2048, 100));
    }

    /**
     * <p>A packet that carries nothing is bound the same way. It is not buffered, so
     * it needs no room, but it still moves the high-water mark, and every ACK we
     * send after it reports that we have received through wherever it jumped to.
     */
    @Test
    public void testWildEmptyPacketRefused() {
        assertFalse(_in.canAccept(1000000, 0));
        assertTrue(_in.canAccept(2048, 0));
        assertTrue(_in.canAccept(100, 0));
    }

    /**
     * <p>The bound is measured from the highest block delivered, not the highest one
     * received, so a peer cannot ratchet it forward: a far-ahead block raises the
     * received mark without filling the gap under it, and the next jump is refused
     * against the same anchor.
     */
    @Test
    public void testTheBoundDoesNotFollowThePeerForward() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        // a buffer that holds 16 blocks, so the bound is 17 IDs ahead
        MessageInputStream in = new MessageInputStream(ctx, 1730, 2048, 1730 * 16, 2048);
        in.messageReceived(0, null);
        assertTrue("one jump to the bound", in.canAccept(17, 0));
        in.messageReceived(17, null);
        assertEquals(17, in.getHighestBlockId());
        assertEquals("the jump left a gap under it", 0, in.getHighestReadyBlockId());
        // 17 past the highest received would be 34, and would be accepted if the
        // bound followed the peer; the anchor stays at the delivered block, so
        // anything past 0 + 17 is refused however far the peer has jumped.
        assertFalse(in.canAccept(34, 0));
        assertFalse("one past the bound, measured from the delivered block", in.canAccept(18, 0));
    }

    /**
     * <p>A refused empty packet leaves the high-water mark where it was, so the ACKs
     * sent afterwards report no gap and NACK nothing.
     */
    @Test
    public void testRefusedEmptyPacketLeavesTheAcksAlone() {
        _in.messageReceived(0, null);
        assertFalse(_in.canAccept(1000000, 0));
        assertEquals(0, _in.getHighestBlockId());
        assertEquals(0, _in.getNacksLocked().length);
    }

    /**
     * <p>What empty packets are for still passes: a CLOSE at the next block, and a
     * retransmit of a block already delivered.
     */
    @Test
    public void testEmptyPacketsInSequenceAccepted() {
        _in.messageReceived(0, null);
        assertTrue("the next block, empty - a CLOSE", _in.canAccept(1, 0));
        assertTrue("a retransmit of a delivered block", _in.canAccept(0, 0));
    }
}
