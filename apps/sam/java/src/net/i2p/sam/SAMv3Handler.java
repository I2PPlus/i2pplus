package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */


import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSessionException;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.Log;
import net.i2p.util.PasswordManager;

/**
 * <p>Class able to handle a SAM version 3 client connection.
 */

class SAMv3Handler extends SAMv1Handler
{

    /** <p>I2P session. */
    private Session session;
    // TODO remove singleton, hang off SAMBridge like dgserver
    /** <p>Global session-id to handler map shared by every SAMv3 bridge. */
    public static final SessionsDB sSessionsHash = new SessionsDB();
    /** <p>Stolen socket. */
    volatile boolean stolenSocket;
    /** <p>Stream forwarding socket. */
    volatile boolean streamForwardingSocket;
    /** <p>True once the SESSION CREATE has fully initialized; guards against race in execStreamMessage. */
    private volatile boolean sessionReady;
    /** <p>Package-visible so {@link SAMHandlerPool} can read it. */
    final boolean sendPorts;
    /** <p>Authentication error message. */
    private static final String AUTH_ERROR = "AUTH STATUS RESULT=I2P_ERROR";

    /**
     * <p>Create a new SAM version 3 handler.  This constructor expects
     * that the SAM HELLO message has been still answered (and
     * stripped) from the socket input stream.
     *
     * @param s Socket attached to a SAM client
     * @param verMajor SAM major version to manage (should be 3)
     * @param verMinor SAM minor version to manage
     * @param parent the bridge owning this handler and the handler pool it came from
     * @throws SAMException if the version is not supported
     * @throws IOException if an I/O error occurs
     */
    public SAMv3Handler(SocketChannel s, int verMajor, int verMinor, SAMBridge parent) throws SAMException, IOException {
        this(s, verMajor, verMinor, new Properties(), parent);
    }

    /**
     * <p>Create a new SAM version 3 handler.  This constructor expects
     * that the SAM HELLO message has been still answered (and
     * stripped) from the socket input stream.
     *
     * @param s Socket attached to a SAM client
     * @param verMajor SAM major version to manage (should be 3)
     * @param verMinor SAM minor version to manage
     * @param i2cpProps properties to configure the I2CP connection (host, port, etc)
     * @param parent the bridge owning this handler and the handler pool it came from
     * @throws SAMException if the version is not supported
     * @throws IOException if an I/O error occurs
     */

    public SAMv3Handler(SocketChannel s, int verMajor, int verMinor, Properties i2cpProps, SAMBridge parent) throws SAMException, IOException {
        super(s, verMajor, verMinor, i2cpProps, parent);
        sendPorts = (verMajor == 3 && verMinor >= 2) || verMajor > 3;
        if (_log.shouldDebug())
            _log.debug("SAM v3 handler created");
    }

    /**
     * <p>Verify the SAM protocol version is supported by this handler.
     *
     * @return true if the major version matches this handler's version
     */
    @Override
    public boolean verifVersion() {
        return (verMajor == 3);
    }

    /**
     * <p>Get the IP address of the connected SAM client.
     *
     * @return the client's IP address as a string
     */
    public String getClientIP() {
        return this.socket.socket().getInetAddress().getHostAddress();
    }

    /**
     * <p>Whether a client data stream has been taken over by this handler.
     *
     * @return true if the handler has an active data stream (stolen or forwarding)
     */
    boolean hasActiveStream() {
        return stolenSocket || streamForwardingSocket;
    }

    /**
     * <p>For SAMv3StreamSession connect and accept.
     */
    public void stealSocket() {
        stolenSocket = true;
        if (sendPorts) {
            try {
                socket.socket().setSoTimeout(0);
            } catch (SocketException se) { /* ignored */ }
        }
        bridge.unregisterHandlerFromPool(this);
        try {
            socket.configureBlocking(true);
        } catch (IOException ioe) { /* ignored */ }
        stopHandling();
    }

    /**
     * <p>For SAMv3StreamSession.
     * @return the bridge owning this handler
     * @since 0.9.20
     */
    SAMBridge getBridge() {
        return bridge;
    }

    /**
     * <p>For SAMv3DatagramServer.
     * @return may be null
     * @since 0.9.24
     */
    Session getSession() {
        return session;
    }

    /**
     * <p>For subsessions created by {@link MasterSession}.
     * @param sess the raw session to route reply traffic to
     * @since 0.9.25
     */
    void setSession(SAMv3RawSession sess) {
        rawSession = sess; session = sess;
    }

