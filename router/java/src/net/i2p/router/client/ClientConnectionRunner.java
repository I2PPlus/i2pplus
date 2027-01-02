package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.client.I2PClient;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.Payload;
import net.i2p.data.i2cp.DisconnectMessage;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.I2CPMessageReader;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2cp.SendMessageExpiresMessage;
import net.i2p.data.i2cp.SendMessageMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.data.i2cp.SessionStatusMessage;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.TransientSessionKeyManager;
import net.i2p.router.crypto.ratchet.MuxedPQSKM;
import net.i2p.router.crypto.ratchet.MuxedSKM;
import net.i2p.router.crypto.ratchet.RatchetSKM;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.ThreadNames;

/**
 * <p>Bridge the router and the client - managing state for a client.
 * <p>
 * As of release 0.9.21, multiple sessions are supported on a single
 * I2CP connection. These sessions share tunnels and some configuration.
 *
 */
class ClientConnectionRunner {
    /** <p>Logger for the runner. */
    protected final Log _log;
    /** <p>Router context. */
    protected final RouterContext _context;
    /** <p>Client manager managing this runner. */
    protected final ClientManager _manager;
    /** <p>Socket for this particular peer connection. */
    private final Socket _socket;
    /** <p>Output stream of the socket that I2CP messages bound to the client should be written to. */
    private OutputStream _out;

    /** <p>The client's sessions, by destination hash. */
    private final ConcurrentHashMap<Hash, SessionParams> _sessions;

    /** <p>The client's version string. */
    private String _clientVersion;
    /**
     * <p>Mapping of MessageId to Payload, storing messages for retrieval.
     * Unused for {@code i2cp.fastReceive} = "true" (_dontSendMSMOnRecive = true).
     */
    private final Map<MessageId, Payload> _messages;
    /** <p>Lease set publish failures in a row. */
    private int _consecutiveLeaseRequestFails;
    /** <p>When a lease set publish last failed. */
    private long _lastLeaseFailTime;
    /**
     * <p>Set of messageIds created but not yet ACCEPTED.
     * Unused for {@code i2cp.messageReliability} = "none" (_dontSendMSM = true).
     */
    private final Set<MessageId> _acceptedPending;
    /** <p>Reads and processes incoming I2CP messages from the client. */
    protected I2CPMessageReader _reader;
    /** <p>Used for all sessions, which must all have the same crypto keys. */
    private SessionKeyManager _sessionKeyManager;
    /** <p>Used for leaseSets sent to and received from this client. */
    private FloodfillNetworkDatabaseFacade _floodfillNetworkDatabaseFacade;
    /**
     * <p>This contains the last 10 MessageIds that have had their (non-ack) status
     * delivered to the client (so that we can be sure only to update when necessary).
     */
    private final List<MessageId> _alreadyProcessed;
    /** <p>The thread writing replies to the client. */
    private ClientWriterRunner _writer;
    /** <p>True once the connection has been shut down. */
    private volatile boolean _dead;
    /**
     * <p>Whether the shutdown was caused from the client side - a disconnect message or a
     * client socket that went away - as opposed to the router closing the runner itself.
     * Only the row naming the shutdown needs it, and it is set before that row is written.
     */
    private volatile boolean _disconnected;
    /** <p>For outbound traffic. True if {@code i2cp.messageReliability} = "none". @since 0.8.1. */
    private boolean _dontSendMSM;
    /** <p>For inbound traffic. True if {@code i2cp.fastReceive} = "true". @since 0.9.4. */
    private boolean _dontSendMSMOnReceive;
    /** <p>Counter handing out message ids. */
    private final AtomicInteger _messageId; // messageId counter
    /** <p>Hash of the client's encrypted lease set. */
    private Hash _encryptedLSHash;

    /** <p>Largest message id before wrapping. */
    private static final int MAX_MESSAGE_ID = 0x4000000;

    /**
     * <p>Disconnect after this many consecutive LeaseSet request failures.
     * Increased from 5 to 10 to tolerate brief I2CP stalls without mass-disconnect;
     * see {@link #failLeaseRequest(LeaseRequestState)} decay handling.
     */
    private static final int MAX_LEASE_FAILS = 10;
    /** <p>Reset consecutive-fail counter if this much time has elapsed since last failure. */
    private static final long LEASE_FAIL_DECAY_MS = 5*60*1000;
    /** <p>Socket buffer size, in bytes. */
    private static final int BUF_SIZE = 32*1024;
    /** <p>Sessions allowed per client connection. */
    private static final int MAX_SESSIONS = 4;

    /**
     * <p>Maximum number of unclaimed messages to buffer per client connection.
     * Prevents unbounded memory growth if the client is slow to consume.
     *
     * @since 0.9.70
     */
    private static final int MAX_BUFFERED_MESSAGES = 1024;

    /**
     * <p>Config keys for tag counts and send options.
     *
     * @since 0.9.2
     */
    private static final String PROP_TAGS = "crypto.tagsToSend";
    /** <p>Config key for the low tag threshold. */
    private static final String PROP_THRESH = "crypto.lowTagThreshold";

    /**
     * <p>For multisession.
     *
     * @since 0.9.21
     */
    private static class SessionParams {
        /** <p>The session's destination. */
        final Destination dest;
        /** <p>True for the client's primary session. */
        final boolean isPrimary;
        /** <p>Id identifying the session in the stream. */
        SessionId sessionId;
        /** <p>The session's negotiated config. */
        SessionConfig config;
        /** <p>State of the current lease set request. */
        LeaseRequestState leaseRequest;
        /** <p>Timer re-requesting the lease set. */
        Rerequest rerequestTimer;
        /** <p>Current lease set, possibly decrypted. */
        LeaseSet currentLeaseSet;
        /** <p>Encrypted lease set, present only if the client uses encrypted lease sets. */
        LeaseSet currentEncryptedLeaseSet;

        /**
         * <p>Holds one client session's state.
         *
         * @param d the session's destination
         * @param isPrimary true for the primary session
         */
        SessionParams(Destination d, boolean isPrimary) {
            dest = d;
            this.isPrimary = isPrimary;
        }
    }

    /**
     * <p>Create a new runner against the given socket.
     *
     * @param context the router context
     * @param manager the client manager
     * @param socket the I2CP socket
     */
    public ClientConnectionRunner(RouterContext context, ClientManager manager, Socket socket) {
        _context = context;
        _log = _context.logManager().getLog(ClientConnectionRunner.class);
        _manager = manager;
        _socket = socket;
        // unused for fastReceive
        _messages = new ConcurrentHashMap<>();
        _sessions = new ConcurrentHashMap<>(4);
        _alreadyProcessed = new ArrayList<>();
        _acceptedPending = new ConcurrentHashSet<>();
        _messageId = new AtomicInteger(_context.random().nextInt());
    }

    /** <p>The writer thread numbers, harvested back when a writer thread finishes. */
    private static final ThreadNames.Pool _writerNames = new ThreadNames.Pool();

