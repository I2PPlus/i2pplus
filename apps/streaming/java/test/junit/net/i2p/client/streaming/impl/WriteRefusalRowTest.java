package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.data.ByteArray;

/**
 * <p>Tests how a write the send queue did not accept is described: the wait that
 * ended, and the packet it was waiting on, both in the form the caller's row renders.
 *
 * <p>They did not use to be. The exception carried {@code ws.toString()}, and the
 * status <em>is</em> the packet whenever the data reached the queue, so the whole
 * packet report - stream pair and sequence number in brackets, flags, payload size,
 * delivery score, with continuation lines of its own - landed in the middle of the
 * caller's message. A live router rendered 169 characters for one row about a send
 * that never went into the queue, with the caller's own segments carried onto the
 * packet's lines, and the same row printed "Waiting up to -1ms" for a wait that has
 * no limit at all.
 *
 * @since 0.9.72+
 */
public class WriteRefusalRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Builds nothing - both helpers under test are statics of
     * {@link MessageOutputStream} and their inputs are passed in as arguments.
     */
    public WriteRefusalRowTest() {
    }

    /**
     * <p>A packet with a payload, the two stream IDs set, and the sequence number
     * the description deliberately leaves out.
     *
     * @param payload how many payload bytes the packet carries
     * @return the packet, non-null
     */
    private static PacketLocal packet(int payload) {
        PacketLocal pkt = new PacketLocal(I2PAppContext.getGlobalContext(), null,
                                          (I2PSession) null);
        pkt.setReceiveStreamId(0x1234_5678L);
        pkt.setSendStreamId(0x9ABC_DEF0L);
        pkt.setSequenceNum(10_088);
        if (payload > 0) {
            ByteArray ba = new ByteArray(new byte[payload]);
            ba.setValid(payload);
            pkt.setPayload(ba);
        }
        return pkt;
    }

    /**
     * <p>A wait with no limit is said as no limit. The old row printed the
     * configured value, and that value is -1 or 0 for "wait indefinitely", so the
     * log said {@code Waiting up to -1ms} - a negative duration, and one the reader
     * cannot tell apart from a timeout that has already passed.
     */
    @Test
    public void noLimitIsNotANegativeWait() {
        assertEquals("No time limit", MessageOutputStream.waitLimit(0));
        assertEquals("No time limit", MessageOutputStream.waitLimit(-1));
    }

    /** <p>A real limit is a duration, in the unit the duration formatter picks. */
    @Test
    public void aRealLimitCarriesItsUnit() {
        assertEquals("Up to 5s", MessageOutputStream.waitLimit(5_000));
        assertEquals("Up to 250ms", MessageOutputStream.waitLimit(250));
    }

    /**
     * <p>The refused write names the stream and the size, and nothing else: the
     * full packet report runs to a dozen segments and its own continuation lines,
     * and it is what the streaming layer's DEBUG rows print when the packet's
     * delivery score matters.
     */
    @Test
    public void refusedWriteNamesTheStreamAndTheSize() {
        String desc = MessageOutputStream.describePacket(packet(1_812));
        assertTrue(desc, desc.startsWith("Packet [Stream "));
        assertTrue(desc, desc.contains(" * Data: 1812 bytes"));
        assertFalse("no line break in a caller's segment: " + desc, desc.contains("\n"));
        assertFalse("the sequence number belongs to the full report: " + desc,
                    desc.contains("Sequence"));
    }

    /**
     * <p>A status that is not a packet has no identity to name. The old code
     * concatenated {@code toString()} regardless, so a dummy status wrote its class
     * name and hash into the message - an identifier where a description belongs.
     */
    @Test
    public void aStatusThatIsNotAPacketNamesNothing() {
        assertEquals("", MessageOutputStream.describePacket(null));
        assertEquals("", MessageOutputStream.describePacket(new MessageOutputStream.WriteStatus() {
            public void waitForCompletion(int maxWaitMs) {
            }

            public void waitForAccept(int maxWaitMs) {
            }

            public boolean writeAccepted() {
                return false;
            }

            public boolean writeFailed() {
                return true;
            }
        }));
    }

    /**
     * <p>The bullet form puts the same packet on its own row, and says nothing at
     * all when there is no packet - a bare bullet renders as a wasted row.
     */
    @Test
    public void packetClauseCarriesItsOwnBullet() {
        String clause = MessageOutputStream.packetClause(packet(1_812));
        assertTrue(clause, clause.startsWith("\n* Packet [Stream "));
        assertTrue(clause, clause.contains(" * Data: 1812 bytes"));
        assertEquals("", MessageOutputStream.packetClause(null));
    }

    /**
     * <p>The row the caller writes has to fit the log page. This is the measured
     * 169-character row: the caller's reason, then the packet, on one line.
     */
    @Test
    public void theReasonLineFitsTheLogPage() {
        String row = "* Reason: Write not accepted into the queue: " +
                     MessageOutputStream.describePacket(packet(1_812));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }
}
