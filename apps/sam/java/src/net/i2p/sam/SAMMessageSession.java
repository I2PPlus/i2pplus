package net.i2p.sam;
/**
 * <p>free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.SendMessageOptions;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;

/**
 * <p>Base abstract class for SAM message-based sessions.
 *
 */
abstract class SAMMessageSession implements SAMMessageSess {

    /**
     * <p>Logger for this session's messages.
     */
    protected final Log _log;
    /** <p>The I2P session of this SAM session. */
    private final I2PSession session;
    /**
     * <p>True for a session we opened, false for a remote peer's.
     */
    protected final boolean _isOwnSession;
    /** <p>The handler processing the messages. */
    private final SAMMessageSessionHandler handler;
    /** <p>The protocol listened for. */
    private final int listenProtocol;
    /** <p>The port listened on. */
    private final int listenPort;

    /**
     * <p>Initialize a new SAM message-based session.
     *
     * @param dest Base64-encoded destination and private keys,
     *             and optional offline signature section (same format as PrivateKeyFile)
     * @param props Properties to setup the I2P session
     * @throws I2PSessionException if the session cannot be created
     */
    protected SAMMessageSession(String dest, Properties props) throws I2PSessionException {
        this(new ByteArrayInputStream(Base64.decode(dest)), props);
    }

    /**
     * <p>Initialize a new SAM message-based session.
     *
     * @param destStream Input stream containing the binary destination and private keys,
     *                   and optional offline signature section (same format as PrivateKeyFile)
     * @param props Properties to setup the I2P session
     * @throws I2PSessionException if the session cannot be created
     */
    protected SAMMessageSession(InputStream destStream, Properties props) throws I2PSessionException {
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        if (_log.shouldDebug())
            _log.debug("Creating a SAM message session");
        listenProtocol = I2PSession.PROTO_ANY;
        listenPort = I2PSession.PORT_ANY;
        _isOwnSession = true;
        handler = new SAMMessageSessionHandler(destStream, props);
        session = handler.getSession();
    }

    /**
     * <p>Initialize a new SAM message-based session using an existing I2PSession.
     *
     * @param sess the already-established I2P session to attach to, not owned by this wrapper
     * @param listenProtocol the I2CP protocol to bind, or I2PSession.PROTO_ANY for all
     * @param listenPort the local port to bind, or I2PSession.PORT_ANY to let the router choose
     * @since 0.9.25
     */
    protected SAMMessageSession(I2PSession sess, int listenProtocol, int listenPort)
 {
        _log = I2PAppContext.getGlobalContext().logManager().getLog(getClass());
        if (_log.shouldDebug())
            _log.debug("Creating a SAM message session");
        this.listenProtocol = listenProtocol;
        this.listenPort = listenPort;
        _isOwnSession = false;
        session = sess;
        handler = new SAMMessageSessionHandler(session);
    }

    /**
     * <p>Start the SAM message session handler.
     *
     * @since 0.9.25
     */
    public void start() {
        Thread t = new I2PAppThread(handler, "SAMMsgSess");
        t.start();
    }

    /**
     * <p>Get the SAM message-based session Destination.
     *
     * @return The SAM message-based session Destination.
     */
    public Destination getDestination() {
        return session.getMyDestination();
    }

    /**
     * <p>Protocol family to listen for.
     *
     * @return the listen protocol
     * @since 0.9.25
     */
    public int getListenProtocol() {
        return listenProtocol;
    }

    /**
     * <p>Port to listen on.
     *
     * @return the listen port
     * @since 0.9.25
     */
    public int getListenPort() {
        return listenPort;
    }

    /**
     * <p>Send bytes through a SAM message-based session.
     *
     * @param dest destination to send to, as base64, a .b32.i2p name or a hostname
     * @param data Bytes to be sent
     *
     * @return True if the data was sent, false otherwise
     * @throws DataFormatException on unknown / bad dest
     * @throws I2PSessionException on serious error, probably session closed
     */
    public abstract boolean sendBytes(String dest, byte[] data, int proto,
                                      int fromPort, int toPort) throws DataFormatException, I2PSessionException;

    /**
     * <p>Actually send bytes through the SAM message-based session I2PSession
     * (er...).
     *
     * @param dest destination to send to, as base64, a .b32.i2p name or a hostname
     * @param data Bytes to be sent
     * @param proto I2CP protocol
     * @param fromPort I2CP from port
     * @param toPort I2CP to port
     *
     * @return True if the data was sent, false otherwise
     * @throws DataFormatException on unknown / bad dest
     * @throws I2PSessionException on serious error, probably session closed
     */
    protected boolean sendBytesThroughMessageSession(String dest, byte[] data,
                                        int proto, int fromPort, int toPort)
                                        throws DataFormatException, I2PSessionException {
    Destination d = destForSend(dest);

    if (_log.shouldDebug())
        _log.debug("Sending a message -> Size: " + data.length + " bytes * To: " + SAMUtils.destLabel(d));

    return session.sendMessage(d, data, proto, fromPort, toPort);
    }