    /**
     * <p>Actually run the connection - listen for I2CP messages and respond.  This
     * is the main driver for this class, though it gets all its meat from the
     * {@link net.i2p.data.i2cp.I2CPMessageReader I2CPMessageReader}.
     *
     * @throws IOException if the socket I/O fails
     */
    public synchronized void startRunning() throws IOException {
            if (_dead || _reader != null)
                throw new IllegalStateException();
            _reader = new I2CPMessageReader(new BufferedInputStream(_socket.getInputStream(), BUF_SIZE),
                                            createListener());
            _writer = new ClientWriterRunner(_context, this);
            _writerNames.i2pThread(_writer, "I2CPWr").start();
            _out = new BufferedOutputStream(_socket.getOutputStream());
            _reader.startReading();
    // TODO need a cleaner for unclaimed items in _messages, but we have no timestamps...
    }

    /**
     * <p>Allow override for testing.
     *
     * @return the message event listener
     * @since 0.9.8
     */
    protected I2CPMessageReader.I2CPMessageEventListener createListener() {
        return new ClientMessageEventListener(_context, this, true);
    }

    /**
     * <p>Die a horrible death. Cannot be restarted.
     */
    public synchronized void stopRunning() {
        if (_dead) return;
        // router may be null in unit tests
        if ((_context.router() == null || _context.router().isAlive()) &&
            _log.shouldWarn())
            _log.warn(stopRow(getDestHash(), _disconnected));
        _dead = true;
        // we need these keys to unpublish the leaseSet
        if (_reader != null) _reader.stopReading();
        if (_writer != null) _writer.stopWriting();
        if (_socket != null) try { _socket.close(); } catch (IOException ioe) { /* ignored */ }
        _messages.clear();
        _acceptedPending.clear();
        if (_sessionKeyManager != null)
            _sessionKeyManager.shutdown();
        if (_encryptedLSHash != null)
            _manager.unregisterEncryptedDestination(this, _encryptedLSHash);
        _manager.unregisterConnection(this);
        // netdb may be null in unit tests
        if (_context.netDb() != null) {
            // Note that if the client sent us a destroy message,
            // removeSession() was called just before this, and
            // _sessions will be empty.
            for (SessionParams sp : _sessions.values()) {
                // we don't need to unpublish(),
                // as we shut down our subdb below.
                if (!sp.isPrimary)
                    _context.tunnelManager().removeAlias(sp.dest);
            }
            for (SessionParams sp : _sessions.values()) {
                if (sp.isPrimary)
                    _context.tunnelManager().removeTunnels(sp.dest);
                if (sp.rerequestTimer != null)
                    sp.rerequestTimer.cancel();
            }
        }
        if (_floodfillNetworkDatabaseFacade != null)
            _floodfillNetworkDatabaseFacade.shutdown();
        synchronized (_alreadyProcessed) {
            _alreadyProcessed.clear();
        }
        _sessions.clear();
    }

    /**
     * <p>The address of the client socket.
     *
     * @return the client's InetAddress
     * @since 0.9.66
     */
    public InetAddress getAddress() {
        return _socket.getInetAddress();
    }

    /**
     * <p>Current client's config,
     * will be null if session not found
     * IS subsession aware.
     *
     * @param h the session hash
     * @return the config, or null if session not found
     * @since 0.9.21 added hash param
     */
    public SessionConfig getConfig(Hash h) {
        SessionParams sp  = _sessions.get(h);
        if (sp == null)
            return null;
        return sp.config;
    }

    /**
     * <p>Current client's config,
     * will be null if session not found
     * IS subsession aware.
     * Returns null if id is null.
     *
     * @param id the session id
     * @return the config, or null if not found or id is null
     * @since 0.9.21 added id param
     */
    public SessionConfig getConfig(SessionId id) {
        if (id == null)
            return null;
        for (SessionParams sp : _sessions.values()) {
            if (id.equals(sp.sessionId))
                return sp.config;
        }
        return null;
    }

    /**
     * <p>Primary client's config,
     * will be null if session not set up.
     *
     * @return the primary config, or null if not set up
     * @since 0.9.21
     */
    public SessionConfig getPrimaryConfig() {
        for (SessionParams sp : _sessions.values()) {
            if (sp.isPrimary)
                return sp.config;
        }
        return null;
    }

    /**
     * <p>The client version.
     *
     * @param version the client version string
     * @since 0.9.7
     */
    public void setClientVersion(String version) {
        _clientVersion = version;
    }

    /**
     * <p>The client version.
     *
     * @return null if unknown or less than 0.8.7
     * @since 0.9.7
     */
    public String getClientVersion() {
        return _clientVersion;
    }

    /**
     * <p>The current client's SessionKeyManager.
     * As of 0.9.44, returned implementation varies based on supported encryption types.
     *
     * @return the session key manager
     */
    public SessionKeyManager getSessionKeyManager() { return _sessionKeyManager; }

    /**
     * <p>Currently allocated leaseSet.
     * IS subsession aware. Returns primary leaseset only.
     *
     * @param h the session hash
     * @return leaseSet or null if not yet set or unknown hash
     * @since 0.9.21 added hash parameter
     */
    public LeaseSet getLeaseSet(Hash h) {
        SessionParams sp = _sessions.get(h);
        if (sp == null)
            return null;
        return sp.currentLeaseSet;
    }

    /**
     * <p>Equivalent to {@link #getConfig}.getDestination().calculateHash();
     * will be null before session is established
     * Not subsession aware. Returns primary session hash.
     * Don't use if you can help it.
     *
     * @return primary hash or null if not yet set
     */
    public Hash getDestHash() {
        SessionConfig cfg = getPrimaryConfig();
        if (cfg != null) {return cfg.getDestination().calculateHash();}
        return null;
    }

    /**
     * <p>Return the hash for the given ID.
     *
     * @param id the session id
     * @return hash or null if unknown
     * @since 0.9.21
     */
    public Hash getDestHash(SessionId id) {
        if (id == null) {return null;}
        for (Map.Entry<Hash, SessionParams> e : _sessions.entrySet()) {
            if (id.equals(e.getValue().sessionId)) {return e.getKey();}
        }
        return null;
    }

    /**
     * <p>Return the dest for the given ID.
     *
     * @param id the session id
     * @return dest or null if unknown
     * @since 0.9.21
     */
    public Destination getDestination(SessionId id) {
        if (id == null) {return null;}
        for (SessionParams sp : _sessions.values()) {
            if (id.equals(sp.sessionId)) {return sp.dest;}
        }
        return null;
    }

    /**
     * <p>Subsession aware.
     *
     * @param h the local target
     * @return current client's sessionId or null if not yet set or not a valid hash
     * @since 0.9.21
     */
    SessionId getSessionId(Hash h) {
        SessionParams sp = _sessions.get(h);
        if (sp == null) {return null;}
        return sp.sessionId;
    }

    /**
     * <p>Subsession aware.
     *
     * @return all current client's sessionIds, non-null
     * @since 0.9.21
     */
    List<SessionId> getSessionIds() {
        List<SessionId> rv = new ArrayList<>(_sessions.size());
        for (SessionParams sp : _sessions.values()) {
            SessionId id = sp.sessionId;
            if (id != null) {rv.add(id);}
        }
        return rv;
    }