    /**
     * <p>For subsessions created by MasterSession.
     * @param sess the datagram session to route reply traffic to
     * @since 0.9.25
     */
    void setSession(SAMv3DatagramSession sess) {
        datagramSession = sess; session = sess;
    }

    /**
     * <p>For subsessions created by MasterSession.
     * @param sess the stream session to route reply traffic to; setting it also
     * marks the session ready
     * @since 0.9.25
     */
    void setSession(SAMv3StreamSession sess) {
        streamSession = sess; session = sess; sessionReady = true;
    }

    /**
     * <p>Process a single complete command line dispatched by the pool
     * or the legacy {@link #handle()} loop. Returns false to signal the caller
     * that the handler should stop.
     *
     * @param line the complete command line (without trailing newline)
     * @return true if the handler should continue processing commands
     */
    boolean processLine(String line) {
        if (_log.shouldDebug()) {
            int spc = line.indexOf(' ');
            _log.debug("Command from " + getRemoteAddrPort() + " -> " +
                       (spc > 0 ? line.substring(0, spc) : line));
        }
        Properties props;
        try {
            props = SAMUtils.parseParams(line);
        } catch (SAMException e) {
            if (_log.shouldDebug())
                _log.debug("Skipped a malformed SAM command -> Line: " + line.length() + " bytes", e);
            writeString("SESSION STATUS RESULT=I2P_ERROR", "invalid command format");
            return true;
        }
        String domain = (String) props.remove(SAMUtils.COMMAND);
        if (domain == null) {
            if (_log.shouldDebug())
                _log.debug("Skipped an empty line in the SAM command stream");
            return true;
        }
        String opcode = (String) props.remove(SAMUtils.OPCODE);
        if (_log.shouldDebug()) {
            _log.debug("Parsed a SAM command -> Domain: " + domain + " * Command: " + opcode);
        }

        if (domain.equals("HELP")) {
            writeString("HELP STATUS RESULT=OK MESSAGE=https://geti2p.net/en/docs/api/samv3\n");
            return true;
        } else if (domain.equals("QUIT") || domain.equals("STOP") || domain.equals("EXIT")) {
            writeString(domain + " STATUS RESULT=OK MESSAGE=bye\n");
            stopHandling();
            return false;
        }

        if (opcode == null) {
            if (!writeString(domain + " STATUS RESULT=I2P_ERROR", "missing subcommand, enter HELP for help")) {
                stopHandling();
                return false;
            }
            return true;
        }

        boolean canContinue;
        if (domain.equals("STREAM")) {
            canContinue = execStreamMessage(opcode, props);
        } else if (domain.equals("SESSION")) {
            if (i2cpProps != null)
                props.putAll(i2cpProps);
            canContinue = execSessionMessage(opcode, props);
        } else if (domain.equals("DEST")) {
            canContinue = execDestMessage(opcode, props);
        } else if (domain.equals("NAMING")) {
            canContinue = execNamingMessage(opcode, props);
        } else if (domain.equals("DATAGRAM")) {
            canContinue = execDatagramMessage(opcode, props);
        } else if (domain.equals("RAW")) {
            canContinue = execRawMessage(opcode, props);
        } else if (domain.equals("AUTH")) {
            canContinue = execAuthMessage(opcode, props);
        } else {
            canContinue = writeString(domain + " STATUS RESULT=I2P_ERROR", "unsupported command, enter HELP for help");
        }

        if (!canContinue) {
            stopHandling();
            return false;
        }
        return true;
    }

    /**
     * <p>Legacy handle() method. Not used when the handler is managed by
     * {@link SAMHandlerPool}, which dispatches via processLine().
     * Retained to fulfill the abstract contract in {@link SAMHandler}.
     */
    @Override
    public void handle() {
        if (_log.shouldDebug())
            _log.debug("Ignoring the legacy handle() call on a pooled SAM v3 handler");
        // In pool mode, handle() is not called — the pool
        // reads commands and dispatches via processLine().
        // If this does get invoked (standalone mode), treat
        // it as a no-op; stopHandling cleanly shuts down.
        stopHandling();
    }

