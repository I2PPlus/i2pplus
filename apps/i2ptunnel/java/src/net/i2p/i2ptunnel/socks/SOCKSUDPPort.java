package net.i2p.i2ptunnel.socks;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.udp.*;

/**
 * <p>Implements a UDP port and Socks encapsulation / decapsulation.
 * This is for a single port. If there is demuxing for multiple
 * ports, it happens outside of here.
 * <p>
 * TX:
 *   UDPSource -&gt; SOCKSUDPUnwrapper -&gt; (I2PSink in {@link SOCKSUDPTunnel})
 * <p>
 * RX:
 *   UDPSink &lt;- SOCKSUDPWrapper ( &lt;- MultiSink &lt;- I2PSource in SOCKSUDPTunnel)
 * <p>
 * The Unwrapper passes headers to the Wrapper through a cache.
 * MultiSink routes packets based on toPort.
 */
public class SOCKSUDPPort implements Source, Sink {
    /** <p>Sends datagrams into the tunnel. */
    private final UDPSink udpsink;
    /** <p>Delivers datagrams arriving from the tunnel. */
    private final UDPSource udpsource;
    /** <p>Adds the SOCKS framing on the way out. */
    private final SOCKSUDPWrapper wrapper;
    /** <p>Removes the SOCKS framing on the way in. */
    private final SOCKSUDPUnwrapper unwrapper;

    /**
     * <p>Creates a SOCKS UDP port bound to a local address and port, wiring together
     * the I2P and UDP halves of the encapsulation over a shared header cache.
     *
     * @param host the local address to bind the UDP socket to
     * @param port the local UDP port to bind, or 0 to let the OS choose one
     * @param replyMap the map from reply port to SOCKSUDPPort, used by the MultiSink for demux
     */
    public SOCKSUDPPort(InetAddress host, int port, Map<Integer, SOCKSUDPPort> replyMap) {

        // this passes the host and port from UDPUnwrapper to UDPWrapper
        Map<I2PSocketAddress, SOCKSHeader> cache = new ConcurrentHashMap<>(4);

        // rcv from I2P and send to a port
        this.wrapper = new SOCKSUDPWrapper(cache);
        this.udpsink = new UDPSink(host, port);
        this.wrapper.setSink(this.udpsink);

        // rcv from the same port and send to I2P
        DatagramSocket sock = this.udpsink.getSocket();
        this.udpsource = new UDPSource(sock);
        this.unwrapper = new SOCKSUDPUnwrapper(cache);
        this.udpsource.setSink(this.unwrapper);
    }

    /**
     * <p>Returns the UDP port number that this port is listening on.
     *
     * @return the local UDP port number
     * @since 0.9.53
     */
    public int getPort() {
        return this.udpsink.getPort();
    }

    /**
     * <p>Sets the sink for incoming UDP datagrams from I2P.
     *
     * @param sink the sink to receive processed UDP datagrams
     * @since 0.9.53
     */
    public void setSink(Sink sink) {
        this.unwrapper.setSink(sink);
    }

    /**
     * <p>Starts the UDP source to begin receiving datagrams.
     *
     * @since 0.9.53
     */
    public void start() {
        // the other Sources don't use start
        this.udpsource.start();
    }

    /**
     * <p>Stops the UDP source and sink, closing the underlying sockets.
     *
     * @since 0.9.53
     */
    public void stop() {
        this.udpsink.stop();
        this.udpsource.stop();
    }

    /**
     * <p>May throw RuntimeException from underlying sink.

     * @param from will be passed along
     * @param fromPort will be passed along
     * @param toPort will be passed along
     * @throws RuntimeException if the wrapped sink fails to send the data
     * @since 0.9.53 added fromPort and toPort parameters
     */
    public void send(Destination from, int fromPort, int toPort, byte[] data) {
        this.wrapper.send(from, fromPort, toPort, data);
    }
}