    /**
     * <p>Subsession aware.
     *
     * @return all current client's destinations, non-null
     * @since 0.9.21
     */
    List<Destination> getDestinations() {
        List<Destination> rv = new ArrayList<>(_sessions.size());
        for (SessionParams sp : _sessions.values()) {rv.add(sp.dest);}
        return rv;
    }

    /**
     * <p>To be called only by {@link ClientManager}.
     *
     * @param hash for the session
     * @param id the session id to set
     * @throws IllegalStateException if already set
     * @since 0.9.21 added hash param
     */
    void setSessionId(Hash hash, SessionId id) {
        if (hash == null) {throw new IllegalStateException();}
        if (id == null) {throw new NullPointerException();}
        SessionParams sp = _sessions.get(hash);
        if (sp == null || sp.sessionId != null) {throw new IllegalStateException();}
        sp.sessionId = id;
     }

    /**
     * <p>Kill the session. Caller must kill runner if none left.
     * If the session is primary and there are subsessions, this removes all subsessions also.
     *
     * @param id the session id to remove
     * @since 0.9.21
     */
    void removeSession(SessionId id) {
        if (id == null)
            return;
        boolean isPrimary = false;
        for (Iterator<SessionParams> iter = _sessions.values().iterator(); iter.hasNext();) {
            SessionParams sp = iter.next();
            if (id.equals(sp.sessionId)) {
                if (_log.shouldInfo())
                    _log.info("Destroying client session " + id);
                iter.remove();
                // Tell client manger
                _manager.unregisterSession(id, sp.dest);
                LeaseSet ls = sp.currentLeaseSet;
                if (ls != null && _floodfillNetworkDatabaseFacade != null)
                    _floodfillNetworkDatabaseFacade.unpublish(ls);
                // unpublish encrypted LS also
                ls = sp.currentEncryptedLeaseSet;
                if (ls != null && _floodfillNetworkDatabaseFacade != null)
                    _floodfillNetworkDatabaseFacade.unpublish(ls);
                isPrimary = sp.isPrimary;
                if (isPrimary)
                    _context.tunnelManager().removeTunnels(sp.dest);
                else
                    _context.tunnelManager().removeAlias(sp.dest);
                synchronized(this) {
                    if (sp.rerequestTimer != null)
                        sp.rerequestTimer.cancel();
                }
                break;
            }
        }
        if (isPrimary && !_sessions.isEmpty()) {
            // kill all the others also
            for (SessionParams sp : _sessions.values()) {
                if (_log.shouldInfo())
                    _log.info("Destroying remaining client subsession " + sp.sessionId);
                _manager.unregisterSession(sp.sessionId, sp.dest);
                LeaseSet ls = sp.currentLeaseSet;
                if (ls != null && _floodfillNetworkDatabaseFacade != null)
                    _floodfillNetworkDatabaseFacade.unpublish(ls);
                // unpublish encrypted LS also
                ls = sp.currentEncryptedLeaseSet;
                if (ls != null && _floodfillNetworkDatabaseFacade != null)
                    _floodfillNetworkDatabaseFacade.unpublish(ls);
                _context.tunnelManager().removeAlias(sp.dest);
                synchronized(this) {
                    if (sp.rerequestTimer != null)
                        sp.rerequestTimer.cancel();
                }
            }
            _sessions.clear();
        }
    }

    /**
     * <p>Data for the current leaseRequest, or null if there is no active leaseSet request.
     * Not subsession aware. Returns primary ID only.
     *
     * @param h the session hash
     * @return the lease request state, or null if none
     * @since 0.9.21 added hash param
     */
    LeaseRequestState getLeaseRequest(Hash h) {
        SessionParams sp = _sessions.get(h);
        if (sp == null) {return null;}
        return sp.leaseRequest;
    }

    /**
     * <p>Fail the given lease request and track consecutive failures.
     * The counter decays after {@link #LEASE_FAIL_DECAY_MS} of no failures,
     * so a brief I2CP stall does not permanently prime a disconnect.
     * Counter resets to zero on successful LeaseSet receipt.
     * All null states (request, requested LeaseSet, or its destination) are
     * guarded before any dereference; RequestLeaseSetJob calls this with a
     * null LeaseSet or null destination on its early-failure paths.
     *
     * @param req the failed request, or null to ignore
     */
    public void failLeaseRequest(LeaseRequestState req) {
        if (req == null) {
            return;
        }
        boolean disconnect = false;
        LeaseSet requested = req.getRequested();
        Destination requestedDest = requested != null ? requested.getDestination() : null;
        if (requestedDest == null) {
            // Empty or incomplete request state — clear slot without disconnecting
            synchronized (this) {
                for (SessionParams sp : _sessions.values()) {
                    if (sp.leaseRequest == req) {
                        sp.leaseRequest = null;
                        break;
                    }
                }
            }
            return;
        }
        Hash h = requestedDest.calculateHash();
        SessionParams sp = _sessions.get(h);
        if (sp == null) {return;}
        synchronized (this) {
            if (sp.leaseRequest == req) {
                sp.leaseRequest = null;
                long now = _context.clock().now();
                if (now - _lastLeaseFailTime > LEASE_FAIL_DECAY_MS) {
                    _consecutiveLeaseRequestFails = 0;
                }
                _lastLeaseFailTime = now;
                disconnect = ++_consecutiveLeaseRequestFails > MAX_LEASE_FAILS;
            }
        }
        if (disconnect)
            disconnectClient("Too many leaseset request fails");
    }

    /**
     * <p>Already closed?
     *
     * @return true if the runner is dead
     */
    boolean isDead() { return _dead; }

    /**
     * <p>Only call if _dontSendMSMOnReceive is false, otherwise will always be null.
     *
     * @param id the message id
     * @return the payload, or null
     */
    Payload getPayload(MessageId id) {
        return _messages.get(id);
    }

    /**
     * <p>Only call if _dontSendMSMOnReceive is false.
     *
     * @param id the message id
     * @param payload the payload to store
     */
    void setPayload(MessageId id, Payload payload) {
        if (!_dontSendMSMOnReceive) {
            if (_messages.size() >= MAX_BUFFERED_MESSAGES) {
                if (_log.shouldWarn()) {
                    _log.warn("Buffered message limit reached (" + MAX_BUFFERED_MESSAGES
                              + "), dropping entries for client");
                }
                // CHM keySet iterator is weakly consistent, so retry until enough room.
                while (_messages.size() >= MAX_BUFFERED_MESSAGES) {
                    int toEvict = Math.max(1, _messages.size() / 4);
                    for (Iterator<MessageId> iter = _messages.keySet().iterator();
                         iter.hasNext() && toEvict > 0; toEvict--) {
                        iter.next();
                        iter.remove();
                    }
                }
            }
            _messages.put(id, payload);
        }
    }

    /**
     * <p>Only call if _dontSendMSMOnReceive is false.
     *
     * @param id the message id to remove
     */
    void removePayload(MessageId id) {
        _messages.remove(id);
    }