    /**
     * <p>Actually send bytes through the SAM message-based session I2PSession,
     * using per-message extended options.
     * For efficiency, use the method without all the extra options if they are all defaults.
     *
     * @param dest destination to send to, as base64, a .b32.i2p name or a hostname
     * @param data Bytes to be sent
     * @param proto I2CP protocol
     * @param fromPort I2CP from port
     * @param toPort I2CP to port
     * @param sendLeaseSet true is the usual setting and the I2CP default
     * @param sendTags 0 to leave as default
     * @param tagThreshold 0 to leave as default
     * @param expiration SECONDS from now, NOT absolute time, 0 to leave as default
     *
     * @return True if the data was sent, false otherwise
     * @throws DataFormatException on unknown / bad dest
     * @throws I2PSessionException on serious error, probably session closed
     * @since 0.9.24
     */
    protected boolean sendBytesThroughMessageSession(String dest, byte[] data,
                                        int proto, int fromPort, int toPort,
                                        boolean sendLeaseSet, int sendTags,
                                        int tagThreshold, int expiration)
                                        throws DataFormatException, I2PSessionException {
    Destination d = destForSend(dest);

    if (_log.shouldDebug())
        _log.debug("Sending a message -> Size: " + data.length + " bytes * To: " + SAMUtils.destLabel(d));
    SendMessageOptions opts = new SendMessageOptions();
    if (!sendLeaseSet)
        opts.setSendLeaseSet(false);
    if (sendTags > 0)
        opts.setTagsToSend(sendTags);
    if (tagThreshold > 0)
        opts.setTagThreshold(tagThreshold);
    if (expiration > 0)
        opts.setDate(I2PAppContext.getGlobalContext().clock().now() + ((long) expiration * 1000));

    return session.sendMessage(d, data, 0, data.length, proto, fromPort, toPort, opts);
    }

    /**
     * <p>Resolve the destination a send is going to. A base32 address is looked up
     * through this session instead of the router's naming service, so the router
     * fetches the leaseset over our client tunnels and caches it in our netdb -
     * its own lookup would use the router's tunnels and leave ours without it.
     *
     * @param dest a base32 address, a full base64 destination, or a hostname
     * @return the destination to send to, never null
     * @throws DataFormatException if the base32 address has no leaseset, or the
     *                             destination string is not valid at all
     * @throws I2PSessionException if the base32 lookup does not complete
     * @since 0.9.72+
     */
    private Destination destForSend(String dest) throws DataFormatException, I2PSessionException {
        if (SAMUtils.isB32Address(dest)) {
            Destination d = lookupDest(session, dest);
            if (d == null)
                throw new DataFormatException(SAMUtils.LEASESET_NOT_FOUND + dest);
            return d;
        }
        return SAMUtils.getDest(dest);
    }

    /**
     * <p>Lookup a destination through the I2CP session.
     * Blocking.
     *
     * @return the Destination or null
     * @since 0.9.69
     */
    public Destination lookupDest(String name) throws I2PSessionException {
        return lookupDest(session, name);
    }

    /**
     * <p>Lookup a destination through the I2CP session.
     * Blocking.
     *
     * @param session the I2P session whose tunnel pool performs the lookup
     * @param name the base32 hostname, or full destination, to resolve
     * @return the Destination or null
     * @throws I2PSessionException if the lookup does not complete within the 10 second
     *                             session timeout
     * @since 0.9.69
     */
    static Destination lookupDest(I2PSession session, String name) throws I2PSessionException {
        // session will convert b32 to hash, no need to do it here
        return session.lookupDest(name, (long) 10*1000);
    }

    /**
     * <p>Close a SAM message-based session.
     */
    public void close() {
        handler.stopRunning();
    }

    /**
     * <p>Handle a new received message.
     *
     * @param msg the received datagram payload, passed on to the handler
     * @param proto I2CP protocol
     * @param fromPort I2CP from port
     * @param toPort I2CP to port
     */
    protected abstract void messageReceived(byte[] msg, int proto, int fromPort, int toPort);

    /**
     * <p>Do whatever is needed to shutdown the SAM session.
     */
    protected abstract void shutDown();

    /**
     * <p>Get the I2PSession object used by the SAM message-based session.
     *
     * @return The I2PSession of the SAM message-based session
     */
    protected I2PSession getI2PSession() {
        return session;
    }

