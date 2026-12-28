package org.cybergarage.upnp.ssdp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>Reading the HOST header of a multicast SSDP message.
 *
 * <p>That header names the group the message was sent to, and the router compares it
 * against the group each notify socket listens on to decide whether the message is for
 * it. The text is chosen by whoever sent it, so it has to be read as a numeric literal:
 * the old form passed it to a socket address constructor, which resolved a peer-chosen
 * name with a blocking DNS lookup on the receive thread, and threw for a header like
 * ":1900" - an exception that escaped the loop and left that interface deaf to
 * notifications until the router noticed. Anything that is not a numeric address on the
 * SSDP port is no match, and saying so is what the caller needs.
 *
 * @since 0.9.72+
 */
public class SSDPPacketHostTest {

    /** <p>Runs the header cases; it holds no state. */
    public SSDPPacketHostTest() {}

    /**
     * <p>Builds a received SSDP message out of its text.
     *
     * @param headers the header lines, each ending with CRLF, following the request line
     * @return the packet as the receive path would hand it over
     */
    private static SSDPPacket packet(String headers) {
        String msg = "NOTIFY * HTTP/1.1\r\n" + headers + "\r\n";
        byte[] bytes = msg.getBytes(StandardCharsets.UTF_8);
        return new SSDPPacket(bytes, bytes.length);
    }

    /** <p>Builds a message carrying one HOST header.</p> */
    private static SSDPPacket withHost(String hostValue) {
        return packet("HOST: " + hostValue + "\r\n");
    }

    /**
     * <p>The ordinary case: the IPv4 SSDP group on the SSDP port, read without touching
     * the resolver.
     */
    @Test
    public void aNumericGroupAddressIsReadDirectly() {
        assertEquals(InetAddress.getLoopbackAddress(),
                     withHost("127.0.0.1:1900").getHostInetAddress());
        assertEquals("239.255.255.250",
                     withHost("239.255.255.250:1900").getHostInetAddress().getHostAddress());
    }

    /**
     * <p>A bracketed IPv6 group address is read as the address inside the brackets.
     *
     * @throws UnknownHostException if the example IPv6 literal could not be parsed
     */
    @Test
    public void aBracketedIpv6GroupAddressIsRead() throws UnknownHostException {
        SSDPPacket pkt = withHost("[ff02::c]:1900");
        assertEquals(InetAddress.getByName("ff02::c"), pkt.getHostInetAddress());
    }

    /**
     * <p>A HOST with nothing in front of the colon used to throw StringIndexOutOfBounds
     * - the first character of an empty address - out of the notify loop.
     */
    @Test
    public void anEmptyAddressIsNotAMatch() {
        assertNull(withHost(":1900").getHostInetAddress());
    }

    /**
     * <p>A name is not a numeric literal, so it is refused rather than looked up: a peer
     * that can name a host can otherwise make the receive thread spend a resolver
     * timeout on every notification.
     */
    @Test
    public void aPeerChosenNameIsNotResolved() {
        assertNull(withHost("localhost:1900").getHostInetAddress());
        assertNull(withHost("ssdp.example.com:1900").getHostInetAddress());
    }

    /**
     * <p>A HOST with no colon at all, or an empty header, names no group. It used to
     * answer with the loopback address, which matches nothing the router listens on but
     * reads as an address.
     */
    @Test
    public void aHeaderWithoutAPortNamesNothing() {
        assertNull(withHost("239.255.255.250").getHostInetAddress());
        assertNull(packet("").getHostInetAddress());
    }

    /** <p>A port other than the SSDP port is not an SSDP message for this router.</p> */
    @Test
    public void aWrongPortIsNotAMatch() {
        assertNull(withHost("239.255.255.250:1901").getHostInetAddress());
        assertNull(withHost("239.255.255.250:").getHostInetAddress());
        assertNull(withHost("239.255.255.250:abc").getHostInetAddress());
    }

    /** <p>An address that is not four decimal octets is not an IPv4 address.</p> */
    @Test
    public void aMalformedAddressIsNotAMatch() {
        assertNull(withHost("999.1.1.1:1900").getHostInetAddress());
        assertNull(withHost("239.255.255:1900").getHostInetAddress());
        assertNull(withHost("239.255.255.255.250:1900").getHostInetAddress());
        assertNull(withHost("239.255.255.-1:1900").getHostInetAddress());
        assertNull(withHost("ff02::c:1900").getHostInetAddress());
    }

    /** <p>An unbalanced bracket is not an IPv6 literal.</p> */
    @Test
    public void anUnbalancedBracketIsNotAMatch() {
        assertNull(withHost("[ff02::c:1900").getHostInetAddress());
        assertNull(withHost("[]:1900").getHostInetAddress());
    }

    /**
     * <p>A packet remembers the socket it arrived on, so a response can go back out of
     * that socket instead of a new ephemeral one.
     *
     * @throws SocketException if no local datagram socket could be opened for the test
     */
    @Test
    public void aPacketRemembersTheSocketItArrivedOn() throws SocketException {
        SSDPPacket pkt = withHost("239.255.255.250:1900");
        assertNull(pkt.getSocket());
        DatagramSocket sock = new DatagramSocket();
        try {
            pkt.setSocket(sock);
            assertSame(sock, pkt.getSocket());
        } finally {
            sock.close();
        }
        assertNotNull(pkt.getHostInetAddress());
    }
}
