package net.i2p.router.web.helpers;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The address column of a ban-log line, as {@link BanlistRenderer#hasAddress}
 * reads it.
 * <p>
 * The producer writes the literal UNKNOWN when it has no address at ban time
 * and follows up with a second row for the same hash carrying the real one once
 * the RouterInfo lookup lands. The renderer gave the first row for a hash the
 * slot and treated UNKNOWN as a value, so the placeholder shadowed the address
 * for good: about 39% of the banned-peers page showed UNKNOWN, and with no
 * address there was nothing to queue a GeoIP lookup for.
 *
 * @since 0.9.72+
 */
public class BanlistRendererAddressColumnTest {

    /** <p>Runs the address-column decisions; it holds no state. */
    public BanlistRendererAddressColumnTest() {}

    /** <p>A plain IPv4 with a port is what the column is there to carry. */
    @Test
    public void anIPv4WithAPortIsAnAddress() {
        assertTrue(BanlistRenderer.hasAddress("1.2.3.4:5678"));
    }

    /** <p>Both IPv6 forms the log writes are addresses. */
    @Test
    public void anIPv6IsAnAddress() {
        assertTrue(BanlistRenderer.hasAddress("2001:db8::1"));
        assertTrue(BanlistRenderer.hasAddress("[2001:db8::1]:5678"));
    }

    /**
     * <p>The producer's placeholder is not an address, and this is the case that
     * hid the real one: the placeholder row is read first and only a later row
     * carries the address.
     */
    @Test
    public void thePlaceholderIsNotAnAddress() {
        assertFalse(BanlistRenderer.hasAddress("UNKNOWN"));
    }

    /** <p>An empty column is the same answer as the placeholder. */
    @Test
    public void anEmptyColumnIsNotAnAddress() {
        assertFalse(BanlistRenderer.hasAddress(""));
    }

    /**
     * <p>The placeholder is written in one case only, and a peer cannot choose it:
     * a lowercase spelling is a real value from a malformed line, not the
     * producer's marker, so it stays an address.
     */
    @Test
    public void onlyTheExactPlaceholderIsRejected() {
        assertTrue(BanlistRenderer.hasAddress("unknown"));
    }
}
