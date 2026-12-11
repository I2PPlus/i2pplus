package net.i2p.i2ptunnel;

import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.util.EventDispatcher;

/**
 * <p>HTTP proxy reusing server's I2PSocketManager without outproxy capability.
 */
public class I2PTunnelHTTPBidirProxy extends I2PTunnelHTTPClient implements Runnable {

    /**
     * <p>Create a bidirectional HTTP proxy tunnel on localPort, reusing the
     * server's existing I2P socket manager.
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call startRunning() for that.
     *
     * @param localPort the local port to bind to
     * @param l the logger the tunnel and its listeners write through
     * @param sockMgr the I2P socket manager
     * @param tunnel the I2P tunnel
     * @param notifyThis the event dispatcher for notifications
     * @param clientId the client ID
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelHTTPBidirProxy(int localPort, Logging l, I2PSocketManager sockMgr, I2PTunnel tunnel, EventDispatcher notifyThis, long clientId) {
        super(localPort, l, sockMgr, tunnel, notifyThis, clientId);

        setName("HTTPBidir");
        notifyEvent("openHTTPClientResult", "ok");
    }
}
