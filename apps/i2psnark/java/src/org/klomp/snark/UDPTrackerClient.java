package org.klomp.snark;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.client.I2PSessionMuxedListener;
import net.i2p.client.SendMessageOptions;
import net.i2p.client.datagram.Datagram2;
import net.i2p.client.datagram.Datagram3;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import org.klomp.snark.dht.DatagramSender;

/**
 * <p>One of these for all trackers and info hashes. Ref: BEP 15, proposal 160.
 *
 * <p>The main difference from BEP 15 is that the announce response contains a 32-byte hash instead
 * of a 4-byte IP and a 2-byte port.
 *
 * <p>We send both repliable and raw datagrams, but we only receive raw datagrams, as
 * follows:
 *
 * <table class="doc-table">
 * <caption>Datagrams exchanged with the tracker</caption>
 * <thead>
 * <tr><th scope="col">Message</th><th scope="col">Direction</th><th scope="col">Transport</th></tr>
 * </thead>
 * <tbody>
 * <tr><td>Connection request</td><td>we send</td><td>repliable Datagram2</td></tr>
 * <tr><td>Connection response</td><td>we receive</td><td>raw</td></tr>
 * <tr><td>Announce</td><td>we send</td><td>repliable Datagram3</td></tr>
 * <tr><td>Announce response</td><td>we receive</td><td>raw</td></tr>
 * <tr><td>Error</td><td>we receive</td><td>raw</td></tr>
 * </tbody>
 * </table>
 *
 * @since 0.9.53, unused until protocol finalized in 0.9.67
 */
class UDPTrackerClient implements I2PSessionMuxedListener {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for UDP tracker traffic. */
    private final Log _log;

    /** <p>Hook to inject and receive datagrams. */
    private final I2PSession _session;

    /** <p>The webapp's configuration helper. */
    private final I2PSnarkUtil _util;
    /** <p>Hash of this client's destination. */
    private final Hash _myHash;

    /** <p>Unsigned datagrams. */
    private final int _rPort;

    /** <p>Dest and port to tracker data. */
    private final ConcurrentHashMap<HostPort, Tracker> _trackers;

    /** <p>Our TID to tracker. */
    private final Map<Integer, ReplyWaiter> _sentQueries;

    /** <p>True while the client thread is running. */
    private boolean _isRunning;

    /** <p>Initial connection id sent in the connect request. */
    private static final long INIT_CONN_ID = 0x41727101980L;

    /**
     * <p>No event (periodic announce).
     */
    public static final int EVENT_NONE = 0;
    /**
     * <p>Torrent download completed.
     */
    public static final int EVENT_COMPLETED = 1;
    /**
     * <p>Torrent download started.
     */
    public static final int EVENT_STARTED = 2;
    /**
     * <p>Torrent stopped.
     */
    public static final int EVENT_STOPPED = 3;
    /**
     * <p>Partial seed (BEP 21), HTTP only; not defined in the UDP protocol.
     *
     * @since 0.9.71+
     */
    public static final int EVENT_PAUSED = 5;

    /** <p>Action value for a connection request. */
    private static final int ACTION_CONNECT = 0;
    /** <p>Action value for an announce request. */
    private static final int ACTION_ANNOUNCE = 1;
    /** <p>Action value for a scrape request. */
    private static final int ACTION_SCRAPE = 2;
    /** <p>Action value marking an error reply. */
    private static final int ACTION_ERROR = 3;

    /**
     * <p>The words for a BEP 15 action number, so a log line never prints a bare code.
     * The word is the greppable term - {@code "Sent announce"} finds every announce
     * - so the number is not repeated beside it.
     *
     * @param action one of the {@code ACTION_*} values above
     * @return the name to show, e.g. {@code "announce"}
     */
    static String actionName(int action) {
        String name;
        switch (action) {
            case ACTION_CONNECT: name = "connect"; break;
            case ACTION_ANNOUNCE: name = "announce"; break;
            case ACTION_SCRAPE: name = "scrape"; break;
            case ACTION_ERROR: name = "error"; break;
            default: name = "unknown"; break;
        }
        return name;
    }

    /**
     * <p>A tracker as a log value: its local name when the name table knows it, the
     * bracketed eight-character form when the host is a raw base32 address. The fetch
     * path already names trackers this way, so the same tracker reads the same in
     * every snark log line.
     *
     * @param host the tracker's host as its URL carries it, not null
     * @return the name to log
     * @since 0.9.72+
     */
    private static String trackerName(String host) {
        return SnarkLogFormatter.host(host);
    }

    /**
     * <p>The words for a BEP 15 announce event number, so a log line never prints a
     * bare code. As for {@link #actionName(int)}, the word is what a reader greps.
     *
     * @param event one of the {@code EVENT_*} values above
     * @return the name to show, e.g. {@code "started"}, or {@code none} for an
     *         announce that carries no event
     */
    static String eventName(int event) {
        String name;
        switch (event) {
            case EVENT_COMPLETED: name = "completed"; break;
            case EVENT_STARTED: name = "started"; break;
            case EVENT_STOPPED: name = "stopped"; break;
            case EVENT_PAUSED: name = "paused"; break;
            default: name = "none"; break;
        }
        return name;
    }

    /**
     * <p>One outstanding BEP 15 request, named for a log line: the action in words,
     * the transaction id, the tracker it went to, and how the wait stands.
     * <p>Split out of {@code ReplyWaiter.toString()} and null-tolerant, because that
     * renderer runs inside {@code SimpleTimer2}'s scheduling row - a row written
     * before the waiter's own fields exist whenever the waiter schedules itself from
     * its superclass constructor. Dereferencing them there threw an NPE out of the
     * constructor, after the datagram was already on the wire and before the waiter
     * was filed in the reply map, so the reply could never be matched.
     *
     * @param action one of the {@code ACTION_*} values
     * @param tid the transaction id of the request
     * @param trackerHost the tracker's host as its URL carries it, or null when no
     *                    tracker is assigned to this request yet
     * @param state how the wait stands, or null before one is assigned
     * @return the description, never null
     * @since 0.9.72+
     */
    static String describeRequest(int action, int tid, String trackerHost, WaitState state) {
        return actionName(action) + " * Transaction: " + tid
               + " * Tracker: " + (trackerHost != null ? trackerHost : "not assigned")
               + " * State: " + state;
    }

    /** <p>How long a connection ID stays valid, in milliseconds (BEP 15 connection lifetime). */
    private static final long CONN_EXPIRATION = 3 * (long) 60 * 1000;

