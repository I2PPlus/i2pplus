package net.i2p.router.transport.udp;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.DataHelper;
import net.i2p.router.Banlist;
import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;
import net.i2p.router.util.CoDelBlockingQueue;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Pull inbound packets from the inbound receiver's queue, figure out what
 * peer session they belong to (if any), authenticate and decrypt them
 * with the appropriate keys, and push them to the appropriate handler.
 * Data and ACK packets go to the peer state that owns them, the various
 * establishment packets go to the EstablishmentManager, and, once implemented,
 * relay packets will go to the relay manager.  At the moment, this is
 * an actual pool of packet handler threads, each pulling off the inbound
 * receiver's queue and pushing them as necessary.
 * <p>
 * Supports dynamic thread count adjustment via {@link #adjustThreads}.
 * @since 0.9.14 (dynamic resizing since 0.9.70+)
 */
class PacketHandler {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the packet handler. */
    private final Log _log;
    /** <p>The transport the packets belong to. */
    private final UDPTransport _transport;
    /** <p>Handler of the peer setup packets. */
    private final EstablishmentManager _establisher;
    /** <p>Handler of the peer test packets. */
    private final PeerTestManager _testManager;
    /** <p>True while the handler threads keep reading. */
    private volatile boolean _keepReading;
    /** <p>The running handler threads. */
    private final CopyOnWriteArrayList<Handler> _handlers;
    /** <p>Handler threads currently reading. */
    private final AtomicInteger _activeHandlers = new AtomicInteger();
    /** <p>Packets being processed right now. */
    private final AtomicInteger _processingCount = new AtomicInteger();
    /** <p>Packets waiting to be processed. */
    private final BlockingQueue<UDPPacket> _inboundQueue;
    /** <p>Network id the packets must match. */
    private final int _networkID;

    /** <p>Queue entry type that stops a handler. */
    private static final int TYPE_POISON = -99999;
    /** <p>Smallest packet queue allowed. */
    private static final int MIN_QUEUE_SIZE = SystemVersion.isSlow() ? 16 : 64;
    /** <p>Largest packet queue allowed. */
    private static final int MAX_QUEUE_SIZE = SystemVersion.isSlow() ? 64 : 512;
    /** <p>Most handler threads allowed. */
    private static volatile int _maxHandlers = Math.max(SystemVersion.getCores() / 2, 4);
    /** <p>Numbers for the handler threads, harvested back when a handler stops. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();
    /**
     * <p>Stem of every handler thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, and it
     * scales this pool from that figure, so the stem here and the Tuner's stage
     * table are one fact, not two that can drift.
     *
     * @since 0.9.72+
     */
    public static final String THREAD_NAME_PREFIX = "UDPPktH";

    /**
     * <p>Counter for an inbound packet that did not decrypt as a session request.
     * The write site and the registration below share this name, because
     * {@link StatManager#addRateData} drops a write to a name it cannot find.
     *
     * @since 0.9.72+
     */
    static final String STAT_NOT_SESSION_REQUEST = "udp.notSessionRequest";

    /**
     * <p>Create a new packet handler.
     *
     * @param ctx the router context
     * @param transport the UDP transport
     * @param establisher the establishment manager
     * @param testManager the peer test manager
     * @param introManager the introduction manager
     */
    PacketHandler(RouterContext ctx, UDPTransport transport, EstablishmentManager establisher,
                  PeerTestManager testManager, IntroductionManager introManager) {
        _context = ctx;
        _log = ctx.logManager().getLog(PacketHandler.class);
        _transport = transport;
        _establisher = establisher;
        _testManager = testManager;
        _networkID = ctx.router().getNetworkID();

        long maxMemory = SystemVersion.getMaxMemory();
        int qsize = (int) Math.max(MIN_QUEUE_SIZE, Math.min(MAX_QUEUE_SIZE, maxMemory / (2*1024*1024L)));
        _inboundQueue = new CoDelBlockingQueue<>(ctx, "UDP-Receiver", qsize);
        _handlers = new CopyOnWriteArrayList<>();

        registerStats(_context.statManager());
        // Removed: udp.blockedPacketBytes (no emission). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here was measured.
    }

    /**
     * <p>Register the counters the packet handlers write to. Both are required
     * rate stats, so they reach the stats page at zero instead of disappearing.
     * <p>
     * {@code udp.notSessionRequest} is the aggregate behind the record for a
     * packet from a host we have no session with that decrypted with the intro
     * key but did not read as a session request. That record ran once per
     * packet - 1,135 of them in the 87 seconds the last four ring files cover,
     * from over a hundred different hosts, almost all of them not SSU2 at all -
     * so the record went to debug and this counter carries the rate.
     *
     * @param stats the context's stat manager, not null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRateStat("udp.destroyedInvalidSkew", "Session destroyed (bad skew)", "Transport [UDP]", UDPTransport.RATES);
        stats.createRateStat(STAT_NOT_SESSION_REQUEST,
                             "Inbound UDP packet that did not decrypt as an SSU2 session request",
                             "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Returns the current max packet handler threads.
     *
     * @return the max handlers
     * @since 0.9.70+
     */
    public static int getMaxHandlers() { return _maxHandlers; }

    /**
     * <p>The target max packet handler threads.
     * Takes effect immediately via {@link #adjustThreads}.
     *
     * @param handlers the new max handlers
     * @since 0.9.70+
     */
    public static void setMaxHandlers(int handlers) {
        _maxHandlers = Math.max(2, Math.min(16, handlers));
    }

    /**
     * <p>Returns the current number of active handler threads.
     *
     * @return the active handler count
     * @since 0.9.70+
     */
    public int getActiveHandlers() { return _activeHandlers.get(); }

    /**
     * <p>Returns the number of handlers actively processing packets (not parked on take()).
     *
     * @return the processing count
     * @since 0.9.70+
     */
    public int getProcessingCount() { return _processingCount.get(); }

    /**
     * <p>Packet handler pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return the utilization ratio
     * @since 0.9.70+
     */
    public double getUtilization() {
        int max = getMaxHandlers();
        return max > 0 ? (double) _processingCount.get() / max : Double.NaN;
    }

    /** <p>Start the packet handler. */
    public synchronized void startup() {
        _keepReading = true;
        adjustThreads();
    }

    /** <p>Shut down the packet handler. */
    public synchronized void shutdown() {
        _keepReading = false;
        stopQueue();
    }

    /**
     * <p>Dynamically adjust handler thread count to match the target.
     * Handlers are added or removed one at a time. Excess handlers
     * receive a poison packet and exit cleanly.
     * @since 0.9.70+
     */
    void adjustThreads() {
        if (!_keepReading) return;
        int target = _maxHandlers;
        long maxMemory = SystemVersion.getMaxMemory();
        if (maxMemory < 128*1024*1024L) target = 1;
        int current = _activeHandlers.get();
        while (current < target) {
            if (_activeHandlers.compareAndSet(current, current + 1)) {
                Handler h = new Handler();
                _handlers.add(h);
                _threadNames.i2pThread(h, THREAD_NAME_PREFIX).start();
                current = _activeHandlers.get();
            } else {
                current = _activeHandlers.get();
            }
        }
        while (current > target) {
            if (_activeHandlers.compareAndSet(current, current - 1)) {
                UDPPacket poison = UDPPacket.acquire(_context, false);
                poison.setMessageType(TYPE_POISON);
                _inboundQueue.offer(poison);
                current = _activeHandlers.get();
            } else {
                current = _activeHandlers.get();
            }
        }
    }

    /**
     * <p>The handler status string.
     *
     * @return a summary listing how many handlers are currently active, followed
     *         by one "handler i" entry per handler in the pool
     */
    String getHandlerStatus() {
        StringBuilder rv = new StringBuilder();
        rv.append("Handlers: ").append(_activeHandlers.get());
        for (int i = 0; i < _handlers.size(); i++) {
            rv.append(" handler ").append(i);
        }
        return rv.toString();
    }

    /**
     * <p>Queue a received packet for processing.
     *
     * @param packet the received packet to hand to the inbound thread
     * @throws InterruptedException if interrupted while waiting
     */
    public void queueReceived(UDPPacket packet) throws InterruptedException {
        _inboundQueue.put(packet);
    }

    /**
     * <p>Blocking for a while.
     */
    private void stopQueue() {
        _inboundQueue.clear();
        for (int i = 0; i < _activeHandlers.get(); i++) {
            UDPPacket poison = UDPPacket.acquire(_context, false);
            poison.setMessageType(TYPE_POISON);
            _inboundQueue.offer(poison);
        }
        for (int i = 1; i <= 5 && !_inboundQueue.isEmpty(); i++) {
            try {Thread.sleep(i * 50L);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        _inboundQueue.clear();
        _handlers.clear();
        _activeHandlers.set(0);
    }

    /**
     * <p>Blocking call to retrieve the next inbound packet, or null if we have
     * shut down.
     *
     * @return the next packet, or null if shut down
     */
    public UDPPacket receiveNext() {
        UDPPacket rv = null;
        while (_keepReading && rv == null) {
            try {rv = _inboundQueue.take();}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (rv != null && rv.getMessageType() == TYPE_POISON) {
                rv.release();
                return null;
            }
        }
        return rv;
    }

    /** <p>Thread processing the queued packets. */
    private class Handler implements Runnable {

        /**
         * <p>The packet-reading task run by each UDP receive handler thread.
         */
        private Handler() {}

        @Override
        public void run() {
            try {
                while (_keepReading) {
                    Tuner.adjustHandlerPriority();
                    UDPPacket packet = receiveNext();
                    if (packet == null) {break;}

                    _processingCount.incrementAndGet();
                    try {
                        packet.received();
                        // No row here. The receiver already logged this datagram with
                        // its address and size, and nothing between that row and here
                        // records a timestamp, so a second row could only repeat the
                        // first. A wedged handler shows as receiver rows with nothing
                        // downstream, and _processingCount is the counter for that.
                        try {handlePacket(packet);}
                        catch (RuntimeException e) {
                            if (_log.shouldError()) {
                                _log.error("Internal error handling a UDP packet from " + packet, e);
                            }
                        }
                        // back to the cache with thee!
                        packet.release();
                    } finally {
                        _processingCount.decrementAndGet();
                    }
                }
            } finally {
                _handlers.remove(this);
            }
        }

        /**
         * <p>Initial handling, called for every packet.
         * Find the state and call the correct receivePacket() variant.
         * <p>
         * Classify the packet by source IP/port, into 4 groups:
         * <ol>
         * <li>Established session
         * <li>Pending inbound establishment
         * <li>Pending outbound establishment
         * <li>No established or pending session found.
         * </ol>
         *
         * @param packet the received packet to classify and dispatch
         */
        private void handlePacket(UDPPacket packet) {
            RemoteHostId rem = packet.getRemoteHost();
            PeerState state = _transport.getPeerState(rem);
            if (state == null) {
                InboundEstablishState est = _establisher.getInboundState(rem);
                if (est != null) {
                    // Group 2: Inbound Establishment
                    if (_log.shouldDebug()) {
                        _log.debug("Packet received IS for an Inbound establishment");
                    }
                    receiveSSU2Packet(rem, packet, (InboundEstablishState2) est);
                } else {
                    OutboundEstablishState oest = _establisher.getOutboundState(rem);
                    if (oest != null) {
                        // Group 3: Outbound Establishment
                        if (_log.shouldDebug()) {
                            _log.debug("Packet received IS for an Outbound establishment");
                        }
                        receiveSSU2Packet(packet, (OutboundEstablishState2) oest);
                    } else {
                        // Group 4: New conn or needs fallback
                        if (_log.shouldDebug()) {
                            _log.debug("Packet received is not for an Inbound or Outbound establishment");
                        }
                        // ok, not already known establishment, try as a new one
                        // Last chance for success, using our intro key
                        receiveSSU2Packet(rem, packet, (InboundEstablishState2) null);
                    }
                }
            } else {
                ((PeerState2) state).receivePacket(rem, packet);
            }
        }
    }

    /**
     * <p>Decrypt the header and hand off to the state for processing.
     * Packet is trial-decrypted, so fallback
     * processing is possible if this returns false.
     * <p>
     * Possible messages here are Session Request, Token Request, Session Confirmed, or Peer Test.
     * Data messages out-of-order from Session Confirmed, or following a
     * Session Confirmed that was lost, or in-order but before the Session Confirmed was processed,
     * will handed to the state to be queued for deferred handling.
     * <p>
     * Min packet data size: 56 (token request) if state is null; 40 (data) if state is non-null.
     *
     * @param from the remote host the packet came from
     * @param packet the received packet
     * @param state must be version 2, but will be null for session request unless retransmitted
     * @return true if the header was validated as an SSU2 packet
     * @since 0.9.54
     */
    private boolean receiveSSU2Packet(RemoteHostId from, UDPPacket packet, InboundEstablishState2 state) {
        byte[] k1 = _transport.getSSU2StaticIntroKey();
        byte[] k2;
        SSU2Header.Header header;
        int type = -1;

        if (state == null) {
            k2 = k1;
            header = SSU2Header.trialDecryptHandshakeHeader(packet, k1, k2);
            if (header == null ||
                header.getType() != SSU2Util.SESSION_REQUEST_FLAG_BYTE ||
                !SSU2Util.isSupportedVersion(header.getVersion()) ||
                header.getNetID() != _networkID) {

                if (header != null) {
                    // One counter for exactly the event the record below used to
                    // report, so the rate stays on the stats page once the
                    // per-packet record goes to debug.
                    _context.statManager().addRateData(STAT_NOT_SESSION_REQUEST, 1);
                    if (_log.shouldDebug()) {
                        _log.debug(notSessionRequestLine(from, packet.getPacket().getLength(), header.getType(),
                                                         header.getVersion(), header.getNetID(), _networkID));
                    }
                }

                header = SSU2Header.trialDecryptLongHeader(packet, k1, k2);
                if (header == null ||
                    !SSU2Util.isSupportedVersion(header.getVersion()) ||
                    header.getNetID() != _networkID) {
                    if (header != null) {
                        long id = header.getDestConnID();
                        PeerState2 ps2 = _transport.getPeerState(id);
                        if (ps2 != null) {
                            if (_log.shouldInfo()) {
                                _log.info("Migrated " + packet.getPacket().getLength() + " byte packet from " + from + ps2);
                            }
                            ps2.receivePacket(from, packet);
                            return true;
                        }
                        PeerStateDestroyed dead = _transport.getRecentlyClosed(id);
                        if (dead != null) {
                            if (_log.shouldDebug()) {
                                _log.debug("Handling " + packet.getPacket().getLength() + " byte packet from " + from +
                                           " for recently closed ID " + id);
                            }
                            dead.receivePacket(from, packet);
                            return true;
                        }
                    }
                    countBadPacket(from);
                    return false;
                }
                type = header.getType();

                if (type == SSU2Util.SESSION_CONFIRMED_FLAG_BYTE) {
                    countBadPacket(from);
                    return false;
                }
            } else {
                type = SSU2Util.SESSION_REQUEST_FLAG_BYTE;
            }
        } else {
            k2 = state.getRcvHeaderEncryptKey2();
            if (k2 == null) {
                k2 = k1;
                header = SSU2Header.trialDecryptHandshakeHeader(packet, k1, k2);
                if (header == null ||
                    header.getType() != SSU2Util.SESSION_REQUEST_FLAG_BYTE ||
                    !SSU2Util.isSupportedVersion(header.getVersion()) ||
                    header.getNetID() != _networkID) {

                    header = SSU2Header.trialDecryptLongHeader(packet, k1, k2);
                    if (header == null ||
                        header.getType() != SSU2Util.TOKEN_REQUEST_FLAG_BYTE ||
                        !SSU2Util.isSupportedVersion(header.getVersion()) ||
                        header.getNetID() != _networkID) {
                        if (_log.shouldDebug()) {
                            _log.debug("Undecryptable Session or Token Request -> Tried every key" +
                                       "\n* Size: " + packet.getPacket().getLength() + " bytes" +
                                       "\n* Peer: " + state +
                                       "\n* Packet header: " + (header != null ? header : "nothing decoded"));
                        }
                        return false;
                    }
                }
                if (header.getSrcConnID() != state.getSendConnID()) {
                    if (_log.shouldDebug()) {
                        _log.debug("Packet's source connection ID is not the one we send to -> Not for this session" +
                                   "\n* Size: " + packet.getPacket().getLength() + " bytes" +
                                   "\n* Peer: " + state +
                                   "\n* Packet header: " + header);
                    }
                    return false;
                }
                if (header.getDestConnID() != state.getRcvConnID()) {
                    if (_log.shouldDebug()) {
                        _log.debug("Packet's destination connection ID is not ours -> Not for this session" +
                                   "\n* Size: " + packet.getPacket().getLength() + " bytes" +
                                   "\n* Peer: " + state +
                                   "\n* Packet header: " + header);
                    }
                    return false;
                }
                type = header.getType();
            } else {
                header = SSU2Header.trialDecryptShortHeader(packet, k1, k2);
                if (header == null) {
                    if (_log.shouldWarn()) {
                        _log.warn("Received SessionConfirmed packet was too short (" +
                                  + packet.getPacket().getLength() + " bytes) on " + state);
                    }
                    return false;
                }
                if (header.getDestConnID() != state.getRcvConnID()) {
                    if (_log.shouldDebug()) {
                        _log.debug("Packet's destination connection ID is not ours -> Not for this session" +
                                   "\n* Peer: " + state +
                                   "\n* Packet header: " + header);
                    }
                    return false;
                }
                if (header.getPacketNumber() != 0 ||
                    header.getType() != SSU2Util.SESSION_CONFIRMED_FLAG_BYTE) {
                    if (_log.shouldInfo()) {
                        _log.info("Packet is not a Session Confirmed -> Queued as a possible data packet" +
                                  "\n* Size: " + packet.getPacket().getLength() + " bytes" +
                                  "\n* Peer: " + state);
                    }
                    state.queuePossibleDataPacket(packet);
                    return true;
                }
                type = SSU2Util.SESSION_CONFIRMED_FLAG_BYTE;
            }
        }

        if (type != -1) {
            SSU2Header.acceptTrialDecrypt(packet, header);
            switch (type) {
              case SSU2Util.SESSION_REQUEST_FLAG_BYTE:
                if (_log.shouldDebug()) {_log.debug("Received a SessionRequest on " + state);}
                _establisher.receiveSessionOrTokenRequest(from, state, packet);
                break;

              case SSU2Util.TOKEN_REQUEST_FLAG_BYTE:
                if (_log.shouldDebug()) {_log.debug("Received a TokenRequest on " + state);}
                _establisher.receiveSessionOrTokenRequest(from, state, packet);
                break;

              case SSU2Util.SESSION_CONFIRMED_FLAG_BYTE:
                if (_log.shouldDebug()) {_log.debug("Received a SessionConfirmed on " + state);}
                _establisher.receiveSessionConfirmed(state, packet);
                break;

              case SSU2Util.PEER_TEST_FLAG_BYTE:
                if (_log.shouldDebug()) {_log.debug("Received a PeerTest from " + from);}
                _testManager.receiveTest(from, packet);
                break;

              case SSU2Util.HOLE_PUNCH_FLAG_BYTE:
                if (_log.shouldDebug()) {_log.debug("Received a HolePunch from " + from);}
                _establisher.receiveHolePunch(from, packet);
                break;

              default:
                // Preauth: the introduction key is published and the long header
                // carries no MAC, so this type byte is the sender's to choose.
                // Counted toward the bad-packet ban, and throttled - a source that
                // picks a new type per packet would otherwise get one row each time
                countBadPacket(from);
                _log.warnThrottled("ssu-unknown-type",
                                   "Unknown SSU2 message type -> Dropping the packet" +
                                   "\n* From: " + from +
                                   "\n* Packet header: " + header);
                break;
            }
            return true;
        }

        return false;
    }

    /**
     * <p>Decrypt the header and hand off to the state for processing.
     * Packet is trial-decrypted, so fallback
     * processing is possible if this returns false.
     * But that's probably not necessary.
     * <p>
     * Possible messages here are Session Created or Retry
     * <p>
     * Min packet data size: 56 (retry).
     *
     * @param packet the received packet
     * @param state must be version 2, non-null
     * @return true if the header was validated as an SSU2 packet
     * @since 0.9.54
     */
    private boolean receiveSSU2Packet(UDPPacket packet, OutboundEstablishState2 state) {
        // decrypt header
        byte[] k1 = state.getRcvHeaderEncryptKey1();
        byte[] k2 = state.getRcvHeaderEncryptKey2();
        SSU2Header.Header header;
        if (k2 != null) {
            header = SSU2Header.trialDecryptHandshakeHeader(packet, k1, k2);
            if (header != null) {
                // dest conn ID decrypts the same for both Session Created
                // and Retry, so we can bail out now if it doesn't match
                if (header.getDestConnID() != state.getRcvConnID()) {
                    if (_log.shouldDebug()) {
                        _log.debug("Packet's destination connection ID is not ours -> Not our Session Created" +
                                   "\n* Peer: " + state +
                                   "\n* Packet header: " + header);
                    }
                    return false;
                }
            }
        } else {header = null;} // we have only sent a Token Request
        int type;
        if (header == null ||
            header.getType() != SSU2Util.SESSION_CREATED_FLAG_BYTE ||
            !SSU2Util.isSupportedVersion(header.getVersion()) ||
            header.getNetID() != _networkID) {
            if (_log.shouldInfo()) {
                _log.info("Packet did not decrypt as a Session Created -> Trying the Retry key" +
                          "\n* Packet header: " + (header != null ? header : "nothing decoded"));
            }
            k2 = state.getRcvRetryHeaderEncryptKey2();
            header = SSU2Header.trialDecryptLongHeader(packet, k1, k2);
            if (header == null || header.getType() != SSU2Util.RETRY_FLAG_BYTE ||
                !SSU2Util.isSupportedVersion(header.getVersion()) || header.getNetID() != _networkID) {
                if (_log.shouldInfo()) {
                    _log.info("Packet did not decrypt as a Session Created or a Retry -> Giving up on the packet" +
                              "\n* Peer: " + state +
                              "\n* Packet header: " + (header != null ? header : "nothing decoded"));
                }
                return false;
            }
            type = SSU2Util.RETRY_FLAG_BYTE;
        } else {type = SSU2Util.SESSION_CREATED_FLAG_BYTE;}
        if (header.getDestConnID() != state.getRcvConnID()) {
            if (_log.shouldDebug()) {
                _log.debug("Packet's destination connection ID is not ours -> Not for this session" +
                           "\n* Packet header: " + header);
            }
            return false;
        }
        if (header.getSrcConnID() != state.getSendConnID()) {
            if (_log.shouldDebug()) {
                _log.debug("Packet's source connection ID is not the one we send to -> Not for this session" +
                           "\n* Packet header: " + header);
            }
            return false;
        }

        // all good
        SSU2Header.acceptTrialDecrypt(packet, header);
        if (type == SSU2Util.SESSION_CREATED_FLAG_BYTE) {
            if (_log.shouldDebug()) {_log.debug("Received a SessionCreated on " + state);}
            _establisher.receiveSessionCreated(state, packet);
        } else {
            if (_log.shouldDebug()) {_log.debug("Received a Retry on " + state);}
            _establisher.receiveRetry(state, packet);
        }
        return true;
    }

    /**
     * <p>The line for an inbound packet from a host we have no session with, whose
     * header decrypted with the intro key but did not read as a session request.
     * The caller tries the long-header keys next, so the record says what
     * happens to the packet rather than only that something failed.
     * <p>
     * The header fields come from a trial decryption, which is not
     * authenticated: for a packet that is not SSU2 at all they are whatever the
     * keystream produced, so the type is named in words only when it maps to a
     * type this router defines, and the raw value is kept beside it for
     * grepping. The old line printed the bare type and version ints with no
     * words at all, and put the address in square brackets, the form the console
     * log viewer reserves for hashes.
     *
     * @param from the host the packet came from, null if it has no address
     * @param length the packet length in bytes
     * @param type the header type byte read from the trial decryption, 0 to 255
     * @param version the SSU version byte read from the trial decryption
     * @param netID the network id read from the trial decryption
     * @param ourNetID our network id, the value the packet must match
     * @return the line to log, on three lines, never null
     * @since 0.9.72+
     */
    static String notSessionRequestLine(RemoteHostId from, int length, int type, int version, int netID,
                                        int ourNetID) {
        return "Packet did not decrypt as a session request -> Trying a token request, peer test, or hole punch key" +
               "\n* From: " + (from != null ? from.toString() : "no address") + " * Size: " + length + " bytes" +
               "\n* Type: " + SSU2Util.headerTypeLabel(type) +
               " * Version: " + version +
               (netID != ourNetID ? " * Network ID: " + netID : "");
    }

    /**
     * <p>Count a malformed/unrecognized SSU2 packet from a source that has no
     * established or pending session (e.g. a BAD-Destination-ConnectionID
     * flood). Feeds the optional {@link Banlist#badPacket(String, String)}
     * offender tracker, which auto-blocklists an IP once it exceeds
     * {@code router.banlist.maxOffenses} within the offense window.
     * <p>
     * Only direct (IP+port) senders are tracked; a hash-only peer with no
     * reachable address cannot be blocklisted by IP, so it is skipped.
     * The policy is self-limiting (startup grace + maxOffenses threshold), so
     * sporadic malformed packets from a legitimate peer are harmless.
     *
     * @param from the source of the bad packet, never null
     * @since 0.9.71
     */
    private void countBadPacket(RemoteHostId from) {
        if (from == null || from.getIP() == null) {return;}
        // badPacket() takes a String, so its three cheap early-outs (feature
        // disabled, inside the startup grace period, null IP) come too late to
        // avoid building the address. This is on the unauthenticated inbound
        // path, so replicate the gates here first. isBadPacketBanEnabled() and
        // getStartupGrace() are the same fields badPacket() tests.
        Banlist banlist = _context.banlist();
        if (!banlist.isBadPacketBanEnabled()) {return;}
        if (_context.router().getUptime() < banlist.getStartupGrace()) {return;}
        banlist.badPacket(Addresses.toString(from.getIP()), null);
    }

}
