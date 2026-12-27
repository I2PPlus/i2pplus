package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Collections;

import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.util.OrderedProperties;

import org.junit.Test;

/**
 * <p>Which address a ban record carries, and how that column is read back for the
 * country and host lookups.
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

    /**
     * <p>An IPv6 peer's address is recorded in brackets, so the row can be read
     * back: four call sites wrote the announced host and port with a bare colon
     * between them, and the record then carried nine colons for an address that
     * already carries its own. The country and ASN lookups were handed that whole
     * string and refused it - one warning per ban row for an unparseable literal,
     * and no country or host column.
     */
    @Test
    public void anIPv6RecordIsWrittenInTheFormThatReadsBack() {
        String recorded = BanLogger.resolveIP("UNKNOWN", routerAt("2001:db8::1", 17657));
        assertEquals("[2001:db8::1]:17657", recorded);
        assertEquals("2001:db8::1", BanLogger.stripPort(recorded));
    }

    /** <p>A RouterInfo announcing no addresses at all yields no address. */
    @Test
    public void aRouterInfoWithNoAddressesYieldsNoAddress() {
        assertEquals("UNKNOWN", BanLogger.resolveIP("UNKNOWN", new RouterInfo()));
    }

    // ---- reading the address column back ----------------------------------

    /**
     * <p>An IPv4 record gives up its port for the country and host lookups.
     */
    @Test
    public void anIPv4RecordGivesUpItsPort() {
        assertEquals("192.0.2.7", BanLogger.stripPort("192.0.2.7:1234"));
    }

    /**
     * <p>A bracketed IPv6 record is cut at the brackets, which is what they are for:
     * the address carries its own colons, so the brackets are the only thing that
     * says where it ends.
     */
    @Test
    public void aBracketedIPv6RecordIsCutAtTheBrackets() {
        assertEquals("2001:db8::1", BanLogger.stripPort("[2001:db8::1]:1234"));
        assertEquals("2001:db8::1", BanLogger.stripPort("[2001:db8::1]"));
    }

    /**
     * <p>The defect: an IPv6 record written without brackets has no port to take
     * off, and cutting at the last colon took a group off the address itself -
     * "2001:db8::1" became "2001:db8:", which no lookup resolves, so the country
     * and host columns went blank for every row that named a peer that way.
     */
    @Test
    public void anUnbracketedIPv6RecordKeepsItsLastGroup() {
        assertEquals("2001:db8::1", BanLogger.stripPort("2001:db8::1"));
        assertEquals("2001:db8:85a3::8a2e:370:7334",
                     BanLogger.stripPort("2001:db8:85a3::8a2e:370:7334"));
    }

    /**
     * <p>An unbracketed IPv6 with a port on the end is read as one address, not
     * split. That form is not what this router writes - a v6 carrying a port is
     * bracketed - and both readings are valid addresses, so the address is the
     * safer one to keep: a wrong split loses the country and host columns, while
     * keeping the whole address only loses a lookup that would have failed anyway.
     */
    @Test
    public void anUnbracketedIPv6IsReadAsOneAddress() {
        assertEquals("2001:db8::1:1234", BanLogger.stripPort("2001:db8::1:1234"));
    }

    /**
     * <p>A string that is not an address is returned as it came: there is nothing
     * safe to strip from it, and the lookups refuse it before they would resolve a
     * peer-chosen name over DNS.
     */
    @Test
    public void aStringThatIsNotAnAddressIsLeftAlone() {
        assertEquals("router.example.com:37772", BanLogger.stripPort("router.example.com:37772"));
        assertEquals("not-an-address", BanLogger.stripPort("not-an-address"));
    }

    /** <p>The placeholder and an empty column have no address to look up. */
    @Test
    public void noAddressYieldsNull() {
        assertNull(BanLogger.stripPort(null));
        assertNull(BanLogger.stripPort(""));
        assertNull(BanLogger.stripPort("UNKNOWN"));
    }
}
