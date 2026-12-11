package net.i2p.i2ptunnel.socks;

/**
 * <p>UDP tunnel implementation for SOCKS protocol with multiple port support.
 * <p>
 * This class extends I2PTunnelUDPClientBase to provide UDP tunneling
 * capabilities through SOCKS protocol, supporting multiple bidirectional
 * ports on the UDP side. It manages SOCKSUDPWrapper instances
 * for port multiplexing and handles datagram routing between
 * I2P and local UDP endpoints.
 * <p>
 * Designed for applications requiring UDP communication through I2P,
 * with support for dynamic port addition and removal. The implementation
 * ensures proper reply routing and maintains port mappings for
 * session tracking.
 */

import java.net.InetAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.udpTunnel.I2PTunnelUDPClientBase;

/**
 * <p>A Datagram Tunnel that can have multiple bidirectional ports on the UDP side.
 * <p>
 * TX:
 * (multiple SOCKSUDPPorts -&gt; ) I2PSink
 * <p>
 * RX:
 * (SOCKSUDPWrapper in multiple SOCKSUDPPorts &lt;- ) MultiSink &lt;- I2PSource
 * <p>
 * The replies must be to the same I2CP toPort as the outbound fromPort.
 * If the server does not honor that, the replies will be dropped.
 * <p>
 * The replies must be repliable. Raw datagrams are not supported, and would
 * require a unique source port for each target.
 * <p>
 * Preliminary, untested, possibly incomplete.
 */
public class SOCKSUDPTunnel extends I2PTunnelUDPClientBase {
    /** <p>Open UDP ports, by SOCKS port number. */
    private final Map<Integer, SOCKSUDPPort> ports;
    /** <p>Hands each received datagram to its port. */
    private final MultiSink<SOCKSUDPPort> demuxer;

    /**
     * <p>Set up a tunnel with no UDP side yet.
     * Use add() for each port.
     *
     * @param tunnel the parent tunnel supplying the logging facility, event
     *               dispatcher, I2CP session and client options for the UDP association
     */
    public SOCKSUDPTunnel(I2PTunnel tunnel) {
        super(null, tunnel, tunnel, tunnel);

        this.ports = new ConcurrentHashMap<>(1);
        this.demuxer = new MultiSink<>(ports);
        setSink(this.demuxer);
    }


    /**
     * <p>Adds a new UDP port to the tunnel for bidirectional SOCKS UDP communication.
     *
     * @param host the local address to bind to
     * @param port the local port to bind to, or 0 for any available port
     * @return the actual port number the socket was bound to
     * @since 0.9.53
     */
    public int add(InetAddress host, int port) {
        SOCKSUDPPort sup = new SOCKSUDPPort(host, port, ports);
        this.ports.put(Integer.valueOf(sup.getPort()), sup);
        sup.setSink(this);
        sup.start();
        return sup.getPort();
    }

    /**
     * <p>Removes a UDP port from the tunnel and stops its associated resources.
     *
     * @param port the UDP port number to remove
     * @since 0.9.53
     */
    public void remove(Integer port) {
        SOCKSUDPPort sup = this.ports.remove(port);
        if (sup != null)
            sup.stop();
    }

    /**
     * <p>Starts the tunnel and begins processing datagrams.
     * Ports must be added after this call.
     *
     * @since 0.9.53
     */
    @Override
    public final void startRunning() {
        super.startRunning();
        // demuxer start() doesn't do anything
        startall();
    }

    /**
     * <p>Closes the tunnel and all associated ports.
     *
     * @param forced if true, force immediate close without graceful shutdown
     * @return true if closed successfully
     * @since 0.9.53
     */
    @Override
    public boolean close(boolean forced) {
        stopall();
        return super.close(forced);
    }

    /** <p>You should really add() after {@link #startRunning()}. */
    private void startall() { /* no-op */ }

    /** <p>Closes every open UDP port. */
    private void stopall() {
         for (SOCKSUDPPort sup : this.ports.values()) {
              sup.stop();
         }
         this.ports.clear();
    }
}
