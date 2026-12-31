package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.junit.Test;

/**
 * <p>Pins what the router accepts as its external address when a UPnP gateway
 * answers.
 *
 * <p>The answer to {@code GetExternalIPAddress} is a string off the wire from the
 * device, and the code handed it straight to {@code InetAddress.getByName()}, which
 * resolves anything that is not a literal by asking DNS. A gateway reporting a name
 * or a placeholder therefore cost the router a clear-net lookup provoked by the
 * device, and whatever came back was recorded as our own external address: a device
 * answering {@code localhost} put us on loopback and the router concluded it was
 * double-NATed. The answer is now refused unless it is a literal address, and the
 * refusal row names what the device said without spending the log on it.
 *
 * <p>No case here touches the network - a literal is parsed, a non-literal is
 * refused before anything is resolved.
 *
 * @since 0.9.72+
 */
public class UPnPExternalAddressDecisionTest {

    /** <p>A documentation IPv6 address, the shape a v6-capable gateway answers.</p> */
    private static final String V6 = "2001:db8::1";

    /** <p>An answer of the given length, the shape a chatty device can send.</p> */
    private static String chars(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append('a');
        }
        return buf.toString();
    }

    /**
     * <p>A hostname is not an address and is not resolved. This is the regression:
     * the answer went to {@code getByName()} and the lookup decided the router's own
     * reachability.
     */
    @Test
    public void aHostNameIsNotResolved() throws UnknownHostException {
        assertNull(UPnP.externalAddress("router.example.invalid"));
    }

    /** <p>A placeholder answer is refused for the same reason.</p> */
    @Test
    public void aPlaceholderIsNotResolved() throws UnknownHostException {
        assertNull(UPnP.externalAddress("localhost"));
    }

    /** <p>A status page URL, which some devices answer, is not an address.</p> */
    @Test
    public void aUrlIsNotResolved() throws UnknownHostException {
        assertNull(UPnP.externalAddress("http://192.0.2.1/goform/goform_get_cmd_process"));
    }

    /** <p>A literal IPv4 answer is used as given, with no lookup.</p> */
    @Test
    public void aLiteralIPv4IsUsed() throws UnknownHostException {
        InetAddress addr = UPnP.externalAddress("203.0.113.7");
        assertNotNull(addr);
        assertEquals("203.0.113.7", addr.getHostAddress());
        assertEquals(4, addr.getAddress().length);
    }

    /** <p>A literal IPv6 answer is used as given.</p> */
    @Test
    public void aLiteralIPv6IsUsed() throws UnknownHostException {
        InetAddress addr = UPnP.externalAddress(V6);
        assertNotNull(addr);
        byte[] bytes = addr.getAddress();
        assertEquals(16, bytes.length);
        // 2001:db8::1 - checked as bytes, since getHostAddress() expands the zeros
        assertEquals(0x20, bytes[0] & 0xff);
        assertEquals(0x01, bytes[1] & 0xff);
        assertEquals(0x0d, bytes[2] & 0xff);
        assertEquals(0xb8, bytes[3] & 0xff);
        assertEquals(0x01, bytes[15] & 0xff);
    }

    /**
     * <p>An IPv4-mapped IPv6 literal is the same address written two ways, and a
     * gateway that writes it that way must keep working - the guard normalizes it
     * rather than refusing it.
     */
    @Test
    public void anIPv4MappedLiteralIsStillUsed() throws UnknownHostException {
        InetAddress addr = UPnP.externalAddress("::ffff:203.0.113.7");
        assertNotNull(addr);
        assertEquals(4, addr.getAddress().length);
        assertEquals("203.0.113.7", addr.getHostAddress());
    }

    /** <p>A refusal row names the answer the device sent.</p> */
    @Test
    public void theRefusalNamesTheAnswer() {
        String row = UPnP.notAnAddressRow("localhost");
        assertTrue(row, row.contains("localhost"));
    }

    /** <p>A refusal row is one line even when the answer holds a line break.</p> */
    @Test
    public void theRefusalIsOneLine() {
        String row = UPnP.notAnAddressRow("some\ndevice\nanswer");
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.contains("some"));
    }

    /**
     * <p>A long answer is bounded to {@code ANSWER_MAX} characters of itself, so the
     * row a device can provoke stays inside the log line budget while still naming
     * how much was there.
     */
    @Test
    public void aLongAnswerIsBoundedAndItsLengthNamed() {
        String row = UPnP.notAnAddressRow(chars(4096));
        assertTrue(row, row.contains("(4096 characters)"));
        assertTrue(row.length() + " cols", row.length() <= 100);
    }

    /** <p>The bound is a named constant, so the row width is pinned, not implied.</p> */
    @Test
    public void theBoundIsTheConstantUnderTest() {
        assertTrue(UPnP.notAnAddressRow(chars(UPnP.ANSWER_MAX)).contains(chars(UPnP.ANSWER_MAX)));
        assertTrue(UPnP.notAnAddressRow(chars(UPnP.ANSWER_MAX + 1)).contains("characters)"));
    }

    /** <p>An empty answer still renders a row - the value slot is never blank.</p> */
    @Test
    public void anEmptyAnswerStillRenders() {
        String row = UPnP.notAnAddressRow("");
        assertTrue(row, row.length() > 0);
        assertEquals(row, 1, row.split("\n").length);
    }
}