    /** <p>Query timeout before any backoff, in milliseconds. */
    private static final long DEFAULT_TIMEOUT = (long) 90 * 1000;

    /**
     * <p>Time that must be left of the caller's budget for another attempt to be worth
     * starting, in ms. Below this a resent datagram would not have time to be answered.
     */
    private static final long RETRANSMIT_FLOOR_MS = 1000;

    /**
     * <p>How many attempts the caller's overall wait is divided between, so the reply timer
     * fires with time left to resend.
     */
    private static final int ATTEMPTS_PER_BUDGET = 2;

    /** <p>Announce interval used until a tracker reports one, in seconds. */
    private static final int DEFAULT_INTERVAL = 60 * 60;

    /** <p>Shortest announce interval accepted from a tracker, in seconds. */
    private static final int MIN_INTERVAL = 15 * 60;

    /** <p>Longest announce interval accepted from a tracker, in seconds. */
    private static final int MAX_INTERVAL = 8 * 60 * 60;

    /**
     * <p>Create a client bound to one torrent's session, listening on the port just below
     * {@link TrackerClient#PORT} so it never collides with the HTTP tracker client.
     *
     * @param ctx the application context supplying the log and timer services
     * @param session the torrent's session, used to send datagrams and to derive our own hash
     * @param util the utility instance supplying the enabled-tracker configuration
     */
    public UDPTrackerClient(I2PAppContext ctx, I2PSession session, I2PSnarkUtil util) {
        _context = ctx;
        _session = session;
        _util = util;
        _log = ctx.logManager().getLog(UDPTrackerClient.class);
        _rPort = TrackerClient.PORT - 1;
        _myHash = session.getMyDestination().calculateHash();
        _trackers = new ConcurrentHashMap<>(8);
        _sentQueries = new ConcurrentHashMap<>(32);
    }

