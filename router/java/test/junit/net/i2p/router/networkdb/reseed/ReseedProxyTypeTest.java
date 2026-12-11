package net.i2p.router.networkdb.reseed;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.SSLEepGet;

/**
 * <p>Whether the configured https reseed proxy type is one a reseed fetch can use.
 * <p>
 * {@code router.reseedSSLProxyType} has no control on the reseed page, so it is
 * hand-typed into router.config, and {@link SSLEepGet.ProxyType} has seven values
 * while a reseed can use five of them. HTTPS and TRANSPARENT reach
 * {@code SSLEepGet}'s connect switch and throw "Unsupported proxy type" there, so
 * every reseed URL failed with that one line and no reseed happened; a name that is
 * not one of the seven threw out of the reseed request and surfaced as "Reseed
 * failed to start" over a stack trace naming neither the property nor the value.
 * Both now resolve to HTTP, and the substitution is logged - while the unset default
 * is not.
 *
 * @since 0.9.72+
 */
public class ReseedProxyTypeTest {

    /**
     * <p>The five types a reseed can be configured to use are used as configured.
     */
    @Test
    public void testUsableTypesAreKept() {
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("HTTP"));
        assertEquals(SSLEepGet.ProxyType.SOCKS4, Reseeder.reseedProxyType("SOCKS4"));
        assertEquals(SSLEepGet.ProxyType.SOCKS5, Reseeder.reseedProxyType("SOCKS5"));
        assertEquals(SSLEepGet.ProxyType.INTERNAL, Reseeder.reseedProxyType("INTERNAL"));
        assertEquals(SSLEepGet.ProxyType.NONE, Reseeder.reseedProxyType("NONE"));
    }

    /**
     * <p>The property is matched the way every other proxy type in the tree is -
     * case-insensitively and ignoring the whitespace a hand-edited line picks up.
     */
    @Test
    public void testMatchingIsLenient() {
        assertEquals(SSLEepGet.ProxyType.SOCKS5, Reseeder.reseedProxyType("socks5"));
        assertEquals(SSLEepGet.ProxyType.SOCKS5, Reseeder.reseedProxyType("  SOCKS5  "));
    }

    /**
     * <p>The two enum values {@code SSLEepGet} throws on are not reseed options, so
     * they become the default rather than a failed fetch.
     */
    @Test
    public void testUnusableTypesFallBackToHTTP() {
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("HTTPS"));
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("TRANSPARENT"));
    }

    /**
     * <p>A name that is not one of the seven used to throw out of the reseed request,
     * leaving "Reseed failed to start" and a stack trace in place of a reseed.
     */
    @Test
    public void testUnknownNameFallsBackToHTTP() {
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("socks5a"));
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("SOCKS 5"));
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("http://proxy"));
    }

    /**
     * <p>An unset or empty property is the documented default, not a bad value, and it
     * must not be reported as one.
     */
    @Test
    public void testUnsetIsHTTP() {
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType(null));
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType(""));
        assertEquals(SSLEepGet.ProxyType.HTTP, Reseeder.reseedProxyType("   "));
    }

    /**
     * <p>A reseed with SSL proxying enabled and this property never typed is the normal
     * configuration, so resolving it to HTTP must not put a warning in the log.
     */
    @Test
    public void testDefaultsAreNotReported() {
        assertFalse(Reseeder.proxyTypeWasReplaced(null, SSLEepGet.ProxyType.HTTP));
        assertFalse(Reseeder.proxyTypeWasReplaced("", SSLEepGet.ProxyType.HTTP));
        assertFalse(Reseeder.proxyTypeWasReplaced("   ", SSLEepGet.ProxyType.HTTP));
        assertFalse(Reseeder.proxyTypeWasReplaced("HTTP", SSLEepGet.ProxyType.HTTP));
        assertFalse(Reseeder.proxyTypeWasReplaced("http", SSLEepGet.ProxyType.HTTP));
        assertFalse(Reseeder.proxyTypeWasReplaced("  socks5  ", SSLEepGet.ProxyType.SOCKS5));
    }

    /**
     * <p>Anything that was written down and then not used is worth one line saying so -
     * otherwise the operator is left reading a reseed that quietly went out over a
     * different proxy than they configured.
     */
    @Test
    public void testReplacementsAreReported() {
        assertTrue(Reseeder.proxyTypeWasReplaced("HTTPS", SSLEepGet.ProxyType.HTTP));
        assertTrue(Reseeder.proxyTypeWasReplaced("TRANSPARENT", SSLEepGet.ProxyType.HTTP));
        assertTrue(Reseeder.proxyTypeWasReplaced("socks5a", SSLEepGet.ProxyType.HTTP));
        assertTrue(Reseeder.proxyTypeWasReplaced("SOCKS5", SSLEepGet.ProxyType.HTTP));
    }
}