    /**
     * <p>Caller must send a SessionStatusMessage to the client with the returned code.
     * Caller must call disconnectClient() on failure.
     * Side effect: Sets the session ID.
     *
     * @param config the session config
     * @return SessionStatusMessage return code, 1 for success, != 1 for failure
     */
    public int sessionEstablished(SessionConfig config) {
        Destination dest = config.getDestination();
        Hash destHash = dest.calculateHash();
        if (_log.shouldLog(Log.DEBUG))
            _log.debug("SessionEstablished called for destination [" + destHash.toShortBase32() + "]");
        if (_sessions.size() > MAX_SESSIONS)
            return SessionStatusMessage.STATUS_REFUSED;
        boolean isPrimary = _sessions.isEmpty();
        if (!isPrimary) {
            // all encryption keys must be the same
            for (SessionParams sp : _sessions.values()) {
                if (!dest.getPublicKey().equals(sp.dest.getPublicKey())) {
                    _log.error("LeaseSet public key mismatch for key [" + destHash.toShortBase32() + "]");
                    return SessionStatusMessage.STATUS_INVALID;
                }
            }
        }
        SessionParams sp = new SessionParams(dest, isPrimary);
        sp.config = config;
        SessionParams old = _sessions.putIfAbsent(destHash, sp);
        if (old != null)
            return SessionStatusMessage.STATUS_DUP_DEST;
        // We process a few options here, but most are handled by the tunnel manager.
        // The ones here can't be changed later.
        Properties opts = config.getOptions();
        if (isPrimary && opts != null) {
            _dontSendMSM = "none".equals(opts.getProperty(I2PClient.PROP_RELIABILITY, "").toLowerCase(Locale.US));
            _dontSendMSMOnReceive = Boolean.parseBoolean(opts.getProperty(I2PClient.PROP_FAST_RECEIVE));
        }

        // Set up the per-destination session key manager to prevent
        // rather easy correlation based on the specified encryption types in the config
        if (isPrimary && _sessionKeyManager == null) {
            int tags = TransientSessionKeyManager.DEFAULT_TAGS;
            int thresh = TransientSessionKeyManager.LOW_THRESHOLD;
            boolean hasElg = false;
            boolean hasEC = false;
            boolean hasPQ = false;
            int pqType = 0;
            // router may be null in unit tests, avoid NPEs in ratchet
            // we won't actually be using any SKM anyway
            if (opts != null && _context.router() != null) {
                String ptags = opts.getProperty(PROP_TAGS);
                if (ptags != null) {
                    try { tags = Integer.parseInt(ptags); } catch (NumberFormatException nfe) { /* ignored */ }
                }
                String pthresh = opts.getProperty(PROP_THRESH);
                if (pthresh != null) {
                    try { thresh = Integer.parseInt(pthresh); } catch (NumberFormatException nfe) { /* ignored */ }
                }
                String senc = opts.getProperty("i2cp.leaseSetEncType");
                if (senc != null) {
                    String[] senca = DataHelper.split(senc, ",");
                    for (String sencaa : senca) {
                        if (sencaa.equals("0")) {hasElg = true;}
                        else if (sencaa.equals("4")) {hasEC = true;}
                        else if (sencaa.equals("5") || sencaa.equals("6") || sencaa.equals("7")) {
                            if (hasPQ) {
                                _log.error("Bad encryption type combination in i2cp.leaseSetEncType for [" +
                                           dest.calculateHash().toShortBase32() + "]");
                                return SessionStatusMessage.STATUS_INVALID;
                            }
                            try {pqType = Integer.parseInt(sencaa);}
                            catch (NumberFormatException nfe) {pqType = 0;}
                            hasPQ = true;
                        }
                    }
                } else {hasElg = true;}
            } else {hasElg = true;}
            if (hasElg) {
                if (hasPQ) {
                    _log.error("Bad encryption type combination in i2cp.leaseSetEncType for [" +
                               dest.calculateHash().toShortBase32() + "]");
                    return SessionStatusMessage.STATUS_INVALID;
                }
                TransientSessionKeyManager tskm = new TransientSessionKeyManager(_context, tags, thresh);
                if (hasEC) {
                    RatchetSKM rskm = new RatchetSKM(_context, dest);
                    _sessionKeyManager = new MuxedSKM(tskm, rskm);
                } else {
                    _sessionKeyManager = tskm;
                }
            } else if (hasPQ) {
                if (hasEC) {
                    // ECIES
                    RatchetSKM rskm1 = new RatchetSKM(_context, dest);
                    // PQ
                    RatchetSKM rskm2 = new RatchetSKM(_context, dest, EncType.getByCode(pqType));
                    _sessionKeyManager = new MuxedPQSKM(rskm1, rskm2);
                } else {
                    _sessionKeyManager = new RatchetSKM(_context, dest, EncType.getByCode(pqType));
                }
            } else {
                if (hasEC) {
                    _sessionKeyManager = new RatchetSKM(_context, dest);
                } else {
                    _log.error("No supported encryption types in i2cp.leaseSetEncType " +
                           "for key [" + dest.calculateHash().toShortBase32() + "]");
                    return SessionStatusMessage.STATUS_INVALID;
                }
            }
        }

        if (isPrimary && _floodfillNetworkDatabaseFacade == null) {
            if (_log.shouldDebug()) {_log.debug("Initializing floodfill NetDb for client " +
                                                " -> Destination: [" + destHash.toShortBase32() + "]");}
            _floodfillNetworkDatabaseFacade = new FloodfillNetworkDatabaseFacade(_context, destHash);
            _floodfillNetworkDatabaseFacade.startup();
        }
        return _manager.destinationEstablished(this, dest);
    }

    /**
     * <p>Send a notification to the client that their message (id specified) was
     * delivered (or failed delivery)
     * Note that this sends the Guaranteed status codes, even though we only support best effort.
     * Doesn't do anything if {@code i2cp.messageReliability} = "none"
     * <p>
     * Do not use for status = STATUS_SEND_ACCEPTED; use ackSendMessage() for that.
     *
     * @param dest the client whose session is notified; no notification if it has none
     * @param id the router's ID for this message
     * @param messageNonce the client's ID for this message, greater than zero
     * @param status see I2CP MessageStatusMessage for success/failure codes
     */
    void updateMessageDeliveryStatus(Destination dest, MessageId id, long messageNonce, int status) {
        if (_dead || messageNonce <= 0) {return;}
        SessionParams sp = _sessions.get(dest.calculateHash());
        if (sp == null) {return;}
        SessionId sid = sp.sessionId;
        if (sid == null) {return;}  // sid = new SessionId(foo) ???
        _context.jobQueue().addJob(new MessageDeliveryStatusUpdate(sid, id, messageNonce, status));
    }

