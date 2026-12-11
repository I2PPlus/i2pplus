package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;

/**
 * <p>What the retransmit pass says about a packet it puts back on the wire.
 *
 * <p>The line ran "Resending packet" at the point the packet is only queued -
 * {@code PacketQueue} has written nothing when {@code enqueue()} returns - and
 * printed the send count as "Sends so far" while reading it before the increment
 * {@code PacketQueue} does on the real write, so the number shown was always one
 * short of the send being described. The direct and paced paths carried the same
 * six-line copy independently, and the paced path - the route most resends take
 * once the immediate burst is past - reported nothing at all.
 *
 * @since 0.9.72+
 */
public class ConnectionResendLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static and take the connection
     * label as an argument, so no connection is needed.
     */
    public ConnectionResendLineTest() {
    }

    /** <p>The connection prefix every line leads with. */
    private static final String LABEL = "From: [aaaaaa] * To: [by7luzwh]";

    /**
     * <p>A packet with something in its own description, so the dump is visible.
     *
     * @param sends sends already made, as {@code PacketQueue} counts them
     * @param sequence the sequence number to carry
     * @return the packet, non-null
     */
    private static PacketLocal packet(int sends, long sequence) {
        PacketLocal pkt = new PacketLocal(I2PAppContext.getGlobalContext(), null, (I2PSession) null);
        pkt.setFlag(Packet.FLAG_CLOSE);
        pkt.setSequenceNum(sequence);
        for (int i = 0; i < sends; i++) {pkt.incrementSends();}
        return pkt;
    }

    /**
     * <p>The line says the packet was queued for another send - an enqueue is not a
     * send, and the old wording claimed one had happened.
     */
    @Test
    public void theLineSaysThePacketWasQueuedNotSent() {
        String line = Connection.resendLine(LABEL, packet(1, 42));
        assertTrue(line, line.contains("-> Queued packet for a resend"));
        assertFalse(line, line.contains("Resending packet"));
        assertFalse(line, line.contains("Resent packet"));
    }

    /**
     * <p>The count is labelled as the sends that came before this one. The value is
     * read before {@code PacketQueue} increments it on the actual write, so
     * "Sends so far" reported a send that has not happened yet.
     */
    @Test
    public void theSendCountIsLabelledAsPriorSends() {
        String line = Connection.resendLine(LABEL, packet(3, 42));
        assertTrue(line, line.contains("* Prior sends: 3"));
        assertFalse(line, line.contains("Sends so far"));
    }

    /**
     * <p>The line names the connection it belongs to and the packet's sequence, so
     * a reader can tie the resend to one peer and one packet.
     */
    @Test
    public void theLineNamesTheConnectionAndTheSequence() {
        String line = Connection.resendLine(LABEL, packet(5, 1234));
        assertTrue(line, line.startsWith(LABEL + " ->"));
        assertTrue(line, line.contains("* Sequence: 1234"));
    }

    /**
     * <p>Only the first resend of a packet carries its full dump - the later ones
     * repeat nine lines of unchanged flags.
     */
    @Test
    public void onlyTheFirstResendCarriesTheDump() {
        String first = Connection.resendLine(LABEL, packet(1, 7));
        String later = Connection.resendLine(LABEL, packet(9, 7));
        assertTrue(first, first.contains("CLOSE"));
        assertFalse(later, later.contains("CLOSE"));
        // the head line plus the measurements
        assertEquals(2, later.split("\n").length);
    }

    /**
     * <p>A queue that refuses the packet says so in the same shape, so the two read
     * together, and still carries the dump.
     */
    @Test
    public void aRefusedResendSaysTheQueueWouldNotTakeIt() {
        String line = Connection.resendRefusedLine(LABEL, packet(2, 88));
        assertTrue(line, line.contains("-> Could not queue packet for a resend"));
        assertTrue(line, line.contains("* Prior sends: 2"));
        assertTrue(line, line.contains("* Sequence: 88"));
        assertTrue(line, line.contains("CLOSE"));
    }

    /**
     * <p>A resend held for pacing is reported too - the paced path was silent, so a
     * reader could not tell it from a packet the router gave up on - and the hold
     * is a duration with its unit, not a bare count of milliseconds.
     */
    @Test
    public void aPacedResendNamesTheDelayWithItsUnit() {
        String line = Connection.pacedResendLine(LABEL, packet(4, 99), 250L);
        assertTrue(line, line.contains("-> Holding the packet for a paced resend"));
        assertTrue(line, line.contains("* Delay: 250ms"));
        assertTrue(line, line.contains("* Prior sends: 4"));
        assertTrue(line, line.contains("* Sequence: 99"));
    }

    /**
     * <p>A sub-second hold is not rounded away to "0s" by hand-rolled arithmetic,
     * and a multi-second one is not printed as a pile of milliseconds - the house
     * formatter picks the unit.
     */
    @Test
    public void aShortHoldIsNotRoundedAway() {
        String line = Connection.pacedResendLine(LABEL, packet(1, 3), 900L);
        assertTrue(line, line.contains("* Delay: 900ms"));
        assertFalse(line, line.contains("Delay: 0"));
        line = Connection.pacedResendLine(LABEL, packet(1, 3), 20 * 1000L);
        assertTrue(line, line.contains("* Delay: 20s"));
        assertFalse(line, line.contains("20000ms"));
    }

    /**
     * <p>A resend row is a throttled tally, so the repeat count rides it as well.
     * With a real connection label and that tail, the head and the measurement
     * line both stay inside the guide's width - the packet dump is the packet's
     * own report and is not this row's to size.
     */
    @Test
    public void headAndMeasurementLinesFitTheLogWidth() {
        String[] heads = {Connection.resendLine(LABEL, packet(9, 123456)),
                          Connection.resendRefusedLine(LABEL, packet(9, 123456))};
        for (String entry : heads) {
            String[] parts = entry.split("\n");
            for (int i = 0; i < 2 && i < parts.length; i++) {
                assertTrue("[" + parts[i].length() + " " + parts[i] + "]",
                           parts[i].length() <= 100);
            }
        }
        String paced = Connection.pacedResendLine(LABEL, packet(9, 123456), 1500L);
        for (String part : paced.split("\n")) {
            assertTrue("[" + part.length() + " " + part + "]", part.length() <= 100);
        }
    }

    /**
     * <p>Every line carries exactly one arrow, pointing at what the router did, with
     * the measurements after it as segments.
     */
    @Test
    public void everyLineCarriesOneArrow() {
        String[] lines = {Connection.resendLine(LABEL, packet(2, 1)),
                          Connection.resendRefusedLine(LABEL, packet(2, 1)),
                          Connection.pacedResendLine(LABEL, packet(2, 1), 1500L)};
        for (String line : lines) {
            assertEquals(line, 1, line.split("->", -1).length - 1);
            assertFalse(line, line.contains("->\n"));
        }
    }
}
