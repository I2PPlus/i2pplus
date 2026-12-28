package org.cybergarage.upnp.ssdp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>How much of an SSDP message a datagram actually carries.
 *
 * <p>A friendly name or USN is whatever the device owner typed, and the message is
 * encoded as UTF-8 on the way out. Sizing the datagram from the character count instead
 * of the encoded byte count sends a prefix of the message and drops the rest, so a
 * device with one non-ASCII character in its name announces a truncated USN and stops
 * being findable by anything that compares it.
 *
 * @since 0.9.72+
 */
public class SSDPSendLengthTest {

    /** <p>A name with a non-ASCII character, which is two bytes in UTF-8. */
    private static final String NON_ASCII = "Caf\u00e9 Player";

    /** <p>Runs the datagram cases; it holds no state. */
    public SSDPSendLengthTest() {}

    /** <p>The bytes of a message as it goes on the wire.</p> */
    private static byte[] wire(String msg) {
        return msg.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * <p>A unicast SSDP message is sent whole, including the bytes past the last
     * character count.
     */
    @Test
    public void aUnicastDatagramCarriesTheWholeMessage() {
        InetAddress addr = InetAddress.getLoopbackAddress();
        DatagramPacket pkt = HTTPUSocket.datagram(NON_ASCII, addr, 1900);
        assertEquals(wire(NON_ASCII).length, pkt.getLength());
        assertArrayEquals(wire(NON_ASCII),
                         java.util.Arrays.copyOfRange(pkt.getData(), 0, pkt.getLength()));
    }

    /**
     * <p>A multicast SSDP message is sent whole for the same reason: the group datagram
     * is sized the same way.
     */
    @Test
    public void aMulticastDatagramCarriesTheWholeMessage() {
        SocketAddress group = new InetSocketAddress(InetAddress.getLoopbackAddress(), 1900);
        DatagramPacket pkt = HTTPMUSocket.multicastDatagram(NON_ASCII, group);
        assertEquals(wire(NON_ASCII).length, pkt.getLength());
        assertArrayEquals(wire(NON_ASCII),
                         java.util.Arrays.copyOfRange(pkt.getData(), 0, pkt.getLength()));
    }

    /** <p>An all-ASCII message is unchanged by this - characters and bytes agree.</p> */
    @Test
    public void anAsciiMessageIsUnchanged() {
        String msg = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n\r\n";
        DatagramPacket pkt = HTTPUSocket.datagram(msg, InetAddress.getLoopbackAddress(), 1900);
        assertEquals(msg.length(), pkt.getLength());
    }

    /**
     * <p>A longer non-ASCII message loses more than one byte: the gap is the count of
     * bytes the encoding added, so a name with several of them truncates further.
     */
    @Test
    public void theGapGrowsWithTheEncodedBytes() {
        String msg = "\u00fc\u00e4\u00f6 \u4e2d\u6587 device";
        SocketAddress group = new InetSocketAddress(InetAddress.getLoopbackAddress(), 1900);
        DatagramPacket pkt = HTTPMUSocket.multicastDatagram(msg, group);
        assertEquals(wire(msg).length, pkt.getLength());
        // 13 characters, 20 bytes: three two-byte letters and two three-byte ones
        assertEquals(wire(msg).length, msg.length() + 7);
    }
}
