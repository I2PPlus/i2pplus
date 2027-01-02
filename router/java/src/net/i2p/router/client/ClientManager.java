package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import net.i2p.CoreVersion;
import net.i2p.client.I2PSessionException;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.Payload;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.data.i2cp.SessionStatusMessage;
import net.i2p.data.i2cp.SetDateMessage;
import net.i2p.internal.I2CPMessageQueue;
import net.i2p.router.ClientManagerFacade;
import net.i2p.router.ClientMessage;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.stat.RateConstants;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

/**
 * <p>Coordinate connections and various tasks.
 *
 */
class ClientManager {
    /** <p>Logger for the client manager. */
    private final Log _log;
    /** <p>Registered client listener runners. */
    protected final List<ClientListenerRunner> _listeners;
    /** <p>The runners, by destination. */
    private final Map<Destination, ClientConnectionRunner>  _runners;
    /** <p>The runners, by destination hash. */
    private final Map<Hash, ClientConnectionRunner>  _runnersByHash;
    /** <p>Runners waiting for their session to start. */
    private final Set<ClientConnectionRunner> _pendingRunners;
    /** <p>Session ids taken by the runners. */
    private final Set<SessionId> _runnerSessionIds;
    /** <p>Destinations of the metadata sessions. */
    private final Set<Destination> _metaDests;
    /** <p>Destination hashes of the metadata sessions. */
    private final Set<Hash> _metaHashes;
    /** <p>Router context. */
    protected final RouterContext _ctx;
    /** <p>I2CP listen port. */
    protected final int _port;
    /** <p>True after {@link #start()} completes. */
    protected volatile boolean _isStarted;
    /** <p>True if start() was ever called. */
    protected volatile boolean _wasStarted;
    /** <p>Timer stamping the client sessions' clocks. */
    private final SimpleTimer2.TimedEvent _clientTimestamper;

    /**
     * <p>Disable external interface, allow internal clients only.
     * @since 0.8.3
     */
    private static final String PROP_DISABLE_EXTERNAL = "i2cp.disableInterface";
    /**
     * <p>SSL interface (only).
     * @since 0.8.3
     */
    private static final String PROP_ENABLE_SSL = "i2cp.SSL";
    /**
     * <p>Disable local-local loopback, force all traffic through tunnels.
     * @since 0.9.44
     */
    private static final String PROP_DISABLE_LOOPBACK = "i2cp.disableLoopback";
    /** <p>Time to wait for a requested lease set. */
    private static final long REQUEST_LEASESET_TIMEOUT = 60L*1000;
    /** <p>Largest session id assignable. */
    private static final int MAX_SESSION_ID = 65534; /** <p>2 bytes; 65535 is reserved for unknown. */
    private static final String PROP_MAX_SESSIONS = "i2cp.maxSessions";
    /** <p>Default session id pool size. */
    private static final int DEFAULT_MAX_SESSIONS = SystemVersion.isSlow() ? 4096 : 16384;
    /** <p>Sentinel session ID for unknown/unidentified sessions. */
    public static final SessionId UNKNOWN_SESSION_ID = new SessionId(MAX_SESSION_ID + 1);

