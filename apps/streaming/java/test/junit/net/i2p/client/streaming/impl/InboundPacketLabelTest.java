package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for {@link ConnectionPacketHandler#inboundPacketLabel}, the word the
 * inbound-packet row uses for a packet.
 * <p>The row is the only place a packet that carries a sequence number and no payload is
 * described as anything at all: {@link Packet#formatInline()} prints the flags and adds
 * the payload size only when there is one, so a label that calls such a packet an ACK is
 * the whole record of a state it never was in.
 */
public class InboundPacketLabelTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each one;
     * the class carries no state at all - every case calls the static label directly.
     *
     * @since 0.9.72+
     */
    public InboundPacketLabelTest() {}

    /** <p>A packet that named a block, held nothing, and was not new - a CLOSE retransmit. */
    @Test
    public void aDuplicateWithASequenceNumberIsNotAnAck() {
        String label = ConnectionPacketHandler.inboundPacketLabel(true, false, 7, false, 0);
        assertEquals("Duplicate empty packet", label);
        assertFalse("a packet with a sequence number is never an ACK",
                    label.contains("ACK-only"));
    }

    /** <p>Sequence 0 and no payload is the one packet that really is an ACK. */
    @Test
    public void aPacketWithNoSequenceNumberAndNoPayloadIsAnAck() {
        assertEquals("ACK-only packet",
                     ConnectionPacketHandler.inboundPacketLabel(true, false, 0, false, 0));
    }

    /**
     * <p>Sequence 0 carrying payload still goes down the duplicate path in the handler -
     * it is only the pair of no sequence number and no payload that sets the ack-only
     * flag - so the label has to agree with that, not with the sequence number alone.
     */
    @Test
    public void aPacketWithPayloadIsADuplicateWhateverTheSequenceNumber() {
        assertEquals("Duplicate packet",
                     ConnectionPacketHandler.inboundPacketLabel(true, false, 0, false, 120));
        assertEquals("Duplicate packet",
                     ConnectionPacketHandler.inboundPacketLabel(true, false, 9, false, 120));
    }

    /** <p>A SYN names a block of its own, so a repeated SYN is a duplicate, not an ACK. */
    @Test
    public void aRepeatedSynIsADuplicate() {
        assertEquals("Duplicate empty packet",
                     ConnectionPacketHandler.inboundPacketLabel(true, false, 0, true, 0));
    }

    /** <p>Being new outranks the payload test - a new empty block is still a new packet. */
    @Test
    public void aNewPacketIsNamedNew() {
        assertEquals("New packet",
                     ConnectionPacketHandler.inboundPacketLabel(true, true, 3, false, 0));
    }

    /**
     * <p>Arriving before the SYN outranks everything: the handler will not ACK it, so
     * calling it new or a duplicate would both be wrong.
     */
    @Test
    public void beforeTheSynIsNamedForWhatItIs() {
        assertEquals("Non-SYN packet before the SYN",
                     ConnectionPacketHandler.inboundPacketLabel(false, false, 0, false, 0));
        assertEquals("Non-SYN packet before the SYN",
                     ConnectionPacketHandler.inboundPacketLabel(false, false, 40, false, 500));
    }

    /**
     * <p>Every label is a segment value on a row that already carries the stream pair and
     * the sequence, so none of them may repeat those or run past the house line length.
     */
    @Test
    public void everyLabelIsShortEnoughForTheRow() {
        String[] labels = {"Non-SYN packet before the SYN", "New packet",
                           "Duplicate empty packet", "ACK-only packet", "Duplicate packet"};
        for (String label : labels) {
            assertTrue("label over 30: " + label, label.length() <= 30);
            assertTrue("no sequence number in the label: " + label,
                       !label.matches(".*\\d.*"));
        }
    }
}
