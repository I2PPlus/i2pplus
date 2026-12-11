/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel.udpTunnel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PSocketAddress;
import net.i2p.crypto.SigType;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.I2PTunnelTask;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.EventDispatcher;

/**
 * <p>Base client class that sets up an I2P Datagram client destination.
 * The UDP side is not implemented here, as there are at least
 * two possibilities:
 * <p>
 * 1) UDP side is a "server"
 * Example: Streamr Consumer
 * - Configure a destination host and port
 * - External application sends no data
 * - Extending class must have a constructor with host and port arguments
 * <p>
 * 2) UDP side is a client/server
 * Example: SOCKS UDP (DNS requests?)
 * - configure an inbound port and a destination host and port
 * - External application sends and receives data
 * - Extending class must have a constructor with host and 2 port arguments
 * <p>
 * So the implementing class must create a UDPSource and/or UDPSink,
 * and must call {@link #setSink}.
 */
 public abstract class I2PTunnelUDPClientBase extends I2PTunnelTask implements Source, Sink {

    /** <p>The I2P app context. */
    protected I2PAppContext _context;
    /** <p>Logging instance. */
    protected Logging l;

    /** <p>Default connect timeout. */
    static final long DEFAULT_CONNECT_TIMEOUT = (long) 60 * 1000;

    /** <p>Counts the client ids handed out. */
    private static final AtomicLong __clientId = new AtomicLong();
    /** <p>Unique client identifier. */
    protected long _clientId;

    /** <p>Guards starting the destination's sockets. */
    private final Object startLock = new Object();
    /** <p>The session carrying the datagrams. */
    private final I2PSession _session;
    /** <p>Reads datagrams arriving from I2P. */
    private final Source _i2pSource;
    /** <p>Sends datagrams out over I2P. */
    private final Sink _i2pSink;

    /**
     * <p>Set up the I2P client, destination keypair, and I2CP session for
     * this tunnel.
     *
     * @param destination I2P destination to send to; null for send-to-anyone
     * @param l the logging facility used for this tunnel's output
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the parent tunnel, supplying the context and I2CP options
     * @throws IllegalArgumentException if the I2CP configuration is so broken
     *                                  that we can't create a socketManager
     */
    public I2PTunnelUDPClientBase(String destination, Logging l, EventDispatcher notifyThis,
                                  I2PTunnel tunnel) throws IllegalArgumentException {
        super("UDPServer", notifyThis, tunnel);
        _clientId = __clientId.incrementAndGet();
        this.l = l;

        _context = tunnel.getContext();

        tunnel.getClientOptions().setProperty("i2cp.dontPublishLeaseSet", "true");

        // Create the I2P client and its destination keypair.
        I2PClient client = I2PClientFactory.createClient(tunnel.getContext());
        byte[] key;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            SigType stype = I2PClient.DEFAULT_SIGTYPE;
            String st = tunnel.getClientOptions().getProperty(I2PClient.PROP_SIGTYPE);
            if (st != null) {
                SigType type = SigType.parseSigType(st);
                if (type != null)
                    stype = type;
                else
                    l.log("Unsupported sig type " + st);
            }
            client.createDestination(out, stype);
            key = out.toByteArray();
        } catch(Exception exc) {
            throw new RuntimeException("failed to create i2p-destination", exc);
        }

        // Create an I2CP session from the destination keypair.
        try {
            ByteArrayInputStream in = new ByteArrayInputStream(key);
            _session = client.createSession(in, tunnel.getClientOptions());
            connected(_session);
        } catch(Exception exc) {
            throw new RuntimeException("failed to create session", exc);
        }

        // Setup the source. Handle both repliable and raw datagrams, on all ports.
        _i2pSource = new I2PSource(_session, I2PSource.Protocol.BOTH);

        // Setup the sink. Always send repliable datagrams.
        if (destination != null && !destination.isEmpty()) {
            I2PSocketAddress addr = new I2PSocketAddress(destination);
            if (addr.isUnresolved()) {
                // unlike in I2PTunnelClient, we don't defer and retry resolution later
                l.log("Could not resolve " + destination);
                throw new RuntimeException("failed to create session - could not resolve " + destination);
            }
            _i2pSink = new I2PSink(_session, addr.getAddress(), false, addr.getPort());
        } else {
            _i2pSink = new I2PSinkAnywhere(_session, false);
        }
    }

    /**
     * <p>Starts the tunnel and begins processing datagrams.
     * Classes should override to start UDP side as well.
     *
     * @since 0.9.53
     */
    public void startRunning() {
        synchronized (startLock) {
            try {
                _session.connect();
            } catch(I2PSessionException exc) {
                throw new RuntimeException("failed to connect session", exc);
            }
            start();
            startLock.notifyAll();
        }
        open = true;
    }

    /**
     * <p>Closes the tunnel and destroys the session.
     *
     * @param forced if true, force immediate close without graceful shutdown
     * @return true if closed successfully
     * @since 0.9.53
     */
    @Override
    public boolean close(boolean forced) {
        // No early return on !open: startRunning() can throw after the session
        // is created (connect failure), leaving open false — the session would
        // never be destroyed and its tunnels and streams leak.
        if (_session != null) {
            try {
                _session.destroySession();
            } catch (I2PSessionException ise) { /* ignored */ }
        }
        if (open) {
            l.log("Closing client " + toString());
        }
        open = false;
        return true;
    }

    /**
     * <p>Sets the receiver of the UDP datagrams from I2P.
     * Subclass must call this after constructor and before {@link #start()}.
     *
     * @param s the sink to receive incoming datagrams
     * @since 0.9.53
     */
    @Override
    public void setSink(Sink s) {
        _i2pSource.setSink(s);
    }

    /**
     * <p>Starts the I2P source to begin receiving datagrams.
     *
     * @since 0.9.53
     */
    @Override
    public void start() {
        _i2pSource.start();
    }

    /**
     * <p>Sends data through the I2P sink to the configured destination.
     *
     * @param to the destination to send to, ignored if configured for a single destination
     * @param fromPort I2CP source port, 0-65535
     * @param toPort I2CP destination port, 0-65535
     * @param data the data to send
     * @throws RuntimeException if the session is closed
     * @since 0.9.53 added fromPort and toPort parameters
     */
    public void send(Destination to, int fromPort, int toPort, byte[] data) {
        _i2pSink.send(to, fromPort, toPort, data);
    }
}
