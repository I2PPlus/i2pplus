/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel.irc;

import java.io.IOException;
import java.net.Socket;
import net.i2p.I2PException;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.I2PTunnelClientBase;
import net.i2p.i2ptunnel.I2PTunnelRunner;
import net.i2p.i2ptunnel.Logging;
import net.i2p.util.EventDispatcher;

/**
 * <p>A standard client, using an existing socket manager.
 * Targets a single destination and port.
 * Naming resolution is delayed until connect time.
 *
 * @since 0.8.9
 */
public class I2PTunnelDCCClient extends I2PTunnelClientBase {

    /** <p>Destination of the DCC peer, resolved only at connect time. */
    private final String _dest;
    /** <p>Port the DCC peer listens on. */
    private final int _remotePort;
    /** <p>When this client's tunnel stops being kept alive, in ms. Volatile: the runner writes it on stop, the filter and expiry sweep read it. */
    private volatile long _expires;

    /** <p>How long an inbound DCC tunnel is kept - 30 minutes. */
    private static final long INBOUND_EXPIRE = 30*(long) 60*1000;
    /** <p>How long after the last use an inbound DCC tunnel is stopped - 30 minutes. */
    private static final long INBOUND_STOP_EXPIRE = 30*(long) 60*1000;
    /** <p>Event fired when DCC connection starts. */
    public static final String CONNECT_START_EVENT = "connectionStarted";
    /** <p>Event fired when DCC connection stops. */
    public static final String CONNECT_STOP_EVENT = "connectionStopped";

    /**
     * <p>Create an IRC DCC client tunnel, offering one outbound file transfer
     * connection to dest:remotePort.
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call startRunning() for that.
     *
     * @param dest the target, presumably b32
     * @param localPort if 0, use any port, get actual port selected with getLocalPort()
     * @param remotePort port on the remote IRC side that the transfer will use
     * @param l logging implementation, passed to the superclass for this client
     * @param sktMgr socket manager used to open the I2P socket and send on it
     * @param notifyThis dispatcher notified of the connect and stop events
     * @param tunnel the owning tunnel, supplying the router context and clock
     * @param clientId id handed to the superclass to tag jobs and log messages
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelDCCClient(String dest, int localPort, int remotePort, Logging l,
                           I2PSocketManager sktMgr, EventDispatcher notifyThis,
                           I2PTunnel tunnel, long clientId) throws IllegalArgumentException {
        super(localPort, l, sktMgr, tunnel, notifyThis, clientId);
        _dest = dest;
        _remotePort = remotePort;
        _expires = tunnel.getContext().clock().now() + INBOUND_EXPIRE;

        setName("DCCTX");
    }

    /**
     * <p>Accept one connection only.
     */
    protected void clientConnectionRun(Socket s) {
        I2PSocket i2ps = null;
        if (_log.shouldInfo())
            _log.info("Opening DCC connection to " + _dest + ':' + _remotePort);
        Destination dest = _context.namingService().lookup(_dest);
        if (dest == null) {
            _log.error("Could not find leaseset for DCC connection to " + _dest + ':' + _remotePort);
            closeSocket(s);
            stop();
            notifyEvent(CONNECT_STOP_EVENT, Integer.valueOf(getLocalPort()));
            return;
        }

        I2PSocketOptions opts = sockMgr.buildOptions();
        opts.setPort(_remotePort);
        try {
            i2ps = createI2PSocket(dest, opts);
            Thread t = new Runner(s, i2ps);
            // we are called from an unlimited thread pool, so run inline
            t.run();
        } catch (IOException ex) {
            _log.error("Could not make DCC connection to " + _dest + ':' + _remotePort, ex);
            notifyEvent(CONNECT_STOP_EVENT, Integer.valueOf(getLocalPort()));
        } catch (I2PException ex) {
            _log.error("Could not make DCC connection to " + _dest + ':' + _remotePort, ex);
            notifyEvent(CONNECT_STOP_EVENT, Integer.valueOf(getLocalPort()));
        } finally {
            // only because we are running it inline
            closeSocket(s);
            if (i2ps != null) {
                try { i2ps.close(); } catch (IOException ioe) { /* ignored */ }
            }
        }
        stop();
    }

    /**
     * <p>Returns the expiration time for this DCC connection.
     *
     * @return the expiration time in milliseconds since epoch
     * @since 0.8.9
     */
    public long getExpires() {
        return _expires;
    }

    /**
     * <p>Returns the destination base32 address for this DCC connection.
     *
     * @return the destination Base32 address
     * @since 0.8.9
     */
    public String getDest() {
        return _dest;
    }

    /**
     * <p>Returns the remote port for this DCC connection.
     *
     * @return the remote port number
     * @since 0.8.9
     */
    public int getRemotePort() {
        return _remotePort;
    }

    /**
     * <p>Stop listening for new sockets.
     * We can't call super.close() as it kills all sockets in the sockMgr.
     */
    public void stop() {
        open = false;
        try {
            ss.close();
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Just so we can do the callbacks.
     *
     * @since 0.8.9
     */
    private class Runner extends I2PTunnelRunner {

        /**
         * <p>Does NOT start itself. Caller must call run() directly.
         *
         * @param s the local socket
         * @param i2ps the I2P socket
         * @since 0.8.9
         */
        public Runner(Socket s, I2PSocket i2ps) {
            super(s, i2ps, sockLock, null, null, mySockets, (FailCallback) null);
        }

        /**
         * <p>Brackets the superclass transfer with connect start/stop events and
         * extends the inbound expiry on either side.
         */
        @Override
        public void run() {
            _expires = getTunnel().getContext().clock().now() + INBOUND_STOP_EXPIRE;
            notifyEvent(CONNECT_START_EVENT, I2PTunnelDCCClient.this);
            super.run();
            _expires = getTunnel().getContext().clock().now() + INBOUND_STOP_EXPIRE;
            notifyEvent(CONNECT_STOP_EVENT, Integer.valueOf(getLocalPort()));
        }
    }
}
