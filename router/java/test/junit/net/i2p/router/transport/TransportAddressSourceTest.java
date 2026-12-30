package net.i2p.router.transport;

import net.i2p.router.transport.Transport.AddressSource;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for how an address source and a reported address reach the log:
 * {@link AddressSource#display()},
 * {@link TransportImpl#reportedAddress(byte[], int)} and
 * {@link TransportImpl#receivedAddressRow(String, byte[], int)}.
 * <p>The rows that say an external address was seen or removed used to print
 * the enum constant ({@code SOURCE_SSU}) and a bracketed address that was
 * {@code [null:12345]} whenever the source named a port only - a value that
 * reads as a broken address, and a name only the source explains.
 */
public class TransportAddressSourceTest {

    /** <p>Runs the cases; each builds its own source and address. */
    public TransportAddressSourceTest() {
        super();
    }

    /**
     * <p>Every source has words, and they are not the enum constant's name.
     */
    @Test
    public void testEverySourceHasWords() {
        assertEquals("UPnP", AddressSource.SOURCE_UPNP.display());
        assertEquals("local interface", AddressSource.SOURCE_INTERFACE.display());
        assertEquals("config", AddressSource.SOURCE_CONFIG.display());
        assertEquals("SSU", AddressSource.SOURCE_SSU.display());
        for (AddressSource src : AddressSource.values()) {
            assertFalse("no enum constant in the log: " + src.display(),
                        src.display().startsWith("SOURCE_"));
        }
    }

    /**
     * <p>The config strings are untouched - they are what the router's config file
     * and the transport sources property are written with.
     */
    @Test
    public void testConfigStringsAreUnchanged() {
        assertEquals("upnp", AddressSource.SOURCE_UPNP.toConfigString());
        assertEquals("local", AddressSource.SOURCE_INTERFACE.toConfigString());
        assertEquals("config", AddressSource.SOURCE_CONFIG.toConfigString());
        assertEquals("ssu", AddressSource.SOURCE_SSU.toConfigString());
    }

    /**
     * <p>A real address is written bare, as host:port: the console linkifier links
     * a bare IPv4 to the netdb page and reads a bracketed token as a hash.
     */
    @Test
    public void testAnAddressIsWrittenBare() {
        byte[] ip = new byte[] {(byte) 192, 0, 2, 1};
        String line = TransportImpl.reportedAddress(ip, 12345);
        assertEquals("192.0.2.1:12345", line);
        assertFalse(line, line.contains("["));
    }

    /**
     * <p>A source that reported a port only is named as such, not rendered as a
     * null address.
     */
    @Test
    public void testPortOnlyIsNamed() {
        String line = TransportImpl.reportedAddress(null, 12345);
        assertEquals("No address, port only", line);
        assertFalse("no null rendered as an address: " + line, line.contains("null"));
    }

    /**
     * <p>An IPv6 host keeps its brackets when a port follows - the address carries
     * its own colons, so the brackets are what separates it from the port - and
     * no leading slash from Java's own notation.
     */
    @Test
    public void testIPv6KeepsItsForm() {
        byte[] ip = new byte[16];
        ip[0] = 0x20;
        ip[1] = 0x01;
        ip[14] = 0x00;
        ip[15] = 0x01;
        String line = TransportImpl.reportedAddress(ip, 51111);
        assertTrue(line, line.startsWith("[2001:"));
        assertTrue(line, line.endsWith("]:51111"));
        assertFalse("no java notation slash: " + line, line.startsWith("/"));
    }

    /**
     * <p>A report that carries no host does not put the word "address" in front of it.
     * The row both transports wrote read "Received address No address, port only from
     * config" - the noun twice and the finding buried mid-sentence, so the reader had to
     * parse the sentence to notice there was no host in it at all.
     */
    @Test
    public void testARowNeverSaysAddressTwice() {
        String row = TransportImpl.receivedAddressRow("config", null, 12345);
        assertFalse(row, row.contains("address No address"));
        assertTrue(row, row.startsWith("Received a port with no address from config: "));
        assertTrue(row, row.endsWith("12345"));
    }

    /**
     * <p>A report that does carry a host says so, names who reported it, and shows the
     * value in the form the console links.
     */
    @Test
    public void testAnAddressReportNamesTheSourceAndShowsTheValue() {
        byte[] ip = new byte[] {(byte) 198, 51, 100, 7};
        String row = TransportImpl.receivedAddressRow("SSU", ip, 17616);
        assertEquals("Received an external address from SSU: 198.51.100.7:17616", row);
    }

    /**
     * <p>An IPv6 host keeps the bracketed form that separates it from the port, even
     * inside a sentence that already ends on a colon.
     */
    @Test
    public void testAnIPv6ReportKeepsItsForm() {
        byte[] ip = new byte[16];
        ip[0] = 0x20;
        ip[1] = 0x01;
        ip[14] = 0x00;
        ip[15] = 0x01;
        String row = TransportImpl.receivedAddressRow("local", ip, 51111);
        assertTrue(row, row.endsWith("[2001:0:0:0:0:0:0:1]:51111"));
    }

    /**
     * <p>A report with neither host nor port is still a report, and the row says which
     * it is rather than showing an empty value or a bare zero.
     */
    @Test
    public void testAReportWithNeitherHostNorPortSaysSo() {
        String row = TransportImpl.receivedAddressRow("UPnP", null, 0);
        assertEquals("Received an address with no host or port from UPnP", row);
        assertFalse("no bare zero standing in for a port: " + row, row.contains(": 0"));
    }

    /**
     * <p>No arrow: the sentence is the finding and the value after the colon is what the
     * sentence is about, not a second measurement the reader has to reconcile with it.
     */
    @Test
    public void testTheRowCarriesNoArrow() {
        byte[] ip = new byte[] {(byte) 192, 0, 2, 1};
        for (String row : new String[] {
                TransportImpl.receivedAddressRow("SSU", ip, 12345),
                TransportImpl.receivedAddressRow("config", null, 12345),
                TransportImpl.receivedAddressRow("config", null, 0) }) {
            assertFalse("no dangling or value-aimed arrow: " + row, row.contains("->"));
        }
    }
}