    /**
     * <p>Stop the SAM handler, close the socket (unless stolen),
     * unregister from the bridge and the handler pool.
     *
     * @since 0.9.20
     */
    @Override
    public void stopHandling() {
        boolean alreadyStopping;
        synchronized (stopLock) {
            alreadyStopping = stopHandler;
            stopHandler = true;
        }
        if (alreadyStopping)
            return;
        if (_log.shouldInfo()) {
            _log.info("Stopping the session for the client at " + getRemoteAddrPort() + " -> " +
                      (stolenSocket ? "Another session took the socket" : "Closing the client socket"));
        }
        if (!stolenSocket) {
            try {
                closeClientSocket();
            } catch (IOException e) { /* ignored */ }
        }
        if (streamForwardingSocket && this.getStreamSession() != null) {
            try {
                ((SAMv3StreamSession)streamSession).stopForwardingIncoming();
            } catch (SAMException e) {
                if (_log.shouldWarn())
                    _log.warn("Stopping the forwarded streams failed -> " + DataHelper.messageOf(e));
            } catch (InterruptedIOException e) {
                if (_log.shouldWarn())
                    _log.warn("Stopping the forwarded streams was interrupted -> " + DataHelper.messageOf(e));
            }
        }
        die();
        bridge.unregisterHandlerFromPool(this);
        bridge.unregister(this);
    }

