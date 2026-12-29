package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import net.i2p.data.router.RouterAddress;
import net.i2p.util.OrderedProperties;

import org.junit.Test;

/**
 * <p>The family an IPv4-mapped host parses to.
 *
 * <p>{@code UDPAddress} derives the family from the host string, so a host of
 * {@code ::ffff:a.b.c.d} — what i2pd up to 0.9.64 publishes for an IPv4 address — set
 * both {@code _isIPv4} and {@code _isIPv6}, and the MTU rectification below the parse
 * took the IPv6 branch for an IPv4 peer. Collapsing the host at the parse keeps the two
 * flags, the MTU and the socket address on one family.
 *
 * @since 0.9.72+
 */
public class UDPAddressMappedHostTest {

    private RouterAddress address(String host, String caps) {
        OrderedProperties props = new OrderedProperties();
        if (host != null) {props.setProperty("host", host);}
        if (caps != null) {props.setProperty("caps", caps);}
        props.setProperty("port", "28088");
        return new RouterAddress("SSU2", props, 10);
    }

    @Test
    public void mappedHostIsIPv4Only() {
        UDPAddress ua = new UDPAddress(address("::ffff:122.250.183.87", null));
        assertTrue(ua.isIPv4());
        assertFalse("a mapped host is not also IPv6", ua.isIPv6());
        assertEquals("122.250.183.87", ua.getHost());
    }

    @Test
    public void plainIPv4HostUnchanged() {
        UDPAddress ua = new UDPAddress(address("122.250.183.87", null));
        assertTrue(ua.isIPv4());
        assertFalse(ua.isIPv6());
        assertEquals("122.250.183.87", ua.getHost());
    }

    @Test
    public void plainIPv6HostUnchanged() {
        UDPAddress ua = new UDPAddress(address("2001:db8::1", null));
        assertFalse(ua.isIPv4());
        assertTrue(ua.isIPv6());
        assertEquals("2001:db8::1", ua.getHost());
    }

    /**
     * <p>The caps fallback still carries the family for an address with no host, and a
     * mapped host does not inherit an IPv6 cap it was not given.
     */
    @Test
    public void capsStillDecideFamilyWithoutAHost() {
        UDPAddress v6 = new UDPAddress(address(null, "6"));
        assertTrue(v6.isIPv6());
        assertFalse(v6.isIPv4());
        UDPAddress both = new UDPAddress(address(null, "46"));
        assertTrue(both.isIPv4());
        assertTrue(both.isIPv6());
    }

    @Test
    public void invalidAddressHasNoFamily() {
        UDPAddress ua = new UDPAddress(null);
        assertFalse(ua.isIPv4());
        assertFalse(ua.isIPv6());
        assertNull(ua.getHost());
    }
}