    /**
     * <p>Does not start the listeners.
     * Caller must call start().
     *
     * @param context the router context
     * @param port the I2CP port
     */
    public ClientManager(RouterContext context, int port) {
        _ctx = context;
        _log = context.logManager().getLog(ClientManager.class);
        _listeners = new ArrayList<>(4);
        _runners = new ConcurrentHashMap<>(4);
        _runnersByHash = new ConcurrentHashMap<>(4);
        _pendingRunners = new HashSet<>(4);
        _runnerSessionIds = new HashSet<>(4);
        _metaDests = new ConcurrentHashSet<>(4);
        _metaHashes = new ConcurrentHashSet<>(4);
        _port = port;
        _clientTimestamper = new ClientTimestamper();
        // following are for RequestLeaseSetJob
        _ctx.statManager().createRequiredRateStat("client.requestLeaseSetSuccess", "Successful LeaseSet requests", "ClientMessages", new long[] { RateConstants.ONE_MINUTE });
        _ctx.statManager().createRequiredRateStat("client.requestLeaseSetTimeout", "Requests for new LeaseSet without reply", "ClientMessages", new long[] { RateConstants.ONE_MINUTE });
        _ctx.statManager().createRequiredRateStat("client.requestLeaseSetDropped", "Requests for new LeaseSet dropped by the client", "ClientMessages", new long[] { RateConstants.ONE_MINUTE });
        _ctx.statManager().createRequiredRateStat("client.internalQueueFull", "I2CP in-JVM queue overflow drops", "ClientMessages", new long[] { RateConstants.ONE_MINUTE });
        _ctx.statManager().createRequiredRateStat("i2cp.internalQueueSize", "I2CP internal queue capacity", "ClientMessages", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _ctx.statManager().createRequiredRateStat("i2cp.internalQueueBacklog", "Messages queued to an in-JVM client that it has not read yet", "ClientMessages", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
    }

    /**
     * <p>Start the listeners.
     * @since 0.9.8
     */
    public synchronized void start() {startListeners();}

    /**
     * <p>Call from synchronized method
     * Todo: Start a 3rd listener for IPV6?
     */
    protected void startListeners() {
        ClientListenerRunner listener;
        if (SystemVersion.isAndroid()) {
            try {
                Class<? extends ClientListenerRunner> clazz = Class.forName("net.i2p.router.client.DomainClientListenerRunner")
                                                                   .asSubclass(ClientListenerRunner.class);
                Constructor<? extends ClientListenerRunner> ctor =
                    clazz.getDeclaredConstructor(RouterContext.class, ClientManager.class);
                listener = ctor.newInstance(_ctx, this);
                Thread t = new I2PThread(listener, "DomClnListen", true);
                t.start();
                _listeners.add(listener);
            } catch (ClassNotFoundException e) {
                if (_log.shouldWarn())
                    _log.warn("Loading domain client listener failed -> No listener runs" +
                              Log.errorWords(e));
            } catch (ClassCastException e) {
                _log.error("Error creating DomainClientListenerRunner", e);
            } catch (NoSuchMethodException e) {
                _log.error("Error creating DomainClientListenerRunner", e);
            } catch (InstantiationException e) {
                _log.error("Error creating DomainClientListenerRunner", e);
            } catch (IllegalAccessException e) {
                _log.error("Error creating DomainClientListenerRunner", e);
            } catch (InvocationTargetException e) {
                _log.error("Error creating DomainClientListenerRunner", e);
            }
        }
        if (!_ctx.getBooleanProperty(PROP_DISABLE_EXTERNAL)) {
            // there's no option to start both an SSL and non-SSL listener
            if (_ctx.getBooleanProperty(PROP_ENABLE_SSL)) {
                listener = new SSLClientListenerRunner(_ctx, this, _port);
            } else {
                listener = new ClientListenerRunner(_ctx, this, _port);
            }
            Thread t = new I2PThread(listener, "ClntL" + _port, true);
            t.start();
            _listeners.add(listener);
            _clientTimestamper.schedule(ClientTimestamper.LOOP_TIME);
        }
        _isStarted = true;
        _wasStarted = true;
        if (_log.shouldInfo()) {_log.info("Started the ClientManager");}
    }

    /**
     * <p>Restart the client manager, disconnecting and reconnecting all clients.
     * <p>The two-second wait for the old listener to die is taken under this
     * object's monitor so a start, shutdown or another restart cannot interleave
     * with the disconnect-and-relisten sequence. That also holds up
     * {@link #isAlive()} for the duration, which is the trade: a health check
     * that saw a half-restarted manager would report a state that never exists.
     */
    public synchronized void restart() {
        shutdown("Router restart");

        // to let the old listener die
        try { Thread.sleep(2L*1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }

        startListeners();
    }

    /**
     * <p>Shutdown the client manager, disconnecting all clients.
     *
     * @param msg message to send to the clients
     */
    public synchronized void shutdown(String msg) {
        _isStarted = false;
        if (_log.shouldInfo())
            _log.info("Shutting down the ClientManager");
        for (ClientListenerRunner listener : _listeners) {listener.stopListening();}
        _listeners.clear();
        // CHM values() iterator is thread-safe, no external sync needed
        Set<ClientConnectionRunner> runners = new HashSet<>(_runners.values());
        synchronized (_pendingRunners) {
            for (ClientConnectionRunner runner : _pendingRunners) {runners.add(runner);}
        }
        for (ClientConnectionRunner runner : runners) {runner.disconnectClient(msg, Log.WARN);}
        _runnersByHash.clear();
        _clientTimestamper.cancel();
    }

    /**
     * <p>The InternalClientManager interface.
     * Connects to the router, receiving a message queue to talk to the router with.
     *
     * @return the message queue for communicating with the router
     * @throws I2PSessionException if the router isn't ready
     * @since 0.8.3
     */
    public I2CPMessageQueue internalConnect() throws I2PSessionException {
        if (!_isStarted) {
            if (_wasStarted) {throw new I2PSessionException("Router ClientManager is shut down");}
            // don't throw the early birds out
            // ClientManager starts shortly after the console, should be less than a second
            // Wait up to 60 secs before giving up
            int i = 0;
            do {
                try {Thread.sleep(200);}
                catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new I2PSessionException("Router ClientManager interrupted", ie);
                }
            } while (!_isStarted && i++ < 300);
            if (!_isStarted) {
                throw new I2PSessionException("Router ClientManager failed to start");
            }
        }
        LinkedBlockingQueue<I2CPMessage> in = new LinkedBlockingQueue<>(net.i2p.router.Tuner.getInternalQueueSize());
        LinkedBlockingQueue<I2CPMessage> out = new LinkedBlockingQueue<>(net.i2p.router.Tuner.getInternalQueueSize());
        _ctx.statManager().addRateData("i2cp.internalQueueSize", net.i2p.router.Tuner.getInternalQueueSize(), in.size());
        I2CPMessageQueueImpl myQueue = new I2CPMessageQueueImpl(in, out);
        I2CPMessageQueueImpl hisQueue = new I2CPMessageQueueImpl(out, in);
        // Each end gets its own wrapper over the shared pair, with the queues swapped, so a
        // close at one end and a reader at the other are invisible to each other until this
        // joins them.
        myQueue.link(hisQueue);
        ClientConnectionRunner runner = new QueuedClientConnectionRunner(_ctx, this, myQueue);
        registerConnection(runner);
        return hisQueue;
    }

    /**
     * <p>Test whether the ClientManager is running.
     * <p>
     * As of 0.9.45, this returns true iff the ClientManager is running.
     * Prior to that, it also required all external I2CP listeners
     * that were registered to be running.
     * Since most of our connections are in-JVM, we now return true even
     * if we have I2CP port conflicts.
     *
     * @return true if the ClientManager is running
     */
    public synchronized boolean isAlive() {return _isStarted;}

    /**
     * <p>Register a new client connection.
     *
     * @param runner the client connection to start and hold as pending until it
     *               claims a destination
     */
    public void registerConnection(ClientConnectionRunner runner) {
        try {
            runner.startRunning();
            synchronized (_pendingRunners) {_pendingRunners.add(runner);}
        } catch (IOException ioe) {
            _log.error("Error starting up the ClientConnection Runner", ioe);
            runner.stopRunning();
        }
    }

    /**
     * <p>Remove all sessions for this runner.
     *
     * @param runner the client connection whose session IDs and destination
     *               mappings are dropped
     */
    public void unregisterConnection(ClientConnectionRunner runner) {
        synchronized (_pendingRunners) {_pendingRunners.remove(runner);}

        List<SessionId> ids = runner.getSessionIds();
        List<Destination> dests = runner.getDestinations();
        if (_log.shouldWarn() && ids != null && !ids.isEmpty()) {
            _log.warn("Dropping Client connection with IDs: " + ids);
        }
        synchronized (_runners) {
            if (ids != null) {
                for (SessionId id : ids) {_runnerSessionIds.remove(id);}
            }
            for (Destination dest : dests) {
                // Value-aware: destinationEstablished() may have replaced this
                // runner's registration for a dest since it was looked up;
                // removing by key alone would drop the replacement.
                _runners.remove(dest, runner);
                _runnersByHash.remove(dest.calculateHash(), runner);
            }
        }
    }

    /**
     * <p>Remove only the following session. Does not remove the runner if it has more.
     *
     * @param id the session ID
     * @param dest the destination whose registration this session holds
     * @since 0.9.21
     */
    public void unregisterSession(SessionId id, Destination dest) {
        if (_log.shouldInfo()) {_log.info("Unregistering Client session: " + id);}
        synchronized (_runners) {
            _runnerSessionIds.remove(id);
            _runners.remove(dest);
            _runnersByHash.remove(dest.calculateHash());
        }
    }

    /**
     * <p>Remove the hash for the encrypted LS.
     * Call before unregisterConnection, or when the hash changes.
     *
     * @param runner the connection the hash belongs to; not consulted by the body
     * @param hash the hash to remove
     * @since 0.9.39
     */
    public void unregisterEncryptedDestination(ClientConnectionRunner runner, Hash hash) {
        if (_log.shouldWarn()) {_log.warn("Unregistering ENCRYPTED LeaseSet [" + hash.toShortBase32() + "]");}
        synchronized (_runners) {_runnersByHash.remove(hash);}
    }

    /**
     * <p>Add to the clients list. Check for a dup destination.
     * Side effect: Sets the session ID of the runner.
     * Caller must call runner.disconnectClient() on failure.
     * <p>
     * A destination held by a connection that is still live is only taken over
     * by a session the destination authorized later than the one in possession,
     * see {@link #mayTakeOver}; otherwise the claim is refused and the owner
     * keeps the destination.
     *
     * @param runner the connection claiming the destination
     * @param dest the destination being claimed; must not already be registered
     * @return SessionStatusMessage return code: STATUS_CREATED (1) on success,
     *         STATUS_DUP_DEST (5) if a live connection holds the destination and
     *         this claim is not a newer session, STATUS_REFUSED (4) if the
     *         session limit is reached
     */
    public int destinationEstablished(ClientConnectionRunner runner, Destination dest) {
        if (_log.shouldDebug()) {
            _log.debug("DestinationEstablished called for: [" + dest.calculateHash().toShortBase32() + "]");
        }

        synchronized (_pendingRunners) {_pendingRunners.remove(runner);}
        int rv = SessionStatusMessage.STATUS_CREATED;
        ClientConnectionRunner stale = null;
        synchronized (_runners) {
            Hash destHash = dest.calculateHash();
            SessionId id = locked_getNextSessionId();
            if (id != null) {
                ClientConnectionRunner old = _runnersByHash.get(destHash);
                if (old != null && old != runner) {
                    SessionConfig freshCfg = runner.getConfig(destHash);
                    SessionConfig liveCfg = old.getConfig(destHash);
                    if (mayTakeOver(freshCfg != null ? freshCfg.getCreationDate() : null,
                                    liveCfg != null ? liveCfg.getCreationDate() : null,
                                    old.isDead())) {
                        // A previous connection still owns this destination (e.g.
                        // the client reconnected after its session died). Replace
                        // it below, and stop the stale runner once out of the
                        // lock; its teardown re-enters unregisterConnection() with
                        // value-aware removals, so it can't drop the new entry.
                        stale = old;
                        for (Destination od : old.getDestinations()) {
                            _runners.remove(od, old);
                            _runnersByHash.remove(od.calculateHash(), old);
                        }
                    } else {
                        // The owner is still connected and this frame is not
                        // newer than the one it holds - a replay of the owner's
                        // own CreateSession, or a second key holder that would
                        // not wait. Refuse it and leave the owner alone.
                        rv = SessionStatusMessage.STATUS_DUP_DEST;
                    }
                }
                if (rv == SessionStatusMessage.STATUS_CREATED) {
                    runner.setSessionId(destHash, id);
                    _runners.put(dest, runner);
                    _runnersByHash.put(destHash, runner);
                }
            } else {rv = SessionStatusMessage.STATUS_REFUSED;}
        }
        if (stale != null) {
            if (_log.shouldInfo()) {
                _log.info("Replacing connection for destination [" + dest.calculateHash().toShortBase32() + ']');
            }
            // The replaced session's lease-set keys go with it, so the successor
            // does not keep decrypting inbound garlic with keys the old session
            // registered. The successor registers its own when it sends its
            // LeaseSet, which cannot arrive before this point.
            for (Destination od : stale.getDestinations()) {
                _ctx.keyManager().unregisterKeys(od);
            }
            stale.disconnectClient("Replaced by a new connection for the same destination", Log.WARN);
        } else if (rv == SessionStatusMessage.STATUS_DUP_DEST && _log.shouldWarn()) {
            _log.warn("Duplicate destination refused -> Already connected [" + dest.calculateHash().toShortBase32() + ']');
        }
        if (rv == SessionStatusMessage.STATUS_REFUSED) {
            _log.error("Max sessions exceeded for: [" + dest.calculateHash().toShortBase32() + "]");
        }
        return rv;
    }

    /**
     * <p>May a second CreateSession for a destination take it over from the
     * connection that already holds it?
     * <p>
     * A connection that is closed, or that no longer has a session for the
     * destination, gives way unconditionally - that is what lets a client
     * reconnect immediately after its own session dies. A live one gives way
     * only to a frame the destination authorized later than the frame it is
     * holding: the CreateSession date is inside the signature and is not
     * covered by any nonce or sequence number, so a byte-for-byte replay of the
     * owner's own frame carries that frame's date and cannot take over, while a
     * fresh session from any holder of the keys can.
     *
     * @param freshDate when the asking session was authorized, null if unknown
     * @param liveDate when the session now in possession was authorized, null if
     *                 it no longer holds a session for this destination
     * @param liveDead whether the connection now in possession is already closed
     * @return true if the connection in possession gives way
     * @since 0.9.72+
     */
    static boolean mayTakeOver(Date freshDate, Date liveDate, boolean liveDead) {
        if (liveDead || liveDate == null) {return true;}
        return freshDate != null && freshDate.after(liveDate);
    }

    /**
     * <p>Call after {@link #destinationEstablished},
     * when an encrypted leaseset is created, so we know it's local.
     * Add to the clients list. Check for a dup hash.
     * Caller must call runner.disconnectClient() on failure.
     *
     * @param runner the connection to associate with the hash
     * @param hash the location of the encrypted LS, will change every day
     * @return success, false on dup
     * @since 0.9.39
     */
    public boolean registerEncryptedDestination(ClientConnectionRunner runner, Hash hash) {
        if (_log.shouldDebug()) {_log.debug("New ENCRYPTED LeaseSet: [" + hash.toShortBase32() + "]");}

        boolean rv;
        synchronized (_runners) {
            rv = !_runnersByHash.containsKey(hash);
            if (rv) {_runnersByHash.put(hash, runner);}
        }

        if (!rv) {
            _log.error("Encrypted destination collision for LeaseSet [" + hash.toShortBase32() + "]");
        }
        return rv;
    }

    /**
     * <p>Declare that we're going to publish a meta LS for this destination.
     * Must be called before publishing the leaseset.
     *
     * @param dest the destination the meta LeaseSet will be published under;
     *             must not already be registered
     * @throws I2PSessionException on duplicate dest
     * @since 0.9.41
     */
    public void registerMetaDest(Destination dest) throws I2PSessionException {
        synchronized (_runners) {
            if (_runners.containsKey(dest) || _metaDests.contains(dest)) {
                String msg = "Client attempted to register duplicate destination " + dest.toBase32();
                _log.error(msg);
                throw new I2PSessionException(msg);
            }
            _metaDests.add(dest);
            _metaHashes.add(dest.calculateHash());
        }
    }

    /**
     * <p>Declare that we're no longer going to publish a meta LS for this destination.
     *
     * @param dest the destination to stop publishing a meta LeaseSet for
     * @since 0.9.41
     */
    public void unregisterMetaDest(Destination dest) {
        synchronized (_runners) {
            _metaDests.remove(dest);
            _metaHashes.remove(dest.calculateHash());
        }
    }

    /**
     * <p>Generate a new random, unused sessionId. Caller must synch on _runners.
     *
     * @return null on failure
     * @since 0.9.12
     */
    private SessionId locked_getNextSessionId() {
        if (_ctx.commSystem().isDummy()) {return null;}
        int max = Math.max(1, Math.min(2048, _ctx.getProperty(PROP_MAX_SESSIONS, DEFAULT_MAX_SESSIONS)));
        if (_runnerSessionIds.size() >= max) {
            _log.logAlways(Log.WARN, "Session refused, maximum sessions (" + max + ") exceeded -> Increase via: " + PROP_MAX_SESSIONS);
            return null;
        }
        for (int i = 0; i < 100; i++) {
            SessionId id = new SessionId(_ctx.random().nextInt(MAX_SESSION_ID + 1));
            if (_runnerSessionIds.add(id)) {return id;}
        }
        _log.logAlways(Log.WARN, "Session refused -> No ID slot found");
        return null;
    }

    /**
     * <p>Distribute message to a local or remote destination.
     *
     * @param sender non-null
     * @param fromDest the sending client's own destination, which must be
     *                 registered for the remote path
     * @param toDest the destination being sent to; a local one is delivered inline
     * @param payload the message payload
     * @param msgId the router's ID for this message
     * @param messageNonce the client's ID for this message
     * @param expiration the expiry deadline carried into the queued message,
     *                   only used on the remote path
     * @param flags not used for local delivery
     */
    void distributeMessage(ClientConnectionRunner sender, Destination fromDest, Destination toDest, Payload payload,
                           MessageId msgId, long messageNonce, long expiration, int flags) {
        ClientConnectionRunner runner;
        if (_ctx.getBooleanProperty(PROP_DISABLE_LOOPBACK)) {runner = null;}
        else {runner = getRunner(toDest);} // check if there is a runner for it
        if (runner != null) {
            if (_log.shouldDebug()) {
                _log.debug("Message " + msgId + " is targeting a local destination" +
                           " -> Distributing locally");
            }
            if (runner != sender) {
            // run this inline so we don't clog up the job queue
            Job j = new DistributeLocal(_ctx, toDest, runner, sender, fromDest, payload, msgId, messageNonce);
            j.runJob();
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Loopback attempt -> Client: [" +
                              fromDest.getHash().toShortBase32() + "]");
                }
                int rc = MessageStatusMessage.STATUS_SEND_FAILURE_LOOPBACK;
                sender.updateMessageDeliveryStatus(fromDest, msgId, messageNonce, rc);
            }
        } else if (!_metaDests.isEmpty() && _metaDests.contains(toDest)) {
            // meta dests don't have runners but are local, and you can't send to them
            int rc = MessageStatusMessage.STATUS_SEND_FAILURE_BAD_LEASESET;
            sender.updateMessageDeliveryStatus(fromDest, msgId, messageNonce, rc);
        } else {
            // remote.  w00t
            if (_log.shouldDebug()) {
                _log.debug("Message " + msgId + " is targeting a remote destination" +
                       " -> Added to the client message pool");
            }
            runner = getRunner(fromDest);
            if (runner == null) {return;} // sender went away
            SessionConfig config = runner.getConfig(fromDest.calculateHash());
            if (config == null) {return;}
            ClientMessage msg = new ClientMessage(toDest, payload, config,
                                                  fromDest, msgId,
                                                  messageNonce, expiration, flags);
            _ctx.clientMessagePool().add(msg, true);
        }
    }

    /** <p>Job delivering a message to a local destination. */
    private static class DistributeLocal extends JobImpl {
        /** <p>The destination the message goes to. */
        private final Destination _toDest;
        /** <p>The runner delivering the message. */
        private final ClientConnectionRunner _to;
        /** <p>The runner the message came from, null from the network. */
        private final ClientConnectionRunner _from;
        /** <p>The destination the message came from. */
        private final Destination _fromDest;
        /** <p>The message payload. */
        private final Payload _payload;
        /** <p>The message id. */
        private final MessageId _msgId;
        /** <p>The message nonce for replay checks. */
        private final long _messageNonce;

        /**
         * <p>Distribute a message from one client connection directly to another.
         *
         * @param ctx the router context
         * @param toDest the destination being sent to
         * @param to the client connection the message goes to
         * @param from the client connection the message came from
         * @param fromDest the destination the message came from
         * @param payload the message payload
         * @param id the router's ID for this message
         * @param messageNonce the client's ID for this message
         */
        public DistributeLocal(RouterContext ctx, Destination toDest, ClientConnectionRunner to, ClientConnectionRunner from,
                               Destination fromDest, Payload payload, MessageId id, long messageNonce) {
            super(ctx);
            _toDest = toDest;
            _to = to;
            _from = from;
            _fromDest = fromDest;
            _payload = payload;
            _msgId = id;
            _messageNonce = messageNonce;
        }

        public String getName() {return "Distribute Local Message";}

        public void runJob() {
            boolean ok = _to.receiveMessage(_toDest, _fromDest, _payload);
            if (_from != null) {
                int rc = ok ? MessageStatusMessage.STATUS_SEND_SUCCESS_LOCAL : MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL;
                _from.updateMessageDeliveryStatus(_fromDest, _msgId, _messageNonce, rc);
            }
        }
    }

    /**
     * <p>Request that a particular client authorize the Leases contained in the
     * LeaseSet, after which the onCreateJob is queued up.  If that doesn't occur
     * within the timeout specified, queue up the onFailedJob.  This call does not
     * block.
     * <p>
     * UNUSED, the call below without jobs is always used.
     *
     * @param dest Destination from which the LeaseSet's authorization should be requested
     * @param set LeaseSet with requested leases - this object must be updated to contain the
     *            signed version (as well as any changed/added/removed Leases).
     *            The LeaseSet contains Leases only; it is unsigned and does not have the destination set.
     *
     * @param timeout ms to wait before failing
     * @param onCreateJob Job to run after the LeaseSet is authorized
     * @param onFailedJob Job to run after the timeout passes without receiving authorization
     */
    public void requestLeaseSet(Destination dest, LeaseSet set, long timeout, Job onCreateJob, Job onFailedJob) {
        ClientConnectionRunner runner = getRunner(dest);
        if (runner == null) {
            if (_log.shouldWarn()) {
                _log.warn("Cannot request a LeaseSet for [" + dest.calculateHash().toShortBase32() +
                          "] -> No client runner, queued the failure job");
            }
            _ctx.jobQueue().addJob(onFailedJob);
        } else {runner.requestLeaseSet(dest.calculateHash(), set, timeout, onCreateJob, onFailedJob);}
    }

    /**
     * <p>Request that a particular client authorize the Leases contained in the
     * LeaseSet.
     *
     * @param dest Destination from which the LeaseSet's authorization should be requested
     * @param ls  LeaseSet with requested leases - this object must be updated to contain the
     *            signed version (as well as any changed/added/removed Leases).
     *            The LeaseSet contains Leases only; it is unsigned and does not have the destination set.
     */
    public void requestLeaseSet(Hash dest, LeaseSet ls) {
        ClientConnectionRunner runner = getRunner(dest);
        // no need to fire off any jobs...
        if (runner != null)  {runner.requestLeaseSet(dest, ls, REQUEST_LEASESET_TIMEOUT, null, null);}
        else {
            if (_log.shouldWarn()) {
                _log.warn("Cannot request a LeaseSet for [" +
                          (dest != null ? dest.toShortBase32() : "null") +
                          "] -> No client runner");
            }
        }
    }

    /**
     * <p>Unsynchronized.
     * DOES contain meta destinations.
     *
     * @param dest the destination to check
     * @return true if local
     */
    public boolean isLocal(Destination dest) {
        return _runners.containsKey(dest) || _metaDests.contains(dest);
    }

    /**
     * <p>Unsynchronized.
     * DOES contain meta destinations.
     *
     * @param destHash the destination hash to check
     * @return true if local
     */
    public boolean isLocal(Hash destHash) {
        if (destHash == null) {return false;}
        return _runnersByHash.containsKey(destHash) || _metaHashes.contains(destHash);
    }

    /**
     * <p>Determine if we should publish a leaseSet for this hash.
     *
     * @param destHash the destination hash
     * @return true if we don't know about this destination at all
     */
    public boolean shouldPublishLeaseSet(Hash destHash) {
        if (destHash == null) {return true;}
        ClientConnectionRunner runner = getRunner(destHash);
        if (runner == null) {
            if (_log.shouldDebug()) {
                _log.debug("Should Publish LeaseSet: No runner for [" +
                           destHash.toShortBase32() + "]");
            }
            return true;
        }
        SessionConfig config = runner.getConfig(destHash);
        if (config == null) {
            if (_log.shouldDebug()) {
                _log.debug("Should Publish LeaseSet: No config for [" +
                           destHash.toShortBase32() + "]");
            }
            return true;
        }
        String prop = config.getOptions().getProperty(ClientManagerFacade.PROP_CLIENT_ONLY);
        if (_log.shouldDebug()) {
            _log.debug("Should Publish LeaseSet: [" + destHash.toShortBase32() +
                       "] dontPublishLeaseSet: " + prop);
        }
        return !Boolean.parseBoolean(prop);
    }

    /**
     * <p>Unsynchronized.
     * Does NOT contain meta destinations.
     *
     * @return non-null set of local destinations
     */
    public Set<Destination> listClients() {
        Set<Destination> rv = new HashSet<>();
        rv.addAll(_runners.keySet());
        return rv;
    }

    /**
     * <p>Looks up a client's runner without holding the lock.
     *
     * @param dest the destination key, as opposed to the hash overload
     * @return the runner, or null
     */
    ClientConnectionRunner getRunner(Destination dest) {return _runners.get(dest);}

    /**
     * <p>Return the client's current config, or null if not connected.
     *
     * @param dest the destination whose session config is wanted
     * @return the SessionConfig, or null
     */
    public SessionConfig getClientSessionConfig(Destination dest) {
        ClientConnectionRunner runner = getRunner(dest);
        if (runner != null) {return runner.getConfig(dest.calculateHash());}
        else {return null;}
    }

    /**
     * <p>Return the client's SessionKeyManager
     * Use this instead of the {@link net.i2p.router.RouterContext#sessionKeyManager}
     * to prevent correlation attacks across destinations.
     *
     * @param dest the destination hash
     * @return the SessionKeyManager, or null
     */
    public SessionKeyManager getClientSessionKeyManager(Hash dest) {
        ClientConnectionRunner runner = getRunner(dest);
        if (runner != null) {return runner.getSessionKeyManager();}
        else {return null;}
    }

    /**
     * <p>Looks up a client's runner by hash without holding the lock.
     *
     * @param destHash the destination hash to look up, null returns null
     * @return the runner registered under that hash, or null
     */
    private ClientConnectionRunner getRunner(Hash destHash) {
        if (destHash == null) {return null;}
        return _runnersByHash.get(destHash);
    }

    /**
     * <p>Update the message delivery status for a client.
     *
     * @param fromDest the source destination
     * @param id the router's ID for this message
     * @param messageNonce the client's ID for this message, greater than zero
     * @param status see I2CP MessageStatusMessage for success/failure codes
     */
    public void messageDeliveryStatusUpdate(Destination fromDest, MessageId id, long messageNonce, int status) {
        ClientConnectionRunner runner = getRunner(fromDest);
        if (runner != null) {
            if (_log.shouldDebug()) {
                _log.debug("Delivering status " + status + " to [" + fromDest.toBase32().substring(0,8) +
                           "] for message " + id);
            }
            runner.updateMessageDeliveryStatus(fromDest, id, messageNonce, status);
        } else {
            if (_log.shouldWarn()) {
                _log.warn("Cannot deliver status " + status + " to [" + fromDest.toBase32().substring(0,8) +
                          "] for message " + id);
            }
        }
    }

    /**
     * <p>Get the set of all runner destinations.
     *
     * @return unmodifiable, not a copy
     */
    Set<Destination> getRunnerDestinations() {return Collections.unmodifiableSet(_runners.keySet());}

    /**
     * <p>Reports abuse on one destination, or on every local destination.
     *
     * @param dest null for all local destinations
     * @param reason the abuse reason
     * @param severity the abuse severity
     */
    public void reportAbuse(Destination dest, String reason, int severity) {
        if (dest != null) {
            ClientConnectionRunner runner = getRunner(dest);
            if (runner != null) {runner.reportAbuse(dest, reason, severity);}
        } else {
            for (Destination d : _runners.keySet()) {reportAbuse(d, reason, severity);}
        }
    }

    /**
     * <p>Receive and process an incoming client message inline.
     *
     * @param msg the message to process
     */
    public void messageReceived(ClientMessage msg) {
        (new HandleJob(msg)).runJob(); // This is fast and non-blocking, run in-line
    }

    /**
     * <p>The FloodfillNetworkDatabaseFacade associated with a particular client destination.
     * This is inside the runner, so it won't be there if the runner isn't ready.
     *
     * @param destHash destination hash associated with the client who's subDb we're looking for, may be null
     * @return will be null if desthash is null or client does not exist or its netDb is not initialized
     * @since 0.9.61
     */
    public FloodfillNetworkDatabaseFacade getClientFloodfillNetworkDatabaseFacade(Hash destHash) {
        if (destHash != null) {
            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("Looking up client floodfill NetDb -> Destination: [" + destHash.toShortBase32() + "]");
            }
            ClientConnectionRunner runner = getRunner(destHash);
            if (runner == null) {
                if (_log.shouldDebug()) {
                    _log.debug(noRunnerLine(destHash));
                }
                return null;
            }
            if (_log.shouldLog(Log.DEBUG)) {
                _log.debug("ClientManager received a runner for [" + destHash.toShortBase32() + "]");
            }
            return runner.getFloodfillNetworkDatabaseFacade();
        }
        return null;
    }

