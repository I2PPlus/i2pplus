package net.i2p.util;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the SOCKS 4 to SOCKS 5 fallback for an IPv6 destination in
 * {@link SSLEepGet#useSocks5Fallback}.
 */
public class SSLEepGetSocksFallbackTest {

    /**
     * <p>SOCKS 4 has no field for an IPv6 destination, so the fetch has to ask the
     * same proxy over SOCKS 5 or fail without ever reaching it.
     */
    @Test
    public void testFallsBackForIPv6() {
        assertTrue(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, "2001:db8::1"));
        assertTrue(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, "::1"));
    }

    /**
     * <p>Everything a SOCKS 4 proxy can name stays on SOCKS 4 - an upgrade the proxy
     * may not implement is not worth paying for when the request would have worked.
     */
    @Test
    public void testKeepsSocks4ForEverythingElse() {
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, "192.0.2.1"));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, "reseed.example.i2p"));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, "2001:db8::1/64"));
    }

    /**
     * <p>Only a configured SOCKS 4 proxy is upgraded: SOCKS 5 already names IPv6, and
     * the other proxy types do not speak SOCKS at all.
     */
    @Test
    public void testOnlySocks4IsUpgraded() {
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS5, "2001:db8::1"));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.HTTP, "2001:db8::1"));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.INTERNAL, "2001:db8::1"));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.NONE, "2001:db8::1"));
        assertFalse(SSLEepGet.useSocks5Fallback(null, "2001:db8::1"));
    }

    /**
     * <p>A missing host is not an IPv6 host - the caller's own argument checks report it.
     */
    @Test
    public void testNoFallbackWithoutAHost() {
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, null));
        assertFalse(SSLEepGet.useSocks5Fallback(SSLEepGet.ProxyType.SOCKS4, ""));
    }
}
