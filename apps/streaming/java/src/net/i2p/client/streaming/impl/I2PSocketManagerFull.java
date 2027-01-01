package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.streaming.I2PServerSocket;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.client.streaming.IncomingConnectionFilter;
import net.i2p.crypto.SigAlgo;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.DataHelper;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.ConvertToHash;
import net.i2p.util.Log;

/**
 * <p>Centralize the coordination and multiplexing of the local client's streaming.
 * There should be one I2PSocketManager for each I2PSession, and if an application
 * is sending and receiving data through the streaming library using an
 * I2PSocketManager, it should not attempt to call {@link I2PSession}'s setSessionListener
 * or receive any messages with its .receiveMessage
 * <p>
 * This is what {@link net.i2p.client.streaming.I2PSocketManagerFactory#createManager} returns.
 * Direct instantiation by others is deprecated.
 */
public class I2PSocketManagerFull implements I2PSocketManager {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the socket manager. */
    private final Log _log;
    /** <p>The session serving this manager. */
    private final I2PSession _session;
    /** <p>Extra sessions opened for bandwidth. */
    private final Set<I2PSession> _subsessions;
    /** <p>Options each subsession was opened with. */
    private final Map<I2PSession, ConnectionOptions> _subsessionsOptions;
    /** <p>The server socket wrapper for this manager. */
    private final I2PServerSocketFull _serverSocket;
    /** <p>The real server socket, null until bound. */
    private StandardServerSocket _realServerSocket;
    /** <p>Default options for new connections. */
    private final ConnectionOptions _defaultOptions;
    /** <p>Time accept() waits, in ms. */
    private long _acceptTimeout;
    /** <p>Name of this manager, for the logs. */
    private String _name;
    /** <p>Counter numbering the managers. */
    private static final AtomicInteger _managerId = new AtomicInteger();
    /** <p>The manager of the streaming connections. */
    private final ConnectionManager _connectionManager;
    /** <p>True once the manager is destroyed. */
    private final AtomicBoolean _isDestroyed = new AtomicBoolean();

    /**
     * <p>Does not support EC.
     * @since 0.9.21
     */
    private static final Set<Hash> _ecUnsupported = new HashSet<>(16);
    /** <p>Signature types an EC destination cannot use. */
    private static final String[] EC_UNSUPPORTED_HASHES = {
        // list from http://zzz.i2p/topics/1682?page=1#p8414
        // bzr.welterde.i2p
        "Cvs1gCZTTkgD2Z2byh2J9atPmh5~I8~L7BNQnQl0hUE=",
        // docs.i2p2.i2p
        "WCXV87RdrF6j-mnn6qt7kVSBifHTlPL0PmVMFWwaolo=",
        // flibusta.i2p
        "yy2hYtqqfl84N9skwdRkeM7baFMXHKyDWU3XRShlEo8=",
        // forum.i2p
        "3t5Ar2NCTIOId70uzX2bZyJljR0aBogxMEzNyHirB7A=",
        // i2jump.i2p
        "9vaoGZbOaeqdRK2qEunlwRM9mUSW-I9R4OON35TDKK4=",
        // irc.welterde.i2p
        "5rjezx4McFk3bNhoJV-NTLlQW1AR~jiUcN6DOWMCCVc=",
        // lists.i2p2.i2p
        "qwtgoFoMSK0TOtbT4ovBX1jHUzCoZCPzrJVxjKD7RCg=",
        // mtn.i2p2.i2p
        "X5VDzYaoX9-P6bAWnrVSR5seGLkOeORP2l3Mh4drXPo=",
        // nntp.welterde.i2p
        "VXwmNIwMy1BcUVmut0oZ72jbWoqFzvxJukmS-G8kAAE=",
        // paste.i2p2.i2p
        "DoyMyUUgOSTddvRpqYfKHFPPjkkX~iQmResyfjjBYWs=",
        // syndie.welterde.i2p
        "xMxC54BFgyp-~zzrQI3F8m2CK--9XMcNmSAep6RH4Kk=",
        // ugha.i2p
        "zsu3WF~QLBxZXH-gHq9MuZE6y8ROZmMF7dA2MbMMKkY=",
        // tracker.welterde.i2p
        "EVkFgKkrDKyGfI7TIuDmlHoAmvHC~FbnY946DfujR0A=",
        // www.i2p2.i2p
        "im9gytzKT15mT1sB5LC9bHXCcwytQ4EPcrGQhoam-4w="
    };

    /**
     * <p>Does not support Ed.
     * @since 0.9.23
     */
    private static final Set<Hash> _edUnsupported = new HashSet<>(16);
    /** <p>Signature types an EdDSA destination cannot use. */
    private static final String[] ED_UNSUPPORTED_HASHES = {
        // list from http://zzz.i2p/topics/1682?page=1#p8414
        // minus those tested to support Ed
        // last tested 2015-11-04
        // bzr.welterde.i2p
        "Cvs1gCZTTkgD2Z2byh2J9atPmh5~I8~L7BNQnQl0hUE=",
        // docs.i2p2.i2p
        "WCXV87RdrF6j-mnn6qt7kVSBifHTlPL0PmVMFWwaolo=",
        // i2jump.i2p
        "9vaoGZbOaeqdRK2qEunlwRM9mUSW-I9R4OON35TDKK4=",
        // irc.welterde.i2p
        "5rjezx4McFk3bNhoJV-NTLlQW1AR~jiUcN6DOWMCCVc=",
        // lists.i2p2.i2p
        "qwtgoFoMSK0TOtbT4ovBX1jHUzCoZCPzrJVxjKD7RCg=",
        // mtn.i2p2.i2p
        "X5VDzYaoX9-P6bAWnrVSR5seGLkOeORP2l3Mh4drXPo=",
        // nntp.welterde.i2p
        "VXwmNIwMy1BcUVmut0oZ72jbWoqFzvxJukmS-G8kAAE=",
        // paste.i2p2.i2p
        "DoyMyUUgOSTddvRpqYfKHFPPjkkX~iQmResyfjjBYWs=",
        // syndie.welterde.i2p
        "xMxC54BFgyp-~zzrQI3F8m2CK--9XMcNmSAep6RH4Kk=",
        // tracker.welterde.i2p
        "EVkFgKkrDKyGfI7TIuDmlHoAmvHC~FbnY946DfujR0A=",
        // www.i2p2.i2p
        "im9gytzKT15mT1sB5LC9bHXCcwytQ4EPcrGQhoam-4w="
    };

