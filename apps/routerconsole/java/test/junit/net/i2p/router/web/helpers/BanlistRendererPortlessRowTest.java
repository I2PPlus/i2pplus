package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * <p>A sessionban row whose address column carries no port is read as an address
 * with nothing after it.
 *
 * <p>The router writes that form when it knows the address it talked to but has no
 * port for it - the transport's peer-address cache holds an address only - and it
 * used to write {@code :0} instead, a port it never reported on 28,205 of the
 * 29,775 IPv4 rows in one router's ban log. Splitting the column at the last
 * colon is only correct when there is one: an address read that way without a
 * port would lose its last group, and an IPv4 address with no port at all would
 * read as a host and a port that is part of the address.
 *
 * @since 0.9.72+
 */
public class BanlistRendererPortlessRowTest {

    /**
     * <p>Builds nothing - the decisions under test are statics.
     */
    public BanlistRendererPortlessRowTest() {}

    /**
     * <p>An address with a port splits into the two parts the table shows.
     */
    @Test
    public void anAddressWithAPortSplits() {
        assertEquals("1.2.3.4", BanlistRenderer.extractIP("1.2.3.4:5222"));
        assertEquals("5222", BanlistRenderer.extractPort("1.2.3.4:5222"));
        assertEquals("2001:db8::1", BanlistRenderer.extractIP("[2001:db8::1]:5222"));
        assertEquals("5222", BanlistRenderer.extractPort("[2001:db8::1]:5222"));
    }

    /**
     * <p>An address with no port stays whole and reports no port. The last group
     * of a dotted address is not a port number.
     */
    @Test
    public void anAddressWithNoPortStaysWhole() {
        assertEquals("1.2.3.4", BanlistRenderer.extractIP("1.2.3.4"));
        assertNull(BanlistRenderer.extractPort("1.2.3.4"));
        assertEquals("2001:db8::1", BanlistRenderer.extractIP("2001:db8::1"));
        assertNull(BanlistRenderer.extractPort("2001:db8::1"));
    }

    /**
     * <p>A bracketed address with nothing after the bracket is still the address,
     * and no port.
     */
    @Test
    public void aBracketedAddressWithNoPortHasNone() {
        assertEquals("2001:db8::1", BanlistRenderer.extractIP("[2001:db8::1]"));
        assertNull(BanlistRenderer.extractPort("[2001:db8::1]"));
    }
}
