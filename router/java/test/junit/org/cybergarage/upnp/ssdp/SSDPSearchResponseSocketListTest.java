package org.cybergarage.upnp.ssdp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.Test;

/**
 * <p>Whether UPnP discovery is actually listening after the response sockets are
 * opened.
 *
 * <p>The router opens one response socket per interface and only retries on another port
 * when that reports failure, so a list that answers "opened" while every socket in it
 * failed to bind makes the retry loop dead and leaves discovery silently deaf. An
 * interface the router cannot bind - one that is down, or one that is not this host's
 * at all - is that interface's problem: the sockets on the interfaces it can bind have
 * to survive it, and only an empty list is a real failure.
 *
 * @since 0.9.72+
 */
public class SSDPSearchResponseSocketListTest {

    /** <p>An address no host can bind, so its socket always fails to open.</p> */
    private static final String UNBINDABLE = "240.0.0.1";

    /** <p>Runs the open cases; it holds no state. */
    public SSDPSearchResponseSocketListTest() {}

    /** <p>An address literal, without touching the resolver.</p> */
    private static InetAddress addr(String text) {
        try {
            return InetAddress.getByName(text);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * <p>A bindable interface yields one socket that really is bound, which is what the
     * caller means by a successful open.
     */
    @Test
    public void aBindableAddressOpensAWorkingSocket() {
        InetAddress[] binds = {InetAddress.getLoopbackAddress()};
        SSDPSearchResponseSocketList list = new SSDPSearchResponseSocketList(binds);
        try {
            assertTrue(list.open(0));
            assertEquals(1, list.size());
            assertNotNull(list.getSSDPSearchResponseSocket(0).getDatagramSocket());
        } finally {
            list.close();
        }
    }

    /**
     * <p>An address that cannot be bound is not a listening socket, so the open reports
     * failure and the caller can retry. It used to report success with one broken socket
     * in the list, which left the router believing it was listening on nothing.
     */
    @Test
    public void anUnbindableAddressOpensNothing() {
        InetAddress[] binds = {addr(UNBINDABLE)};
        SSDPSearchResponseSocketList list = new SSDPSearchResponseSocketList(binds);
        try {
            assertFalse(list.open(0));
            assertEquals(0, list.size());
        } finally {
            list.close();
        }
    }

    /**
     * <p>One interface the router cannot bind does not take away the sockets it opened
     * on the others: the working socket stays in the list and the open still succeeds.
     */
    @Test
    public void aWorkingInterfaceSurvivesABrokenOne() {
        InetAddress[] binds = {addr(UNBINDABLE), InetAddress.getLoopbackAddress()};
        SSDPSearchResponseSocketList list = new SSDPSearchResponseSocketList(binds);
        try {
            assertTrue(list.open(0));
            assertEquals(1, list.size());
            SSDPSearchResponseSocket sock = list.getSSDPSearchResponseSocket(0);
            assertNotNull(sock.getDatagramSocket());
            assertEquals(InetAddress.getLoopbackAddress().getHostAddress(), sock.getLocalAddress());
        } finally {
            list.close();
        }
    }
}
