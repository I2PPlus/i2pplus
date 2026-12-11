package net.i2p.router.transport.udp;

/**
 * <p>Listener for socket events.
 * @since 0.9.16
 */
interface SocketListener {
    /**
     * <p>Notification that the socket failed.
     */
    public void fail();
}