    static {
        for (int i = 0; i < EC_UNSUPPORTED_HASHES.length; i++) {
            String s = EC_UNSUPPORTED_HASHES[i];
            Hash h = ConvertToHash.getHash(s);
            if (h != null)
                _ecUnsupported.add(h);
            else
                System.out.println("Bad hash " + s);
        }
        for (int i = 0; i < ED_UNSUPPORTED_HASHES.length; i++) {
            String s = ED_UNSUPPORTED_HASHES[i];
            Hash h = ConvertToHash.getHash(s);
            if (h != null)
                _edUnsupported.add(h);
            else
                System.out.println("Bad hash " + s);
        }
    }

    /** <p>Cached property value to detect changes. */
    private static volatile String userDsaList = "";
    /** <p>Destinations pinned to DSA by configuration. */
    private static final Set<Hash> _userDsaOnly = new ConcurrentHashSet<>(4);
    /** <p>Config key listing the DSA-only destinations. */
    private static final String PROP_DSALIST = "i2p.streaming.dsalist";

    /**
     * <p>How long to wait for the client app to accept() before sending back CLOSE?
     * This includes the time waiting in the queue.  Set to 10 seconds.
     */
    private static final long ACCEPT_TIMEOUT_DEFAULT = (long) 10*1000;

    /**
     * <p>No longer supported, throws UnsupportedOperationException.
     *
     * @param context ignored, the call always throws
     * @param session ignored, the call always throws
     * @param opts ignored, the call always throws
     * @param name ignored, the call always throws
     * @deprecated use 4-arg constructor
     * @throws UnsupportedOperationException always; this overload has no
     *                                       implementation and never initialises the manager
     */
    @Deprecated
    public void init(I2PAppContext context, I2PSession session, Properties opts, String name) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>
     * This is what {@link net.i2p.client.streaming.I2PSocketManagerFactory#createManager} returns.
     * Direct instantiation by others is deprecated.
     *
     * @param context non-null
     * @param session non-null
     * @param opts may be null
     * @param name non-null
     * @param connectionFilter the filter for incoming connections, may be null
     */
    public I2PSocketManagerFull(I2PAppContext context, I2PSession session, Properties opts, String name,
                IncomingConnectionFilter connectionFilter) {
        _context = context;
        _session = session;
        _subsessions = new ConcurrentHashSet<>(4);
        _subsessionsOptions = new ConcurrentHashMap<>(4);
        _log = _context.logManager().getLog(I2PSocketManagerFull.class);

        _name = name + " " + (_managerId.incrementAndGet());
        _acceptTimeout = ACCEPT_TIMEOUT_DEFAULT;
        _defaultOptions = new ConnectionOptions(opts);
        if (opts != null && opts.getProperty(ConnectionOptions.PROP_MAX_MESSAGE_SIZE) == null) {
            // set higher MTU for ECIES
            String senc = opts.getProperty("i2cp.leaseSetEncType");
            if (senc != null && !senc.equals("0")) {
                String[] senca = DataHelper.split(senc, ",");
                boolean has0 = false;
                boolean has4 = false;
                for (int i = 0; i < senca.length; i++) {
                    if (senca[i].equals("0")) {
                        has0 = true;
                    } else if (senca[i].equals("4")) {
                        has4 = true;
                    }
                }
                if (has4) {
                    _defaultOptions.setMaxMessageSize(ConnectionOptions.DEFAULT_MAX_MESSAGE_SIZE_RATCHET);
                    if (!has0)
                        _defaultOptions.setMaxInitialMessageSize(ConnectionOptions.DEFAULT_MAX_MESSAGE_SIZE_RATCHET);
                }
            }
        }
        _connectionManager = new ConnectionManager(_context, _session, _defaultOptions, connectionFilter);
        _serverSocket = new I2PServerSocketFull(this);

        if (_log.shouldInfo()) {
            // The client's own property set is filtered down to the streaming
            // keys: an application such as I2PSnark hands over the router's
            // whole config, and printing it here cost 1,849 continuation lines
            // across 12 managers in 75 minutes, one line of it 1,393 columns
            // wide.
            _log.info("Socket manager created -> Default options" +
                      _defaultOptions + clientProperties(opts));
        }
        debugInit(context);
    }

    /**
     * <p>The properties the manager was created with, restricted to the ones that
     * change how it connects, as {@code \n* key: value} continuation lines.
     * <p>An application may hand over its entire property set - I2PSnark passes
     * the router's own config - so the unfiltered dump re-printed router.config
     * on every socket manager created. Keys outside the streaming namespace
     * cannot affect this manager, so they are not logged, and the keys that are
     * logged keep their full config spelling: that is what tells them apart
     * from the prose-labelled defaults they follow, and a reader can grep them
     * in router.config.
     *
     * @param opts the properties the manager was created with, may be null
     * @return continuation lines, empty when no streaming key is set, non-null
     * @since 0.9.72+
     */
    static String clientProperties(Properties opts) {
        if (opts == null) {return "";}
        List<String> segs = new ArrayList<>(8);
        // Sorted by key: the property set is a hash map, and a row whose
        // segments change order between two identical managers cannot be
        // compared against its predecessor.
        List<String> names = new ArrayList<>(opts.stringPropertyNames());
        Collections.sort(names);
        for (String name : names) {
            if (name.startsWith("i2p.streaming.")) {
                segs.add(name + ": " + opts.getProperty(name));
            }
        }
        return ConnectionOptions.joinLogSegments(segs);
    }

    /**
     * <p>Create a copy of the current options, to be used in a {@link #setDefaultOptions} call.
     *
     * @return a copy of the current default options
     */
    public I2PSocketOptions buildOptions() { return buildOptions(null); }

    /**
     * <p>Create a modified copy of the current options, to be used in a setDefaultOptions() call.
     * <p>
     * Defaults in opts are honored: a property absent from opts keeps its
     * current value rather than reverting to the default.
     *
     * @param opts The new options, may be null
     * @return a new options object with the specified modifications
     */
    public I2PSocketOptions buildOptions(Properties opts) {
        ConnectionOptions curOpts = new ConnectionOptions(_defaultOptions);
        curOpts.setProperties(opts);
        return curOpts;
    }

    /**
     * <p>The I2P session for this socket manager.
     * @return the session, non-null
     */
    public I2PSession getSession() {
        return _session;
    }

    /**
     * <p>For a server, you must call {@link #connect} on the returned object.
     * Connecting the primary session does NOT connect any subsessions.
     * If the primary session is not connected, connecting a subsession will connect the primary session first.
     *
     * @param privateKeyStream null for transient, if non-null must have same encryption keys as primary session
     *                         and different signing keys
     * @param opts subsession options if any, may be null
     * @return a new subsession, non-null
     * @since 0.9.21
     */
    public I2PSession addSubsession(InputStream privateKeyStream, Properties opts) throws I2PSessionException {
        if (privateKeyStream == null) {
            // We don't actually need the same pubkey in the dest, just in the LS.
            // The dest one is unused. But this is how we find the LS keys
            // to reuse in RequestLeaseSetMessageHandler.
            SigType type = getSigType(opts);
            ByteArrayStream keyStream = new ByteArrayStream(1024);
            if (type != SigType.DSA_SHA1) {
                // hassle, have to set up the padding and cert, see I2PClientImpl
                throw new I2PSessionException("type " + type + " unsupported");
            }
            try {
                PublicKey pub = _session.getMyDestination().getPublicKey();
                PrivateKey priv = _session.getDecryptionKey();
                SimpleDataStructure[] keys = _context.keyGenerator().generateSigningKeys(type);
                pub.writeBytes(keyStream);
                keys[0].writeBytes(keyStream); // signing pub
                Certificate.NULL_CERT.writeBytes(keyStream);
                priv.writeBytes(keyStream);
                keys[1].writeBytes(keyStream); // signing priv
            } catch (GeneralSecurityException e) {
                throw new I2PSessionException("Error creating keys", e);
            } catch (DataFormatException e) {
                throw new I2PSessionException("Error creating keys", e);
            } catch (IOException e) {
                throw new I2PSessionException("Error creating keys", e);
            } catch (RuntimeException e) {
                throw new I2PSessionException("Error creating keys", e);
            }
            privateKeyStream = keyStream.asInputStream();
        }
        I2PSession rv = _session.addSubsession(privateKeyStream, opts);
        boolean added = _subsessions.add(rv);
        if (!added) {
            // shouldn't happen
            _session.removeSubsession(rv);
            throw new I2PSessionException("dup");
        }
        ConnectionOptions defaultOptions = new ConnectionOptions(opts);
        int protocol = I2PSession.PROTO_STREAMING;
        rv.addMuxedSessionListener(_connectionManager.getMessageHandler(), protocol, defaultOptions.getLocalPort());
        if (_log.shouldDebug())
            _log.debug("Added subsession [" + destTag(rv) + "] -> Listening for streaming on port " +
                       defaultOptions.getLocalPort());
        return rv;
    }

    /**
     * <p>Sig type from the options, or the default if unset or unsupported.
     * @param opts may be null
     * @return the sig type
     * @throws I2PSessionException if the options name a sig type that is
     *                             unavailable on this router
     * @since 0.9.21 copied from I2PSocketManagerFactory
     */
    private SigType getSigType(Properties opts) throws I2PSessionException {
        if (opts != null) {
            String st = opts.getProperty(I2PClient.PROP_SIGTYPE);
            if (st != null) {
                SigType rv = SigType.parseSigType(st);
                if (rv != null && rv.isAvailable())
                    return rv;
                if (rv != null)
                    st = rv.toString();
                throw new I2PSessionException("Tunnel configuration error: Unsupported sig type " + st);
            }
        }
        return I2PClient.DEFAULT_SIGTYPE;
    }

    /**
     * <p>Remove the subsession.
     *
     * @since 0.9.21
     */
    public void removeSubsession(I2PSession session) {
        _session.removeSubsession(session);
        boolean removed = _subsessions.remove(session);
        _subsessionsOptions.remove(session);
        if (removed) {
            if (_log.shouldDebug())
                _log.debug("Removed subsession [" + destTag(session) + "]");
        } else {
            if (_log.shouldDebug())
                _log.debug("Subsession not found to remove [" + destTag(session) + "] -> Already gone");
        }
    }

    /**
     * <p>Short base32 tag of a session's local destination, for log lines that have
     * to say which manager or subsession they are about and stay on one line.
     * {@code I2PSession.toString()} is a multi-line dump.
     *
     * @param session the session to name, non-null
     * @return 8 characters, or "unknown" before the session has a local destination
     */
    private static String destTag(I2PSession session) {
        return session.getMyDestination() != null ?
               session.getMyDestination().calculateHash().toShortBase32() : "unknown";
    }

    /**
     * <p>Subsession list, not including the primary session.
     * @return a list of subsessions, non-null, does not include the primary session
     * @since 0.9.21
     */
    public List<I2PSession> getSubsessions() {
        return _session.getSubsessions();
    }

    /**
     * <p>Connection manager for this socket manager.
     * @return the connection manager
     */
    public ConnectionManager getConnectionManager() {
        return _connectionManager;
    }

    /**
     * <p>The accept() call.
     * <p>
     * This only listens on the primary session. There is no way to get
     * incoming connections on a subsession.
     *
     * @return connected I2PSocket, never null
     * @throws I2PException if session is closed
     * @throws net.i2p.client.streaming.RouterRestartException (extends I2PException) if the router is apparently restarting
     * @throws ConnectException if the I2PServerSocket is closed, or if interrupted
     * @throws SocketTimeoutException if a timeout was previously set with setSoTimeout and the timeout has been reached.
     */
    public I2PSocket receiveSocket() throws I2PException, ConnectException, SocketTimeoutException {
        verifySession();
        Connection con = _connectionManager.getConnectionHandler().accept(_connectionManager.getSoTimeout());
        I2PSocketFull sock = new I2PSocketFull(con, _context);
        con.setSocket(sock);
        return sock;
    }

     /**
      * <p>Ping the specified peer, returning true if they replied to the ping within
      * the timeout specified, false otherwise.  This call blocks.
      * <p>
      * Uses the ports from the default options.
      *
      * @param peer Destination to ping
      * @param timeoutMs timeout in ms, greater than zero
      * @return true on success, false on failure
      * @throws IllegalArgumentException if timeoutMs is not greater than zero
      */
     public boolean ping(Destination peer, long timeoutMs) {
         if (timeoutMs <= 0)
             throw new IllegalArgumentException("Bad timeout");
         return _connectionManager.ping(peer, _defaultOptions.getLocalPort(),
                                        _defaultOptions.getPort(), timeoutMs);
     }

     /**
      * <p>Ping the specified peer, returning true if they replied to the ping within
      * the timeout specified, false otherwise.  This call blocks.
      * <p>
      * Uses the ports specified.
      *
      * @param peer Destination to ping
      * @param localPort 0 - 65535
      * @param remotePort 0 - 65535
      * @param timeoutMs timeout in ms, greater than zero
      * @return success or failure
      * @throws IllegalArgumentException if ports or timeout are invalid
      * @since 0.9.12
      */
     public boolean ping(Destination peer, int localPort, int remotePort, long timeoutMs) {
         if (localPort < 0 || localPort > 65535 ||
             remotePort < 0 || remotePort > 65535)
             throw new IllegalArgumentException("Bad port");
         if (timeoutMs <= 0)
             throw new IllegalArgumentException("Bad timeout");
         return _connectionManager.ping(peer, localPort, remotePort, timeoutMs);
     }

     /**
      * <p>Ping the specified peer through a specific subsession, returning true
      * if they replied to the ping within the timeout specified, false otherwise.
      * This call blocks.
      *
      * @param peer Destination to ping
      * @param session the subsession to use
      * @param localPort 0 - 65535
      * @param remotePort 0 - 65535
      * @param timeoutMs timeout in ms, greater than zero
      * @return success or failure
      * @throws IllegalArgumentException if ports or timeout are invalid
      * @since 0.9.71+
      */
     public boolean ping(Destination peer, I2PSession session, int localPort, int remotePort, long timeoutMs) {
         if (localPort < 0 || localPort > 65535 ||
             remotePort < 0 || remotePort > 65535)
             throw new IllegalArgumentException("Bad port");
         if (timeoutMs <= 0)
             throw new IllegalArgumentException("Bad timeout");
         return _connectionManager.ping(peer, session, localPort, remotePort, timeoutMs);
     }

     /**
      * <p>Ping the specified peer, returning true if they replied to the ping within
      * the timeout specified, false otherwise.  This call blocks.
      * <p>
      * Uses the ports specified.
      *
      * @param peer Destination to ping
      * @param localPort 0 - 65535
      * @param remotePort 0 - 65535
      * @param timeoutMs timeout in ms, greater than zero
      * @param payload to include in the ping
      * @return the payload received in the pong, zero-length if none, null on failure or timeout
      * @throws IllegalArgumentException if ports or timeout are invalid
      * @since 0.9.18
      */
     public byte[] ping(Destination peer, int localPort, int remotePort, long timeoutMs, byte[] payload) {
         if (localPort < 0 || localPort > 65535 ||
             remotePort < 0 || remotePort > 65535)
             throw new IllegalArgumentException("Bad port");
         if (timeoutMs <= 0)
             throw new IllegalArgumentException("Bad timeout");
         return _connectionManager.ping(peer, localPort, remotePort, timeoutMs, payload);
     }

     /**
      * <p>Ping the specified peer through a specific subsession, returning true
      * if they replied to the ping within the timeout specified, false otherwise.
      * This call blocks.
      *
      * @param peer Destination to ping
      * @param session the subsession to use
      * @param localPort 0 - 65535
      * @param remotePort 0 - 65535
      * @param timeoutMs timeout in ms, greater than zero
      * @param payload to include in the ping
      * @return the payload received in the pong, zero-length if none, null on failure or timeout
      * @throws IllegalArgumentException if ports or timeout are invalid
      * @since 0.9.71+
      */
     public byte[] ping(Destination peer, I2PSession session, int localPort, int remotePort, long timeoutMs, byte[] payload) {
         if (localPort < 0 || localPort > 65535 ||
             remotePort < 0 || remotePort > 65535)
             throw new IllegalArgumentException("Bad port");
         if (timeoutMs <= 0)
             throw new IllegalArgumentException("Bad timeout");
         return _connectionManager.ping(peer, session, localPort, remotePort, timeoutMs, payload);
     }

     /**
      * <p>Set the accept timeout in milliseconds.
      * @param ms the accept timeout in milliseconds
      */
     public void setAcceptTimeout(long ms) {
         _acceptTimeout = ms;
         _connectionManager.getConnectionHandler().setAcceptTimeout((int)ms);
     }

     /**
      * <p>Time accept() waits for an incoming connection.
      *
      * @return the timeout, in ms
      */
     public long getAcceptTimeout() { return _acceptTimeout; }

     /**
      * <p>Update the options on a running socket manager.
      * Parameters in the I2PSocketOptions interface may be changed directly
      * with the setters; no need to use this method for those.
      * This does NOT update the underlying I2CP or tunnel options; use {@link #getSession()}.updateOptions() for that.
      * It does not change the options of a connection that is already open, either:
      * each connection keeps the set it was created with, so the new values apply
      * to connections built from here on, and to the connection-rate limits at once.
      *
      * @param options as created from a call to buildOptions(properties), non-null
      */
     public void setDefaultOptions(I2PSocketOptions options) {
         if (!(options instanceof ConnectionOptions))
             throw new IllegalArgumentException();
         ConnectionOptions next = (ConnectionOptions) options;
         String changes = _defaultOptions.describeChanges(next);
         _defaultOptions.updateAll(next);
         _connectionManager.updateOptions();
         String tag = "Manager [" + destTag(_session) + "]";
         if (changes.isEmpty()) {
             if (_log.shouldInfo())
                 {_log.info(tag + " -> Default options saved, nothing changed");}
         } else if (_log.shouldInfo()) {
             _log.info(tag + " -> Default options changed, applied to new connections" +
                       changes +
                       "\n* Live connections: " + _connectionManager.getConnectionCount());
         }
         if (_log.shouldDebug())
             {_log.debug(tag + " -> Full default options" + _defaultOptions);}
     }

     /**
      * <p>Update the options on a running subsession.
      * Parameters in the I2PSocketOptions interface may be changed directly
      * with the setters; no need to use this method for those.
      * This does NOT update the underlying I2CP or tunnel options, and it does not
      * change the options of a connection that is already open - each connection
      * keeps the set it was created with.
      *
      * @param session the subsession to update
      * @param options as created from a call to buildOptions(properties), non-null
      * @since 0.9.71+
      */
     public void setDefaultOptions(I2PSession session, I2PSocketOptions options) {
         if (!(options instanceof ConnectionOptions))
             throw new IllegalArgumentException();
         ConnectionOptions next = (ConnectionOptions) options;
         // Until this call the subsession had no options of its own and used the
         // manager defaults, so that is the baseline the diff is against.
         ConnectionOptions prev = _subsessionsOptions.get(session);
         String changes = (prev != null ? prev : _defaultOptions).describeChanges(next);
         _subsessionsOptions.put(session, next);
         _connectionManager.updateOptions();
         String tag = "Subsession [" + destTag(session) + "]";
         if (session != _session && !_subsessions.contains(session)) {
             if (_log.shouldWarn())
                 {_log.warn(tag + " -> Options saved for a session that is not a subsession of this manager");}
         } else if (changes.isEmpty()) {
             if (_log.shouldInfo())
                 {_log.info(tag + " -> Options saved, nothing changed");}
         } else if (_log.shouldInfo()) {
             _log.info(tag + " -> Options changed, recorded for the subsession" + changes);
         }
     }

     /**
      * <p>Returns the current default options.
      * This does NOT update the underlying I2CP or tunnel options;
      * use getSession().updateOptions() for that.
      * @return the default options
      */
     public I2PSocketOptions getDefaultOptions() {
         return _defaultOptions;
     }

     /**
      * <p>Returns non-null socket.
      * This method does not throw exceptions, but methods on the returned socket
      * may throw exceptions if the socket or socket manager is closed.
      * <p>
      * This only listens on the primary session. There is no way to get
      * incoming connections on a subsession.
      *
      * @return non-null
      */
     public I2PServerSocket getServerSocket() {
         _connectionManager.setAllowIncomingConnections(true);
         return _serverSocket;
     }

    /**
     * <p>Like getServerSocket but returns a real ServerSocket for easier porting of apps.
     * <p>
     * This only listens on the primary session. There is no way to get
     * incoming connections on a subsession.
     *
     * @return the standard server socket
     * @since 0.8.4
     */
    public synchronized ServerSocket getStandardServerSocket() throws IOException {
        if (_realServerSocket == null)
            _realServerSocket = new StandardServerSocket(_serverSocket);
        _connectionManager.setAllowIncomingConnections(true);
        return _realServerSocket;
    }

    /**
     * <p>Verify the session is connected, reconnecting if needed.
     * @throws I2PException if session is closed; this is an I2PSessionException which extends I2PException
     */
    private void verifySession() throws I2PException {
        verifySession(_connectionManager.getSession());
    }

    /**
     * <p>Throw unless the session is alive and ready.
     *
     * @param session the session to check, reconnected if it is closed
     * @throws I2PException if this manager is destroyed or the closed session
     *                      cannot be reconnected
     * @since 0.9.21
     */
    private void verifySession(I2PSession session) throws I2PException {
        if (_isDestroyed.get())
            throw new I2PSessionException("Session was closed");
        if (!session.isClosed())
            return;
        session.connect();
    }

    /**
     * <p>Create a new connected socket. Blocks until the socket is created,
     * unless the connectDelay option ({@code i2p.streaming.connectDelay}) is
     * set and greater than zero. If so this will return immediately,
     * and the client may quickly write initial data to the socket and
     * this data will be bundled in the SYN packet.
     *
     * @param peer Destination to connect to
     * @param options I2P socket options to be used for connecting, may be null
     *
     * @return I2PSocket if successful
     * @throws NoRouteToHostException if the peer is not found or not reachable
     * @throws I2PException if there is some other I2P-related problem
     */
     public I2PSocket connect(Destination peer, I2PSocketOptions options)
                              throws I2PException, NoRouteToHostException {
         if (peer == null)
             throw new NullPointerException();
         if (options == null)
             options = _defaultOptions;
         ConnectionOptions opts = null;
         if (options instanceof ConnectionOptions)
             opts = new ConnectionOptions((ConnectionOptions)options);
         else
             opts = new ConnectionOptions(options);
         String hashPrefix = peer.calculateHash().toShortBase64();
         if (_log.shouldInfo()) {
             // Only what differs from the manager's defaults: a connect carries
             // those defaults almost always, and the full option dump cost
             // 1,484 continuation lines across 212 connects in 75 minutes.
             String changes = _defaultOptions.describeChanges(opts);
             _log.info("Connecting to [" + hashPrefix + ']' +
                       (changes.isEmpty() ? "" : " -> Options changed from the defaults" + changes));
         }
         // pick the subsession here
         I2PSession session = _session;
         if (!_subsessions.isEmpty()) {
             updateUserDsaList();
             Hash h = peer.calculateHash();
             SigAlgo myAlgo = session.getMyDestination().getSigType().getBaseAlgorithm();
            if ((myAlgo == SigAlgo.EC && _ecUnsupported.contains(h)) ||
                (myAlgo == SigAlgo.EdDSA && _edUnsupported.contains(h)) ||
                (!_userDsaOnly.isEmpty() && _userDsaOnly.contains(h))) {
                // Peer requires DSA but our local algorithm is EC/EdDSA or the
                // peer is in the user-specified DSA-only list. Select the first
                // DSA_SHA1 subsession. If none exists, fall back to the primary
                // session which may not be compatible — the connect attempt will
                // likely fail, but this is better than throwing an obscure error.
                for (I2PSession sess : _subsessions) {
                    if (sess.getMyDestination().getSigType() == SigType.DSA_SHA1) {
                        session = sess;
                        break;
                    }
                }
                if (session == _session) {
                    if (_log.shouldWarn())
                        _log.warn("No DSA subsession found for peer [" + h.toShortBase64() + "]"
                                  + " -> Falling back to the primary session");
                }
            }
         }
         verifySession(session);
         // the following blocks unless connect delay > 0
         Connection con = _connectionManager.connect(peer, opts, session);
         if (con == null)
             throw new TooManyStreamsException("Too many streams, max " + _defaultOptions.getMaxConns());
         I2PSocketFull socket = new I2PSocketFull(con,_context);
         con.setSocket(socket);
         if (con.getConnectionError() != null) {
             // No result row here, and none below for the success either:
             // ConnectionManager already logs this connect's outcome for the same
             // destination, in the house form and with its own elapsed. On a live
             // router 656 failed and 425 successful connects in 79 minutes were each
             // written twice, the second copy naming the destination as 6 base64
             // characters, which the console log does not link as a destination.
             con.disconnect(false);
             throw new NoRouteToHostException(con.getConnectionError());
         }
        return socket;
    }

    /**
     * <p>Update the global user DSA-only list.
     * This does not affect the hardcoded Ex_UNSUPPORTED_HASHES lists above,
     * the user can only add, not remove.
     *
     * @since 0.9.21
     */
    private void updateUserDsaList() {
        String hashes = _context.getProperty(PROP_DSALIST, "");
        if (!userDsaList.equals(hashes)) {
            // rebuild _userDsaOnly when property changes
            synchronized(_userDsaOnly) {
                if (!hashes.isEmpty()) {
                    Set<Hash> newSet = new HashSet<>();
                    StringTokenizer tok = new StringTokenizer(hashes, ",; ");
                    while (tok.hasMoreTokens()) {
                        String hashstr = tok.nextToken();
                        Hash hh = ConvertToHash.getHash(hashstr);
                        if (hh != null)
                            newSet.add(hh);
                        else
                            _log.error("Bad " + PROP_DSALIST + " entry: " + hashstr);
                    }
                    _userDsaOnly.addAll(newSet);
                    _userDsaOnly.retainAll(newSet);
                    userDsaList = hashes;
                } else {
                    _userDsaOnly.clear();
                    userDsaList = "";
                }
            }
        }
    }

    /**
     * <p>Create a new connected socket. Blocks until the socket is created,
     * unless the connectDelay option ({@code i2p.streaming.connectDelay}) is
     * set and greater than zero in the default options. If so this will return immediately,
     * and the client may quickly write initial data to the socket and
     * this data will be bundled in the SYN packet.
     *
     * @param peer Destination to connect to
     *
     * @return I2PSocket if successful
     * @throws NoRouteToHostException if the peer is not found or not reachable
     * @throws I2PException if there is some other I2P-related problem
     */
    public I2PSocket connect(Destination peer) throws I2PException, NoRouteToHostException {
        return connect(peer, _defaultOptions);
    }

    /**
     * <p>Like connect() but returns a real Socket, and throws only IOE,
     * for easier porting of apps.
     * @since 0.8.4
     */
    public Socket connectToSocket(Destination peer) throws IOException {
        return connectToSocket(peer, _defaultOptions);
    }

    /**
     * <p>Like connect() but returns a real Socket, and throws only IOE,
     * for easier porting of apps.
     * @param timeout ms if &gt; 0, forces blocking (disables connectDelay)
     * @since 0.8.4
     */
    public Socket connectToSocket(Destination peer, int timeout) throws IOException {
        ConnectionOptions opts = new ConnectionOptions(_defaultOptions);
        opts.setConnectTimeout(timeout);
        if (timeout > 0)
            opts.setConnectDelay(-1);
        return connectToSocket(peer, opts);
    }

    /**
     * <p>Like connect() but returns a real Socket, and throws only IOE,
     * for easier porting of apps.
     *
     * @param peer the destination to connect to
     * @param options may be null
     * @return a socket wrapping the established I2P socket
     * @throws IOException if the connect fails, with the I2P failure as its cause
     * @since 0.8.4
     */
    private Socket connectToSocket(Destination peer, I2PSocketOptions options) throws IOException {
        try {
            I2PSocket sock = connect(peer, options);
            return new StandardSocket(sock);
        } catch (I2PException i2pe) {
            IOException ioe = new IOException("connect fail");
            ioe.initCause(i2pe);
            throw ioe;
        }
    }

    /**
     * <p>Destroy the socket manager, freeing all the associated resources.  This
     * method will block until all the managed sockets are closed.
     * <p>
     * CANNOT be restarted.
     */
    public void destroySocketManager() {
        if (!_isDestroyed.compareAndSet(false,true)) {
            // shouldn't happen, log a stack trace to find out why it happened
            _log.logCloseLoop("I2PSocketManager", getName());
            return;
        }
        _connectionManager.setAllowIncomingConnections(false);
        _connectionManager.shutdown();
        if (!_subsessions.isEmpty()) {
            for (I2PSession sess : _subsessions) {
                 removeSubsession(sess);
            }
        }

        // should we destroy the _session too?
        // yes, since the old lib did (and SAM wants it to, and I don't know why not)
        if ( (_session != null) && (!_session.isClosed()) ) {
            try {
                _session.destroySession();
            } catch (I2PSessionException ise) {
                // No trace: the frames under a failed destroy are the caller's own
                // shutdown path, and the session's own words are the finding.
                if (_log.shouldWarn())
                    _log.warn("Destroying the session failed -> Continuing the shutdown" +
                              Log.errorWords(ise));
            }
            PcapWriter pcap = null;
            synchronized(_pcapInitLock) {
                pcap = pcapWriter;
            }
            if (pcap != null) {
                pcap.flush();
                pcap.close();
            }
        }
    }

    /**
     * <p>Has the socket manager been destroyed?
     *
     * @return true once {@link #destroySocketManager()} has completed; the flag is set at
     *         the start of that method, so it also guards against a second destroy
     * @since 0.9.9
     */
    public boolean isDestroyed() {
        return _isDestroyed.get();
    }

    /**
     * <p>Retrieve a set of currently connected I2PSockets, either initiated locally or remotely.
     *
     * @return set of currently connected I2PSockets
     */
    public Set<I2PSocket> listSockets() {
        Set<Connection> connections = _connectionManager.listConnections();
        Set<I2PSocket> rv = new HashSet<>(connections.size());
        for (Connection con : connections) {
            if (con.getSocket() != null)
                rv.add(con.getSocket());
        }
        return rv;
    }

    /**
     * <p>For logging / diagnostics only.
     * @return the name this manager was constructed with, suffixed with a sequence number
     * that distinguishes concurrent managers
     */
    public String getName() { return _name; }

    /**
     * <p>For logging / diagnostics only.
     */
    public void setName(String name) { _name = name; }


    /**
     * <p>Add a disconnect listener.
     * @param lsnr the disconnect listener to add
     */
    public void addDisconnectListener(I2PSocketManager.DisconnectListener lsnr) {
        _connectionManager.getMessageHandler().addDisconnectListener(lsnr);
    }

    /**
     * <p>Remove a disconnect listener.
     * @param lsnr the disconnect listener to remove
     */
    public void removeDisconnectListener(I2PSocketManager.DisconnectListener lsnr) {
        _connectionManager.getMessageHandler().removeDisconnectListener(lsnr);
    }

    /** <p>Lock for the pcap initialization. */
    private static final Object _pcapInitLock = new Object();
    /** <p>True once the pcap writer is set up. */
    private static boolean pcapInitialized;
    /** <p>The PCAP writer. */
    static PcapWriter pcapWriter;
    /** <p>The PCAP property. */
    static final String PROP_PCAP = "i2p.streaming.pcap";
    /** <p>File name of the streaming pcap capture. */
    private static final String PCAP_FILE = "streaming.pcap";

    /**
     * <p>Initialize PCAP logging if the property is set.
     * @param ctx the I2P application context
     */
    private static void debugInit(I2PAppContext ctx) {
        if (!ctx.getBooleanProperty(PROP_PCAP))
            return;
        synchronized(_pcapInitLock) {
            if (!pcapInitialized) {
                try {
                    pcapWriter = new PcapWriter(ctx, PCAP_FILE);
                } catch (IOException ioe) {
                     System.err.println("pcap init ioe: " + ioe);
                }
                 pcapInitialized = true;
            }
        }
    }

    /**
     * <p>Initial window size, Tuner delegation to ConnectionOptions.
     *
     * @return the initial window size
     * @since 0.9.70+
     */
    public static int getInitialWindowSize() { return ConnectionOptions.getInitialWindowSize(); }

    /**
     * <p>Initial window size.
     * @param val the new initial window size
     * @since 0.9.70+
     */
    public static void setInitialWindowSize(int val) { ConnectionOptions.setInitialWindowSize(val); }

    /**
     * <p>Initial retransmission timeout used for new connections.
     *
     * @return the timeout, in ms
     * @since 0.9.70+
     */
    public static int getInitialRTO() { return ConnectionOptions.getInitialRTO(); }

    /**
     * <p>Initial retransmission timeout.
     * @param val the new initial retransmission timeout
     * @since 0.9.70+
     */
    public static void setInitialRTO(int val) { ConnectionOptions.setInitialRTO(val); }

    /**
     * <p>Default delay before the first ACK is sent.
     *
     * @return the delay, in ms
     * @since 0.9.70+
     */
    public static int getDefaultInitialAckDelay() { return ConnectionOptions.getDefaultInitialAckDelay(); }

    /**
     * <p>Default initial ACK delay.
     * @param val the new default initial ACK delay
     * @since 0.9.70+
     */
    public static void setDefaultInitialAckDelay(int val) { ConnectionOptions.setDefaultInitialAckDelay(val); }

    /**
     * <p>Default delay before a passive stream is flushed.
     *
     * @return the delay, in ms
     * @since 0.9.70+
     */
    public static int getDefaultPassiveFlushDelay() { return MessageOutputStream.getDefaultPassiveFlushDelay(); }

    /**
     * <p>Default passive flush delay.
     * @param val the new default passive flush delay
     * @since 0.9.70+
     */
    public static void setDefaultPassiveFlushDelay(int val) { MessageOutputStream.setDefaultPassiveFlushDelay(val); }

    /**
     * <p>Default time an idle connection is kept before closing.
     *
     * @return the timeout, in ms
     * @since 0.9.70+
     */
    public static int getDefaultInactivityTimeout() { return ConnectionOptions.getDefaultInactivityTimeout(); }

    /**
     * <p>Default inactivity timeout.
     * @param val the new default inactivity timeout
     * @since 0.9.70+
     */
    public static void setDefaultInactivityTimeout(int val) { ConnectionOptions.setDefaultInactivityTimeout(val); }

    /**
     * <p>Maximum inbound buffer cap.
     * @return the maximum inbound buffer cap (bytes)
     * @since 0.9.70+
     */
    public static int getMaxInboundBuffer() { return ConnectionOptions.getMaxInboundBufferStatic(); }

    /**
     * <p>Maximum inbound buffer cap.
     * @param val the new maximum inbound buffer cap (bytes)
     * @since 0.9.70+
     */
    public static void setMaxInboundBuffer(int val) { ConnectionOptions.setMaxInboundBufferStatic(val); }

    /**
     * <p>The Tuner's reactive cap on concurrent streams; 0 = not armed (each manager
     * uses its own configured {@code maxConcurrentStreams}).
     * @return the current override, or 0 if disabled
     * @since 0.9.71+
     */
    public static int getMaxStreamsOverride() { return ConnectionOptions.getMaxConcurrentStreamsOverride(); }

    /**
     * <p>Arm or clear the Tuner's reactive stream-cap override. Clamped to
     * {@code [0, maxMaxConcurrentStreams]}; a manager enforces
     * {@code min(config, override)}.
     * @param val the new override cap, or 0 to disable
     * @since 0.9.71+
     */
    public static void setMaxStreamsOverride(int val) { ConnectionOptions.setMaxConcurrentStreamsOverride(val); }

    /**
     * <p>The Tuner-managed default for inbound packet receive workers; 0 = no
     * override (each manager uses its configured value or the core count).
     * @return the current default worker count, or 0 if disabled
     * @since 0.9.71+
     */
    public static int getReceiveWorkerThreads() { return ConnectionOptions.getReceiveWorkerThreads(); }

    /**
     * <p>Set the Tuner-managed default for inbound packet receive workers.
     * Clamped to {@code [0, 8]}; 0 disables the override.
     * @param val the new default worker count, or 0 to disable
     * @since 0.9.71+
     */
    public static void setReceiveWorkerThreads(int val) { ConnectionOptions.setReceiveWorkerThreads(val); }

    /**
     * <p>Apply a new receive-worker default and resize every live dispatcher to
     * match, so existing managers (not just ones created afterwards) follow the
     * Tuner. The resize drains each dispatcher's shard queues before rebuilding,
     * so per-connection ordering and the never-drop guarantee are preserved.
     * @param val the new worker count, clamped to {@code [1, 8]}; 0 only updates
     *            the default for future managers
     * @since 0.9.71+
     */
    public static void resizeReceiveWorkers(int val) {
        ConnectionOptions.setReceiveWorkerThreads(val);
        if (val > 0)
            PacketDispatcher.resizeAll(val);
    }

    /**
     * <p>The operator-tunable ceiling for the Tuner's stream-cap override.
     * Reads from {@code i2p.streaming.maxMaxConcurrentStreams} in {@code router.config}.
     * @return the current ceiling
     * @since 0.9.71+
     */
    public static int getMaxMaxConcurrentStreams() { return ConnectionOptions.getMaxMaxConcurrentStreams(); }

    /**
     * <p>Set the operator-tunable ceiling for the Tuner's stream-cap override.
     * @param val the new ceiling, clamped to [64, 65536] - the same band the
     *            config value is clamped to
     * @since 0.9.71+
     */
    public static void setMaxMaxConcurrentStreams(int val) { ConnectionOptions.setMaxMaxConcurrentStreams(val); }

    /**
     * <p>Largest SYN queue allowed, as an override set through this API.
     * <p>Written by the Tuner's {@code i2p.streaming.maxQueueSize} parameter. When
     * it is 0 - never tuned, or tuned back to automatic - {@link
     * ConnectionHandler#getMaxQueueSize} falls through to the config property of
     * that name, whose default is 4,096.
     */
    private static volatile int _maxSYNQueueSize;

    /**
     * <p>Max SYN queue size override, 0 for none. See
     * {@link #_maxSYNQueueSize}.
     * @return the current max SYN queue size override, or 0 if none
     * @since 0.9.71+
     */
    public static int getMaxSYNQueueSize() { return _maxSYNQueueSize; }

    /**
     * <p>Max SYN queue size override. See {@link #_maxSYNQueueSize}.
     * <p>Clamped to {@code [0, ConnectionHandler.SYN_QUEUE_BACKSTOP]}: the accept
     * deque is allocated at that capacity, so a larger number is not a deeper
     * queue, it is the same queue with a cap it can never reach.
     * @param val the new max SYN queue size, 0 to fall back to the config property
     * @since 0.9.71+
     */
    public static void setMaxSYNQueueSize(int val) {
        _maxSYNQueueSize = Math.max(0, Math.min(ConnectionHandler.SYN_QUEUE_BACKSTOP, val));
    }

    /** <p>SYN timeout scale, Tuner override. */
    private static volatile int _rttSynTimeoutScale;

    /**
     * <p>Scale factor applied to a sampled recent round-trip time when computing
     * the adaptive SYN accept-queue timeout under tunnel stress. A slow-but-alive
     * fabric (high RTT) must keep a longer window than a fast one so that SYNs
     * aren't expired before the handshake completes. Dynamically adjustable by
     * the Tuner.
     * <p>0 (the unset default) selects {@code ConnectionHandler.SYN_RTT_SCALE_DEFAULT}
     * (4), so the RTT-aware floor stays active out of the box.
     *
     * @return the RTT scale factor, or 0 for the built-in default
     * @since 0.9.71+
     */
    public static int getRttSynTimeoutScale() { return _rttSynTimeoutScale; }

    /**
     * <p>Multiplier applied to recent RTT when sizing the adaptive SYN timeout.
     * @param val the new scale factor; 0 or a negative value selects the built-in default (4)
     * @since 0.9.71+
     */
    public static void setRttSynTimeoutScale(int val) { _rttSynTimeoutScale = val; }

    /**
     * <p>SYN expiry threshold, as an override set through this API. The Tuner has no
     * parameter for it, so a running router leaves it 0 and
     * {@link ConnectionHandler#getAdaptiveSynTimeout} falls back to
     * {@link ConnectionHandler#SYN_EXPIRE_THRESHOLD_DEFAULT}.
     */
    private static volatile int _synExprExpireThresh;

    /**
     * <p>Fraction (percent) of recent SYN-queue entries that must expire un-accepted
     * before the adaptive timeout clamp is armed, in addition to low tunnel build
     * success. Requiring positive stall evidence keeps a slow-but-alive server from
     * being punished by its own latency.
     * <p>An override set through this API, not a Tuner parameter: 0 means unset and
     * the caller substitutes its default.
     *
     * @return the expire-rate threshold as a percent [0,100], 100 disables the clamp
     * @since 0.9.71+
     */
    public static int getSynExprExpireThresh() { return _synExprExpireThresh; }

    /**
     * <p>Fraction of recent SYNs that must expire un-accepted to arm the clamp.
     * @param val the new threshold percent; 100 disables the clamp entirely
     * @since 0.9.71+
     */
    public static void setSynExprExpireThresh(int val) { _synExprExpireThresh = val; }

    /**
     * <p>The accept-worker override set through this API; 0 = no override, so each
     * manager's configured {@code i2p.streaming.acceptWorkerThreads} applies.
     * Written by the Tuner's parameter of that name.
     * @return the current override worker count, or 0 if disabled
     * @since 0.9.71+
     */
    public static int getAcceptWorkerThreads() {
        return ConnectionOptions.getAcceptWorkerThreads();
    }

    /**
     * <p>Set the accept-worker override. Clamped to {@code [0, 16]}; 0 removes the
     * override. @since 0.9.71+.
     * @param val the new override worker count, or 0 to disable
     */
    public static void setAcceptWorkerThreads(int val) {
        ConnectionOptions.setAcceptWorkerThreads(val);
    }

    /**
     * <p>Inbound SYN rate cap per window, per hosted destination: how many SYNs
     * this manager will start handshakes for before it answers further SYNs with a
     * reset. 0 = no override, so the configured
     * {@code i2p.streaming.maxInboundSynRate} applies - and that defaults to 0,
     * which leaves the guard off.
     * <p>The guard exists because one hosted destination has one accept queue and
     * one accept pool, shared by every peer connecting to it: with the cap off, one
     * peer's flood fills that queue and every other peer's handshake to the same
     * destination is reset by it - 203,050 of those resets in 12.7 hours, while the
     * cap shed nothing.
     * @return the current override cap, or 0 if the config applies
     * @since 0.9.72+
     */
    public static int getInboundSynRateCap() {
        return ConnectionOptions.getInboundSynRateCap();
    }

    /**
     * <p>Set the inbound SYN rate cap override. Clamped to {@code [0, 10000]};
     * 0 removes the override and lets the config property apply.
     * @param val SYNs per window per destination, 0 to disable the override
     * @since 0.9.72+
     */
    public static void setInboundSynRateCap(int val) {
        ConnectionOptions.setInboundSynRateCap(val);
    }
}
