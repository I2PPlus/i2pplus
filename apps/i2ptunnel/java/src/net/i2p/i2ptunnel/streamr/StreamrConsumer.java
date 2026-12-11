package net.i2p.i2ptunnel.streamr;

import java.net.InetAddress;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.i2ptunnel.udpTunnel.I2PTunnelUDPClientBase;
import net.i2p.util.EventDispatcher;

/**
 * <p>Streamr consumer that acts as an I2P client and UDP server,
 * receiving data from I2P destinations and forwarding it to a configured UDP host/port.
 */
public class StreamrConsumer extends I2PTunnelUDPClientBase {

    /**
     * <p>
     * Creates a Streamr consumer that receives data from I2P and forwards it to a UDP destination.
     *
     * @param host UDP destination hostname
     * @param port UDP destination port
     * @param destination I2P destination to subscribe to
     * @param l the Logging instance this tunnel's status messages are sent to
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the parent tunnel, supplying the context and I2CP options
     * @since 0.9.53
     */
    public StreamrConsumer(InetAddress host, int port, String destination,
                           Logging l, EventDispatcher notifyThis,
                           I2PTunnel tunnel) {
        super(destination, l, notifyThis, tunnel);

        UDPSink udps = new UDPSink(host, port);
        int localPort = udps.getPort();
        this.sink = udps;
        setSink(this.sink);

        this.pinger = new Pinger(_context, localPort);
        this.pinger.setSink(this);
    }

    /**
     * <p>Starts the consumer and begins receiving data.
     * @since 0.9.53
     */
    @Override
    public final void startRunning() {
        super.startRunning();
        this.pinger.start();
        l.log("Streamr client ready");
    }

    /**
     * <p>Stops the consumer and releases resources.
     * @param forced if true, forces immediate close
     * @return true if closed successfully
     * @since 0.9.53
     */
    @Override
    public boolean close(boolean forced) {
        this.pinger.stop();
        this.sink.stop();
        return super.close(forced);
    }

    /** <p>Where received messages are delivered. */
    private final UDPSink sink;
    /** <p>Sends the keep-alive pings. */
    private final Pinger pinger;
}