    /**
     * <p>Called after a new leaseSet is granted by the client and the NetworkDb has been
     * updated.  This takes care of all the LeaseRequestState stuff (including firing any jobs).
     *
     * @param ls if encrypted, the encrypted LS, not the decrypted one
     */
    void leaseSetCreated(LeaseSet ls) {
        Hash h = ls.getDestination().calculateHash();
        SessionParams sp = _sessions.get(h);
        if (sp == null) {return;}
        LeaseRequestState state;
        synchronized (this) {
            if (ls.getType() == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                EncryptedLeaseSet encls = (EncryptedLeaseSet) ls;
                sp.currentEncryptedLeaseSet = encls;
                ls = encls.getDecryptedLeaseSet();
            }
            sp.currentLeaseSet = ls;
            state = sp.leaseRequest;
            if (state == null) {
                // We got the LS after the timeout?
                // ClientMessageEventListener told the router to publish.
                if (_log.shouldWarn())
                    _log.warn("Received a new LeaseSet but the lease request is no longer active");
                return;
            } else {
                state.setIsSuccessful(true);
                if (_log.shouldDebug())
                    _log.debug("LeaseSet creation completed: " + state + '\n' + ls);
                sp.leaseRequest = null;
                _consecutiveLeaseRequestFails = 0;
                if (sp.rerequestTimer != null) {
                    sp.rerequestTimer.cancel();
                    sp.rerequestTimer = null;
                }
            }
        }
        if (state.getOnGranted() != null) {
            _context.jobQueue().addJob(state.getOnGranted());
        }
    }

    /**
     * <p>Call after destinationEstablished(),
     * when an encrypted leaseset is created, so we know it's local.
     * Add to the clients list. Check for a dup hash.
     * Caller must call runner.disconnectClient() on failure.
     *
     * @param hash the location of the encrypted LS, will change every day
     * @return success, false on dup
     * @since 0.9.39
     */
    public boolean registerEncryptedLS(Hash hash) {
        boolean rv = true;
        synchronized(this) {
            if (!hash.equals(_encryptedLSHash)) {
                if (_encryptedLSHash != null)
                    _manager.unregisterEncryptedDestination(this, _encryptedLSHash);
                rv = _manager.registerEncryptedDestination(this, hash);
                if (rv)
                    _encryptedLSHash = hash;
            }
        }
        return rv;
    }

    /**
     * <p>Send a DisconnectMessage and log with level Log.ERROR.
     * This is always bad.
     * See {@link net.i2p.router.client.ClientMessageEventListener#handleCreateSession}
     * for why we don't send a SessionStatusMessage when we do this.
     *
     * @param reason will be truncated to 255 bytes
     */
    void disconnectClient(String reason) {disconnectClient(reason, Log.ERROR);}

    /**
     * <p>Disconnect the client with the given reason and log level.
     *
     * @param reason will be truncated to 255 bytes
     * @param logLevel accepted but never read; the disconnect is logged at WARN
     * @since 0.8.2
     */
    void disconnectClient(String reason, int logLevel) {
        DisconnectMessage msg = new DisconnectMessage();
        if (_log.shouldInfo()) {_log.info("Disconnecting the client -> " + reason);}
        if (reason.length() > 255) {reason = reason.substring(0, 255);}
        msg.setReason(reason);
        try {doSend(msg);}
        catch (I2CPMessageException ime) {
            if (_log.shouldWarn()) {
                _log.warn("Sending disconnect message failed -> Client is dropped anyway" +
                          Log.errorWords(ime));
            }
        }
        // give it a little time to get sent out...
        // even better would be to have stopRunning() flush it?
        try {Thread.sleep(50);}
        catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        // The client is being dropped, not the router shutting a runner down on its own
        // initiative, so the shutdown row says so.
        _disconnected = true;
        stopRunning();
    }

    /**
     * <p>Distribute the message.  If the dest is local, it blocks until its passed
     * to the target ClientConnectionRunner (which then fires it into a MessageReceivedJob).
     * If the dest is remote, it blocks until it is added into the ClientMessagePool.
     *
     * @param message the message to distribute
     * @return the message id assigned
     */
    MessageId distributeMessage(SendMessageMessage message) {
        Payload payload = message.getPayload();
        Destination dest = message.getDestination();
        MessageId id = new MessageId();
        id.setMessageId(getNextMessageId());
        long expiration = 0;
        int flags = 0;
        if (message.getType() == SendMessageExpiresMessage.MESSAGE_TYPE) {
            SendMessageExpiresMessage msg = (SendMessageExpiresMessage) message;
            expiration = msg.getExpirationTime();
            flags = msg.getFlags();
        }
        if ((!_dontSendMSM) && message.getNonce() != 0) {_acceptedPending.add(id);}

        if (_log.shouldDebug()) {
            _log.debug("** Receiving message " + id.getMessageId() + " with payload of size "
                       + payload.getSize() + " for session " + message.getSessionId());
        }
        // the following blocks as described above
        Destination fromDest = getDestination(message.getSessionId());
        if (fromDest != null)
            _manager.distributeMessage(this, fromDest, dest, payload,
                                       id, message.getNonce(), expiration, flags);
        return id;
    }

    /**
     * <p>Send a notification to the client that their message (id specified) was accepted
     * for delivery (but not necessarily delivered)
     * Doesn't do anything if {@code i2cp.messageReliability} = "none"
     * or if the nonce is 0.
     *
     * @param sid the session id
     * @param id OUR id for the message
     * @param nonce HIS id for the message
     */
    void ackSendMessage(SessionId sid, MessageId id, long nonce) {
        if (_dontSendMSM || nonce == 0) {return;}
        if (_log.shouldDebug()) {
            _log.debug("ACKing message send [accepted]" + id + " / " + nonce + " for sessionId " + sid);
        }
        MessageStatusMessage status = new MessageStatusMessage();
        status.setMessageId(id.getMessageId());
        status.setSessionId(sid.getSessionId());
        status.setSize(0L);
        status.setNonce(nonce);
        status.setStatus(MessageStatusMessage.STATUS_SEND_ACCEPTED);
        try {
            doSend(status);
            _acceptedPending.remove(id);
        } catch (I2CPMessageException ime) {
            if (_log.shouldWarn()) {_log.warn("Sending message status failed -> Client is not told" +
                                  Log.errorWords(ime));}
        }
    }

    /**
     * <p>Synchronously deliver the message to the current runner
     * <p>
     * Failure indication is available as of 0.9.29.
     * Fails on e.g. queue overflow to client, client dead, etc.
     *
     * @param toDest non-null
     * @param fromDest generally null when from remote, non-null if from local
     * @param payload the payload to deliver
     * @return true if the client was told about the message
     */
    boolean receiveMessage(Destination toDest, Destination fromDest, Payload payload) {
        if (_dead) {return false;}
        MessageReceivedJob j = new MessageReceivedJob(_context, this, toDest, fromDest, payload, _dontSendMSMOnReceive);
        return j.receiveMessage();
    }

    /**
     * <p>Synchronously deliver the message to the current runner
     * <p>
     * Failure indication is available as of 0.9.29.
     * Fails on e.g. queue overflow to client, client dead, etc.
     *
     * @param toHash non-null
     * @param fromDest generally null when from remote, non-null if from local
     * @param payload the payload to deliver
     * @return true if a session existed for {@code toHash} and the client was told
     * @since 0.9.21
     */
    boolean receiveMessage(Hash toHash, Destination fromDest, Payload payload) {
        SessionParams sp = _sessions.get(toHash);
        if (sp == null) {
            _log.warnThrottled("client-no-session-for-dest",
                               "No session for destination [" + toHash.toShortBase32() + "] -> Dropped the message");
            return false;
        }
        return receiveMessage(sp.dest, fromDest, payload);
    }