    /**
     * <p>SAM message-based session handler, running in its own thread.
     *
     */
    private class SAMMessageSessionHandler implements Runnable, I2PSessionMuxedListener {

        /** <p>The session whose messages are received. */
        private final I2PSession _session;
        /** <p>The lock held while the receiver runs. */
        private final Object runningLock = new Object();
        /** <p>True while the receiver runs. */
        private volatile boolean stillRunning = true;

        /**
         * <p>Create a new SAM message-based session handler.
         *
         * @param destStream Input stream containing the destination keys
         * @param props Properties to setup the I2P session
         * @throws I2PSessionException if the session cannot be created
         */
        public SAMMessageSessionHandler(InputStream destStream, Properties props) throws I2PSessionException {
            if (_log.shouldDebug())
                _log.debug("Starting the SAM message session handler thread");

            I2PClient client = I2PClientFactory.createClient();
            String name = props.getProperty("inbound.nickname");
            if (name == null || name.trim().isEmpty()) {
                name = "SAM UDP Client";
                props.setProperty("inbound.nickname", name);
            }
            String name2 = props.getProperty("outbound.nickname");
            if (name2 == null || name2.trim().isEmpty())
                props.setProperty("outbound.nickname", name);
            _session = client.createSession(destStream, props);

            if (_log.shouldDebug())
                _log.debug("Connecting the I2P session");
            _session.connect();
            if (_log.shouldDebug())
                _log.debug("I2P session connected");

            _session.addMuxedSessionListener(this, listenProtocol, listenPort);
        }

        /**
         * <p>Create a new SAM message-based session handler on an existing I2PSession.
         *
         * @param sess the session to receive from
         * @since 0.9.25
         */
        public SAMMessageSessionHandler(I2PSession sess) {
            _session = sess;
            _session.addMuxedSessionListener(this, listenProtocol, listenPort);
        }

        /**
         * <p>The session.
         * @return the I2PSession this handler was constructed around, either a
         *         newly created and connected one or an existing one passed in
         * @since 0.9.25
         */
        public final I2PSession getSession() {
            return _session;
        }

        /**
         * <p>Stop a SAM message-based session handling thread.
         *
         */
        public final void stopRunning() {
            synchronized (runningLock) {
                stillRunning = false;
                runningLock.notifyAll();
            }
        }

        /**
         * <p>Serves the session's listener thread until the session stops.
         */
        public void run() {

            if (_log.shouldDebug())
                _log.debug("SAM message session handler running");

            synchronized (runningLock) {
                while (stillRunning) {
                    try {
                        runningLock.wait();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            if (_log.shouldDebug())
                _log.debug("Stopping the SAM message session handler");

            shutDown();
            session.removeListener(listenProtocol, listenPort);

            if (_isOwnSession) {
                try {
                    if (_log.shouldDebug())
                        _log.debug("Destroying the I2P session");
                    session.destroySession();
                    if (_log.shouldDebug())
                        _log.debug("I2P session destroyed");
                } catch (I2PSessionException e) {
                        _log.error("Destroying the I2P session failed", e);
                }
            }
        }

        /**
         * <p>Stops the session when the underlying I2P session drops.
         */
        public void disconnected(I2PSession session) {
            if (_log.shouldDebug())
                _log.debug("I2P session disconnected");
            stopRunning();
        }

        public void errorOccurred(I2PSession session, String message,
                                  Throwable error) {
            if (_log.shouldDebug())
                _log.debug("I2P session error -> " + message, error);
            stopRunning();
        }

        /**
         * <p>Fetches the named message with unspecified protocol and ports.
         */
        public void messageAvailable(I2PSession session, int msgId, long size) {
            messageAvailable(session, msgId, size, I2PSession.PROTO_UNSPECIFIED,
                             I2PSession.PORT_UNSPECIFIED, I2PSession.PORT_UNSPECIFIED);
        }

        /**
         * <p>Forward a received message to the SAM client.
         *
         * @since 0.9.24
         */
        public void messageAvailable(I2PSession session, int msgId, long size,
                                     int proto, int fromPort, int toPort) {

            if (_log.shouldDebug()) {
                _log.debug("A message arrived from I2P -> ID: " + msgId + " * Size: " + size + " bytes");
            }
            try {
                byte[] msg = session.receiveMessage(msgId);
                if (msg == null)
                    return;
                messageReceived(msg, proto, fromPort, toPort);
            } catch (I2PSessionException e) {
                _log.error("Reading a message from the I2P session failed", e);
                stopRunning();
            }
        }

        /**
         * <p>Logs the abuse report and stops the session.
         */
        public void reportAbuse(I2PSession session, int severity) {
            if (_log.shouldWarn())
                _log.warn("Abuse reported on the I2P session (Severity: " + severity + ")");
            stopRunning();
        }
    }
}
