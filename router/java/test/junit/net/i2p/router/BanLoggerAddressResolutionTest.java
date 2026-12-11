package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.util.Collections;

import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.util.OrderedProperties;

import org.junit.Test;

/**
 * <p>Which address a ban record carries.
 * <p>A ban is usually logged by code holding the peer's RouterInfo and not the
 * address it was reached on - the netdb's LU and XG bans, the transports'
 * handshake rejections, the blocklist. Those calls wrote the literal UNKNOWN
 * while the address sat in the object they had just passed in, so the record's
 * address column was empty, the country and ASN columns were never looked up,
 * and the console showed a ban with no address to inspect. Measured on a live
 * router over one session: 12,550 of 37,200 records carried no address, and
 * 12,335 of those came from a call holding the RouterInfo.
 *
 * @since 0.9.72+
 */
public class BanLoggerAddressResolutionTest {

    /**
     * <p>Runs the address-resolution checks; the class holds no state, every case
     * is a call to a pure function.
     */
    public BanLoggerAddressResolutionTest() {
    }

    /**
     * <p>A RouterInfo announcing one NTCP2 address at the given host.
     *
     * @param host the announced host, an IP literal or a name
     * @param port the announced port, or 0 for none
     * @return a RouterInfo carrying that single address
     */
    private static RouterInfo routerAt(String host, int port) {
        OrderedProperties props = new OrderedProperties();
        props.setProperty(RouterAddress.PROP_HOST, host);
        if (port > 0) {
            props.setProperty(RouterAddress.PROP_PORT, String.valueOf(port));
        }
        RouterAddress addr = new RouterAddress("NTCP2", props, 5);
        RouterInfo ri = new RouterInfo();
        ri.setAddresses(Collections.singletonList(addr));
        return ri;
    }

    /** <p>An address the caller already knew is recorded exactly as it was given. */
    @Test
    public void theCallersAddressIsKept() {
        assertEquals("192.0.2.7:1234", BanLogger.resolveIP("192.0.2.7:1234", routerAt("203.0.113.9", 37772)));
    }

    /**
     * <p>The defect: the caller had no address and the RouterInfo it handed over
     * did, and the record wrote UNKNOWN anyway.
     */
    @Test
    public void theAddressComesFromTheRouterInfo() {
        assertEquals("203.0.113.9:37772", BanLogger.resolveIP("UNKNOWN", routerAt("203.0.113.9", 37772)));
        assertEquals("203.0.113.9:37772", BanLogger.resolveIP(null, routerAt("203.0.113.9", 37772)));
        assertEquals("203.0.113.9:37772", BanLogger.resolveIP("", routerAt("203.0.113.9", 37772)));
    }

    /**
     * <p>A host name the peer chose for itself is not an address: it is unverified,
     * and the country and ASN lookups would resolve it over DNS.
     */
    @Test
    public void aHostNameIsNotAnAddress() {
        assertEquals("UNKNOWN", BanLogger.resolveIP("UNKNOWN", routerAt("router.example.com", 37772)));
    }

    /** <p>Nothing to record when there is no RouterInfo and no caller address. */
    @Test
    public void nothingKnownStaysUnknown() {
        assertEquals("UNKNOWN", BanLogger.resolveIP("UNKNOWN", null));
        assertEquals("UNKNOWN", BanLogger.resolveIP(null, null));
        assertEquals("UNKNOWN", BanLogger.resolveIP("", null));
    }

    /** <p>A RouterInfo announcing no addresses at all yields no address. */
    @Test
    public void aRouterInfoWithNoAddressesYieldsNoAddress() {
        assertEquals("UNKNOWN", BanLogger.resolveIP("UNKNOWN", new RouterInfo()));
    }
}
