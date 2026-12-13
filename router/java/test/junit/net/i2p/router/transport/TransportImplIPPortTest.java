package net.i2p.router.transport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.util.Addresses;
import net.i2p.util.OrderedProperties;

import org.junit.Test;
import static org.junit.Assert.*;

/**
 * <p>Tests how {@link TransportImpl#getRouterIPPort} names a banned peer: only a
 * literal IP may do it, and only a port that address actually carries.
 *
 * <p>A peer picks its own host string, so a RouterInfo can announce a DNS name,
 * and a name written into sessionbans.txt is both unverified text in the log and
 * an argument to the country and ASN lookups. On the port side, the transport's
 * peer-address cache holds an address with no port, and the address was written
 * with {@code :0} on the end - 28,205 of the 29,775 IPv4 rows in one router's
 * ban log.
 *
 * No router context is needed: the helpers are static and read only the
 * addresses on the RouterInfo they are given.
 *
 * @since 0.9.72+
 */
public class TransportImplIPPortTest {

    /**
     * <p>Builds nothing - the helpers under test are statics.
     */
    public TransportImplIPPortTest() {}

    /**
     * <p>An address with the given host and port on a throwaway transport.
     *
     * @param host the host property to announce, null to announce no host
     * @param port the port property to announce, 0 to announce no port
     * @return an address carrying those two options
     */
    private static RouterAddress addr(String host, int port) {
        OrderedProperties opts = new OrderedProperties();
        if (host != null) {opts.setProperty(RouterAddress.PROP_HOST, host);}
        if (port > 0) {opts.setProperty("port", Integer.toString(port));}
        return new RouterAddress("NTCP2", opts, 42);
    }

    /**
     * <p>A RouterInfo announcing the given addresses.
     *
     * @param addresses the addresses to announce
     * @return a RouterInfo carrying them
     */
    private static RouterInfo router(RouterAddress... addresses) {
        RouterInfo ri = new RouterInfo();
        ri.setAddresses(Arrays.asList(addresses));
        return ri;
    }

    /**
     * <p>An announced literal IPv4 with a port is written as the pair.
     */
    @Test
    public void literalIPv4WithPort() {
        assertEquals("1.2.3.4:1234", TransportImpl.formatAnnouncedIPPort(router(addr("1.2.3.4", 1234))));
    }

    /**
     * <p>An announced IPv6 is bracketed when a port follows it, the only form that
     * separates the two.
     */
    @Test
    public void literalIPv6IsBracketed() {
        assertEquals("[2001:db8::1]:5222", TransportImpl.formatAnnouncedIPPort(router(addr("2001:db8::1", 5222))));
    }

    /**
     * <p>An address announced without a port is written without one, not with a
     * zero on the end.
     */
    @Test
    public void noPortGivesBareAddress() {
        assertEquals("1.2.3.4", TransportImpl.formatAnnouncedIPPort(router(addr("1.2.3.4", 0))));
    }

    /**
     * <p>A host name a peer chose for itself never names a banned peer, so an
     * address list of nothing but names yields the placeholder.
     */
    @Test
    public void hostNamesAreNeverUsed() {
        assertEquals("UNKNOWN", TransportImpl.formatAnnouncedIPPort(router(addr("peer.example.com", 1234))));
        assertEquals("UNKNOWN", TransportImpl.formatAnnouncedIPPort(router(addr("", 1234))));
        assertEquals("UNKNOWN", TransportImpl.formatAnnouncedIPPort(router(addr(null, 1234))));
    }

    /**
     * <p>A literal address is taken from anywhere in the list, ahead of a name
     * announced before it.
     */
    @Test
    public void literalWinsOverANameAnnouncedFirst() {
        RouterInfo ri = router(addr("peer.example.com", 1234), addr("1.2.3.4", 1234));
        assertEquals("1.2.3.4:1234", TransportImpl.formatAnnouncedIPPort(ri));
    }

    /**
     * <p>No addresses at all, or a list holding only a null, yields the placeholder
     * rather than an index error.
     */
    @Test
    public void noAddressesGivesUnknown() {
        RouterInfo ri = new RouterInfo();
        ri.setAddresses(Collections.<RouterAddress>emptyList());
        assertEquals("UNKNOWN", TransportImpl.formatAnnouncedIPPort(ri));
        List<RouterAddress> withNull = new ArrayList<>();
        withNull.add(null);
        ri.setAddresses(withNull);
        assertEquals("UNKNOWN", TransportImpl.formatAnnouncedIPPort(ri));
    }