    /**
     * <p>Send async abuse message to the client.
     *
     * @param dest the offending destination
     * @param reason the human-readable description of the abuse
     * @param severity the severity level
     */
    public void reportAbuse(Destination dest, String reason, int severity) {
        if (_dead) return;
        _context.jobQueue().addJob(new ReportAbuseJob(_context, this, dest, reason, severity));
    }

    /**
     * <p>Re-queue the pending lease request after netdb publish() rejected the
     * client's LeaseSet as expired (client clock skew or slow signing). The
     * same LeaseRequestState is re-run so the session slot, callbacks, and
     * deadline stay intact while the job recomputes lease end times against
     * the current clock, instead of leaving the request to wait out the full
     * timeout check. Bounded by
     * {@link LeaseRequestState#MAX_TRANSIENT_PUBLISH_RETRIES} so a
     * persistently skewed client cannot re-request forever.
     *
     * @param dest the session destination, null for no session
     * @return true if a retry was queued
     * @since 0.9.71+
     */
    boolean rerequestAfterTransientPublishFailure(Destination dest) {
        if (_dead || dest == null)
            return false;
        LeaseRequestState state;
        synchronized (this) {
            SessionParams sp = _sessions.get(dest.calculateHash());
            if (sp == null)
                return false;
            state = sp.leaseRequest;
            if (state == null || !state.claimTransientPublishRetry())
                return false;
        }
        _context.jobQueue().addJob(new RequestLeaseSetJob(_context, this, state));
        return true;
    }

    /**
     * <p>Request that a particular client authorize the Leases contained in the
     * LeaseSet, after which the onCreateJob is queued up.  If that doesn't occur
     * within the timeout specified, queue up the onFailedJob.  This call does not
     * block.
     * <p>
     * Job args are always null, may need some fixups if we start using them.
     *
     * @param h the Destination's hash
     * @param set LeaseSet with requested leases - this object must be updated to contain the
     *            signed version (as well as any changed/added/removed Leases)
     *            The LeaseSet contains Leases only, it is unsigned.
     *            Must be unique for this hash, do not reuse for subsessions.
     *
     * @param expirationTime ms to wait before failing
     * @param onCreateJob Job to run after the LeaseSet is authorized, null OK
     * @param onFailedJob Job to run after the timeout passes without receiving authorization, null OK
     */
    void requestLeaseSet(Hash h, LeaseSet set, long expirationTime, Job onCreateJob, Job onFailedJob) {
        if (_dead) {
            if (_log.shouldWarn())
                _log.warn("Requesting a LeaseSet from a disconnected client");
            if (onFailedJob != null)
                _context.jobQueue().addJob(onFailedJob);
            return;
        }
        SessionParams sp = _sessions.get(h);
        if (sp == null) {
            _log.warnThrottled("client-unknown-session-lsreq",
                               "Requesting a LeaseSet for an unknown session [" + h.toShortBase32() +
                               "] -> Dropped");
            return;
        }
        // If set is null, use the current LeaseSet as the basis for renewal
        if (set == null) {
            synchronized (this) {
                set = sp.currentLeaseSet;
            }
            if (set == null) {
                if (_log.shouldWarn())
                    _log.warn("Requesting a LeaseSet with no current LeaseSet for [" + h.toShortBase32() +
                              "] -> Queued the failure job");
                if (onFailedJob != null)
                    _context.jobQueue().addJob(onFailedJob);
                return;
            }
            if (_log.shouldInfo())
                _log.info("Using current LeaseSet as basis for renewal: " + set);
        }
        // Empty LeaseSets cannot be signed (LS2 expires stays 0) and only
        // produce a 60s client timeout; refuse before allocating request state.
        if (set.getLeaseCount() <= 0) {
            if (_log.shouldWarn())
                _log.warn("Requesting LeaseSet with no leases -> Destination: [" +
                          h.toShortBase32() + "]");
            if (onFailedJob != null)
                _context.jobQueue().addJob(onFailedJob);
            return;
        }
        // We can't use LeaseSet.equals() here because the dest, keys, and sig on
        // the new LeaseSet are null. So we compare leases one by one.
        // In addition, the client rewrites the expiration time of all the leases to
        // the earliest one, so we can't use Lease.equals() or Lease.getEndDate().
        // So compare by tunnel ID, and then by gateway.
        // (on the remote possibility that two gateways are using the same ID).
        //  so the comparison will always work.
        int leases = set.getLeaseCount();
        // synch so _currentLeaseSet isn't changed out from under us
        LeaseSet current;
        Destination dest = sp.dest;
        LeaseRequestState state;
        synchronized (this) {
            current = sp.currentLeaseSet;
            // Skip this check for meta, for now, TODO
            if (current != null && current.getLeaseCount() == leases &&
                current.getType() != DatabaseEntry.KEY_TYPE_META_LS2 &&
                current.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
                for (int i = 0; i < leases; i++) {
                    if (! current.getLease(i).getTunnelId().equals(set.getLease(i).getTunnelId()))
                        break;
                    if (! current.getLease(i).getGateway().equals(set.getLease(i).getGateway()))
                        break;
                    if (i == leases - 1) {
                        if (_log.shouldDebug())
                            _log.debug("Requested LeaseSet hasn't changed");
                        // Force renew if current LS is expiring within 3 min or
                        // stale.  A request that only bumps the lease dates would
                        // otherwise be swallowed here, leaving the destination
                        // with an LS that expires before the next republish.
                        long earliestExpiry = current.getEarliestLeaseDate();
                        long now = _context.clock().now();
                        if (earliestExpiry > now && earliestExpiry < now + 3L * 60 * 1000) {
                            if (_log.shouldInfo())
                                _log.info("Current LeaseSet expires in " +
                                          DataHelper.formatDuration(earliestExpiry - now) +
                                          " -> Forcing a renew of [" + h.toShortBase32() + "]");
                            break; // fall through to I2CP request
                        }
                        if (onCreateJob != null)
                            _context.jobQueue().addJob(onCreateJob);
                        return; // no change
                    }
                }
            }

            if (_log.shouldInfo())
                _log.info("Current " + current + "; New LeaseSet: " + set);

            state = sp.leaseRequest;
            if (state != null) {
                LeaseSet requested = state.getRequested();
                long ours = set.getEarliestLeaseDate();
                if ((requested != null) && (requested.getEarliestLeaseDate() > ours)) {
                    // theirs is newer
                    if (_log.shouldDebug())
                        _log.debug("Already requesting, theirs is newer -> Doing nothing * " + state);
                } else {
                    // ours is newer, so wait a few secs and retry
                    if (set.getDestination() == null)
                        set.setDestination(dest);
                    // Cancel any existing timer before creating a new one
                    if (sp.rerequestTimer != null) {
                        sp.rerequestTimer.cancel();
                    }
                    Rerequest timer = new Rerequest(set, expirationTime, onCreateJob, onFailedJob);
                    sp.rerequestTimer = timer;
                    timer.schedule(3*1000L);
                    if (_log.shouldDebug())
                        _log.debug("Already requesting, ours is newer -> Waiting 3s before retrying * " + state);
                }
                // fire onCreated?
                return; // already requesting
            } else {
                if (set.getDestination() == null)
                    set.setDestination(dest);
                if (current == null && _context.tunnelManager().getOutboundClientTunnelCount(h) <= 0) {
                    // at startup of a client, where we don't have a leaseset, wait for
                    // an outbound tunnel also, so the client doesn't start sending data
                    // before we are ready
                    Rerequest timer = new Rerequest(set, expirationTime, onCreateJob, onFailedJob);
                    sp.rerequestTimer = timer;
                    timer.schedule(1000);
                    if (_log.shouldDebug())
                        _log.debug("No current LeaseSet and no Outbound tunnels -> Waiting 1 sec to request [" + h.toShortBase32() + "]");
                    return;
                } else {
                    // so the timer won't fire off with an older LS request
                    if (sp.rerequestTimer != null) {
                        sp.rerequestTimer.cancel();
                        sp.rerequestTimer = null;
                    }
                    long earliest = (current != null) ? current.getEarliestLeaseDate() : 0;
                    sp.leaseRequest = state = new LeaseRequestState(onCreateJob, onFailedJob, earliest,
                                                                _context.clock().now() + expirationTime, set);
                    if (_log.shouldDebug())
                        _log.debug("New LeaseSet request: " + state);
                }
            }
        }
        _context.jobQueue().addJob(new RequestLeaseSetJob(_context, this, state));
    }

