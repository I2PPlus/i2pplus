/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel.udpTunnel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.Destination;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.I2PTunnelTask;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.udp.*;
import net.i2p.util.EventDispatcher;
import net.i2p.util.Log;

/**
 * <p>Base client class that sets up an I2P Datagram server destination.
 * The UDP side is not implemented here, as there are at least
 * two possibilities:
 * <p>
 * 1) UDP side is a "client"
 * Example: Streamr Producer
 * - configure an inbound port
 * - External application receives no data
 * - Extending class must have a constructor with a port argument
 * <p>
 * 2) UDP side is a client/server
 * Example: DNS
 * - configure an inbound port and a destination host and port
 * - External application sends and receives data
 * - Extending class must have a constructor with host and 2 port arguments
 * <p>
 * So the implementing class must create a UDPSource and/or UDPSink,
 * and must call {@link #setSink}.
 */

public class I2PTunnelUDPServerBase extends I2PTunnelTask implements Source, Sink {

    /** <p>The log this server writes to, distinct from the console-bound {@link #l}. */
    private final Log _log;

    /** <p>Held while shutting down and reconfiguring, so those cannot overlap. */
    private final Object lock = new Object();

    /** <p>Held while a read or write is in flight on the client's socket. */
    protected Object slock = new Object();

    /** <p>The logging facility the owning tunnel reports through. */
    protected Logging l;

    /** <p>Reads wait forever unless the config says otherwise. */
    private static final long DEFAULT_READ_TIMEOUT = -1;
    /** <p>Default timeout to 3 minutes - override if desired. */
    protected long readTimeout = DEFAULT_READ_TIMEOUT;

    /** <p>The session carrying the datagrams. */
    private I2PSession _session;
    /** <p>Reads datagrams arriving from I2P. */
    private Source _i2pSource;
    /** <p>Sends datagrams out over I2P. */
    private Sink _i2pSink;

    /**
     * <p>Creates a UDP server tunnel using the private key in the given file.
     *
     * @param privkey file containing the private key for the destination
     * @param privkeyname name of the private key file
     * @param l the logging facility reporting to the console and logs
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the owning I2PTunnel, which supplies the client options and context
     * @throws IllegalArgumentException if the I2CP configuration is b0rked so
     *                                  badly that we cant create a socketManager
     */
    public I2PTunnelUDPServerBase(File privkey, String privkeyname, Logging l,
                           EventDispatcher notifyThis, I2PTunnel tunnel) {
        super("UDPServer <- " + privkeyname, notifyThis, tunnel);
        _log = tunnel.getContext().logManager().getLog(I2PTunnelUDPServerBase.class);
        try (FileInputStream fis = new FileInputStream(privkey)) {
            init(fis, l);
        } catch (IOException ioe) {
            _log.error("Error starting server", ioe);
            notifyEvent("openServerResult", "error");
        }
    }

    /**
     * <p>Opens the session and wires up the source and sink.
     *
     * @param privData the private key data to open with
     * @param l where to log
     */
    private void init(InputStream privData, Logging l) {
        this.l = l;

        I2PClient client = I2PClientFactory.createClient(getTunnel().getContext());

        try {
            _session = client.createSession(privData, getTunnel().getClientOptions());
            connected(_session);
        } catch(I2PSessionException exc) {
            throw new RuntimeException("failed to create session", exc);
        }

        // Setup the source. Always expect repliable datagrams, listen on all ports.
        _i2pSource = new I2PSource(_session, I2PSource.Protocol.REPLIABLE);

        // Setup the sink. Always send raw datagrams.
        _i2pSink = new I2PSinkAnywhere(_session, true);
    }

    /**
     * <p>Starts the tunnel and begins processing datagrams.
     * Classes should override to start UDP side as well.
     *
     * @since 0.9.53
     */
    public void startRunning() {
        try {
            _session.connect();
        } catch(I2PSessionException exc) {
            throw new RuntimeException("failed to connect session", exc);
        }
        start();

        notifyEvent("openServerResult", "ok");
        open = true;
    }

    /**
     * <p>Sets the read idle timeout for newly-created connections (in
     * milliseconds). After this time expires without data being received from
     * the I2P network, the connection itself will be closed.
     *
     * @param ms the timeout in milliseconds, or -1 for no timeout
     */
    public void setReadTimeout(long ms) {
        readTimeout = ms;
    }

    /**
     * <p>Read idle timeout for newly-created connections (in milliseconds).
     *
     * @return the read timeout used for connections, or -1 for no timeout
     */
    public long getReadTimeout() {
        return readTimeout;
    }

    /**
     * <p>Closes the tunnel and destroys the session.
     *
     * @param forced if true, force immediate close without graceful shutdown
     * @return true if closed successfully
     * @since 0.9.53
     */
    public boolean close(boolean forced) {
        // No early return on !open: a session created by a failed or aborted
        // start (open still false) would otherwise never be destroyed.
        synchronized (lock) {
            if (open) {
                l.log("Shutting down server " + toString());
            }
            try {
                if (_session != null) {
                    _session.destroySession();
                    _session = null;
                }
            } catch (I2PException ex) {
                _log.error("Error destroying the session", ex);
            }
            if (open) {
                l.log("Server shut down.");
            }
            open = false;
            return true;
        }
    }

    /**
     * <p>Sets the receiver of the UDP datagrams from I2P.
     * Subclass must call this after constructor and before {@link #start()}.
     *
     * @param s the sink to receive incoming datagrams
     * @since 0.9.53
     */
    public void setSink(Sink s) {
        _i2pSource.setSink(s);
    }

    /**
     * <p>Starts the I2P source to begin receiving datagrams.
     *
     * @since 0.9.53
     */
    public void start() {
        _i2pSource.start();
    }

    /**
     * <p>Sends data through the I2P sink.
     *
     * @param to the destination to send to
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