    /** <p>Terminate the handler. */
    private void die() {
        SessionRecord rec = null;

        if (session!=null) {
            String nick = session.getNick();
            rec = nick != null ? sSessionsHash.get(nick) : null;
        }

        // Close the server socket (if any) so the SocketForwarder thread
        // can exit. Only the session-owning control handler or the FORWARD
        // handler should stop forwarding. Stolen-socket handlers
        // (CONNECT/ACCEPT) must NOT touch forwarding, and pool handlers
        // that reference streamSession but don't own it must not either.
        if (streamSession != null && (session != null || streamForwardingSocket)) {
            try {
                ((SAMv3StreamSession)streamSession).stopForwardingIncoming();
            } catch (SAMException e) { /* no server socket, fine */ }
              catch (InterruptedIOException e) { /* session gone, fine */ }
        }

        if (rec == null)
            return;

        // Only the session-owning control handler performs full cleanup.
        // Stolen-socket and FORWARD handlers share the session with the
        // control handler and must not close it.
        if (!stolenSocket && !streamForwardingSocket) {
            // Free the nick immediately so it can be reused by another handler
            sSessionsHash.del(session.getNick());

            // Close the I2P session and its resources
            session.close();

            // Interrupt and wait for session threads, with timeout
            // to avoid blocking the selector thread indefinitely
            List<Thread> threads = rec.getThreads();
            for (Thread t : threads)
                t.interrupt();
            long deadline = System.currentTimeMillis() + 10000;
            boolean alive = true;
            while (alive && System.currentTimeMillis() < deadline) {
                alive = false;
                for (Thread t : threads) {
                    if (t.isAlive()) {
                        alive = true;
                        break;
                    }
                }
                if (alive) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            session = null;
            streamSession = null;
        }
    }

    /**
     * <p>Parse and execute a SESSION message.
     *
     * @param opcode the SESSION sub-command (e.g. CREATE, ADD, REMOVE)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    @Override
    protected boolean execSessionMessage(String opcode, Properties props) {
        String nick = (String) props.remove("ID");
        if (nick == null)
            return writeString(SESSION_ERROR, "ID not specified");

        if (opcode.equals("CREATE"))
            return execSessionCreate(nick, props);

        if (opcode.equals("ADD") || opcode.equals("REMOVE"))
            return execSessionAddRemove(opcode, nick, props);

        if (_log.shouldWarn())
            _log.warn("Rejected a SESSION command -> An unknown sub-command (Command: " + opcode + ')');
        return writeString(SESSION_ERROR, "Unrecognized opcode");
    }

    /**
     * <p>Execute SESSION CREATE — generates or validates a destination,
     * registers the nick, builds tunnels, and creates the session object.
     *
     * @param nick validated session ID
     * @param props parsed message properties
     * @return true if the handler should continue processing
     */
    private boolean execSessionCreate(String nick, Properties props) {
        boolean ok = false;
        try {
            String style = (String) props.remove("STYLE");
            if (style == null)
                return writeString(SESSION_ERROR, "No SESSION STYLE specified");

            if (getRawSession() != null || getDatagramSession() != null ||
                getStreamSession() != null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected SESSION CREATE -> This connection already has a session");
                return writeString(SESSION_ERROR, "Session already exists");
            }
            if (props.isEmpty()) {
                if (_log.shouldWarn())
                    _log.warn("Rejected SESSION CREATE -> No parameters given");
                return writeString(SESSION_ERROR, "No parameters for SESSION CREATE");
            }

            // codeql[java/toctou-race-condition] props is a per-call argument; sSessionsHash.put/get are synchronized in SessionsDB
            String dest = (String) props.remove("DESTINATION");
            if (dest == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected SESSION CREATE -> No destination given");
                return writeString(SESSION_ERROR, "DESTINATION not specified");
            }

            dest = initDestination(dest, props);

            i2cpProps.setProperty(I2PClient.PROP_RELIABILITY, I2PClient.PROP_RELIABILITY_NONE);
            i2cpProps.setProperty("i2cp.fastReceive", "true");

            Properties allProps = new Properties();
            allProps.putAll(i2cpProps);
            allProps.putAll(props);
            if (style.equals("MASTER") || style.equals("PRIMARY")) {
                allProps.setProperty("i2cp.dontPublishLeaseSet", "false");
            }

            try {
                sSessionsHash.put(nick, new SessionRecord(dest, allProps, this));
            } catch (SessionsDB.ExistingIdException e) {
                if (_log.shouldWarn())
                    _log.warn("Rejected SESSION CREATE -> That session id is already in use");
                return writeString("SESSION STATUS RESULT=DUPLICATED_ID\n");
            } catch (SessionsDB.ExistingDestException e) {
                return writeString("SESSION STATUS RESULT=DUPLICATED_DEST\n");
            }

            instantiateSession(style, nick, allProps, props);

            if (stopHandler) {
                session.close();
                sSessionsHash.del(nick);
                session = null;
                streamSession = null;
                return false;
            }
            sessionReady = true;
            ok = true;
            return writeString("SESSION STATUS RESULT=OK DESTINATION=" + dest + '\n');
        } catch (DataFormatException e) {
            _log.error("Rejected SESSION CREATE -> The destination is not valid" +
                       " * Error: " + DataHelper.messageOf(e));
            return writeString("SESSION STATUS RESULT=INVALID_KEY", e.getMessage());
        } catch (I2PSessionException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR, e.getMessage());
        } catch (SAMException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR, e.getMessage());
        } catch (IOException e) {
            logSessionError(e);
            return writeString(SESSION_ERROR, e.getMessage());
        } finally {
            if (!ok && nick != null) {
                sSessionsHash.del(nick);
                // instantiateSession() starts the session before the last of the checks
                // run, so a start that fails after that point leaves a live session -
                // destination, streaming connection, threads - filed under a nick that is
                // no longer in the sessions db, where nothing is ever looking for it again.
                // A stolen-socket or forwarding handler shares the session with the
                // control handler and must not close it.
                if (session != null && !stolenSocket && !streamForwardingSocket) {
                    try {
                        session.close();
                    } catch (RuntimeException e) {
                        // ERROR, trace and all: nothing here throws a RuntimeException
                        // on purpose, so the frames are what locate the bug.
                        _log.error("Closing the SAM session left by a failed start failed", e);
                    }
                }
                session = null;
                streamSession = null;
                datagramSession = null;
                rawSession = null;
            }
        }
    }

    /**
     * <p>Resolve TRANSIENT or validate a user-supplied private key.
     *
     * @param dest DESTINATION value, may be "TRANSIENT"
     * @param props properties (SIGNATURE_TYPE consumed if TRANSIENT)
     * @return Base64-encoded private key
     * @throws DataFormatException if SIGNATURE_TYPE names an unsupported type,
     *                             or the supplied DESTINATION is not a valid
     *                             private destination
     */
    private static String initDestination(String dest, Properties props) throws DataFormatException {
        if (dest.equals("TRANSIENT")) {
            String sigTypeStr = (String) props.remove("SIGNATURE_TYPE");
            SigType sigType;
            if (sigTypeStr != null) {
                sigType = SigType.parseSigType(sigTypeStr);
                if (sigType == null)
                    throw new DataFormatException("unsupported SIGNATURE_TYPE " + sigTypeStr);
            } else {
                sigType = SigType.DSA_SHA1;
            }
            ByteArrayOutputStream priv = new ByteArrayOutputStream(663);
            SAMUtils.genRandomKey(priv, null, sigType);
            return Base64.encode(priv.toByteArray());
        }
        if (!SAMUtils.checkPrivateDestination(dest))
            throw new DataFormatException("invalid private key");
        return dest;
    }

    /**
     * <p>Create and start the session object for the given style.
     * Blocks in the session constructors while tunnels are built.
     *
     * @param style session style: RAW, DATAGRAM, DATAGRAM2, DATAGRAM3, STREAM,
     *              MASTER or PRIMARY
     * @param nick session nickname, used as the session ID
     * @param allProps all message properties, handed to a MASTER session
     * @param props message properties, used to build the datagram server
     * @throws DataFormatException if stored destination or key data is malformed
     * @throws I2PSessionException if the underlying I2P session cannot be created
     * @throws IOException if the datagram server cannot bind its host and port,
     *                     or the session constructors hit an I/O error
     * @throws SAMException if the style is not one of the recognized values, or
     *                      the I2P session cannot be created
     */
    private void instantiateSession(String style, String nick,
                                     Properties allProps, Properties props)
            throws DataFormatException, I2PSessionException, IOException, SAMException {
        SAMv3DatagramServer dgs = style.equals("RAW") || style.equals("DATAGRAM") ||
                                   style.equals("DATAGRAM2") || style.equals("DATAGRAM3") ||
                                   style.equals("MASTER") || style.equals("PRIMARY") ?
                                   bridge.getV3DatagramServer(props) : null;
        if (style.equals("RAW")) {
            SAMv3RawSession v3 = new SAMv3RawSession(nick, dgs);
            rawSession = v3; session = v3;
            v3.start();
        } else if (style.equals("DATAGRAM") || style.equals("DATAGRAM2") || style.equals("DATAGRAM3")) {
            int v = style.equals("DATAGRAM") ? 1 : style.equals("DATAGRAM2") ? 2 : 3;
            SAMv3DatagramSession v3 = new SAMv3DatagramSession(nick, dgs, v);
            datagramSession = v3; session = v3;
            v3.start();
        } else if (style.equals("STREAM")) {
            SAMv3StreamSession v3 = newSAMStreamSession(nick);
            streamSession = v3; session = v3;
            v3.start();
        } else if (style.equals("MASTER") || style.equals("PRIMARY")) {
            MasterSession v3 = new MasterSession(nick, dgs, this, allProps);
            streamSession = v3; datagramSession = v3; rawSession = v3; session = v3;
            v3.start();
        } else {
            throw new SAMException("Unrecognized SESSION STYLE");
        }
    }

    /**
     * <p>Execute SESSION ADD or REMOVE for MASTER sessions.
     *
     * @param opcode the sub-command, ADD or REMOVE
     * @param nick session ID of the sub-session to add or remove
     * @param props message properties, STYLE consumed when adding
     * @return true if the handler should continue processing commands
     */
    private boolean execSessionAddRemove(String opcode, String nick, Properties props) {
        if (streamSession == null || datagramSession == null || rawSession == null)
            return writeString(SESSION_ERROR, "Not a MASTER session");
        String style = (String) props.remove("STYLE");
        MasterSession msess = (MasterSession) session;
        String msg;
        try {
            msg = opcode.equals("ADD") ? msess.add(nick, style, props) : msess.remove(nick, props);
        } catch (RuntimeException e) {
            // A sub-session that blows up on the way in or out must not take the MASTER
            // session's connection down with it - every other sub-session on this
            // connection is live, and its client is still waiting for a status line.
            // ERROR, trace and all: a RuntimeException here is not a client error, and
            // the client already gets the words - the log is for the operator, and the
            // frames are what say which sub-session blew up.
            _log.error("Changing a sub-session of a SAM master session failed", e);
            msg = e.toString();
        }
        if (msg == null)
            return writeString("SESSION STATUS RESULT=OK ID=\"" + nick + '"', opcode + ' ' + nick);
        return writeString(SESSION_ERROR + " ID=\"" + nick + '"', msg);
    }

    /**
     * <p>Create a stream session for a login.
     *
     * @param login nickname of the registered session to reuse
     * @return the new, not yet started, stream session
     * @throws NullPointerException if login nickname is not registered
     * @throws IOException if the stored key stream cannot be read or the I2CP
     *                     connection fails
     * @throws DataFormatException if the stored destination or key data is malformed
     * @throws SAMException if the I2CP port property is not a number, or the
     *                      I2P session cannot be created
     */
    private static SAMv3StreamSession newSAMStreamSession(String login )
        throws IOException, DataFormatException, SAMException {
            return new SAMv3StreamSession(login);
        }

    /**
     * <p>Parse and execute a STREAM message.
     *
     * @param opcode the STREAM sub-command (e.g. CONNECT, ACCEPT, FORWARD)
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    @Override
    protected boolean execStreamMessage ( String opcode, Properties props ) {
        String nick = null;
        SessionRecord rec = null;

        if ( session != null ) {
            _log.error("Rejected a STREAM command -> This control connection carries no streams");
            try {
                notifyStreamResult(true, "I2P_ERROR", "v3 control socket cannot be used for STREAM");
            } catch (IOException e) { /* ignored */ }
            return false;
        }

        nick = (String) props.remove("ID");
        if (nick == null) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> No session id given");
            try {
                notifyStreamResult(true, "I2P_ERROR", "ID not specified");
            } catch (IOException e) { /* ignored */ }
            return false;
        }

        rec = sSessionsHash.get(nick);
        if ( rec==null ) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> No session with that id (ID: " + nick + ')');
            try {
                notifyStreamResult(true, "INVALID_ID", "STREAM SESSION ID " + nick + " does not exist");
            } catch (IOException e) { /* ignored */ }
            return false;
        }

        if (!mayUseSession(rec)) {
            if (_log.shouldWarn())
                _log.warn("STREAM " + opcode + " denied for session " + nick +
                          " -> Session belongs to another client" +
                          " * Requester: " + getRemoteAddrPort());
            try {
                notifyStreamResult(true, "I2P_ERROR", "STREAM SESSION ID " + nick + " is not accessible from this connection");
            } catch (IOException e) { /* ignored */ }
            return false;
        }

        SAMv3Handler ctl = rec.getHandler();
        streamSession = ctl.streamSession;
        if (streamSession==null || !ctl.sessionReady) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> That session carries no streams (ID: " + nick + ')');
            try {
                notifyStreamResult(true, "I2P_ERROR",  "specified ID " + nick + " is not a STREAM session");
            } catch (IOException e) { /* ignored */ }
            return false;
        }
        if (streamSession.isDestroyed()) {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> The session manager is gone");
            // Remove from hash so no further handlers try to use it
            sSessionsHash.del(nick);
            try {
                notifyStreamResult(true, "I2P_ERROR",  "Session is closed");
            } catch (IOException e) { /* ignored */ }
            return false;
        }

        if ( opcode.equals ( "CONNECT" ) ) {
            return execStreamConnect ( props );
        } else if ( opcode.equals ( "ACCEPT" ) ) {
            return execStreamAccept(props);
        } else if ( opcode.equals ( "FORWARD") ) {
            return execStreamForwardIncoming( props );
        } else {
            if (_log.shouldWarn())
                _log.warn("Rejected a STREAM command -> An unknown sub-command (Command: " + opcode + ')');
            try {
                notifyStreamResult(true, "I2P_ERROR",  "Unrecognized STREAM message opcode: "+opcode );
            } catch (IOException e) { /* ignored */ }
            return false;
        }
    }

    /**
     * <p>Parse and execute a STREAM CONNECT message.
     * Dispatches the blocking I2P socket connect to a shared connector pool
     * so the caller's worker thread is never blocked. Error responses
     * (CONNECTION_REFUSED, CANT_REACH_PEER, TIMEOUT, etc.) are sent
     * asynchronously by the ConnectTask.
     * <p>
     * Supports SILENT mode to suppress status messages.
     *
     * @param props the parsed message properties
     * @return true if the handler should continue processing commands
     */
    @Override
    protected boolean execStreamConnect(Properties props) {
        boolean verbose = !Boolean.parseBoolean(props.getProperty("SILENT"));
        try {
            if (props.isEmpty()) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> No parameters given");
                notifyStreamResult(verbose, "I2P_ERROR", "No parameters specified in STREAM CONNECT message");
                return false;
            }

            String dest = (String) props.remove("DESTINATION");
            if (dest == null) {
                if (_log.shouldWarn())
                    _log.warn("Rejected STREAM CONNECT -> No destination given");
                notifyStreamResult(verbose, "I2P_ERROR", "Destination not specified in STREAM CONNECT message");
                return false;
            }

            ((SAMv3StreamSession) streamSession).connectAsync(this, dest, props);
            return true;
        } catch (DataFormatException e) {
            if (_log.shouldWarn())
                _log.warn("Rejected STREAM CONNECT -> The destination is not valid");
            try {
                notifyStreamResult(verbose, "INVALID_KEY", e.getMessage());
            } catch (IOException ioe) { /* client gone */ }
            return false;
        } catch (IOException e) {
            if (_log.shouldWarn())
                _log.warn("Starting a SAM stream connect failed -> Rejecting the connect" +
                          Log.errorWords(e));
            return false;
        }
    }

    /**
     * <p>Exec stream forward incoming.
     *
     * @param props the parsed message properties, including the receiver PORT
     *              and SILENT flag
     * @return true if forwarding was started, false when it failed
     */
    private boolean execStreamForwardIncoming( Properties props ) {
        // Messages ARE sent if SILENT=true,
        // which is different from CONNECT and ACCEPT.
        // But this matched the specs.
        try {
            try {
                streamForwardingSocket = true;
                ((SAMv3StreamSession)streamSession).startForwardingIncoming(props, sendPorts);
                notifyStreamResult( true, "OK", null );
                return true;
            } catch (SAMException e) {
            if (_log.shouldWarn())
                _log.warn("Forwarding incoming streams failed -> " + DataHelper.messageOf(e));
            notifyStreamResult ( true, "I2P_ERROR", "Forwarding failed : " + e.getMessage() );
            }
        } catch (IOException e) { /* ignored */ }
        return false;
    }

    /**
     * <p>Execute STREAM ACCEPT.  Sends "OK" synchronously and starts the
     * blocking accept in a background thread.  Result (TIMEOUT, I2P_ERROR,
     * or the actual streaming data) arrives asynchronously.
     *
     * @param props the parsed message properties, SILENT flag read
     * @return true if accept was launched, false on immediate error
     */
    private boolean execStreamAccept(Properties props) {
        boolean verbose = !Boolean.parseBoolean(props.getProperty("SILENT"));
        try {
            notifyStreamResult(verbose, "OK", null);
            ((SAMv3StreamSession) streamSession).accept(this, verbose);
            return true;
        } catch (InterruptedIOException e) {
            if (_log.shouldWarn())
                _log.warn("Accepting an incoming stream failed -> " + DataHelper.messageOf(e));
            try {
                notifyStreamResult(verbose, "TIMEOUT", e.getMessage());
            } catch (IOException ioe) { /* client gone */ }
        } catch (SAMException e) {
            if (_log.shouldWarn())
                _log.warn("Accepting an incoming stream failed -> " + DataHelper.messageOf(e));
            try {
                notifyStreamResult(verbose, "ALREADY_ACCEPTING", e.getMessage());
            } catch (IOException ioe) { /* client gone */ }
        } catch (RuntimeException e) {
            // No acceptor thread could be started, or the session is half torn down.
            // Letting this out ends the SAM connection, and with it every other session
            // the client holds on this handler, for a failure the protocol has a word for.
            // ERROR, trace and all: a RuntimeException here is the router failing, not
            // the client, and the frames say which part of the session is torn down.
            _log.error("Starting a SAM stream accept failed", e);
            try {
                notifyStreamResult(verbose, "I2P_ERROR", e.getMessage());
            } catch (IOException ioe) { /* client gone */ }
            // A client retrying the ACCEPT in a loop gets one line per second while the
            // router is short of threads, instead of a line per attempt.
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) { /* the handler ends with the connection */ }
        } catch (IOException e) { /* ignored */ }
        return false;
    }


    /**
     * <p>Send a STREAM STATUS RESULT line to the SAM client, unless verbose is false.
     *
     * @param verbose if false, does nothing
     * @param result non-null
     * @param message may be null
     * @throws IOException if writing the status line to the SAM client socket fails
     */
    public void notifyStreamResult(boolean verbose, String result, String message) throws IOException {
        if (!verbose) return;
        String msgString = createMessageString(message);
        String out = "STREAM STATUS RESULT=" + result + msgString + '\n';

        if (!writeString(out)) {
            throw new IOException ( "Error notifying connection to SAM client" );
        }
    }

    /**
     * <p>Tells the SAM client a new stream connection arrived, naming the ports when requested.
     * @param d the destination of the incoming connection
     * @param fromPort the remote port the connection arrived on
     * @param toPort the local port the connection was accepted on
     * @throws IOException if writing to the SAM client socket fails
     */
    public void notifyStreamIncomingConnection(Destination d, int fromPort, int toPort) throws IOException {
        if (getStreamSession() == null) {
            _log.error("Dropped an incoming stream -> No stream session on this connection");
            throw new NullPointerException("BUG! STREAM session is null!");
        }
        StringBuilder buf = new StringBuilder(600);
        buf.append(d.toBase64());
        if (sendPorts) {
        buf.append(" FROM_PORT=").append(fromPort).append(" TO_PORT=").append(toPort);
        }
        buf.append('\n');
        if (!writeString(buf.toString())) {
            throw new IOException("Error notifying connection to SAM client");
        }
    }

    /**
     * <p>Notify the SAM client of an incoming stream connection on a static channel.
     *
     * @param client the channel to the SAM client the notification is written to
     * @param d the destination of the remote peer
     * @throws IOException if writing to the client socket fails
     */
    public static void notifyStreamIncomingConnection(SocketChannel client, Destination d) throws IOException {
        if (!writeString(d.toBase64() + "\n", client)) {
            throw new IOException("Error notifying connection to SAM client");
        }
    }

    /**
     * <p>Notify the SAM client of an incoming stream connection with port information.
     *
     * @param client the channel to the SAM client the notification is written to
     * @param d the destination of the remote peer
     * @param fromPort the source port
     * @param toPort the destination port
     * @throws IOException if writing to the client socket fails
     * @since 0.9.24
     */
    public static void notifyStreamIncomingConnection(SocketChannel client, Destination d, int fromPort, int toPort) throws IOException {
        if (!writeString(d.toBase64() + " FROM_PORT=" + fromPort + " TO_PORT=" + toPort + '\n', client)) {
            throw new IOException("Error notifying connection to SAM client");
        }
    }

    /**
     * <p>Determine whether this connection may change the bridge's authentication
     * configuration. AUTH commands rewrite the credentials every future
     * connection must present and are persisted to disk, so they are accepted
     * only from the local host, or from a connection that authenticated when
     * it connected.
     *
     * @return true if AUTH commands from this connection are accepted
     * @since 0.9.71+
     */
    boolean mayManageAuth() {
        return mayManageAuth(isLoopbackAddress(getClientIP()), getAuthUser(),
                             Boolean.parseBoolean(i2cpProps.getProperty(SAMBridge.PROP_AUTH)));
    }

    /**
     * <p>Decide whether an AUTH command may be issued from a connection.
     *
     * @param fromLoopback whether the connection is from the local host
     * @param authUser the user the connection authenticated as, may be null
     * @param authEnabled whether bridge authentication is currently enabled
     * @return true if AUTH commands from such a connection are accepted
     * @since 0.9.71+
     */
    static boolean mayManageAuth(boolean fromLoopback, String authUser, boolean authEnabled) {
        return fromLoopback || (authUser != null && authEnabled);
    }

    /**
     * <p>Determine whether this connection may operate on a session created by
     * another connection. STREAM commands are issued from a connection other
     * than the one that created the session, and nicknames are shared by the
     * whole bridge, so access is allowed to the owning connection itself and
     * to connections belonging to the same client: the same authenticated
     * user, or the same address when authentication is disabled.
     *
     * @param rec the looked-up session record, may be null
     * @return true if this connection may use that session
     * @since 0.9.71+
     */
    boolean mayUseSession(SessionRecord rec) {
        if (rec == null) {return false;}
        SAMv3Handler owner = rec.getHandler();
        if (owner == null) {return false;}
        return sameClient(owner);
    }

    /**
     * <p>Handle the AUTH message.
     *
     * @param opcode the AUTH sub-command: ENABLE, DISABLE, ADD or REMOVE
     * @param props the parsed message properties, USER and PASSWORD read for
     *              ADD and REMOVE
     * @return true if the handler should continue processing commands
     * @since 0.9.24
     */
    private boolean execAuthMessage(String opcode, Properties props) {
        if (!mayManageAuth()) {
            if (_log.shouldWarn())
                _log.warn("AUTH " + opcode + " rejected from unauthenticated client " + getRemoteAddrPort());
            return writeString(AUTH_ERROR, "AUTH commands require an authenticated session or a localhost connection");
        }
        if (opcode.equals("ENABLE")) {
            i2cpProps.setProperty(SAMBridge.PROP_AUTH, "true");
        } else if (opcode.equals("DISABLE")) {
            i2cpProps.setProperty(SAMBridge.PROP_AUTH, "false");
        } else if (opcode.equals("ADD")) {
            String user = props.getProperty("USER");
            String pw = props.getProperty("PASSWORD");
            if (user == null || pw == null)
                return writeString(AUTH_ERROR, "USER and PASSWORD required");
            String prop = SAMBridge.PROP_PW_PREFIX + user + SAMBridge.PROP_PW_SUFFIX;
            if (i2cpProps.containsKey(prop))
                return writeString(AUTH_ERROR, "user " + user + " already exists");
            PasswordManager pm = new PasswordManager(I2PAppContext.getGlobalContext());
            String shash = pm.createHash(pw);
            i2cpProps.setProperty(prop, shash);
        } else if (opcode.equals("REMOVE")) {
            String user = props.getProperty("USER");
            if (user == null)
                return writeString(AUTH_ERROR, "USER required");
            String prop = SAMBridge.PROP_PW_PREFIX + user + SAMBridge.PROP_PW_SUFFIX;
            if (!i2cpProps.containsKey(prop))
                return writeString(AUTH_ERROR, "user " + user + " not found");
            i2cpProps.remove(prop);
        } else {
            return writeString(AUTH_ERROR, "Unknown AUTH command");
        }
        try {
            bridge.saveConfig();
            return writeString("AUTH STATUS RESULT=OK\n");
        } catch (IOException ioe) {
            return writeString(AUTH_ERROR, "Config save failed: " + ioe);
        }
    }

}
