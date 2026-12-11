package net.i2p.router.networkdb.reseed;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether the https reseed proxy that was saved can carry proxy credentials.
 * <p>
 * The reseed page puts the proxy type and the "Proxy requires authorization"
 * checkbox beside each other, and nothing stopped the pair being saved as
 * SOCKS 4 plus authentication. SSLEepGet refuses to connect through a SOCKS 4
 * proxy when credentials are set - "Authorization unsupported on SOCKS 4" - so
 * every reseed fetch failed at the proxy, and the only trace was an EepGet
 * attempt line in the logs an hour later. The combination is now reported when
 * it is submitted, and the authentication flag is left off.
 *
 * @since 0.9.72+
 */
public class ReseedProxyAuthDecisionTest {

    /** <p>Runs the decision; it holds no state. */
    public ReseedProxyAuthDecisionTest() {}

    /**
     * <p>SOCKS 4 has no credential exchange, so asking for authentication on it is
     * the combination that stopped reseeding.
     */
    @Test
    public void socks4WithAuthIsUnsupported() {
        assertTrue(Reseeder.proxyAuthUnsupported("SOCKS4", true));
    }

    /**
     * <p>The value is compared the way it is read: the property is upper-cased at
     * fetch time, and the form writes it as typed, so a saved "socks4" means the
     * same proxy.
     */
    @Test
    public void socks4IsUnsupportedInAnyCase() {
        assertTrue(Reseeder.proxyAuthUnsupported("socks4", true));
        assertTrue(Reseeder.proxyAuthUnsupported("Socks4", true));
    }

    /**
     * <p>SOCKS 5 negotiates a username and password, so authentication is valid
     * there and must be left as the user set it.
     */
    @Test
    public void socks5WithAuthIsFine() {
        assertFalse(Reseeder.proxyAuthUnsupported("SOCKS5", true));
    }

    /**
     * <p>An HTTP proxy answers a 407 and takes Basic or Digest credentials, and the
     * outproxy needs no proxy credentials at all.
     */
    @Test
    public void otherProxyTypesWithAuthAreFine() {
        assertFalse(Reseeder.proxyAuthUnsupported("HTTP", true));
        assertFalse(Reseeder.proxyAuthUnsupported("INTERNAL", true));
        assertFalse(Reseeder.proxyAuthUnsupported("NONE", true));
    }

    /**
     * <p>No authentication requested is never a conflict, whatever the proxy type.
     */
    @Test
    public void noAuthIsNeverUnsupported() {
        assertFalse(Reseeder.proxyAuthUnsupported("SOCKS4", false));
        assertFalse(Reseeder.proxyAuthUnsupported("SOCKS5", false));
        assertFalse(Reseeder.proxyAuthUnsupported(null, false));
    }

    /**
     * <p>A missing or empty proxy type means no https proxy at all, so there is no
     * proxy to fail - and a null value must not throw.
     */
    @Test
    public void noProxyTypeIsNotUnsupported() {
        assertFalse(Reseeder.proxyAuthUnsupported(null, true));
        assertFalse(Reseeder.proxyAuthUnsupported("", true));
    }
}
