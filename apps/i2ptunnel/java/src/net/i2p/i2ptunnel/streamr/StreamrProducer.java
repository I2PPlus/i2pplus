package net.i2p.i2ptunnel.streamr;

import java.io.File;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.i2ptunnel.udpTunnel.I2PTunnelUDPServerBase;
import net.i2p.util.EventDispatcher;

/**
 * <p>Streamr producer that acts as an I2P server and UDP client,
 * receiving UDP data on a configured port and forwarding it through I2P.
 */
public class StreamrProducer extends I2PTunnelUDPServerBase {

    /**
     * <p>Creates a Streamr producer that receives UDP data and forwards it through I2P.
     *
     * @param port local UDP port to listen on
     * @param privkey I2P private key file for the destination
     * @param privkeyname name of the private key
     * @param l the logging facility passed on to the superclass
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the owning I2PTunnel, which supplies the client options and context
     * @since 0.9.53
     */
    public StreamrProducer(int port,
                           File privkey, String privkeyname, Logging l,
                           EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(privkey, privkeyname, l, notifyThis, tunnel);

        // The broadcaster
        this.multi = new MultiSource();
        this.multi.setSink(this);

        // The listener
        Sink subscriber = new Subscriber(this.multi);
        setSink(subscriber);

        // now start udp-server
        this.server = new UDPSource(port);
        this.server.setSink(this.multi);
    }

    /**
     * <p>Starts the UDP server and begins forwarding data.
     * @since 0.9.53
     */
    @Override
    public final void startRunning() {
        super.startRunning();
        this.server.start();
        l.log("Streamr server ready");
    }

    /**
     * <p>Stops the server and releases resources.
     * @param forced if true, forces immediate close
     * @return true if closed successfully
     * @since 0.9.53
     */
    @Override
    public boolean close(boolean forced) {
        this.server.stop();
        this.multi.stop();
        return super.close(forced);
    }

    /** <p>Hands the incoming feed to this tunnel's listeners. */
    private final MultiSource multi;
    /** <p>The UDP socket the feed arrives on. */
    private final UDPSource server;
}
