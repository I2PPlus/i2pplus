package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import java.io.IOException;

import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;

import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests what the receive path accepts once the input has been closed locally.
 *
 * <p>The peer's CLOSE carries the last sequence number and no payload, so an
 * empty packet has to be accepted after we close our own side: refusing it sends
 * ConnectionPacketHandler down its after-close branch, which drops the packet and
 * answers a clean shutdown with a RESET. A packet that carries data is still
 * refused there, and a sequence number jumped past what the receive buffer could
 * hold is refused whichever it is.
 *
 * @since 0.9.72+
 */
public class MessageInputStreamAfterCloseTest {

    private MessageInputStream _in;

    /** <p>Build a stream with generous sizing; the tests only drive block ids. */
    @Before
    public void setUp() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        _in = new MessageInputStream(ctx, 1730, 2048, 1730 * 2048, 2048);
    }

    /** <p>The peer's CLOSE, at the next block with no payload, is accepted. */
    @Test
    public void testEmptyPacketAcceptedAfterLocalClose() {
        _in.messageReceived(0, null);
        _in.close();
        assertTrue("the peer's CLOSE at the next block", _in.canAccept(1, 0));
        assertTrue("a retransmit of a delivered block", _in.canAccept(0, 0));
    }

    /** <p>A packet that carries data is refused once the input is closed. */
    @Test
    public void testDataPacketRefusedAfterLocalClose() {
        _in.messageReceived(0, null);
        _in.close();
        assertFalse(_in.canAccept(1, 100));
    }

    /**
     * <p>A stream error closes the input without clearing the blocks held for a gap,
     * so a retransmit of one of those is still accepted and a new block is not.
     */
    @Test
    public void testHeldBlockStillAcceptedAfterStreamError() throws IOException {
        _in.messageReceived(0, null);
        // block 1 is the gap, block 2 is held out of order
        _in.messageReceived(2, new ByteArray(new byte[10]));
        _in.streamErrorOccurred(new IOException("test"));
        assertTrue("retransmit of the block still held", _in.canAccept(2, 10));
        assertFalse("a block we have never seen", _in.canAccept(3, 10));
        assertTrue("an empty packet at the next block", _in.canAccept(3, 0));
    }

    /**
     * <p>Closing the input does not lift the gap bound: an empty packet jumped far
     * ahead is refused, so it cannot move the high-water mark the ACKs report.
     */
    @Test
    public void testWildEmptyPacketStillRefusedAfterLocalClose() {
        _in.messageReceived(0, null);
        _in.close();
        assertFalse(_in.canAccept(1000000, 0));
        assertEquals(0, _in.getHighestBlockId());
    }
}
