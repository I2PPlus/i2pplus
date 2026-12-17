package net.i2p.router.transport;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * <p>The system-proxy probe accepts the empty list {@link java.net.ProxySelector}
 * is allowed to return.
 *
 * <p>{@code ProxySelector.select()} is documented to hand back a list that may be
 * empty, and the transport manager read element zero of it without checking the
 * size, on a path that runs while transports start up with nothing above it
 * catching an exception. An empty list is the same answer as a direct entry -
 * nothing proxies the connection - so it is not a failure to report.
 *
 * @since 0.9.72+
 */
public class TransportManagerProxyProbeTest {

    /** <p>A proxy at a documentation address, for the proxied cases. */
    private static final Proxy HTTP_PROXY =
        new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 3128));

    /** <p>A SOCKS proxy, the other kind a selector may name. */
    private static final Proxy SOCKS_PROXY =
        new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", 1080));

    /** <p>The direct connection every selector may offer.</p> */
    private static final Proxy DIRECT = Proxy.NO_PROXY;

    /**
     * <p>Builds nothing - the decision under test is a static of
     * {@link TransportManager} and its input is passed in as an argument.
     */
    public TransportManagerProxyProbeTest() {
    }

    /** <p>No proxy at all is a direct connection, not a proxied one.</p> */
    @Test
    public void anEmptyListIsNotProxied() {
        List<Proxy> empty = Collections.emptyList();
        assertFalse(TransportManager.proxiedByFirst(empty));
    }

    /** <p>A direct entry leaves UPnP alone.</p> */
    @Test
    public void aDirectProxyIsNotProxied() {
        assertFalse(TransportManager.proxiedByFirst(Collections.singletonList(DIRECT)));
    }

    /** <p>An HTTP or SOCKS entry is a proxy, and disables UPnP.</p> */
    @Test
    public void anHttpOrSocksProxyIsProxied() {
        assertTrue(TransportManager.proxiedByFirst(Collections.singletonList(HTTP_PROXY)));
        assertTrue(TransportManager.proxiedByFirst(Collections.singletonList(SOCKS_PROXY)));
    }

    /**
     * <p>Only the first entry decides: the selector lists the proxies in the
     * order they should be tried, so a direct entry first means the connection
     * goes out directly and UPnP stays on.
     */
    @Test
    public void onlyTheFirstEntryDecides() {
        assertFalse(TransportManager.proxiedByFirst(Arrays.asList(DIRECT, HTTP_PROXY)));
        assertTrue(TransportManager.proxiedByFirst(Arrays.asList(HTTP_PROXY, DIRECT)));
    }
}