    /**
     * <p>The line for a destination whose client runner is gone, so its own netDb
     * segment cannot be used and the lookup falls back to the main netDb.
     * <p>
     * "ClientManager received a NULL runner for [xxxxx]" was written at info,
     * 2,647 records in an 18-minute ring, for a routine consequence of a client
     * tunnel going away: the caller handles the null, and the line named neither
     * the condition nor what the router did next.
     *
     * @param destHash the destination whose runner is missing
     * @return the line to log
     * @since 0.9.72+
     */
    static String noRunnerLine(Hash destHash) {
        return "No client runner for that destination -> Using the main netDb for it" +
               " * Destination: [" + destHash.toShortBase32() + "]";
    }

    /**
     * <p>All the primary hashes for all the clients as a set.
     *
     * @return non-null
     * @since 0.9.61
     */
    public Set<Hash> getPrimaryHashes() {
        Set<Hash> rv = new HashSet<>();
        for (ClientConnectionRunner runner : _runners.values()) {rv.add(runner.getDestHash());}
        return rv;
    }

    /** <p>Job handling one message from a client session. */
    private class HandleJob extends JobImpl {
        /** <p>The message to handle. */
        private final ClientMessage _msg;

        /**
         * <p>Builds the job for one client message.
         *
         * @param msg the message to handle
         */
        public HandleJob(ClientMessage msg) {
            super(_ctx);
            _msg = msg;
        }

