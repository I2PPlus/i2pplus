package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>When the SSU2 packet builder says a packet is larger than the peer's MTU.
 *
 * <p>The debug arm asked the question - {@code packet + header > MTU} - and the
 * info arm did not ask it at all. It sat in an {@code else if} on the same
 * guard, so on a router running at info the line was written for every DATA
 * packet built, whatever its size: 49,844 records in a 14-minute ring, 9 % of
 * everything at INFO or above, reporting an oversize condition that had never
 * been measured. The line also named no outcome and carried the MTU in a
 * parenthetical, the one form the console linkifier reads as a broken hash link.
 *
 * <p>These pin that the claim and the measurement are now the same event.
 *
 * @since 0.9.72+
 */
public class PacketBuilder2OversizeTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * session or peer is needed.
     */
    public PacketBuilder2OversizeTest() {
    }

    /** <p>A packet that fits the peer's MTU is not reported at all. */
    @Test
    public void aPacketThatFitsReportsNothing() {
        assertNull(PacketBuilder2.oversizeLine(1400, 28, 1428, 1372, 1, true));
        assertNull(PacketBuilder2.oversizeLine(1400, 28, 1428, 1372, 1, false));
    }

    /**
     * <p>The boundary is inclusive: a packet whose bytes plus header equal the MTU
     * fit exactly and is not oversize. One byte more is.
     */
    @Test
    public void theBoundaryIsTheMtuItself() {
        assertNull(PacketBuilder2.oversizeLine(1400, 28, 1428, 1372, 1, false));
        assertTrue(PacketBuilder2.oversizeLine(1401, 28, 1428, 1373, 1, false)
                   .startsWith("[SSU] Packet larger than the peer's current MTU"));
    }

    /**
     * <p>The line says what the router did with the packet - it sends it, and the
     * peer retransmits what it cannot take - rather than leaving the reader to
     * work that out.
     */
    @Test
    public void theLineNamesTheOutcome() {
        String line = PacketBuilder2.oversizeLine(1452, 28, 1408, 1400, 2, false);
        assertTrue(line, line.contains("-> Sending it anyway"));
        assertTrue(line, line.contains(" * MTU: 1408 bytes"));
        assertTrue(line, line.contains(" * Packet: 1452 bytes"));
        assertTrue(line, line.contains(" * Header: 28 bytes"));
    }

    /**
     * <p>The MTU is a value on the house separator, not a parenthetical glued to the
     * sentence, and the only brackets on the line are the leading transport tag.
     */
    @Test
    public void theSizesAreValuesNotParentheticals() {
        String line = PacketBuilder2.oversizeLine(1452, 28, 1408, 1400, 2, false);
        assertFalse(line, line.contains("("));
        assertFalse(line, line.contains(")"));
        assertEquals("[SSU]", line.substring(0, 5));
    }

    /**
     * <p>The payload breakdown belongs to the lower level only - the two levels
     * report the same event, and only one of them carries the fragments.
     */
    @Test
    public void thePayloadBreakdownIsOnlyAtTheLowerLevel() {
        String detailed = PacketBuilder2.oversizeLine(1452, 28, 1408, 1400, 2, true);
        assertTrue(detailed, detailed.endsWith("\n* Data: 1400 bytes * Fragments: 2"));
        String brief = PacketBuilder2.oversizeLine(1452, 28, 1408, 1400, 2, false);
        assertFalse(brief, brief.contains("Data:"));
        assertFalse(brief, brief.contains("Fragments:"));
    }
}
