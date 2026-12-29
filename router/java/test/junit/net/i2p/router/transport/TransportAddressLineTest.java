package net.i2p.router.transport;

import net.i2p.data.router.RouterAddress;
import net.i2p.util.OrderedProperties;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for {@link TransportImpl#addressSegments(RouterAddress)}, the
 * segments the address-replacement and address-removal rows carry.
 * <p>{@code RouterAddress.toString()} was used here before, and it rendered an
 * address with no host as a bare colon: the live log read
 * {@code Replacing IPv4 address with NTCP2: : * Cost: 14}, where the missing
 * host is the finding and nothing on the line said so. It also led with the
 * transport's own style, which the row already names.
 */
public class TransportAddressLineTest {

    /** <p>Holds no state; each case builds its own address. */
    public TransportAddressLineTest() {
    }

    /**
     * <p>A complete address is written as host:port with its advertised options
     * and cost beside it, and the option keys in their protocol's own case - the wire
     * map spells {@code mtu} lowercase and the live row printed it that way beside a
     * {@code Cost} segment this method writes itself.
     */
    @Test
    public void testCompleteAddressIsWrittenInFull() {
        String line = TransportImpl.addressSegments(address("SSU2", "192.0.2.1", "12345", "1280", 5));
        assertEquals("192.0.2.1:12345 * MTU: 1280 * Cost: 5", line);
    }

    /**
     * <p>A protocol abbreviation is upper-cased and a key with no abbreviation of its
     * own is left exactly as the wire spells it, so the row stays searchable against
     * the address's own options.
     */
    @Test
    public void testOptionKeysKeepTheirProtocolCase() {
        assertEquals("MTU", TransportImpl.addressOptionKey("mtu"));
        assertEquals("IPv6", TransportImpl.addressOptionKey("ipv6"));
        assertEquals("hidden", TransportImpl.addressOptionKey("hidden"));
    }

    /**
     * <p>An address with no host says so in words - the old line left an empty
     * field, which reads as a formatting glitch rather than a finding.
     */
    @Test
    public void testMissingHostIsNamed() {
        String line = TransportImpl.addressSegments(address("NTCP2", null, "37435", null, 14));
        assertTrue(line, line.contains("No host in the address"));
        assertFalse("no bare colon from an empty field: " + line, line.contains(": :"));
        assertTrue(line, line.contains("Cost: 14"));
    }

    /**
     * <p>The transport style is not repeated - the row that prints these segments
     * already says which transport it is about.
     */
    @Test
    public void testTheStyleIsNotRepeated() {
        String line = TransportImpl.addressSegments(address("SSU2", "192.0.2.1", "12345", null, 5));
        assertFalse(line, line.contains("SSU2"));
    }

    /**
     * <p>The internal options a reader cannot interpret are left out; the cost is
     * always there.
     */
    @Test
    public void testInternalOptionsAreLeftOut() {
        OrderedProperties opts = new OrderedProperties();
        opts.setProperty("host", "192.0.2.1");
        opts.setProperty("port", "12345");
        opts.setProperty("v", "2");
        opts.setProperty("caps", "R");
        opts.setProperty("i", "1234");
        RouterAddress ra = new RouterAddress("SSU2", opts, 5);
        String line = TransportImpl.addressSegments(ra);
        assertFalse(line, line.contains("caps"));
        assertFalse(line, line.contains(" * v:"));
        assertFalse(line, line.contains(" * i:"));
        assertTrue(line, line.contains("Cost: 5"));
    }

    /**
     * <p>The joined row stays inside the log column for a normal address, so the
     * segments need no wrapping, and the arrow has words after it: the segments
     * carry no leading separator, so the row cannot end on a dangling "->".
     */
    @Test
    public void testTheJoinedRowFitsTheColumn() {
        String head = "Replacing IPv4 address ->";
        String line = head + ' ' + TransportImpl.addressSegments(
            address("SSU2", "192.0.2.1", "12345", "1280", 5));
        assertTrue("over the column: " + line.length() + ' ' + line, line.length() <= 100);
        assertFalse("no brackets for the linkifier to misread: " + line, line.contains("["));
        assertFalse("the arrow must point at words: " + line, line.contains("-> *"));
    }

    /**
     * <p>An address with no host still gives the arrow something to point at - the
     * measured row read "Replacing IPv4 address -> * No host in the address", an
     * arrow with nothing after it on the rendered line.
     */
    @Test
    public void testTheNoHostRowKeepsItsArrowFilled() {
        String line = "Removing the address -> " +
                      TransportImpl.addressSegments(address("NTCP2", null, "37435", null, 14));
        assertTrue(line, line.startsWith("Removing the address -> No host in the address"));
        assertFalse("no arrow ending the line: " + line, line.contains("-> *"));
    }

    /**
     * <p>An address built from the given style, host, port and MTU.
     *
     * @param style the transport style of the address
     * @param host the host option, null to leave it out
     * @param port the port option, null to leave it out
     * @param mtu the mtu option, null to leave it out
     * @param cost the address cost
     * @return the address to render
     */
    private static RouterAddress address(String style, String host, String port, String mtu, int cost) {
        OrderedProperties opts = new OrderedProperties();
        if (host != null) {opts.setProperty("host", host);}
        if (port != null) {opts.setProperty("port", port);}
        if (mtu != null) {opts.setProperty("mtu", mtu);}
        return new RouterAddress(style, opts, cost);
    }
}