    /**
     * <p>Re-requests a lease set until it is published.
     */
    @SuppressWarnings("ReferenceEquality")
    private class Rerequest extends SimpleTimer2.TimedEvent {
        /** <p>The lease set being published. */
        private final LeaseSet _ls;
        /** <p>When the re-request gives up. */
        private final long _expirationTime;
        /** <p>Job run when the publish succeeds. */
        private final Job _onCreate;
        /** <p>Job run when the publish fails. */
        private final Job _onFailed;

        /**
         * <p>Caller must schedule().
         *
         * @param ls dest must be set
         * @param expirationTime when the re-request gives up
         * @param onCreate job run when the publish succeeds
         * @param onFailed job run when the publish fails
         */
        public Rerequest(LeaseSet ls, long expirationTime, Job onCreate, Job onFailed) {
            super(_context.simpleTimer2());
            _ls = ls;
            _expirationTime = expirationTime;
            _onCreate = onCreate;
            _onFailed = onFailed;
        }

        public void timeReached() {
            Hash h = _ls.getDestination().calculateHash();
            SessionParams sp = _sessions.get(h);
            if (sp == null) {
                if (_log.shouldWarn())
                    _log.warn("Cancelled the LeaseSet request for [" + h.toShortBase32() + "] -> Session disappeared");
                return;
            }
            synchronized(ClientConnectionRunner.this) {
                if (sp.rerequestTimer != Rerequest.this) {
                    if (_log.shouldInfo())
                        _log.info("Cancelled request for LeaseSet [" + h.toShortBase32() + "] -> Newer request received");
                    return;
                }
            }
            requestLeaseSet(h, _ls, _expirationTime, _onCreate, _onFailed);
        }
    }

    /**
     * <p>The row for an I2CP connection being torn down.
     * <p>"Stopping the I2CP connection" named no destination and no reason, and it
     * followed a row that had already given both - "Client disconnected -> Stopping the
     * connection runner", "Cannot send an I2CP message to the client -> Closing
     * connection" - so the pair read as two unrelated events and the second added nothing.
     * Naming the destination makes it the same connection the earlier row was about, and
     * naming the cause as a client disconnect or a router-side close tells the reader
     * whether their application hung up or the router did.
     *
     * @param dest the destination this runner holds, null when the client never sent one
     * @param byClient true when a client disconnect or a lost client socket caused the
     *                 shutdown, false when the router closed the runner itself
     * @return the row, never null
     * @since 0.9.72+
     */
    static String stopRow(Hash dest, boolean byClient) {
        return "I2CP connection closed -> " +
               (byClient ? "The client disconnected" : "The router closed the runner") +
               " * Destination: " + (dest != null ? "[" + dest.toShortBase32() + ']'
                                                  : "No destination sent yet");
    }

    /** <p>The client was disconnected. */
    void disconnected() {
        _disconnected = true;
        if (_log.shouldWarn())
            _log.warn("Client disconnected -> Stopping the connection runner");
        stopRunning();
    }

    /**
     * <p>Check if the runner is dead.
     *
     * @return true if the runner is dead
     */
    boolean getIsDead() { return _dead; }

    /**
     * <p>Not thread-safe. Blocking. Only used for external sockets.
     * ClientWriterRunner thread is the only caller.
     * Others must use doSend().
     *
     * @param msg the message to write
     */
    synchronized void writeMessage(I2CPMessage msg) {
        try {
            msg.writeMessage(_out);
            _out.flush();
        } catch (I2CPMessageException ime) {
            _log.error("Cannot send an I2CP message to the client -> Closing connection: " + DataHelper.messageOf(ime));
            stopRunning();
        } catch (EOFException eofe) {
            // only warn if client went away
            if (_log.shouldWarn())
                _log.warn("Cannot send an I2CP message to the client -> The client disappeared: " + DataHelper.messageOf(eofe));
            _disconnected = true;
            stopRunning();
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Cannot send an I2CP message to the client -> Closing connection: " + DataHelper.messageOf(ioe));
            _disconnected = true;
            stopRunning();
        } catch (Exception t) {
            _log.log(Log.CRIT, "Unhandled exception sending I2CP message to client", t);
            stopRunning();
        }
    }

    /**
     * <p>Actually send the I2CPMessage to the peer through the socket.
     *
     * @param msg the message to send
     * @throws I2CPMessageException if the message could not be sent
     */
    synchronized void doSend(I2CPMessage msg) throws I2CPMessageException {
        if (_out == null) throw new I2CPMessageException("Output stream is not initialized");
        if (msg == null) throw new I2CPMessageException("Null message?!");
        _writer.addMessage(msg);
    }

    /**
     * <p>Send a message, allowing the transport up to timeoutMs to accept it.
     * <p>For messages whose loss costs more than a short wait. The default is
     * {@link #doSend}: a socket-backed runner hands the message to a writer thread
     * that buffers it regardless, so there is nothing to wait for here. Subclasses
     * that write straight into a bounded queue override this.
     *
     * @param msg the message to send
     * @param timeoutMs how long to wait for the transport to accept the message
     * @throws I2CPMessageException if the message could not be sent
     * @since 0.9.71+
     */
    void doSendWait(I2CPMessage msg, long timeoutMs) throws I2CPMessageException {
        doSend(msg);
    }

    /**
     * <p>Get the next message id.
     *
     * @return the next id
     */
    public int getNextMessageId() {
        // Don't % so we don't get negative IDs
        return _messageId.incrementAndGet() & (MAX_MESSAGE_ID - 1);
    }

