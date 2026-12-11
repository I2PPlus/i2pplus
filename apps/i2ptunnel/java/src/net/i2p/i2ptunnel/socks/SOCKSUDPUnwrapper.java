package net.i2p.i2ptunnel.socks;

import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.Log;

/**
 * <p>Strip a SOCKS header off a datagram, convert it to a Destination and port
 * Ref: RFC 1928.
 */
public class SOCKSUDPUnwrapper implements Source, Sink {
    /** <p>Where the unwrapped datagram is passed on. */
    private Sink sink;
    /** <p>Headers remembered for each peer address */
    private final Map<I2PSocketAddress, SOCKSHeader> cache;

    /**
     * <p>Hold the header cache that maps each unwrapped destination back to the
     * SOCKS header its returning datagrams must be re-encased with.
     *
     * @param cache put headers here to pass to SOCKSUDPWrapper
     */
    public SOCKSUDPUnwrapper(Map<I2PSocketAddress, SOCKSHeader> cache) {
        this.cache = cache;
    }

    /**
     * <p>Sets the sink for outgoing unwrapped UDP datagrams.
     *
     * @param sink the sink to receive unwrapped datagrams
     * @since 0.9.53
     */
    @Override
    public void setSink(Sink sink) {
        this.sink = sink;
    }

    /**
     * <p>Starts the unwrapper. No-op for this implementation.
     *
     * @since 0.9.53
     */
    @Override
    public void start() { /* no-op */ }

    /**
     *
     * <p>May throw RuntimeException from underlying sink.
     * @param ignoredFrom unused; the SOCKS header in the data supplies the
     * destination instead, as this unwrapper never sends
     * from itself
     * @param fromPort will be passed along
     * @param toPort the UDP port to send to, taken from the SOCKS header
     * rather than from this argument
     * @throws RuntimeException if the downstream sink fails to send the unwrapped data
     * @since 0.9.53 added fromPort and toPort parameters
     */
    public void send(Destination ignoredFrom, int fromPort, int toPort, byte[] data) {
        SOCKSHeader h;
        try {
            h = new SOCKSHeader(data);
        } catch (IllegalArgumentException iae) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(SOCKSUDPUnwrapper.class);
            log.error(iae.toString());
            return;
        }
        Destination dest = h.getDestination();
        if (dest == null) {
            // no, we aren't going to send non-i2p traffic to a UDP outproxy :)
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(SOCKSUDPUnwrapper.class);
            log.error("Destination not found: " + h.getHost());
            return;
        }

        cache.put(new I2PSocketAddress(dest, toPort), h);

        int headerlen = h.getBytes().length;
        byte[] unwrapped = new byte[data.length - headerlen];
        System.arraycopy(data, headerlen, unwrapped, 0, unwrapped.length);
        // We pass the local DatagramSocket's port through as the I2CP from port,
        // so that it will come back as the toPort in the reply,
        // and MultiSink will send it to the right SOCKSUDPWrapper/SOCKSUDPPort
        this.sink.send(dest, fromPort, h.getPort(), unwrapped);
    }
}