    /** <p>Can't be restarted after stopping? */
    public synchronized void start() {
        if (_isRunning) {
            return;
        }
        _session.addMuxedSessionListener(this, I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        _isRunning = true;
    }

    /** <p>Stop everything. */
    public synchronized void stop() {
        if (!_isRunning) {
            return;
        }
        _isRunning = false;
        _session.removeListener(I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        _trackers.clear();
        for (ReplyWaiter w : _sentQueries.values()) {
            w.cancel();
        }
        _sentQueries.clear();
    }

    /**
     * <p>Announce and get peers for a torrent. Blocking! Caller should run in a thread.
     *
     * @param ih the Info Hash (torrent)
     * @param peerID the peer ID this client announces itself under
     * @param max maximum number of peers to return
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param toHost the tracker hostname
     * @param toPort the tracker port
     * @param downloaded bytes downloaded so far for this torrent
     * @param left bytes still to download for this torrent
     * @param uploaded bytes uploaded so far for this torrent
     * @param event one of the EVENT_* codes describing why this announce is being made
     * @param fast if true, don't wait for dest, no retx, ...
     * @return null on fail or if fast is true
     */
    public TrackerResponse announce(
            byte[] ih,
            byte[] peerID,
            int max,
            long maxWait,
            String toHost,
            int toPort,
            long downloaded,
            long left,
            long uploaded,
            int event,
            boolean fast) {
        long now = _context.clock().now();
        long end = now + maxWait;
        if (toPort <= 0) {
            throw new IllegalArgumentException();
        }
        Tracker tr = getTracker(toHost, toPort);
        if (tr.getDest(fast) == null) {
            if (_log.shouldInfo()) {
                _log.info("Announce to " + trackerName(tr.host)
                          + " aborted -> Destination not resolved");
            }
            return null;
        }
        long toWait = end - now;
        if (!fast) {
            toWait = toWait * 3 / 4;
        }
        if (toWait < 1000) {
            if (_log.shouldInfo()) {
                _log.info("Announce to " + trackerName(tr.host)
                          + " aborted -> Out of time resolving the destination");
            }
            return null;
        }
        Long cid = getConnection(tr, now + toWait);
        if (cid == null) {
            if (_log.shouldInfo()) {
                _log.info("Announce to " + trackerName(tr.host)
                          + " aborted -> Connect handshake gave no connection id");
            }
            return null;
        }
        if (fast) {
            toWait = 0;
        } else {
            now = _context.clock().now();
            toWait = end - now;
            if (toWait < 1000) {
                if (_log.shouldInfo()) {
                    _log.info("Announce to " + trackerName(tr.host)
                              + " aborted -> Out of time after the connect handshake");
                }
                return null;
            }
        }
        ReplyWaiter w =
                sendAnnounce(
                        tr,
                        cid.longValue(),
                        ih,
                        peerID,
                        downloaded,
                        left,
                        uploaded,
                        event,
                        max,
                        toWait);
        if (fast) {
            return null;
        }
        if (w == null) {
            if (_log.shouldInfo()) {
                _log.info("Announce to " + trackerName(tr.host)
                          + " failed -> Could not send the datagram");
            }
            return null;
        }
        boolean success = waitAndRetransmit(w, end);
        _sentQueries.remove(w.getID());
        if (success) {
            return w.getReplyObject();
        }
        if (_log.shouldInfo()) {
            _log.info("Announce to " + trackerName(tr.host)
                      + " failed -> No reply after the retransmit");
        }
        return null;
    }


    /**
     * <p>Scrape for swarm composition for a torrent. Blocking! Caller should run in a thread.
     *
     * <p>BEP 15 scrape request, single info hash.
     *
     * @param ih the Info Hash (torrent)
     * @param maxWait the maximum time to wait (ms) must be &gt; 0
     * @param toHost the tracker hostname
     * @param toPort the tracker port
     * @return the response, or null on fail or timeout
     * @since 0.9.71+
     */
    public TrackerResponse scrape(byte[] ih, long maxWait, String toHost, int toPort) {
        long now = _context.clock().now();
        long end = now + maxWait;
        if (toPort <= 0) {
            throw new IllegalArgumentException();
        }
        Tracker tr = getTracker(toHost, toPort);
        if (tr.getDest(false) == null) {
            if (_log.shouldInfo()) {
                _log.info("Scrape to " + trackerName(tr.host)
                          + " aborted -> Destination not resolved");
            }
            return null;
        }
        long toWait = end - now;
        toWait = toWait * 3 / 4;
        if (toWait < 1000) {
            if (_log.shouldInfo()) {
                _log.info("Scrape to " + trackerName(tr.host)
                          + " aborted -> Out of time resolving the destination");
            }
            return null;
        }
        Long cid = getConnection(tr, now + toWait);
        if (cid == null) {
            if (_log.shouldInfo()) {
                _log.info("Scrape to " + trackerName(tr.host)
                          + " aborted -> Connect handshake gave no connection id");
            }
            return null;
        }
        now = _context.clock().now();
        toWait = end - now;
        if (toWait < 1000) {
            if (_log.shouldInfo()) {
                _log.info("Scrape to " + trackerName(tr.host)
                          + " aborted -> Out of time after the connect handshake");
            }
            return null;
        }
        ReplyWaiter w = sendScrape(tr, cid.longValue(), ih, toWait);
        if (w == null) {
            if (_log.shouldInfo()) {
                _log.info("Scrape to " + trackerName(tr.host)
                          + " failed -> Could not send the datagram");
            }
            return null;
        }
        boolean success = waitAndRetransmit(w, end);
        _sentQueries.remove(w.getID());
        if (success) {
            return w.getReplyObject();
        }
        if (_log.shouldInfo()) {
            _log.info("Scrape to " + trackerName(tr.host)
                      + " failed -> No reply after the retransmit");
        }
        return null;
    }

    /**
     * <p>Ask a tracker whether it answers BEP 15 at all, by running the connect
     * handshake and nothing else. The connect carries a protocol id, an action
     * and a transaction id, and no info hash, so the question names no torrent
     * and asks for nothing but a connection id. Blocking, and the destination
     * lookup may take seconds, so call from a thread.
     *
     * @param host the tracker hostname
     * @param port the tracker udp port
     * @param maxWait the maximum time to wait (ms), greater than 2000
     * @return true if the tracker answered the connect
     * @throws IllegalArgumentException if the port is not usable, or the time
     *                                  is too short to resolve and connect
     *                                  within
     * @since 0.9.72+
     */
    boolean probe(String host, int port, long maxWait) {
        if (port <= 0 || maxWait <= 2000) {
            throw new IllegalArgumentException();
        }
        long now = _context.clock().now();
        long end = now + maxWait;
        Tracker tr = getTracker(host, port);
        if (tr.getDest(false) == null) {
            if (_log.shouldInfo()) {
                _log.info("Probe of " + trackerName(tr.host)
                          + " aborted -> Destination not resolved");
            }
            return false;
        }
        long toWait = (end - _context.clock().now()) * 3 / 4;
        if (toWait < 1000) {
            if (_log.shouldInfo()) {
                _log.info("Probe of " + trackerName(tr.host)
                          + " aborted -> Out of time resolving the destination");
            }
            return false;
        }
        // A cached connection id counts as an answer, we spoke BEP 15 there recently
        return getConnection(tr, _context.clock().now() + toWait) != null;
    }

    /**
     * <p>Establish a connection to the tracker.
     *
     * @param tr the tracker to connect to
     * @param untilTime the deadline time in milliseconds
     * @return the connection ID, or null on fail
     */
    private Long getConnection(Tracker tr, long untilTime) {
        boolean shouldConnect = false;
        synchronized (tr) {
            boolean wasInProgress = false;
            while (true) {
                Long conn = tr.getConnection();
                if (conn != null) return conn;
                // don't resend right after somebody else failed
                if (wasInProgress) return null;
                long now = _context.clock().now();
                long toWait = untilTime - now;
                if (toWait <= 0) return null;
                if (tr.isConnInProgress()) {
                    wasInProgress = true;
                    try {
                        tr.wait(toWait);
                    } catch (InterruptedException ie) { /* ignored */ }
                } else {
                    shouldConnect = true;
                    tr.setConnInProgress(true);
                    break;
                }
            }
        }
        if (shouldConnect) {
            long now = _context.clock().now();
            long toWait = untilTime - now;
            if (toWait <= 1000) {
                tr.setConnInProgress(false);
                return null;
            }
            ReplyWaiter w = sendConnReq(tr, toWait);
            if (w == null) {
                tr.setConnInProgress(false);
                return null;
            }
            boolean success = waitAndRetransmit(w, untilTime);
            // announce and scrape remove their waiters; the connect path
            // must too, or timed-out entries pile up in _sentQueries forever
            _sentQueries.remove(w.getID());
            if (success) return tr.getConnection();
        }
        return null;
    }

    /**
     * <p>Create or find a tracker entry.
     *
     * @param host the tracker hostname
     * @param port the tracker port
     * @return non-null tracker entry
     */
    private Tracker getTracker(String host, int port) {
        Tracker ndp = new Tracker(host, port);
        Tracker odp = _trackers.putIfAbsent(ndp, ndp);
        if (odp != null) {
            ndp = odp;
        }
        return ndp;
    }


    /**
     * <p>Send one time with a new tid.
     *
     * @param tr the tracker to send the connect request to
     * @param toWait how long to wait for the reply, in ms, greater than zero
     * @return the waiter to poll for the reply, or null if the request could
     *         not be sent
     * @throws IllegalArgumentException if toWait is zero or negative
     */
    private ReplyWaiter sendConnReq(Tracker tr, long toWait) {
        if (toWait <= 0) throw new IllegalArgumentException();
        int tid = _context.random().nextInt();
        byte[] payload = sendConnReq(tr, tid);
        if (payload != null) {
            long attempt = attemptTimeout(tr.getTimeout(), toWait);
            ReplyWaiter rv = new ReplyWaiter(tid, tr, ACTION_CONNECT, payload, attempt);
            _sentQueries.put(Integer.valueOf(tid), rv);
            if (_log.shouldInfo()) {
                _log.info("Sent " + actionName(ACTION_CONNECT) + " to " + trackerName(tr.host)
                          + " -> Awaiting the reply * Timeout: "
                          + DataHelper.formatDuration(attempt));
            }
            return rv;
        }
        return null;
    }

    /**
     * <p>Send one time with given tid.
     *
     * @param tr the tracker to send the connect request to
     * @param tid the transaction ID to send, and to match the reply against
     * @return the payload or null on failure
     */
    private byte[] sendConnReq(Tracker tr, int tid) {
        // same as BEP 15
        byte[] payload = new byte[16];
        DataHelper.toLong8(payload, 0, INIT_CONN_ID);
        // next 4 bytes are already zero
        DataHelper.toLong(payload, 12, 4, tid);
        boolean rv = sendMessage(tr.getDest(true), tr.getPort(), payload, true);
        return rv ? payload : null;
    }

    /**
     * <p>Send one time with a new tid.
     *
     * @param tr the tracker to announce to
     * @param connID the connection ID from the connect response
     * @param ih the 20-byte SHA-1 info hash of the torrent
     * @param id the 20-byte peer ID to advertise
     * @param downloaded bytes downloaded so far for this torrent
     * @param left bytes still to download for this torrent
     * @param uploaded bytes uploaded so far for this torrent
     * @param event one of the EVENT_* codes describing why this announce is made
     * @param numWant maximum number of peers to return
     * @param toWait how long to wait for the reply, in ms, 0 or less to skip
     *               registering a waiter
     * @return null on failure or if toWait &lt;= 0
     */
    private ReplyWaiter sendAnnounce(
            Tracker tr,
            long connID,
            byte[] ih,
            byte[] id,
            long downloaded,
            long left,
            long uploaded,
            int event,
            int numWant,
            long toWait) {
        int tid = _context.random().nextInt();
        byte[] payload =
                sendAnnounce(tr, tid, connID, ih, id, downloaded, left, uploaded, event, numWant);
        if (payload != null) {
            if (toWait > 0) {
                long attempt = attemptTimeout(tr.getTimeout(), toWait);
                ReplyWaiter rv = new ReplyWaiter(tid, tr, ACTION_ANNOUNCE, payload, attempt);
                _sentQueries.put(Integer.valueOf(tid), rv);
                if (_log.shouldInfo()) {
                    _log.info("Sent " + actionName(ACTION_ANNOUNCE) + " to " + trackerName(tr.host)
                              + " -> Awaiting the reply * Timeout: "
                              + DataHelper.formatDuration(attempt));
                }
                return rv;
            }
            if (_log.shouldInfo()) {
                _log.info("Sent " + actionName(ACTION_ANNOUNCE) + " to " + trackerName(tr.host)
                          + " -> Not waiting for the reply * Event: " + eventName(event));
            }
        }
        return null;
    }

    /**
     * <p>Send one time with given tid.
     *
     * @param tr the tracker to announce to
     * @param tid the transaction ID to send, and to match the reply against
     * @param connID the connection ID from the connect response
     * @param ih the 20-byte SHA-1 info hash of the torrent
     * @param id the 20-byte peer ID to advertise
     * @param downloaded bytes downloaded so far for this torrent
     * @param left bytes still to download for this torrent
     * @param uploaded bytes uploaded so far for this torrent
     * @param event one of the EVENT_* codes describing why this announce is made
     * @param numWant maximum number of peers to return
     * @return the payload or null on failure
     */
    private byte[] sendAnnounce(
            Tracker tr,
            int tid,
            long connID,
            byte[] ih,
            byte[] id,
            long downloaded,
            long left,
            long uploaded,
            int event,
            int numWant) {
        byte[] payload = new byte[98];
        DataHelper.toLong8(payload, 0, connID);
        DataHelper.toLong(payload, 8, 4, ACTION_ANNOUNCE);
        DataHelper.toLong(payload, 12, 4, tid);
        System.arraycopy(ih, 0, payload, 16, 20);
        System.arraycopy(id, 0, payload, 36, 20);
        DataHelper.toLong(payload, 56, 8, downloaded);
        DataHelper.toLong(payload, 64, 8, left);
        DataHelper.toLong(payload, 72, 8, uploaded);
        DataHelper.toLong(payload, 80, 4, event);
        DataHelper.toLong(payload, 92, 4, numWant);
        DataHelper.toLong(payload, 96, 2, _rPort);
        boolean rv = sendMessage(tr.getDest(true), tr.getPort(), payload, true);
        return rv ? payload : null;
    }

    /**
     * <p>Send one time with a new tid.
     *
     * @param tr the tracker to scrape from
     * @param connID the connection ID from the connect response
     * @param ih the 20-byte SHA-1 info hash to scrape
     * @param toWait if &lt;= 0 does not register
     * @return null on failure or if toWait &lt;= 0
     */
    private ReplyWaiter sendScrape(Tracker tr, long connID, byte[] ih, long toWait) {
        int tid = _context.random().nextInt();
        byte[] payload = sendScrape(tr, tid, connID, ih);
        if (payload != null) {
            if (toWait > 0) {
                long attempt = attemptTimeout(tr.getTimeout(), toWait);
                ReplyWaiter rv = new ReplyWaiter(tid, tr, ACTION_SCRAPE, payload, attempt);
                _sentQueries.put(Integer.valueOf(tid), rv);
                if (_log.shouldInfo()) {
                    _log.info("Sent " + actionName(ACTION_SCRAPE) + " to " + trackerName(tr.host)
                              + " -> Awaiting the reply * Timeout: "
                              + DataHelper.formatDuration(attempt));
                }
                return rv;
            }
            if (_log.shouldInfo()) {
                _log.info("Sent " + actionName(ACTION_SCRAPE) + " to " + trackerName(tr.host)
                          + " -> Not waiting for the reply");
            }
        }
        return null;
    }

    /**
     * <p>Send one time with given tid.
     *
     * @param tr the tracker to scrape from
     * @param tid the transaction ID to send, and to match the reply against
     * @param connID the connection ID from the connect response
     * @param ih the 20-byte SHA-1 info hash to scrape
     * @return the payload or null on failure
     */
    private byte[] sendScrape(Tracker tr, int tid, long connID, byte[] ih) {
        // BEP 15 scrape request, single info hash
        byte[] payload = new byte[36];
        DataHelper.toLong8(payload, 0, connID);
        DataHelper.toLong(payload, 8, 4, ACTION_SCRAPE);
        DataHelper.toLong(payload, 12, 4, tid);
        System.arraycopy(ih, 0, payload, 16, 20);
        boolean rv = sendMessage(tr.getDest(true), tr.getPort(), payload, true);
        return rv ? payload : null;
    }

    /**
     * <p>Wait after initial send, resend if necessary.
     *
     * @param w the outstanding query to wait for a reply on, locked throughout
     * @param untilTime deadline in ms since epoch to keep retransmitting until
     * @return true if a valid reply was received, false on timeout or resend
     *         failure
     */
    private boolean waitAndRetransmit(ReplyWaiter w, long untilTime) {
        synchronized (w) {
            while (true) {
                try {
                    // add 100 so the ReplyWaiter will fire first on overall timeout, it will
                    // notify()
                    long toWait =
                            Math.min(DEFAULT_TIMEOUT, untilTime + 100 - _context.clock().now());
                    if (toWait <= 0) {
                        return false;
                    }
                    w.wait(toWait);
                } catch (InterruptedException ie) { /* ignored */ }
                switch (w.getState()) {
                    case SUCCESS:
                        return true;

                    case FAIL:
                        return false;

                    case TIMEOUT:
                    case INIT: {
                        // Either the attempt timer fired or the wait ended for another
                        // reason. What decides the outcome is whether the caller's budget
                        // has room left for another attempt: one lost datagram used to end
                        // the whole exchange, because the timer was armed at the entire
                        // budget and fired only once there was nothing left to resend into.
                        long remaining = untilTime - _context.clock().now();
                        if (remaining <= RETRANSMIT_FLOOR_MS) {
                            return false;
                        }
                        if (_log.shouldInfo()) {
                            _log.info(actionName(w.getExpectedAction()) + " unanswered -> "
                                      + "Resending it * Tracker: " + trackerName(w.getSentTo().host)
                                      + " * Time left: " + DataHelper.formatDuration(remaining));
                        }
                        long reWait = Math.min(remaining, w.getSentTo().getTimeout());
                        boolean ok = resend(w, reWait);
                        if (!ok) {
                            return false;
                        }
                        // re-arm the timer so the retransmit times out in its own right
                        w.schedule(reWait);
                        continue;
                    }
                }
            }
        }
    }

    /**
     * <p>How long one attempt at a query waits before it is resent: the tracker's own query
     * timeout, capped so that at least {@link #ATTEMPTS_PER_BUDGET} attempts fit inside the
     * caller's overall budget. The tracker timeout is longer than every budget the announce
     * code passes - 90 s against a 60 s announce and a 5 s fast one - so capping by the
     * budget alone still spends all of it on the first attempt and leaves nothing to
     * retransmit into.
     *
     * @param trackerTimeout the tracker's query timeout with its failure backoff applied,
     *                       from {@code Tracker#getTimeout()}
     * @param budget how long the caller is prepared to wait in total, in ms
     * @return the per-attempt wait in ms, at least one
     * @since 0.9.72+
     */
    static long attemptTimeout(long trackerTimeout, long budget) {
        long share = budget / ATTEMPTS_PER_BUDGET;
        return Math.max(1, Math.min(trackerTimeout, share));
    }

    /**
     * <p>Resend the stored payload.
     *
     * @param w the outstanding query whose stored payload is sent again
     * @param toWait the retransmit timeout in ms, used only for logging
     * @return true if the datagram was handed to the session for sending
     */
    private boolean resend(ReplyWaiter w, long toWait) {
        // per the design (see class javadoc), all requests are repliable, responses are raw
        boolean repliable = true;
        Tracker tr = w.getSentTo();
        int port = tr.getPort();
        if (_log.shouldInfo()) {
            _log.info("Resending " + actionName(w.getExpectedAction()) + " to "
                      + trackerName(tr.host) + " -> Awaiting the reply * Timeout: "
                      + DataHelper.formatDuration(toWait));
        }
        boolean rv = sendMessage(tr.getDest(true), port, w.getPayload(), repliable);
        return rv;
    }

    /**
     * <p>Lowest-level send message call.
     *
     * @param dest may be null, returns false
     * @param toPort the tracker's UDP port to send the datagram to
     * @param payload the BEP 15 request bytes, wrapped before sending
     * @param repliable true to wrap in a repliable Datagram2, false for a raw
     *                  Datagram3 that does not carry our lease set
     * @return true if the session accepted the datagram; false when not
     *         running, when the payload cannot be wrapped in a Datagram2 or
     *         Datagram3, or when the send is rejected
     */
    private boolean sendMessage(Destination dest, int toPort, byte[] payload, boolean repliable) {
        if (!_isRunning) {
            if (_log.shouldInfo()) {
                _log.info("Send failed -> Session not running");
            }
            return false;
        }
        if (dest == null) {
            if (_log.shouldInfo()) {
                _log.info("Send failed -> No destination to send to");
            }
            return false;
        }
        Hash to = dest.calculateHash();
        if (to.equals(_myHash)) {
            throw new IllegalArgumentException("don't send to ourselves");
        }

        if (repliable) {
            try {
                payload = Datagram2.make(_context, _session, payload, to);
            } catch (DataFormatException dfe) {
                if (_log.shouldWarn()) {
                    _log.warn("Datagram2 failure -> " + DataHelper.messageOf(dfe));
                }
                return false;
            }
        } else {
            try {
                payload = Datagram3.make(_context, _session, payload);
            } catch (DataFormatException dfe) {
                if (_log.shouldWarn()) {
                    _log.warn("Datagram3 failure -> " + DataHelper.messageOf(dfe));
                }
                return false;
            }
        }

        SendMessageOptions opts = new SendMessageOptions();
        opts.setDate(_context.clock().now() + 60 * 1000);
        if (!repliable) {
            opts.setSendLeaseSet(false);
        }
        try {
            boolean success =
                    DatagramSender.send(_session, opts, dest, payload, _rPort, toPort, repliable);
            if (!success && _log.shouldWarn()) {
                _log.warn("Sending tracker request failed");
            }
            return success;
        } catch (I2PSessionException ise) {
            if (_log.shouldWarn()) {
                _log.warn("Sending tracker request failed -> " + DataHelper.messageOf(ise));
            }
            return false;
        }
    }


    /**
     * <p>Receive a message.
     *
     * @param from dest or null if it didn't come in on signed port
     * @param fromPort the local port the datagram arrived on, unused
     * @param payload the raw tracker response, ignored if shorter than 8 bytes
     */
    private void receiveMessage(Destination from, int fromPort, byte[] payload) {
        BandwidthGraph.datagramReceived(payload.length);
        if (payload.length < 8) {
            if (_log.shouldInfo()) {
                _log.info("Received short datagram -> Too small to parse * Size: "
                          + payload.length + " bytes");
            }
            return;
        }

        int action = (int) DataHelper.fromLong(payload, 0, 4);
        int tid = (int) DataHelper.fromLong(payload, 4, 4);
        ReplyWaiter waiter = _sentQueries.get(Integer.valueOf(tid));
        if (waiter == null) {
            if (_log.shouldInfo()) {
                _log.info("Received a datagram -> No query outstanding for it * Transaction: "
                          + tid);
            }
            return;
        }

        int expect = waiter.getExpectedAction();
        if (expect != action && action != ACTION_ERROR) {
            if (_log.shouldInfo()) {
                _log.info("Received " + actionName(action) + " -> Expected "
                          + actionName(expect) + " * Transaction: " + tid);
            }
            // spoofed or stale datagram; don't consume the waiter
            return;
        }
        // consume the waiter only after validation, so a bad guess can't kill a pending query
        if (_sentQueries.remove(Integer.valueOf(tid)) != waiter) {
            return; // lost the race to a concurrent reply
        }

        switch (action) {
            case ACTION_CONNECT:
                receiveConnection(waiter, payload);
                break;

            case ACTION_ANNOUNCE:
                receiveAnnounce(waiter, payload);
                break;

            case ACTION_SCRAPE:
                receiveScrape(waiter, payload);
                break;

            case ACTION_ERROR:
                receiveError(waiter, payload, expect);
                break;

            default:
                if (_log.shouldInfo()) {
                    _log.info("Received " + actionName(action)
                              + " -> Unknown action, dropping it * Transaction: " + tid);
                }
                waiter.gotReply(false);
                Tracker tr = waiter.getSentTo();
                tr.gotError();
                break;
        }
    }

    /**
     * <p>Receive a connection reply.
     *
     * @param waiter the outstanding request this reply answers
     * @param payload the connect response: 8-byte action and tid header, an
     *                8-byte connection ID at offset 8, and an optional 2-byte
     *                lifetime in seconds at offset 16
     */
    private void receiveConnection(ReplyWaiter waiter, byte[] payload) {
        Tracker tr = waiter.getSentTo();
        if (payload.length >= 16) {
            long cid = DataHelper.fromLong8(payload, 8);
            long lifetime;
            if (payload.length >= 18) {
                // fromLong is already unsigned (masks 0xFF) and returns a
                // long, so * 1000 cannot overflow or go negative - a 0
                // lifetime is the tracker's own "expire now", per BEP 15
                lifetime = DataHelper.fromLong(payload, 16, 2) * 1000;
            } // extension to BEP 15
            else {
                lifetime = CONN_EXPIRATION;
            }
            if (_log.shouldInfo()) {
                _log.info("Received a connect response -> Connection ID: " + cid
                          + " * Lifetime: " + DataHelper.formatDuration(lifetime)
                          + " * Tracker: " + tr);
            }
            tr.setConnection(cid, lifetime);
            waiter.gotReply(true);
        } else {
            waiter.gotReply(false);
            tr.gotError();
        }
    }

    /**
     * <p>Parses an announce reply and hands it to the waiter.
     *
     * @param waiter the request the reply answers
     * @param payload the reply body
     */
    private void receiveAnnounce(ReplyWaiter waiter, byte[] payload) {
        Tracker tr = waiter.getSentTo();
        if (payload.length >= 20) {
            int interval =
                    Math.min(
                            MAX_INTERVAL,
                            Math.max(MIN_INTERVAL, (int) DataHelper.fromLong(payload, 8, 4)));
            int leeches = (int) DataHelper.fromLong(payload, 12, 4);
            int seeds = (int) DataHelper.fromLong(payload, 16, 4);
            int peers = (payload.length - 20) / Hash.HASH_LENGTH;
            if (_log.shouldInfo()) {
                _log.info("Received " + peers + " peers from " + tr.host);
            }
            Set<Hash> hashes;
            if (peers > 0) {
                hashes = new HashSet<>(peers);
                for (int off = 20;
                        off <= payload.length - Hash.HASH_LENGTH;
                        off += Hash.HASH_LENGTH) {
                    hashes.add(Hash.create(payload, off));
                }
            } else {
                hashes = Collections.emptySet();
            }
            TrackerResponse resp = new TrackerResponse(interval, seeds, leeches, hashes);
            waiter.gotResponse(resp);
        } else {
            waiter.gotReply(false);
            tr.gotError();
        }
    }

    /**
     * <p>Parse a BEP 15 scrape response, single info hash: seeders, completed, leechers.
     *
     * @param waiter the waiter for the scrape request
     * @param payload the raw response
     */
    private void receiveScrape(ReplyWaiter waiter, byte[] payload) {
        Tracker tr = waiter.getSentTo();
        if (payload.length >= 20) {
            int seeds = (int) DataHelper.fromLong(payload, 8, 4);
            int leeches = (int) DataHelper.fromLong(payload, 16, 4);
            if (_log.shouldInfo()) {
                _log.info("Received scrape from " + tr.host + " -> Seeds: " + seeds
                          + " * Leeches: " + leeches);
            }
            TrackerResponse resp = new TrackerResponse(0, seeds, leeches, Collections.emptySet());
            waiter.gotResponse(resp);
        } else {
            waiter.gotReply(false);
            tr.gotError();
        }
    }

    /**
     * <p>Parses an error reply and fails the waiter.
     *
     * @param waiter the request the reply answers
     * @param payload the reply body
     * @param expected the action the reply should have carried
     */
    private void receiveError(ReplyWaiter waiter, byte[] payload, int expected) {
        String msg;
        if (payload.length > 8) {
            msg = DataHelper.getUTF8(payload, 8, payload.length - 8);
        } else {
            msg = "";
        }
        TrackerResponse resp = new TrackerResponse(msg);
        waiter.gotResponse(resp);
        Tracker tr = waiter.getSentTo();
        tr.gotError();
        // TODO if we were waiting for an announce reply, fire off a new connection request
        // No action needed for announce response
    }

    /**
     * <p>Instruct the client that the given session has received a message.
     *
     * <p>Will be called only if you register via addMuxedSessionListener(). Will be called only for
     * the proto(s) and toPort(s) you register for.
     *
     * @param session session to notify
     * @param msgId message number available
     * @param size size of the message - why it's a long and not an int is a mystery
     * @param proto 1-254 or 0 for unspecified
     * @param fromPort 1-65535 or 0 for unspecified
     * @param toPort 1-65535 or 0 for unspecified
     */
    public void messageAvailable(
            I2PSession session, int msgId, long size, int proto, int fromPort, int toPort) {
        // TODO throttle
        try {
            byte[] payload = session.receiveMessage(msgId);
            if (payload == null) {
                return;
            }
            if (toPort == _rPort) {
                receiveMessage(null, fromPort, payload);
            } // raw
            else if (_log.shouldWarn()) {
                _log.warn("Message received on invalid port");
            }
        } catch (I2PSessionException e) {
            if (_log.shouldWarn()) {
                _log.warn("Bad message received");
            }
        }
    }

    /** <p>For non-muxed. */
    @Override
    public void messageAvailable(I2PSession session, int msgId, long size) { /* no-op */ }

    /**
     * <p>Handle a reportAbuse message from the session.
     *
     * @param session the session that reported the abuse
     * @param severity the abuse severity
     */
    @Override
    public void reportAbuse(I2PSession session, int severity) { /* no-op */ }

    /**
     * <p>Handle a session disconnect.
     *
     * @param session the session that dropped
     */
    @Override
    public void disconnected(I2PSession session) {
        if (_log.shouldWarn()) {
            _log.warn("UDP tracker session disconnected -> Failing the waiting queries");
        }
        // mirror KRPC.stop() so waiters fail fast instead of hanging to their timers
        _isRunning = false;
        _session.removeListener(I2PSession.PROTO_DATAGRAM_RAW, _rPort);
        _trackers.clear();
        for (ReplyWaiter w : _sentQueries.values()) {
            w.gotReply(false);
        }
        _sentQueries.clear();
    }

    /**
     * <p>Handle a session error.
     *
     * @param session the session that reported the error
     * @param message the error message
     * @param error the cause of the error, non-null
     */
    @Override
    public void errorOccurred(I2PSession session, String message, Throwable error) {
        if (_log.shouldWarn()) _log.warn("UDP tracker session failed -> " + message, error);
    }

    /**
     * <p>Represents a response from a UDP tracker.<br>
     * This class encapsulates the tracker's response including peer lists, interval information,
     * and any error messages.
     * @since 0.9.20
     */
    public static class TrackerResponse {

        /** <p>Seconds until the next announce, set by the tracker. */
        private final int interval;
        /** <p>Peers with the torrent complete. */
        private final int complete;
        /** <p>Peers still downloading. */
        private final int incomplete;
        /** <p>Error message from the tracker, or null. */
        private final String error;
        /** <p>Peers returned by the reply. */
        private final Set<Hash> peers;

        /**
         * <p>Builds a successful response from the tracker's swarm statistics.
         *
         * @param interval seconds the tracker asks us to wait before the next announce
         * @param seeds number of complete peers the tracker reports in the swarm
         * @param leeches number of incomplete peers the tracker reports in the swarm
         * @param peers the peer hashes returned by the tracker
         */
        public TrackerResponse(int interval, int seeds, int leeches, Set<Hash> peers) {
            this.interval = interval;
            complete = seeds;
            incomplete = leeches;
            this.peers = peers;
            error = null;
        }

        /**
         * <p>Builds a response holding only the tracker's error, with no peers.
         *
         * @param errorMsg the tracker supplied reason the announce did not succeed
         */
        public TrackerResponse(String errorMsg) {
            interval = DEFAULT_INTERVAL;
            complete = 0;
            incomplete = 0;
            peers = null;
            error = errorMsg;
        }

        /**
         * <p>The peers.
         *
         * @return the peer hashes, as parsed from the tracker reply
         */
        public Set<Hash> getPeers() {
            return peers;
        }

        /**
         * <p>Peer count from the tracker response.
         * @return the peer count, derived from peers seen plus seed/leech counts
         */
        public int getPeerCount() {
            return TrackerInfo.getPeerCount(peers, complete, incomplete);
        }

        /**
         * <p>The seed count.
         *
         * @return number of seeds from the tracker reply
         */
        public int getSeedCount() {
            return complete;
        }

        /**
         * <p>The leech count.
         *
         * @return number of leeches from the tracker reply
         */
        public int getLeechCount() {
            return incomplete;
        }

        /**
         * <p>The failure reason.
         *
         * @return error message from the tracker, or null on success
         */
        public String getFailureReason() {
            return error;
        }

        /**
         * <p>In seconds.
         *
         * @return seconds to wait before the next announce
         */
        public int getInterval() {
            return interval;
        }
    }

    /** <p>A tracker host and port. */
    private static class HostPort {

        /** <p>The tracker host name. */
        protected final String host;
        /** <p>The tracker port. */
        protected final int port;

        /**
         * <p>Create a host/port pair.
         *
         * @param host the tracker host
         * @param port the announce port
         */
        public HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }

        /**
         * <p>The announce port.
         *
         * @return the port advertised in the announce
         */
        public int getPort() {
            return port;
        }

        /**
         * <p>Whether hash code is present.
         *
         * @return whether h code is present
         */
        @Override
        public int hashCode() {
            return host.hashCode() ^ port;
        }

        /**
         * <p>Whether this equals the other.
         */
        @Override
        public boolean equals(Object o) {
            if (o == null || !(o instanceof HostPort)) {
                return false;
            }
            HostPort dp = (HostPort) o;
            return port == dp.port && host.equals(dp.host);
        }

        /**
         * <p>String form of the host/port pair.
         */
        @Override
        public String toString() {
            return "UDP Tracker " + host + ':' + port;
        }
    }

    /** <p>State of the connection id for one tracker. */
    private enum ConnState {
        /** <p>No valid id held, a connect is needed. */
        INVALID,
        /** <p>A connect request is outstanding. */
        IN_PROGRESS,
        /** <p>A valid id is held. */
        VALID
    }

    /** <p>One UDP tracker and its connection state. */
    private class Tracker extends HostPort {

        /** <p>Lock guarding the tracker destination. */
        private final Object destLock = new Object();
        /** <p>Destination used for the connection to this tracker. */
        private Destination dest;
        /** <p>Connection id from the tracker, null when none is held. */
        private Long cid;
        /** <p>When the connection id expires. */
        private long expires;
        /** <p>Consecutive failed requests to this tracker. */
        private int consecFails;
        /** <p>Current state of the connection id. */
        private ConnState state = ConnState.INVALID;

        /**
         * <p>Prepares to talk to one UDP tracker.
         *
         * @param host the tracker host
         * @param port the tracker port
         */
        public Tracker(String host, int port) {
            super(host, port);
        }

        /**
         * <p>The destination, or null.
         *
         * @param fast if true, do not lookup
         * @return dest or null
         */
        public Destination getDest(boolean fast) {
            synchronized (destLock) {
                if (dest == null && !fast) {
                    dest = _util.getDestination(host);
                }
                return dest;
            }
        }

        /**
         * <p>Store whether a connection to the tracker is in progress.
         *
         * @param yes true while a connection is in progress
         */
        public synchronized void setConnInProgress(boolean yes) {
            if (yes) {
                state = ConnState.IN_PROGRESS;
            } else if (state == ConnState.IN_PROGRESS) {
                state = ConnState.INVALID;
                notifyAll();
            }
        }

        /**
         * <p>Whether a connection is in progress.
         *
         * @return whether conn in progress
         */
        public synchronized boolean isConnInProgress() {
            return state == ConnState.IN_PROGRESS;
        }

        /**
         * <p>Whether the connection is valid.
         *
         * @return whether conn valid
         */
        public synchronized boolean isConnValid() {
            return state == ConnState.VALID && expires > _context.clock().now();
        }

        /**
         * <p>Called when tracker connection attempt fails.
         */
        public synchronized void connFailed() {
            replyTimeout();
            expires = 0;
            state = ConnState.INVALID;
            notifyAll();
        }

        /** <p>Does not change state. */
        public synchronized void replyTimeout() {
            consecFails++;
        }

        /**
         * <p>Store the connection ID and expiration.
         *
         * @param cid the connection ID to store
         * @param lifetime milliseconds from now until the ID expires
         */
        public synchronized void setConnection(long cid, long lifetime) {
            this.cid = Long.valueOf(cid);
            long now = _context.clock().now();
            expires = now + lifetime;
            consecFails = 0;
            state = ConnState.VALID;
            notifyAll();
        }

        /**
         * <p>The connection ID, or null if invalid.
         *
         * @return null if invalid
         */
        public synchronized Long getConnection() {
            if (isConnValid()) {
                return cid;
            }
            return null;
        }

        /** <p>Mark an error and notify waiters. */
        public synchronized void gotError() {
            consecFails++;
            state = ConnState.INVALID;
            cid = null;
            this.notifyAll();
        }

        /**
         * <p>The query timeout for this connection: the default, doubled for each consecutive
         * failure up to eight times the default.
         *
         * @return the timeout in milliseconds
         */
        public synchronized long getTimeout() {
            return DEFAULT_TIMEOUT << Math.min(consecFails, 3);
        }

        /**
         * <p>String form of the waiter.
         */
        @Override
        public String toString() {
            return "UDP Tracker\n* Host: "
                    + host
                    + ':'
                    + port
                    + " hasDest? "
                    + (dest != null)
                    + " Valid? "
                    + isConnValid()
                    + " [ConnectionID "
                    + (cid != null ? cid : "none")
                    + "] "
                    + state;
        }
    }

    /** <p>State of one outstanding tracker request. */
    enum WaitState {
        /** <p>Waiting for the reply. */
        INIT,
        /** <p>The reply arrived. */
        SUCCESS,
        /** <p>The reply timed out. */
        TIMEOUT,
        /** <p>The request failed. */
        FAIL
    }

    /** <p>Callback for replies. */
    private class ReplyWaiter extends SimpleTimer2.TimedEvent {
        /** <p>Transaction id matching the reply. */
        private final int tid;
        /** <p>The tracker the request was sent to. */
        private final Tracker sentTo;
        /** <p>The action the request carried. */
        private final int action;
        /** <p>The request payload that was sent. */
        private final byte[] data;
        /** <p>The parsed reply, until it arrives. */
        private TrackerResponse replyObject;
        /** <p>Current state of this request. */
        private WaitState state = WaitState.INIT;

        /**
         * <p>
         * Either wait on this object with a timeout, or use non-null Runnables. Any sent data to be
         * remembered may be stored by setSentObject(). Reply object may be in {@link #getReplyObject()}.
         *
         * @param tid the transaction id of the request
         * @param tracker the tracker being queried
         * @param action the tracker action number
         * @param payload the request bytes to send
         * @param toWait the time to wait for the reply, in ms
         */
        public ReplyWaiter(int tid, Tracker tracker, int action, byte[] payload, long toWait) {
            // The unscheduling form of the superclass constructor, deliberately. The
            // two-argument form schedules the event, and scheduling writes a DEBUG row
            // built from toString() - which ran while every field below was still
            // unset, since a superclass constructor body runs before the subclass
            // assigns its own. The NPE escaped the constructor after the datagram was
            // sent and before this waiter was filed in the reply map, so the reply
            // could never be matched and every BEP 15 announce failed.
            super(SimpleTimer2.getInstance());
            this.tid = tid;
            sentTo = tracker;
            this.action = action;
            data = payload;
            schedule(toWait);
        }

        /**
         * <p>The ID.
         *
         * @return the i d
         */
        public int getID() {
            return tid;
        }

        /**
         * <p>The sent-to tracker.
         *
         * @return the sent to
         */
        public Tracker getSentTo() {
            return sentTo;
        }

        /**
         * <p>The expected action.
         *
         * @return the BEP 15 action type the reply must carry
         */
        public int getExpectedAction() {
            return action;
        }

        /**
         * <p>The payload.
         *
         * @return the already-built datagram, as sent or as to be resent
         */
        public byte[] getPayload() {
            return data;
        }

        /**
         * <p>The reply object, may be null depending on what happened. Cast to the expected type.
         *
         * @return may be null depending on what happened. Cast to expected type.
         */
        public synchronized TrackerResponse getReplyObject() {
            return replyObject;
        }

        /**
         * <p>The current state of this request.
         *
         * @return the wait state
         */
        public synchronized WaitState getState() {
            return state;
        }

        /**
         * <p>Will notify this. Also removes from _sentQueries and calls heardFrom(). Sets state to
         * SUCCESS or FAIL.
         *
         * @param success true if the tracker replied without an error
         */
        public synchronized void gotReply(boolean success) {
            cancel();
            _sentQueries.remove(Integer.valueOf(tid));
            setState(success ? WaitState.SUCCESS : WaitState.FAIL);
        }

        /**
         * <p>
         * Will notify this and run onReply. Also removes from _sentQueries and calls heardFrom().
         *
         * @param state the new state of this request
         */
        private synchronized void setState(WaitState state) {
            this.state = state;
            this.notifyAll();
        }

        /**
         * <p>Will notify this. Also removes from _sentQueries and calls heardFrom(). Sets state to
         * SUCCESS.
         *
         * @param resp the response received
         */
        public synchronized void gotResponse(TrackerResponse resp) {
            replyObject = resp;
            gotReply(resp.error == null);
        }

        /** <p>Reset to the INIT state. */
        @Override
        public synchronized void schedule(long toWait) {
            state = WaitState.INIT;
            super.schedule(toWait);
        }

        /** <p>Timer callback on timeout. */
        public synchronized void timeReached() {
            // don't trump success or failure
            if (state != WaitState.INIT) {
                return;
            }
            if (action == ACTION_CONNECT) {
                sentTo.connFailed();
            } else {
                sentTo.replyTimeout();
            }
            setState(WaitState.TIMEOUT);
            // Debug: a tracker query timing out is normal network behaviour, and
            // the state above has already recorded it.
            if (_log.shouldDebug()) {
                _log.debug("Query timer fired -> No reply from " + sentTo.host);
            }
        }

        /**
         * <p>The request this waiter is for, named by action, transaction id,
         * tracker and current wait state.
         */
        @Override
        public String toString() {
            return describeRequest(action, tid, sentTo != null ? sentTo.host : null, state);
        }
    }
}
