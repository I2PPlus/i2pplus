package net.i2p.router;

import net.i2p.router.transport.TransportImpl;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for how an address is written in a ban record and a transport
 * row: {@link TransportImpl#formatIPPort(byte[], int)} and
 * {@link TransportImpl#reportedAddress(byte[], int)}.
 * <p>An IPv4 address is written bare, which is what the console linkifier turns
 * into a netdb link. An IPv6 host keeps its brackets when a port follows - the
 * address carries its own colons, so the brackets are the only thing that tells
 * a reader and the ban log's parser where the address ends.
 */
public class BanAddressFormatTest {

    /**
     * <p>An IPv4 address is four dotted numbers and a port, with no brackets and
     * no leading slash.
     */
    @Test
    public void testIPv4IsDottedAndBare() {
        byte[] ip = new byte[] {(byte) 192, 0, 2, 1};
        String line = TransportImpl.formatIPPort(ip, 12345);
        assertEquals("192.0.2.1:12345", line);
        assertFalse(line, line.contains("["));
        assertFalse(line, line.startsWith("/"));
    }

    /**
     * <p>An IPv6 host with a port is bracketed - the notation that separates the
     * address from the port - and carries no leading slash.
     */
    @Test
    public void testIPv6WithAPortIsBracketed() {
        byte[] ip = new byte[16];
        ip[0] = 0x20;
        ip[1] = 0x01;
        ip[15] = 0x01;
        String line = TransportImpl.formatIPPort(ip, 12345);
        assertTrue("bracketed host: " + line, line.startsWith("[2001:"));
        assertTrue("port after the closing bracket: " + line, line.endsWith("]:12345"));
        assertFalse("no java notation slash: " + line, line.startsWith("/"));
    }

    /**
     * <p>The same address through the transport's reported-address helper, which is
     * what the seen-and-removed rows print.
     */
    @Test
    public void testReportedAddressMatchesTheBanForm() {
        byte[] ip = new byte[] {(byte) 192, 0, 2, 1};
        assertEquals(TransportImpl.formatIPPort(ip, 12345), TransportImpl.reportedAddress(ip, 12345));
    }

    /**
     * <p>A source that reported a port only is named in words, not rendered as a
     * null address.
     */
    @Test
    public void testPortOnlyIsNamed() {
        assertEquals("No address, port only", TransportImpl.reportedAddress(null, 12345));
    }

    /**
     * <p>An address of a length this router does not define is named as unknown
     * rather than rendered as garbage.
     */
    @Test
    public void testUnknownLengthIsNamed() {
        assertEquals("UNKNOWN", TransportImpl.formatIPPort(new byte[6], 12345));
    }
}