    /**
     * <p>True if the client has already been sent the ACCEPTED state for the given
     * message id, false otherwise.
     *
     * @param id the message id whose ACCEPTED notification state is queried
     * @return true if ACCEPTED has already been sent, false if it is still pending
     *         or the runner is dead
     */
    private boolean alreadyAccepted(MessageId id) {
        if (_dead) return false;
        return !_acceptedPending.contains(id);
    }

    /**
     * <p>If the message hasn't been state=ACCEPTED yet, we shouldn't send an update
     * since the client doesn't know the message id (and we don't know the nonce).
     * So, we just wait REQUEUE_DELAY ms before trying again.
     */
    private static final long REQUEUE_DELAY = 500;
    /** <p>Status update requeues before it is dropped. */
    private static final int MAX_REQUEUE = 60;  // retries

    /**
     * <p>The FloodfillNetworkDatabaseFacade for this runner, the client netDb.
     * <p>
     * If a session has not been created yet, it will return null.
     *
     * @return the client netdb or null if no session was created yet
     * @since 0.9.61
     */
    public FloodfillNetworkDatabaseFacade getFloodfillNetworkDatabaseFacade() {
        return _floodfillNetworkDatabaseFacade;
    }

    /** <p>Sends a message status update to the client. */
    private class MessageDeliveryStatusUpdate extends JobImpl {
        /** <p>The session the message belongs to. */
        private final SessionId _sessId;
        /** <p>The message being updated. */
        private final MessageId _messageId;
        /** <p>Nonce the client matches the update to. */
        private final long _messageNonce;
        /** <p>The status code to report. */
        private final int _status;
        /** <p>When the update was last queued. */
        private long _lastTried;
        /** <p>Times the update has been requeued. */
        private int _requeueCount;

        /**
         * <p>Do not use for status = STATUS_SEND_ACCEPTED; use ackSendMessage() for that.
         *
         * @param sid the session the message belongs to
         * @param id the router's ID for this message
         * @param messageNonce the client's ID for this message
         * @param status see I2CP MessageStatusMessage for success/failure codes
         */
        public MessageDeliveryStatusUpdate(SessionId sid, MessageId id, long messageNonce, int status) {
            super(ClientConnectionRunner.this._context);
            _sessId = sid;
            _messageId = id;
            _messageNonce = messageNonce;
            _status = status;
        }

        public String getName() { return "Update Message Delivery Status"; }

        /**
         * <p>
         * Note that this sends the Guaranteed status codes, even though we only support best effort.
         */
        public void runJob() {
            if (_dead) return;

            MessageStatusMessage msg = new MessageStatusMessage();
            msg.setMessageId(_messageId.getMessageId());
            msg.setSessionId(_sessId.getSessionId());
            // has to be >= 0, it is initialized to -1
            msg.setNonce(_messageNonce);
            msg.setSize(0);
            msg.setStatus(_status);

            if (!alreadyAccepted(_messageId)) {
                String statusString = MessageStatusMessage.getStatusString(msg.getStatus());
                long delay = retryLater();
                if (delay < 0) {
                    // bug requeueing forever? failsafe
                    _log.error("Abandoning a " + statusString +
                               " update -> Requeue limit reached"
                               + "\n* Message: " + _messageId + " * Attempts: " + _requeueCount
                               + " * Session: " + _sessId);
                } else {
                    _log.warnThrottled("client-status-requeued",
                                       "Client has not accepted " + _messageId + " -> Delayed the " +
                                       statusString + " update" +
                                       "\n* Delay: " + DataHelper.formatDuration(delay) +
                                       " * Session: " + _sessId);
                }
                return;
            }

            boolean alreadyProcessed = false;
            long beforeLock = _context.clock().now();
            long inLock = 0;
            synchronized (_alreadyProcessed) {
                inLock = _context.clock().now();
                if (_alreadyProcessed.contains(_messageId)) {
                    if (_log.shouldInfo())
                        _log.info("Skipping the status update -> Already delivered * Message: " + _messageId);
                    alreadyProcessed = true;
                } else {
                    _alreadyProcessed.add(_messageId);
                    while (_alreadyProcessed.size() > 10)
                        _alreadyProcessed.remove(0);
                }
            }
            long afterLock = _context.clock().now();

            if (afterLock - beforeLock > 50) {
                if (_log.shouldWarn())
                    _log.warn("Locking the message delivery status took " + (afterLock - beforeLock) +
                              "ms -> Synchronized block took " + (inLock - beforeLock) + "ms");
            }

            if (alreadyProcessed) return;

            if (_lastTried > 0) {
                if (_log.shouldInfo())
                    _log.info("Updating message status -> Message: " + _messageId
                              + " * Status: " + MessageStatusMessage.getStatusString(msg.getStatus())
                              + " * Session: " + _sessId
                              + "\n* Retrying after " +
                              DataHelper.formatDuration(_context.clock().now() - _lastTried));
            } else {
                if (_log.shouldDebug())
                    _log.debug("Updating message status -> Message: " + _messageId
                               + " * Status: " + MessageStatusMessage.getStatusString(msg.getStatus())
                               + " * Session: " + _sessId + " * Nonce version: 2");
            }

            try {
                doSend(msg);
            } catch (I2CPMessageException ime) {
                // The id was claimed above to dedupe concurrent updates for this message, so
                // release it here - otherwise the retry below finds it claimed and does nothing,
                // and a client whose queue was full for one pass never gets the update at all.
                synchronized (_alreadyProcessed) {_alreadyProcessed.remove(_messageId);}
                // A full client queue clears by itself, so the update goes back on the same
                // ladder instead of being lost with the attempt that failed.
                long delay = retryLater();
                if (delay < 0) {
                    _log.error("Abandoning the delivery status update -> " + DataHelper.messageOf(ime)
                               + "\n* Message: " + _messageId + " * Attempts: " + _requeueCount
                               + " * Session: " + _sessId);
                } else {
                    _log.warnThrottled("client-status-queue-full",
                                       Log.packRow("Sending the delivery status update failed -> " +
                                                   DataHelper.messageOf(ime),
                                                   "Message: " + _messageId,
                                                   "Retrying in: " + DataHelper.formatDuration(delay)));
                }
            }
        }

        /**
         * <p>Delay this update and put it back on the job queue, or give up on it.
         * <p>Both reasons for failing are temporary - the client has not been told the message
         * id yet, or its queue is full - so the update is worth another pass. The delay grows
         * with the attempt count so that a message which will never be accepted cannot spin
         * the job queue, and {@link #MAX_REQUEUE} bounds the attempts.
         *
         * @return the delay before the next attempt (ms), or -1 when the attempt limit is
         *         reached and the caller must report the update as abandoned
         */
        private long retryLater() {
            if (++_requeueCount > MAX_REQUEUE) {return -1;}
            long delay = REQUEUE_DELAY;
            if (_requeueCount < 10) {delay = REQUEUE_DELAY / 5;}
            else if (_requeueCount < 20) {delay = REQUEUE_DELAY / 2;}
            _lastTried = _context.clock().now();
            requeue(delay);
            return delay;
        }
    }
}