        public String getName() {return "Handle Inbound Client Messages";}

        public void runJob() {
            ClientConnectionRunner runner;
            Destination dest = _msg.getDestination();
            if (dest != null) {runner = getRunner(dest);}
            else {runner = getRunner(_msg.getDestinationHash());}

            if (runner != null) {
                if (dest != null) {runner.receiveMessage(dest, null, _msg.getPayload());}
                else {runner.receiveMessage(_msg.getDestinationHash(), null, _msg.getPayload());}
            } else if (_log.shouldInfo()) {
                // no client connection... we should pool these somewhere...
                _log.info("Message received but no current connection to [" + (dest != null ? dest.calculateHash().toShortBase32() : "null") + " / " +
                          _msg.getDestinationHash().toShortBase32() + "] -> Dropped");
            }
        }
    }

    /**
     * <p>Tell external clients the time periodically.
     *
     * @since 0.9.20
     */
    private class ClientTimestamper extends SimpleTimer2.TimedEvent {

        /** <p>Interval of the client housekeeping loop. */
        public static final long LOOP_TIME = 5L*60*1000;

        /** <p>Must call schedule() later. */
        public ClientTimestamper() {super(_ctx.simpleTimer2());}

        public void timeReached() {
            if (!_isStarted) {return;}
            if (_runners.isEmpty()) {schedule(LOOP_TIME); return;}

            // dedup subsessions
            Set<ClientConnectionRunner> runners = new HashSet<>(_runners.values());
            for (ClientConnectionRunner runner : runners) {
                if (runner instanceof QueuedClientConnectionRunner) {continue;}
                if (runner.isDead()) {continue;}
                SessionConfig cfg = runner.getPrimaryConfig();
                if (cfg == null) {continue;} // simple session or no session yet
                // don't confuse client while waiting for CreateLeaseSet msg
                if (runner.getLeaseSet(cfg.getDestination().calculateHash()) == null) {continue;}
                try {
                    // only send version if the client can handle it (0.8.7 or greater)
                    runner.doSend(new SetDateMessage(runner.getClientVersion() != null ?
                                                     CoreVersion.PUBLISHED_VERSION : null));
                } catch (I2CPMessageException ime) { /* ignored */ }
            }

            if (_isStarted) {schedule(LOOP_TIME);}
        }
    }

}