    /**
     * <p>The port for an address we connected to comes from the announced address
     * carrying that same IP. The transport's peer-address cache holds an address
     * only, so without this step every ban row for a peer we had a session with
     * reported a port of zero.
     */
    @Test
    public void announcedPortComesFromTheAddressWithThatIP() {
        RouterInfo ri = router(addr("peer.example.com", 1234), addr("1.2.3.4", 5222), addr("2001:db8::1", 7777));
        assertEquals(5222, TransportImpl.announcedPort(ri, Addresses.getIP("1.2.3.4")));
        assertEquals(7777, TransportImpl.announcedPort(ri, Addresses.getIP("2001:db8::1")));
    }

    /**
     * <p>An address we talked to that the peer does not announce has no port to
     * report. Its listening port is not necessarily the port on that address, so
     * pairing them would be a guess, and a zero is worse: it reads as a value.
     */
    @Test
    public void anUnannouncedAddressHasNoPort() {
        RouterInfo ri = router(addr("1.2.3.4", 5222));
        assertEquals(-1, TransportImpl.announcedPort(ri, Addresses.getIP("5.6.7.8")));
        assertEquals(-1, TransportImpl.announcedPort(ri, null));
        // Announced, but with no port on it.
        assertEquals(-1, TransportImpl.announcedPort(router(addr("1.2.3.4", 0)), Addresses.getIP("1.2.3.4")));
        // The same IP announced twice, once without a port: the one that has it wins.
        RouterInfo twice = router(addr("1.2.3.4", 0), addr("1.2.3.4", 5222));
        assertEquals(5222, TransportImpl.announcedPort(twice, Addresses.getIP("1.2.3.4")));
    }

    /**
     * <p>A ban record carries a port when there is one and goes without it when
     * there is not. Measured on a live router: 28,205 of the 29,775 IPv4 address
     * rows in its ban log ended in {@code :0} - a port the router never reported,
     * in a field the format documents as the peer's address and port.
     */
    @Test
    public void aBanAddressIsBareRatherThanPortZero() {
        assertEquals("1.2.3.4:5222", TransportImpl.formatIPPortOrBare(Addresses.getIP("1.2.3.4"), 5222));
        assertEquals("1.2.3.4", TransportImpl.formatIPPortOrBare(Addresses.getIP("1.2.3.4"), -1));
        assertEquals("1.2.3.4", TransportImpl.formatIPPortOrBare(Addresses.getIP("1.2.3.4"), 0));
        assertEquals("[2001:db8:0:0:0:0:0:1]:5222",
                     TransportImpl.formatIPPortOrBare(Addresses.getIP("2001:db8::1"), 5222));
        assertEquals("2001:db8:0:0:0:0:0:1",
                     TransportImpl.formatIPPortOrBare(Addresses.getIP("2001:db8::1"), -1));
    }

    /**
     * <p>No address this formatter writes ends in a fabricated port, for any
     * address and any unknown-port value.
     */
    @Test
    public void noBanAddressEndsInPortZero() {
        byte[][] ips = {Addresses.getIP("1.2.3.4"), Addresses.getIP("2001:db8::1")};
        for (byte[] ip : ips) {
            for (int port : new int[] {-1, 0}) {
                String addr = TransportImpl.formatIPPortOrBare(ip, port);
                assertFalse(addr + " claims port 0", addr.endsWith(":0"));
            }
        }
    }

    /**
     * <p>An unrenderable address is still the placeholder, and a null address no
     * longer throws.
     */
    @Test
    public void anUnrenderableAddressIsUnknown() {
        assertEquals("UNKNOWN", TransportImpl.formatIPPortOrBare(null, 5222));
        assertEquals("UNKNOWN", TransportImpl.formatIPPortOrBare(new byte[6], 5222));
        assertEquals("UNKNOWN", TransportImpl.formatIPPort(null, 5222));
        assertNull(TransportImpl.formatIP(null));
        assertNull(TransportImpl.formatIP(new byte[6]));
    }

    /**
     * <p>The bare host form, on its own: IPv4 dotted, IPv6 unbracketed because
     * brackets only separate an address from a port.
     */
    @Test
    public void formatIPWritesTheHostOnly() {
        assertEquals("1.2.3.4", TransportImpl.formatIP(Addresses.getIP("1.2.3.4")));
        assertEquals("2001:db8:0:0:0:0:0:1", TransportImpl.formatIP(Addresses.getIP("2001:db8::1")));
    }
}
