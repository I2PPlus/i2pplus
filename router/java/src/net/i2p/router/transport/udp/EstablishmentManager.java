package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.InboundEstablishState.InboundState.*;
import static net.i2p.router.transport.udp.OutboundEstablishState.OutboundState.*;
import static net.i2p.router.transport.udp.OutboundEstablishState2.IntroState.*;
import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import net.i2p.stat.RateConstants;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Banlist;
import net.i2p.router.Blocklist;
import net.i2p.router.OutNetMessage;
import net.i2p.router.BanLogger;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.RouterInfoPolicyException;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.Rate;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateStat;
import net.i2p.util.Addresses;
import net.i2p.util.I2PThread;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounter;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;
import java.io.Serializable;

/**
 * <p>Coordinate the establishment of new sessions - both inbound and outbound.
 * This has its own thread to add packets to the packet queue when necessary,
 * as well as to drop any failed establishment attempts.
 */
public class EstablishmentManager {

    /**
     * <p>Name of the single establisher thread. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, so the
     * name here and the Tuner's stage table are one fact, not two that can
     * drift.
     *
     * @since 0.9.72+
     */
    static final String THREAD_NAME_PREFIX = "UDPEstab";
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for SSU connection establishment. */
    private final Log _log;
    /** <p>The SSU transport we serve. */
    private final UDPTransport _transport;
    /** <p>The network id we communicate on. */
    private final int _networkID;
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;

    /** <p>Builder for SSU2 packets. */
    private final PacketBuilder2 _builder2;
    /** <p>Tokens we hold for hosts we contact. */
    private final Map<RemoteHostId, Token> _outboundTokens;
    /** <p>Tokens issued to hosts that contacted us. */
    private final Map<RemoteHostId, Token> _inboundTokens;
    /** <p>Counts termination messages per host. */
    private final ObjectCounter<RemoteHostId> _terminationCounter;
    /**
     * <p>Cached "{@code udp.inboundTokenLifetime}" RateStat handle. Registered in the
     * constructor and never replaced, so it is resolved once rather than on
     * every {@link #getInboundToken(RemoteHostId)} call: that path is
     * reachable from an unauthenticated inbound Token Request, so the stat
     * lookup (a name-based map get followed by a synchronized read of the Rate)
     * was attacker triggerable. Resolved lazily because a test may construct
     * this manager before the stat exists.
     *
     * @since 0.9.71+
     */
    private volatile RateStat _inboundTokenLifetimeStat;

    /** <p>Map of RemoteHostId to InboundEstablishState. */
    private final ConcurrentHashMap<RemoteHostId, InboundEstablishState> _inboundStates;

    /**
     * <p>Map of RemoteHostId to OutboundEstablishState.
     * The key could be either an IP/Port (for direct) or
     * a Hash (for indirect, before the RelayResponse is received).
     * Once the RelayResponse is received we change the key.
     */
    private final ConcurrentHashMap<RemoteHostId, OutboundEstablishState> _outboundStates;

    /**
     * <p>Map of RemoteHostId to a bounded, thread-safe queue of OutNetMessage instances
     * for peers whose outbound establishment is pending due to concurrency limits.
     * Each queue is capped at {@link #MAX_QUEUED_PER_PEER} messages.
     * Thread-safe: no external synchronization required.
     */
    private final ConcurrentHashMap<RemoteHostId, LinkedBlockingQueue<OutNetMessage>> _queuedOutbound;

    /**
     * <p>Map of nonce (Long) to OutboundEstablishState.
     * Only for indirect, before we receive the RelayResponse.
     * This is so we can lookup state for the RelayResponse.
     * After we receive the relay response, _outboundStates is keyed by actual IP.
     */
    private final ConcurrentHashMap<Long, OutboundEstablishState> _liveIntroductions;

    /**
     * <p>Map of claimed IP/port to OutboundEstablishState.
     * Only for indirect, before we receive the RelayResponse.
     * This is so we can lookup a pending introduction by IP
     * even before we know the "real" IP, so we can match an inbound packet.
     * After we receive the relay response, _outboundStates is keyed by actual IP.
     */
    private final ConcurrentHashMap<RemoteHostId, OutboundEstablishState> _outboundByClaimedAddress;

    /**
     * <p>Map of router hash to OutboundEstablishState.
     * Only for indirect, after we receive the RelayResponse.
     * This is so we can lookup a pending connection by Hash
     * even after we've got the IP/port, so we can match a subsequent outbound packet.
     * Before we receive the relay response, _outboundStates is keyed by hash.
     */
    private final ConcurrentHashMap<Hash, OutboundEstablishState> _outboundByHash;

    /**
     * <p>How long we hold off dialling a peer that answered our handshake with
     * TERMINATION / resource limits exceeded, in ms.  They are full, not
     * misbehaving, so this is a retry delay and not a ban - a ban would also
     * refuse their inbound attempt, and they would read that as us banning them.
     * Measured on a live router: 5,470 outbound handshakes ended this way in 25
     * hours, 18 of them to one peer, each costing a full round trip to the
     * token request.
     *
     * @since 0.9.72+
     */
    static final long LIMITS_BACKOFF_MS = 5 * 60 * 1000L;

    /** <p>How many held-off peers to keep before dropping the expired ones. */
    private static final int LIMITS_BACKOFF_MAX_PEERS = 512;

    /**
     * <p>How long we hold off dialling a peer whose first outbound message in a
     * session went unacked, in ms. That failure already cost us the session - we
     * sent a DESTROY and dropped the peer - so dialling straight back is what
     * repeats the cost. Same window as the session-limits hold-off, and for the
     * same reason: a retry delay, not a ban, so their own inbound attempt still
     * reaches us.
     * <p>Measured on a live router: 1,756 of those drops in 13h30m across 187
     * peers, one peer 343 times, arriving in runs exactly 30s apart - the longest
     * run 105 drops in 52 minutes, one session and one DESTROY each time. The only
     * suppression after the drop is the 60s unreachable mark, which the dial path
     * that starts these sessions does not consult.
     *
     * @since 0.9.72+
     */
    static final long FIRST_FAIL_BACKOFF_MS = 5 * 60 * 1000L;

    /** <p>How many first-failure hold-offs to keep before dropping expired ones. */
    private static final int FIRST_FAIL_BACKOFF_MAX_PEERS = 512;

    /**
     * <p>Router hash to the time we may dial them again, for the session-limits
     * hold-off. Written by the TERMINATION handler, read on the outbound send
     * path, so it is pruned on write rather than on read.
     */
    private final ConcurrentHashMap<Hash, Long> _limitsBackoff = new ConcurrentHashMap<>();

    /**
     * <p>Router hash to the time we may dial them again after a session died with
     * its first outbound message unacked. Written by the peer state that drops the
     * session, read by {@link #establish}, so pruned on write like the others.
     */
    private final ConcurrentHashMap<Hash, Long> _firstFailBackoff = new ConcurrentHashMap<>();

    /**
     * <p>Temporary inbound bans after previous IB failure, to prevent excessive DH.
     * SSU 2. Value is expiration time.
     */
    private final Map<RemoteHostId, Long> _inboundBans;

    /** <p>False once the manager has shut down. */
    private volatile boolean _alive;
    /** <p>Lock for the establishment activity count. */
    private final Object _activityLock;
    /** <p>Establishment attempts currently in flight. */
    private int _activity;

    /** <p>Max outbound in progress - max inbound is half of this. */
    private final int DEFAULT_MAX_CONCURRENT_ESTABLISH;
    /** <p>Default concurrent establishments for a low profile. */
    private static volatile int _defaultLowMaxConcurrentEstablish = SystemVersion.isSlow() ? 128 : 512;
    /** <p>Default concurrent establishments for a high profile. */
    private static volatile int _defaultHighMaxConcurrentEstablish = SystemVersion.isSlow() ? 256 : 2048;
    /**
     * <p>The default low max concurrent establish.
     * @return the default cap on concurrent outbound sessions before scaling
     */
    public static int getDefaultLowMaxConcurrentEstablish() { return _defaultLowMaxConcurrentEstablish; }
    /**
     * <p>The default low max concurrent establish, bounded 32-4096.
     * @param val the desired max concurrent outbound sessions, clamped to 32-4096
     */
    public static void setDefaultLowMaxConcurrentEstablish(int val) { _defaultLowMaxConcurrentEstablish = Math.max(32, Math.min(4096, val)); }
    /**
     * <p>The default high max concurrent establish.
     * @return the default ceiling on concurrent outbound sessions
     */
    public static int getDefaultHighMaxConcurrentEstablish() { return _defaultHighMaxConcurrentEstablish; }
    /**
     * <p>The default high max concurrent establish, bounded 64-8192.
     * @param val the desired max concurrent outbound sessions, clamped to 64-8192
     */
    public static void setDefaultHighMaxConcurrentEstablish(int val) { _defaultHighMaxConcurrentEstablish = Math.max(64, Math.min(8192, val)); }
    /** <p>Config key for the concurrent establishment limit. */
    private static final String PROP_MAX_CONCURRENT_ESTABLISH = "i2np.udp.maxConcurrentEstablish";
    /**
     * <p>Tuned max concurrent establish, -1 = use config. Set by Tuner.
     *
     * @since 0.9.71+
     */
    private static volatile int _tunedMaxConcurrentEstablish = -1;
    /**
     * <p>Set the max concurrent establish (called by Tuner).
     * @param val the max concurrent outbound sessions
     * @since 0.9.71+
     */
    public static void setMaxConcurrentEstablish(int val) { _tunedMaxConcurrentEstablish = val; }
    /**
     * <p>The max concurrent establish in effect, tuned value if set else config.
     * @param ctx the router context
     * @return the max concurrent outbound sessions
     * @since 0.9.71+
     */
    public static int getMaxConcurrentEstablishTuned(RouterContext ctx) {
        int t = _tunedMaxConcurrentEstablish;
        if (t >= 0) return t;
        return ctx.getProperty(PROP_MAX_CONCURRENT_ESTABLISH, _defaultLowMaxConcurrentEstablish);
    }

    /** <p>Max pending outbound connections (waiting because we are at MAX_CONCURRENT_ESTABLISH). */
    private static volatile int MAX_QUEUED_OUTBOUND = 128;

    /**
     * <p>The current max queued outbound connections.
     * @return the limit currently in effect
     * @since 0.9.70+
     */
    public static int getMaxQueuedOutbound() { return MAX_QUEUED_OUTBOUND; }

    /**
     * <p>The max queued outbound connections (called by Tuner).
     * @param max the maximum number of queued connections
     * @since 0.9.70+
     */
    public static void setMaxQueuedOutbound(int max) {
        MAX_QUEUED_OUTBOUND = Math.max(32, Math.min(512, max));
    }

    /** <p>Max queued msgs per peer while peer connection is queued. */
    private static final int MAX_QUEUED_PER_PEER = 32;

    /**
     * <p>Ban duration for a peer that supplied an invalid or spoofed SSU address,
     * an unusable MTU, or a bad introduction key.
     *
     * @since 0.9.71
     */
    private static final long BAN_DURATION_INVALID_ADDRESS_MS = 4*60*60*1000L;

    /** <p>Largest possible handshake nonce value. */
    private static final long MAX_NONCE = 0xFFFFFFFFL;

    /**
     * <p>Kill any outbound that takes more than this.
     * Two round trips (Req-Created-Confirmed-Data) for direct;
     * 3 1/2 round trips (RReq-RResp+Intro-HolePunch-Req-Created-Confirmed-Data) for indirect.
     * Tuned to ~3-5x average establish time. The Tuner further adjusts this at runtime.
     */
    static final AtomicLong MAX_OB_ESTABLISH_TIME = new AtomicLong(5*1000L);

    /**
     * <p>Kill any inbound that takes more than this.
     * One round trip (Created-Confirmed), possibly two for SSU2 with retry.
     * Tuned to ~3-5x average establish time; the Tuner further adjusts this at runtime.
     */
    static final AtomicLong MAX_IB_ESTABLISH_TIME = new AtomicLong(5*1000L);

    /**
     * <p>Inbound retry-sent limit: how long we wait to get a session request
     * back after a retry, before giving up (5x the retransmit delay).
     */
    private static final long IB_RETRY_SENT_MAX_TIME = 5 * InboundEstablishState.RETRANSMIT_DELAY;

    /**
     * <p>Extra establishment budget granted to an outbound attempt once a resend has been
     * scheduled and still failed.
     * <p>Additive rather than an absolute like the inbound {@code IB_RETRY_SENT_MAX_TIME}.
     * The inbound figure is 5x its retransmit delay, but the outbound delay is 300ms
     * against the inbound 1000ms, so 5x would be 1500ms - already below the base
     * deadline and therefore incapable of ever binding. An additive extension expresses
     * the same intent at either delay: give a peer that missed our first messages more
     * room, without extending the attempts that never got a reply to begin with.
     *
     * @since 0.9.71+
     */
    private static final long OB_RETRY_EXTRA_MS = 2 * 1000L;

    /**
     * <p>Minimum gap between "Corrupt SessionConfirmed" reports.
     * <p>This one warning was 9.2% of an entire log - roughly 180 lines a minute - and it
     * carries no reason, so the volume bought no information. Two causes are folded into
     * this one catch: a peer that legitimately failed the handshake and then sent
     * SessionConfirmed anyway, which throws IllegalStateException on an already-FAILED
     * state and is ordinary race behaviour; and a genuine key or payload rejection. They
     * need opposite responses, so the reason is now reported and repeats are counted.
     *
     * @since 0.9.71+
     */
    static final long CORRUPT_CONFIRM_LOG_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>The inbound establishment base deadline, as the Tuner has it set.
     * <p>Exposed so the inbound state machine can schedule its next send from the same budget
     * the expiry check uses. When those two were derived independently they drifted, and a state
     * could become due for a retransmission while still short of its deadline - which the
     * establisher then spun through, retransmitting and logging at WARN on every pass.
     *
     * @return the base deadline in milliseconds
     * @since 0.9.71+
     */
    static long getMaxIbEstablishTime() { return MAX_IB_ESTABLISH_TIME.get(); }

    /**
     * <p>The extended budget an inbound attempt gets once it has sent a retry.
     *
     * @return the retry budget in milliseconds
     * @since 0.9.71+
     */
    static long getIbRetrySentMaxTime() { return IB_RETRY_SENT_MAX_TIME; }

    /**
     * <p>Minimum gap between inbound establishment give-up reports.  @since 0.9.71+.
     */
    static final long INBOUND_GIVEUP_LOG_INTERVAL_MS = 60 * 1000L;
    /** <p>When the inbound giveup was last logged. */
    private static final AtomicLong _lastInboundGiveupLog = new AtomicLong();
    /** <p>Giveup logs suppressed since the last one. */
    private static final AtomicLong _inboundGiveupSuppressed = new AtomicLong();

    /**
     * <p>The deadline an inbound attempt was actually given.
     * <p>This was written as a disjunction - {@code lifetime > base || (retried && lifetime >=
     * retryBudget)} - which never extended anything. The first clause expires the attempt at the
     * base on its own, so the second could only matter when the retry budget was the smaller of
     * the two, and then it made a retried attempt die <em>sooner</em>. Observed live: with a
     * 4000ms base and a 3750ms retry budget, a retried attempt died at 3751ms.
     * <p>The predicate now asks this method for the deadline, so the two cannot disagree and the
     * retry budget means what {@code IB_RETRY_SENT_MAX_TIME} exists for: five retransmit delays
     * of extra patience for an attempt that has already tried again.
     *
     * @param isRetrySent true if the attempt had already sent a retry
     * @param maxEstablishTime the base deadline
     * @param retrySentMaxTime the extended budget available after a retry
     * @return the effective deadline in milliseconds
     * @since 0.9.71+
     */
    static long inboundEstablishBudget(boolean isRetrySent, long maxEstablishTime, long retrySentMaxTime) {
        return isRetrySent ? Math.max(maxEstablishTime, retrySentMaxTime) : maxEstablishTime;
    }

    /**
     * <p>Whether to emit an inbound give-up report now, counting any skipped.
     *
     * @param now current time in milliseconds
     * @return true if the caller should log; false if the event was only counted
     * @since 0.9.71+
     */
    static boolean shouldLogInboundGiveup(long now) {
        long last = _lastInboundGiveupLog.get();
        if (now - last < INBOUND_GIVEUP_LOG_INTERVAL_MS) {
            _inboundGiveupSuppressed.incrementAndGet();
            return false;
        }
        _lastInboundGiveupLog.set(now);
        return true;
    }

    /**
     * <p>Inbound give-up events rate-limited away since the last report, and the count
     * of them starts over.
     * <p>The row it feeds says {@code (1/N shown)} - this row stands for N events - so
     * the count has to be the events since the row before it. Read without clearing, it
     * was the total since startup: 496 of these rows on a live router in 9h52m carried a
     * tally that climbed monotonically from 5 to 2,900, so the last row claimed to stand
     * for 2,900 give-ups while it stood for the handful since the previous one, and the
     * family added up to 686,837 events that never happened.
     * <p>Call it once, immediately before writing the row - clearing here means a second
     * read reports nothing.
     *
     * @return the suppressed give-up events since the last row was written, 0 for none
     * @since 0.9.71+
     */
    static long takeInboundGiveupSuppressed() { return _inboundGiveupSuppressed.getAndSet(0); }

    /**
     * <p>The row for an inbound handshake this router stopped waiting for.
     * <p>The state carries the retry question, so the row does not answer it twice. The
     * longer deadline is entered only on {@code IB_STATE_RETRY_SENT}, whose own words are
     * "retry sent, waiting for a new request", and a separate {@code Retried: Yes}
     * segment said the same thing back: 497 of these rows on a live router in 9h52m read
     * {@code * State: Retry sent, waiting for a new request * Retried: Yes}, spending a
     * segment on a value the segment before it already named.
     * <p>The age is not a segment either - this branch runs once the attempt has used its
     * budget, so age and budget are the same number plus a poll - and the budget printed
     * is the one {@link #inboundEstablishBudget(boolean, long, long)} actually applied, so
     * the row cannot report a deadline the attempt was not held to.
     *
     * @param peer the address the attempt came from, as its record renders it
     * @param budgetMs the deadline that actually applied, in ms
     * @param istate the handshake state the attempt had reached, may be null
     * @param suppressed give-up events this row stands in for, 0 for none
     * @return the row on two lines - the give-up with the budget it used, then the state
     * @since 0.9.72+
     */
    static String inboundGiveupRow(String peer, long budgetMs,
                                   InboundEstablishState.InboundState istate, long suppressed) {
        return Log.placeTally("[SSU] Giving up on inbound establishment from " + peer +
                              " -> Timed out after " + DataHelper.formatDuration(budgetMs) +
                              "\n* State: " + Log.capitalized(InboundEstablishState.stateWords(istate)),
                              Log.suppressedTally(suppressed));
    }
    /** <p>When a corrupt confirm was last logged. */
    private static final AtomicLong _lastCorruptConfirmLog = new AtomicLong();
    /** <p>Corrupt confirm logs suppressed since the last one. */
    private static final AtomicLong _corruptConfirmSuppressed = new AtomicLong();

    /**
     * <p>Whether to emit a corrupt-SessionConfirmed report now, counting any skipped.
     *
     * @param now current wall clock
     * @return true if this caller should log; false if the event was only counted
     * @since 0.9.71+
     */
    static boolean shouldLogCorruptConfirm(long now) {
        long last = _lastCorruptConfirmLog.get();
        if (now - last < CORRUPT_CONFIRM_LOG_INTERVAL_MS) {
            _corruptConfirmSuppressed.incrementAndGet();
            return false;
        }
        _lastCorruptConfirmLog.set(now);
        return true;
    }

    /**
     * <p>How many corrupt-SessionConfirmed events were rate-limited away since the last
     * report, and the count of them starts over.
     * <p>The tally on the row is {@code (1/N shown)} - the row stands for N events - so N
     * has to be the events since the row before it. Read without clearing it was the
     * total since startup: 563 of these rows on a live router in 9h52m carried a tally
     * that climbed monotonically from 138 to 49,055, and the family summed to 13.6M
     * events that never happened.
     * <p>The counter is shared with {@code InboundEstablishState2}, which takes the same
     * throttle slot, so draining here is what keeps either row honest. Call it once,
     * immediately before writing the row.
     *
     * @return the suppressed corrupt-SessionConfirmed events since the last row was
     *         written, 0 for none
     * @since 0.9.71+
     */
    static long takeCorruptConfirmSuppressed() { return _corruptConfirmSuppressed.getAndSet(0); }

    /**
     * <p>How long an endpoint whose SessionConfirmed named no reachable address family
     * is refused a new handshake. Long enough to cover several of the peer's own
     * handshake timeouts, short enough that a peer which has since advertised an
     * address we can reach it on is not shut out for a publish cycle.
     *
     * @since 0.9.72+
     */
    static final long FAMILY_HOLD_OFF_MS = 5*60*1000L;

    /**
     * <p>Whether a rejected SessionConfirmed is a fault the endpoint will repeat -
     * its RouterInfo carries no SSU2 address in the family it contacted us over.
     * <p>Classified by type, not by the message text: the fault travels out of the
     * handshake inside the wrappers this catch sees, so the cause chain has to be
     * walked anyway, and the wording is one string in another class. Pure decision,
     * no state, safe for unit tests.
     *
     * @param e the failure thrown out of the handshake, may be null
     * @return true if the endpoint should be refused its next handshake
     * @since 0.9.72+
     */
    static boolean holdsOffEndpoint(Throwable e) {
        // Bounded walk: a self-referencing cause would otherwise spin this loop, and
        // no handshake path nests deeper than the two wrappers this catch unwraps.
        for (int i = 0; i < 8 && e != null; i++, e = e.getCause()) {
            if (e instanceof InboundEstablishState2.AddressFamilyFault) {return true;}
        }
        return false;
    }

    /**
     * <p>The outcome half of the corrupt-SessionConfirmed row: what the router does
     * about the next attempt, not only what it did with this one. A repeatable fault
     * is answered with a hold-off; anything else is only rejected.
     *
     * @param holdOff true if the endpoint was just held off
     * @return the words after the arrow, never null
     * @since 0.9.72+
     */
    static String corruptConfirmOutcome(boolean holdOff) {
        return holdOff ? "Rejected, handshakes refused for " +
                         DataHelper.formatDuration(FAMILY_HOLD_OFF_MS)
                       : "Rejected";
    }

    /**
     * <p>The row for a SessionConfirmed this router could not accept: the outcome of the
     * rejection, then the peer and the root cause, packed onto as few lines as the column takes.
     * <p>The event used to read "Corrupt SessionConfirmed received", and a 82-column head leaves
     * no room for the peer beside it - the packer pushed the peer down, then {@link
     * Log#placeTally} pushed the reason down to make room for the repeat count, so the dominant
     * case cost three lines: 38 of the 44 rows in a 44-minute live window, 114 lines for one
     * finding repeated some 3,700 times.
     *
     * @param outcome what was done with the confirmation, after the arrow, never null
     * @param tally the collapsed-repeats clause from {@link Log#suppressedTally}, empty for none
     * @param segments the labelled values - the peer, the stage where the confirmation arrived,
     *                 and the root cause
     * @return the row, on two lines for a peer named by an IPv4 address and three for an IPv6 one,
     *         never null
     * @since 0.9.72+
     */
    static String corruptConfirmRow(String outcome, String tally, String... segments) {
        return Log.placeTally(Log.packRow("[SSU] Corrupt SessionConfirmed -> " + outcome, segments),
                              tally);
    }

    /**
     * <p>Refuse a new handshake from an endpoint for {@link #FAMILY_HOLD_OFF_MS}, in
     * the same map an expired inbound establishment uses. The next SessionRequest from
     * it is answered with a termination packet instead of a SessionCreated, so the peer
     * learns the handshake failed rather than timing out and starting it again.
     *
     * @param id the endpoint to hold off, not null
     * @since 0.9.72+
     */
    private void holdOffEndpoint(RemoteHostId id) {
        if (id == null) {return;}
        long exp = _context.clock().now() + FAMILY_HOLD_OFF_MS;
        synchronized (_inboundBans) {_inboundBans.put(id, Long.valueOf(exp));}
        _context.statManager().addRateData("udp.establishFamilyHoldOff", 1);
    }

    /**
     * <p>The reason a SessionConfirmed was rejected, for the log line.
     * The RuntimeException and GeneralSecurityException wrappers just
     * re-throw the real handshake failure, so report the root cause.
     *
     * @param e the exception thrown out of the handshake
     * @return a short, single-line description including the exception type
     * @since 0.9.71+
     */
    static String corruptConfirmReason(Throwable e) {
        if (e == null) {return "unknown";}
        while (e.getCause() != null)
            e = e.getCause();
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) {return e.getClass().getSimpleName();}
        // the handshake state carries long chains; keep the reason inside the
        // house line, which it shares with the "* Reason: " label in front of it
        msg = msg.replace('\n', ' ').replace('\r', ' ').trim();
        if (msg.length() > 80) {msg = msg.substring(0, 80) + "...";}
        // The message, not "ClassName: message". The reason is what the operator
        // reads, and the class of a handshake failure is an implementation detail
        // of whichever check happened to throw - the same rejection reaches this
        // catch as IllegalArgumentException from one path and IllegalStateException
        // from another.
        return msg;
    }

    /**
     * <p>Did this handshake failure come from our own netdb declining the RouterInfo
     * the confirmation carried?
     * <p>
     * Every reason behind that rejection is a decision this router makes about an
     * entry that parsed and verified cleanly: the peer is banlisted, its
     * capability mix is one we ban (LU, XG), it is stale, slow or unreachable,
     * published in the future, below the version floor, or in a blocked country.
     * The peer broke no rule, so it must not be charged a bad packet for it, and
     * the row must not be logged as a corrupt confirmation.
     * <p>
     * Classified by type rather than by matching the message text. The reasons
     * are built in eight places in the netdb and most of them are prefixed with
     * the peer's own capability letters, so a text allowlist only covers the
     * names someone thought to write down: one router's log held nine distinct
     * rejection reasons behind this catch, and an allowlist naming two of them
     * left 39% of the events still striking the peer.
     * <p>
     * Pure decision - no state, safe for unit tests.
     *
     * @param e the failure thrown out of the handshake, may be null
     * @return true if a netdb policy rejection is anywhere in the cause chain
     * @since 0.9.72+
     */
    static boolean isLocalPolicyReject(Throwable e) {
        while (e != null) {
            if (e instanceof RouterInfoPolicyException) {
                return true;
            }
            Throwable cause = e.getCause();
            // A Throwable is its own cause until one is set; stop rather than spin.
            e = cause == e ? null : cause;
        }
        return false;
    }

    /**
     * <p>Log a SessionConfirmed that failed only because our netdb declined to store
     * the RouterInfo it carried.
     * <p>
     * Debug, and outside the corrupt-confirm throttle: the throttle exists for
     * remote-paced traffic, and this is our own policy applied to a well-formed
     * packet. Counting it against the corrupt-confirm budget is what hid the real
     * corrupt confirmations - one router suppressed 54,511 rows behind this catch,
     * and half of the rows sampled across the ring were policy rejections, with
     * the genuine faults scrolled out of sight beside them.
     *
     * @param state the inbound state that failed, non-null
     * @param e the failure out of the handshake, non-null
     */
    private void logPolicyReject(InboundEstablishState2 state, RuntimeException e) {
        if (!_log.shouldDebug()) {return;}
        if (_log.shouldDebug())
            _log.debug("[SSU] SessionConfirmed declined -> RouterInfo rejected by local policy"
                       + "\n* " + state.toShortString()
                       + " * Reason: " + corruptConfirmReason(e));
    }

    /**
     * <p>The peer an establish state is about, as a log row names it: a bracketed
     * short hash, or {@code none} before the handshake has identified a peer.
     * <p>The state objects themselves are not printed - their toString() is a
     * multi-line block of stats, and a row that ends in one has its own values
     * glued onto the block's last line.
     *
     * @param id the peer's host id, may be null
     * @return the tag, never null
     * @since 0.9.72+
     */
    private String peerTag(RemoteHostId id) {
        return PeerLogFormatter.routerHashTag(id != null ? id.getPeerHash() : null,
                                              _context.routerHash());
    }

    /**
     * <p>Whether a failed handshake read is a fault in the state we hold for the peer
     * rather than something the peer did to us.
     *
     * <p>The two arrive as the same unchecked type. Curve25519.eval rejects a
     * low-order X25519 point with a plain IllegalArgumentException (RFC 7748), and
     * five of those points pass the transport's bit-255 check, so a peer can put
     * one in its ephemeral key and buy one of those per packet - those stay at
     * debug and are trended in udp.establishDropped. A fault in our own view of the
     * peer, an address with no usable SSU2 static key or a version with no
     * handshake pattern, is not remote-paced, and at debug it leaves the operator
     * no sign that the address they are trying to reach is unusable.
     *
     * @param t the failure out of the handshake read
     * @return true if the fault is ours and belongs in the log
     * @since 0.9.72+
     */
    static boolean ownEstablishFault(Throwable t) {
        return t instanceof EstablishFaultException;
    }

    /**
     * <p>Completion time above which a handshake counts as slow.
     * <p>The recorded {@code udp.*EstablishTime} stats only expose a mean, and the mean is
     * useless for sizing the deadline: measured live, successful outbound handshakes
     * average 196ms, so 4x the mean targets 784ms - below the 2250 that abandoned 117
     * handshakes a minute. Latency here is heavily right-skewed, and the abandonments came
     * from the tail, not the body. This threshold marks the tail so a tuner has something
     * to read. It sits a quarter of the validated floor, so a healthy link records none.
     *
     * @since 0.9.71+
     */
    static final long SLOW_ESTABLISH_MS = 1000L;

    /** <p>Max wait before receiving a response to a single message during outbound establishment. */
    public static final long OB_MESSAGE_TIMEOUT = 2500L;

    /** <p>For the DSM and or netdb store. */
    static final AtomicLong DATA_MESSAGE_TIMEOUT = new AtomicLong(30*1000L);

    /** <p>How long an inbound establishment failure bans a peer. */
    private static final long IB_BAN_TIME = 30*60L*1000L;

    /** <p>Fewest tokens issued to one host. */
    private static final int MIN_TOKENS = SystemVersion.isSlow() ? 64 : 128;
    /** <p>Most tokens issued to one host. */
    private static final int MAX_TOKENS = SystemVersion.isSlow() ? 1024 : 2048;
    /**
     * <p>How long an inbound token stays valid, in milliseconds.
     */
    public static final long IB_TOKEN_EXPIRATION = 60*60L*1000L;
    /** <p>Maximum clock skew accepted in a handshake. */
    private static final long MAX_SKEW = 2*60L*1000L;
    /** <p>File holding the SSU2 tokens across restarts. */
    private static final String TOKEN_FILE = "ssu2tokens.txt";
    /** <p>Max immediate terminations to send to a peer every FAILSAFE_INTERVAL. */
    private static final int MAX_TERMINATIONS = 2;

    /**
     * <p>Creates the establishment manager.
     * @param ctx the router context
     * @param transport the transport we establish sessions for
     */
    public EstablishmentManager(RouterContext ctx, UDPTransport transport) {
        _context = ctx;
        _log = ctx.logManager().getLog(EstablishmentManager.class);
        _networkID = ctx.router().getNetworkID();
        _transport = transport;
        _banLogger = BanLogger.get(ctx);
        _builder2 = transport.getBuilder2();
        _inboundStates = new ConcurrentHashMap<>();
        _outboundStates = new ConcurrentHashMap<>();
        _queuedOutbound = new ConcurrentHashMap<>();
        _liveIntroductions = new ConcurrentHashMap<>();
        _outboundByClaimedAddress = new ConcurrentHashMap<>();
        _outboundByHash = new ConcurrentHashMap<>();
        _inboundBans = new LHMCache<>(128);
        // scale based on expected traffic and system capabilities
        int multiplier = SystemVersion.isSlow() ? 1 : 2;  // Double cache for fast systems
        int tokenCacheSize = Math.max(MIN_TOKENS, Math.min(MAX_TOKENS,
            multiplier * _transport.getMaxConnections() / 2));
        _inboundTokens = new InboundTokens(tokenCacheSize);
        _outboundTokens = new LHMCache<>(tokenCacheSize);
        _terminationCounter = new ObjectCounter<>();

        _activityLock = new Object();
        DEFAULT_MAX_CONCURRENT_ESTABLISH = Math.max(_defaultLowMaxConcurrentEstablish,
                                                    Math.min(_defaultHighMaxConcurrentEstablish,
                                                             ctx.bandwidthLimiter().getOutboundKBytesPerSecond() / 2));
        _context.statManager().createRequiredRateStat("udp.inboundEstablishTime", "Time to establish new inbound session (ms)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.outboundEstablishTime", "Time to establish new outbound session (ms)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.outboundEstablishSlow", "Outbound sessions that took over 1s to establish (tail, not mean)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.inboundEstablishSlow", "Inbound sessions that took over 1s to establish (tail, not mean)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRateStat("udp.sendIntroRelayTimeout", "Relay request timeouts before response (target or intro peer offline)", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.establishDropped", "Dropped an inbound establish message", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.establishLimitsBackoff",
            "Outbound establishes refused because the peer is at its session limits", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.establishFirstFailBackoff",
            "Outbound establishes held off because the peer's last session died on its first message",
            "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.establishFamilyHoldOff",
            "Inbound endpoints refused a new handshake because their RouterInfo has no address in our family",
            "Transport [UDP]", UDPTransport.RATES);
                     _context.statManager().createRequiredRateStat("udp.establishRejected", "Pending outbound connections when we refuse to add any more", "Transport [UDP]", UDPTransport.RATES);
                     _context.statManager().createRequiredRateStat("udp.queuedOutbound.size", "Outbound connection queue size", "Transport [UDP]", UDPTransport.RATES);
                    _context.statManager().createRequiredRateStat("udp.establishOverflow", "Messages queued up on a pending connection when it was too much", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.establishBadIP", "Received IP or port was bad", "Transport [UDP]", UDPTransport.RATES);
        // following are for PeerState
        _context.statManager().createRequiredRateStat("udp.congestionOccurred", "Size of CWIN when congestion occurred (duration = sendBps)", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.congestedRTO", "RTO after congestion (duration = RTT dev)", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.mtuIncrease", "Number of resends to peer when MTU was increased", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.mtuDecrease", "Number of resends to peer when MTU was decreased", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.rejectConcurrentActive", "Messages in transit to peer when we reject it", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.allowConcurrentActive", "Messages in transit to peer when we accept it", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.rejectConcurrentSequence", "Consecutive concurrency rejections when we stop rejecting", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.inboundTokenLifetime", "SSU2 Token lifetime (ms)", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.inboundConn", "Inbound UDP Connection", "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Start the establishment manager.
     */
    public synchronized void startup() {
        loadTokens();
        _alive = true;
        I2PThread t = new I2PThread(new Establisher(), THREAD_NAME_PREFIX, true);
        t.start();
    }

    /**
     * <p>Shut down the establishment manager.
     */
    public synchronized void shutdown() {
        _alive = false;
        saveTokens();
        notifyActivity();
        _inboundStates.clear();
        _outboundStates.clear();
        _queuedOutbound.clear();
        _outboundByClaimedAddress.clear();
        _outboundByHash.clear();
        // each one holds an outbound state with its session key and any messages
        // queued behind it, and nothing else releases them once the thread is gone
        _liveIntroductions.clear();
        _limitsBackoff.clear();
        _firstFailBackoff.clear();
    }

    /**
     * <p>Grab the active establishing state.
     * @param from the peer's IP and port, keying the inbound state map
     * @return null if none
     */
    InboundEstablishState getInboundState(RemoteHostId from) {
            return _inboundStates.get(from);
    }

    /**
     * <p>Grab the active establishing state.
     * @param from the peer's IP and port, tried against the claimed and hash-keyed maps
     * @return null if none
     */
    OutboundEstablishState getOutboundState(RemoteHostId from) {
            OutboundEstablishState state = _outboundStates.get(from);
            if (state == null) {
                state = _outboundByClaimedAddress.get(from);
                if (state != null && _log.shouldInfo()) {
                    _log.info("[SSU] Found by claimed address: " + state);
                }
            }
            return state;
    }

    /**
     * <p>How many concurrent outbound sessions to deal with.
     * @return the max concurrent establish
     */
    private int getMaxConcurrentEstablish() {
        int t = _tunedMaxConcurrentEstablish;
        if (t >= 0) return t;
        return _context.getProperty(PROP_MAX_CONCURRENT_ESTABLISH, DEFAULT_MAX_CONCURRENT_ESTABLISH);
    }

    /**
     * <p>Is the router with the given hash banlisted under any active ban?
     * Null-safe. Shared by the establish, receiveSessionOrTokenRequest, and
     * handleInbound confirmed-complete paths.
     * Any active ban - temporary, hostile, or permanent - blocks inbound
     * SSU2 connections: a banlisted peer is one the local router does not
     * talk to at all (inbound or outbound) until the ban expires.
     * {@link Banlist#isBanlisted(Hash)} returns true for every non-expired
     * entry, so it covers all tiers.
     *
     * @param banlist the router's banlist
     * @param h the peer hash, may be null
     * @return true if the peer has an active ban of any tier
     * @since 0.9.71
     */
    static boolean isBanlisted(Banlist banlist, Hash h) {
        return h != null && banlist.isBanlisted(h);
    }

    /**
     * <p>Is the given IP address in the router's blocklist?
     * Null-safe. Shared by the session/establish and hole-punch paths.
     *
     * @param blocklist the router's blocklist
     * @param ip the IP address, may be null
     * @return true if the IP is blocklisted
     * @since 0.9.71
     */
    static boolean isBlocklisted(Blocklist blocklist, byte[] ip) {
        return ip != null && blocklist.isBlocklisted(ip);
    }

    /**
     * <p>Does the exception carry a message worth showing to the user?
     * Legacy code stores the string "null" in the message.
     *
     * @param t may be null
     * @return true if a useful message is present
     * @since 0.9.71
     */
    static boolean hasUsefulMessage(Throwable t) {
        String msg = t != null ? t.getMessage() : null;
        return msg != null && !msg.equals("null");
    }

    /**
     * <p>Can the given introducer have signed the relay response?
     * A peer that was never contacted, terminated the session, or explicitly
     * rejected the hole punch cannot be the signer.
     *
     * @param istate the intro state
     * @return true if the introducer may be the signer
     * @since 0.9.71
     */
    static boolean canBeSigner(OutboundEstablishState2.IntroState istate) {
        switch (istate) {
            case INTRO_STATE_INIT:
            case INTRO_STATE_EXPIRED:
            case INTRO_STATE_REJECTED:
            case INTRO_STATE_CONNECT_FAILED:
            case INTRO_STATE_BOB_REJECT:
            case INTRO_STATE_CHARLIE_REJECT:
            case INTRO_STATE_FAILED:
            case INTRO_STATE_INVALID:
            case INTRO_STATE_DISCONNECTED:
                return false;
            default:
                return true;
        }
    }

    /**
     * <p>Is the peer's network ID one we will not establish to?
     * The router communicates only with peers in its own network.
     *
     * @param id the peer's network ID
     * @param ourNetworkId this router's network ID
     * @return true if the network IDs differ
     * @since 0.9.71
     */
    static boolean isWrongNetwork(int id, int ourNetworkId) {
        return id != ourNetworkId;
    }

    /**
     * <p>Is the peer's network ID unset (i.e. the legacy -1)?
     * Used to pick the ban reason and duration when {@link #isWrongNetwork}
     * rejects the peer: unset networks get a shorter temporary ban, while
     * a present-but-different network ID is banned indefinitely.
     *
     * @param id the peer's network ID
     * @return true if the ID is the "no network specified" sentinel
     * @since 0.9.71
     */
    static boolean isUnspecifiedNetwork(int id) {
        return id == -1;
    }

    /**
     * <p>Is the claimed address usable for a direct connection?
     * A null address or a port outside 1-65535 is useless to us.
     *
     * @param remAddr the claimed host address, may be null
     * @param port the claimed port
     * @return true if the address can be used directly
     * @since 0.9.71
     */
    static boolean isUsableUDPAddress(InetAddress remAddr, int port) {
        return remAddr != null && port > 0 && port <= 65535;
    }

    /**
     * <p>Is the claimed IP address unusable, either because it isn't a
     * routable public address or because it is ours without local
     * connections allowed?  The caller supplies the per-transport
     * validity and "equals external IP" booleans so this stays a pure
     * decision.
     *
     * @param isValid the transport's verdict on the address
     * @param equalsExternalIP true if the address equals the router's external IP
     * @param allowLocal true if local connections are permitted
     * @return true if the address must be rejected
     * @since 0.9.71
     */
    static boolean isInvalidPeerIP(boolean isValid, boolean equalsExternalIP, boolean allowLocal) {
        return !isValid || (equalsExternalIP && !allowLocal);
    }

    /**
     * <p>Should this establish use the peer's introducers rather than the
     * claimed address?  True when the peer offers introducers or when no
     * usable direct address was found.
     *
     * @param hasIntroducers true if the address advertises introducers
     * @param noDirectAddress true if no claimed address was usable
     * @return true to establish indirectly
     * @since 0.9.71
     */
    static boolean needsIndirect(boolean hasIntroducers, boolean noDirectAddress) {
        return hasIntroducers || noDirectAddress;
    }

    /**
     * <p>Should the message be put on the deferred queue instead of starting a
     * new outbound state?  Only when queueing is requested and the active
     * outbound establish count is at or above the configured cap.
     *
     * @param queueIfMaxExceeded true normally, false when called from admitQueuedOutbound
     * @param activeCount the current number of outbound establish states
     * @param maxConcurrent the configured cap
     * @return true to queue the message
     * @since 0.9.71
     */
    static boolean shouldQueueOutbound(boolean queueIfMaxExceeded, int activeCount, int maxConcurrent) {
        return queueIfMaxExceeded && activeCount >= maxConcurrent;
    }

    /**
     * <p>Should the queued message be rejected outright rather than queued?
     * True when the global deferred queue is at capacity and this peer does
     * not already have a queue we could append to.
     *
     * @param peerAlreadyQueued true if this peer already has a deferred queue
     * @param queuedOutboundSize the global deferred queue count
     * @param maxQueued the global queue cap
     * @return true to reject the message
     * @since 0.9.71
     */
    static boolean shouldRejectQueue(boolean peerAlreadyQueued, int queuedOutboundSize, int maxQueued) {
        return queuedOutboundSize >= maxQueued && !peerAlreadyQueued;
    }

    /**
     * <p>Has this peer's deferred queue hit its per-peer cap?
     *
     * @param queueCount the number of messages now queued for the peer
     * @param maxPerPeer the per-peer queue cap
     * @return true if the queue is at capacity
     * @since 0.9.71
     */
    static boolean queueAtCapacity(int queueCount, int maxPerPeer) {
        return queueCount >= maxPerPeer;
    }

    /**
     * <p>Advance an introducer's state based on whether we already hold a live
     * PeerState for it.  Handles the connected-peer walk in
     * {@link #handlePendingIntro}: an INIT or CONNECTING intro that resolves to
     * a live peer becomes CONNECTED, and a CONNECTED intro whose peer has gone
     * away becomes DISCONNECTED.
     *
     * @param istate the current intro state
     * @param peerPresent true if a live PeerState was found
     * @return the advanced intro state (unchanged for states not handled here)
     * @since 0.9.71
     */
    static OutboundEstablishState2.IntroState nextIntroStateforPeerCheck(OutboundEstablishState2.IntroState istate,
                                                                         boolean peerPresent) {
        switch (istate) {
            case INTRO_STATE_INIT:
            case INTRO_STATE_CONNECTING:
                return peerPresent ? INTRO_STATE_CONNECTED : istate;
            case INTRO_STATE_CONNECTED:
                return peerPresent ? istate : INTRO_STATE_DISCONNECTED;
            default:
                return istate;
        }
    }

    /**
     * <p>Advance an introducer's state based on a local RouterInfo lookup.
     * Only intros we are allowed to connect to (INIT, LOOKUP_SENT, HAS_RI)
     * are advanced, and only to HAS_RI when a local RouterInfo is known;
     * every other state is returned unchanged.
     *
     * @param istate the current intro state
     * @param riFound true if a RouterInfo was found locally
     * @return the advanced intro state (unchanged unless a local RI is found)
     * @since 0.9.71
     */
    static OutboundEstablishState2.IntroState nextIntroStateforLocalLookup(OutboundEstablishState2.IntroState istate,
                                                                           boolean riFound) {
        switch (istate) {
            case INTRO_STATE_INIT:
            case INTRO_STATE_LOOKUP_SENT:
            case INTRO_STATE_HAS_RI:
                return riFound ? INTRO_STATE_HAS_RI : istate;
            default:
                return istate;
        }
    }

    /**
     * <p>Is a raw IP/port pair usable to try a direct connection to an
     * introducer?  Identity with {@link #isUsableUDPAddress(InetAddress, int)}
     * except operating on the already-extracted address bytes.
     *
     * @param ip the address bytes, may be null
     * @param port the claimed UDP port, valid 1-65535
     * @return true if the address can be used
     * @since 0.9.71
     */
    static boolean isUsableUDPAddress(byte[] ip, int port) {
        return ip != null && port > 0 && port <= 65535;
    }

    /**
     * <p>Is the outbound establish state in a terminal state that should be
     * dropped and processed (completed or failed) rather than retried?
     * Guards the scan loop in {@link #handleOutbound}.
     *
     * @param state the outbound state
     * @return true for CONFIRMED_COMPLETELY or VALIDATION_FAILED
     * @since 0.9.71
     */
    static boolean isTerminalOutboundState(OutboundEstablishState.OutboundState state) {
        return state == OB_STATE_CONFIRMED_COMPLETELY || state == OB_STATE_VALIDATION_FAILED;
    }

    /**
     * <p>Has the outbound state gone unanswered for at least the message timeout?
     * A zero/unknown send time never counts as timed out.  Shared by the
     * REQUEST_SENT / CONFIRMED_PARTIALLY / PENDING_INTRO dispatch arms in
     * {@link #handleOutbound}.
     *
     * @param lastSentTime the time we last sent, 0 if never
     * @param timeoutMs the per-message timeout
     * @param now current time in milliseconds
     * @return true if a message was sent and has been unanswered too long
     * @since 0.9.71
     */
    static boolean hasObMessageTimedOut(long lastSentTime, long timeoutMs, long now) {
        return lastSentTime > 0 && lastSentTime + timeoutMs <= now;
    }

    /**
     * <p>Should the outbound establish state be processed as expired, either
     * because its lifetime is over or because it has been unanswered for the
     * message timeout?
     *
     * @param expired true if the state's lifetime is exhausted
     * @param lastSentTime the time we last sent, 0 if never
     * @param timeoutMs the per-message timeout
     * @param now current time in milliseconds
     * @return true to process the state as expired
     * @since 0.9.71
     */
    static boolean shouldFailObState(boolean expired, long lastSentTime, long timeoutMs, long now) {
        return expired || hasObMessageTimedOut(lastSentTime, timeoutMs, now);
    }

    /**
     * <p>Is the state due to send now (its next send time has arrived)?
     *
     * @param nextSendTime the scheduled send time
     * @param now current time in milliseconds
     * @return true if the send is due
     * @since 0.9.71
     */
    static boolean isSendDue(long nextSendTime, long now) {
        return nextSendTime <= now;
    }

    /**
     * <p>Whether an outbound establishment attempt has run out of time.
     * <p>Mirrors {@link #hasInboundEstablishExpired} for the outbound direction, which
     * until now had no equivalent: the outbound deadline was a flat
     * {@code lifetime >= MAX_OB_ESTABLISH_TIME} with no retry grace, while the inbound
     * side got up to {@code IB_RETRY_SENT_MAX_TIME} once a retry was sent. That made the
     * direction which retransmits three times faster (300ms against 1000ms) the one
     * held to the shorter patience, and it is the direction the SSU2 token exchange -
     * one round trip more than SSU1 - runs through.
     *
     * @param lifetime how long the attempt has been alive, in milliseconds
     * @param hasRetried true if a resend has already been scheduled
     * @param maxEstablishTime the base deadline, normally {@code MAX_OB_ESTABLISH_TIME}
     * @param retryExtraMs additional budget granted once a resend has failed
     * @return true if the attempt should be abandoned
     * @since 0.9.71+
     */
    static boolean hasOutboundEstablishExpired(long lifetime, boolean hasRetried,
                                               long maxEstablishTime, long retryExtraMs) {
        return lifetime >= maxEstablishTime + (hasRetried ? retryExtraMs : 0);
    }

    /**
     * <p>Has the inbound establish state lived long enough to be expired, either
     * past the overall establish cap or, when we are waiting for a session
     * request after sending a retry, past the retry-sent limit?
     *
     * @param lifetime how long the state has existed, in milliseconds
     * @param isRetrySent true if the state is waiting in IB_STATE_RETRY_SENT
     * @param maxEstablishTime the overall inbound establish cap
     * @param retrySentMaxTime the extra cap applied only to retry-sent states
     * @return true if the inbound state should be expired
     * @since 0.9.71
     */
    static boolean hasInboundEstablishExpired(long lifetime, boolean isRetrySent,
                                              long maxEstablishTime, long retrySentMaxTime) {
        return lifetime > inboundEstablishBudget(isRetrySent, maxEstablishTime, retrySentMaxTime);
    }

    /**
     * <p>Is this a rejection from the introducer (Bob) rather than from Charlie
     * or a success? SSU2 relay response codes 1-63 reject at the introducer
     * layer. 0 is success and &gt;= 64 reject at the destination (Charlie).
     * Both the live-introduction map handling and the signer selection in
     * {@link #receiveRelayResponse} branch on this.
     *
     * @param code the relay response code
     * @return true if the introducer rejected the request
     * @since 0.9.71
     */
    static boolean isBobRelayReject(int code) {
        return code > 0 && code < 64;
    }

    /**
     * <p>The intro state to record for a relay response, by response code:
     * 0 means Charlie accepted, codes 1-63 mean Bob (the introducer)
     * rejected, and codes 64+ mean Charlie rejected.
     *
     * @param code the relay response code
     * @return the matching intro state; State selection must mirror
     *         {@link #isBobRelayReject}
     * @since 0.9.71
     */
    static OutboundEstablishState2.IntroState relayResponseIntroState(int code) {
        if (code == 0) {return INTRO_STATE_SUCCESS;}
        if (isBobRelayReject(code)) {return INTRO_STATE_BOB_REJECT;}
        return INTRO_STATE_CHARLIE_REJECT;
    }

    /**
     * <p>Does this relay response end the introduction attempt? Only Charlie's
     * rejection does (codes 64+) - he is the destination and he said no. Bob's
     * rejection (1-63) leaves the attempt alive so another introducer can be
     * asked, and an accepted response (0) must leave it alive too: the
     * HolePunch is what proves the endpoint, and it may arrive after the
     * response, which travels through the introducer in two round trips while
     * the punch takes one, and from a source port the response never named,
     * which is what a NAT that maps one port per destination does. The nonce is
     * then the only key that still finds the state, so the response must not
     * spend it.
     *
     * @param code the relay response code
     * @return true if the live introduction entry is spent by this response
     * @since 0.9.72+
     */
    static boolean endsIntroduction(int code) {
        return code >= 64;
    }

    /**
     * <p>Find the outbound state a HolePunch belongs to, looking, but not taking.
     * The endpoint is tried first, because a punch that follows the relay
     * response is keyed by the address it named whenever Charlie's NAT maps the
     * same source port for every destination. When that lookup misses, the
     * nonce is the fallback, and the only key that works when it does not.
     * <p>
     * Nothing is removed here: the caller has not authenticated the punch yet,
     * and a spoofed one that carries a guessed nonce and passes the published
     * introduction key would otherwise delete the live introduction and leave
     * nothing for Charlie's real punch to land on.
     *
     * @param byEndpoint the outbound states, keyed by remote endpoint
     * @param byNonce the live introductions, keyed by nonce
     * @param id the endpoint the punch actually came from
     * @param nonce the nonce from the validated response
     * @return the state, or null if neither key matches it
     * @since 0.9.72+
     */
    static OutboundEstablishState findIntroduction(Map<RemoteHostId, OutboundEstablishState> byEndpoint,
                                                   Map<Long, OutboundEstablishState> byNonce,
                                                   RemoteHostId id, long nonce) {
        OutboundEstablishState state = byEndpoint.get(id);
        if (state != null) {return state;}
        return byNonce.get(Long.valueOf(nonce));
    }

    /**
     * <p>May a validated HolePunch still move an introduced handshake to the
     * address it came from? Yes while the handshake is in flight or has not
     * been sent: the noise state, the token and the keys do not depend on the
     * endpoint, so only the destination changes. No once their SessionCreated
     * has been authenticated, because the session is keyed by that address by
     * then and moving it under the session strands it.
     *
     * @param state the state of the outbound attempt
     * @return true if the endpoint may still be corrected
     * @since 0.9.72+
     */
    static boolean canRepointEndpoint(OutboundEstablishState.OutboundState state) {
        switch (state) {
            case OB_STATE_PENDING_INTRO:
            case OB_STATE_INTRODUCED:
            case OB_STATE_REQUEST_SENT:
                return true;
            default:
                return false;
        }
    }

    /**
     * <p>Is the endpoint a hole punch wants to move an attempt onto already held by
     * a different attempt? The establishment maps keep one state per endpoint,
     * so re-keying onto a taken endpoint silently drops the holder out of the
     * main map while leaving it in the byHash and byClaimedAddress maps, where
     * it is found by lookups that then miss the handshake and is reaped only by
     * the failsafe sweep. A punch that repeats for our own attempt is not a
     * collision — the holder is the state being moved.
     *
     * @param incumbent the state keyed at that endpoint, null when nothing is
     * @param ours the attempt the punch is for
     * @return true if another attempt owns the endpoint
     * @since 0.9.72+
     */
    static boolean endpointTaken(OutboundEstablishState incumbent, OutboundEstablishState ours) {
        return incumbent != null && incumbent != ours;
    }

    /**
     * <p>Is the claimed relay address unacceptable, meaning Charlie asked us to
     * connect somewhere invalid, too close, on our own network, or a
     * blocklisted address? Finding the introducer's own IP in the claim is
     * also rejection-worthy (a relay must not send us back to itself).
     *
     * @param validPort whether the port is in range
     * @param validIP whether the transport accepts the address
     * @param tooClose whether the address is too close to ours
     * @param sameAsIntroducer whether the address is Bob's own IP
     * @param blocklisted whether the address is in the blocklist
     * @return true if any check fails
     * @since 0.9.71
     */
    static boolean isBadRelayDataAddress(boolean validPort, boolean validIP, boolean tooClose,
                                         boolean sameAsIntroducer, boolean blocklisted) {
        return !validPort || !validIP || tooClose || sameAsIntroducer || blocklisted;
    }

    /**
     * <p>Does the SSU2 address advertise at least one usable v2 introducer,
     * meaning a hash that hasn't expired (expiration 0 means never
     * expires)? Used by {@link #createOutboundState} before building a
     * state for an indirect peer, since without any current introducer the
     * establishment can never succeed.
     *
     * @param addr the peer's address
     * @param now the current time
     * @return true if any introducer hash is present and unexpired
     * @since 0.9.71
     */
    static boolean hasValidV2Introducer(UDPAddress addr, long now) {
        int count = addr.getIntroducerCount();
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            long exp = addr.getIntroducerExpiration(i);
            if (h != null && (exp > now || exp == 0)) {return true;}
        }
        return false;
    }

    /**
     * <p>Is either our MTU or the peer's advertised MTU below the minimum
     * usable for SSU2? MTUs of 0 are treated as unknown and pass, matching
     * the original inline check.
     *
     * @param mtu the peer's advertised MTU
     * @param ourMTU our MTU for the same address family
     * @return true if either is positive and below {@link PeerState2#MIN_MTU}
     * @since 0.9.71
     */
    static boolean isMtuTooSmall(int mtu, int ourMTU) {
        return (mtu > 0 && mtu < PeerState2.MIN_MTU) ||
               (ourMTU > 0 && ourMTU < PeerState2.MIN_MTU);
    }

    /**
     * <p>When we may dial a peer again out of a hold-off map, or 0 when no hold-off
     * is in force. One read for every hold-off this class keeps - the session-limits
     * hold-off and the first-message-failure hold-off are the same shape: router hash
     * to the time we may dial them again. Pure and map-injected so the window and its
     * expiry are testable without a router.
     *
     * @param backoff peer hash to the time we may dial them again
     * @param peer the peer we want to dial, null if unknown
     * @param nowMs the current time in ms
     * @return the time we may dial them again, 0 if we may dial them now
     * @since 0.9.72+
     */
    static long backoffRetryTime(Map<Hash, Long> backoff, Hash peer, long nowMs) {
        if (peer == null) {return 0;}
        Long until = backoff.get(peer);
        return until != null && until.longValue() > nowMs ? until.longValue() : 0;
    }

    /**
     * <p>Start a hold-off on dialling a peer, in one of the hold-off maps this class
     * keeps. Prunes expired entries on write, since the read is on the outbound send
     * path. Pure and map-injected for the same reason as {@link #backoffRetryTime}.
     *
     * @param backoff peer hash to the time we may dial them again
     * @param peer the peer to hold off, null to do nothing
     * @param nowMs the current time in ms
     * @param windowMs how long to hold off, in ms, ignored if not positive
     * @param maxPeers how many entries to keep, pruning expired ones first and
     *                 then the soonest to expire
     * @since 0.9.72+
     */
    static void markBackoff(Map<Hash, Long> backoff, Hash peer, long nowMs, long windowMs, int maxPeers) {
        if (peer == null || windowMs <= 0) {return;}
        if (backoff.size() >= maxPeers) {
            backoff.values().removeIf(until -> until.longValue() <= nowMs);
            // A refusal flood leaves every entry live and nothing to prune, so the
            // cap has to bite on its own: drop the hold-offs that end soonest, the
            // peers we would dial again first anyway.
            if (backoff.size() >= maxPeers) {
                List<Map.Entry<Hash, Long>> live = new ArrayList<Map.Entry<Hash, Long>>(backoff.entrySet());
                Collections.sort(live, (a, b) -> Long.compare(a.getValue().longValue(), b.getValue().longValue()));
                int excess = live.size() - maxPeers + 1;
                for (int i = 0; i < excess; i++) {
                    Map.Entry<Hash, Long> e = live.get(i);
                    backoff.remove(e.getKey(), e.getValue());
                }
            }
        }
        backoff.put(peer, Long.valueOf(nowMs + windowMs));
    }

    /**
     * <p>Hold off on dialling a peer that answered our handshake with TERMINATION /
     * resource limits exceeded.  Called from the establishment state that
     * received it.
     *
     * @param peer the peer that refused us, null to do nothing
     * @since 0.9.72+
     */
    void markLimitsBackoff(Hash peer) {
        markBackoff(_limitsBackoff, peer, _context.clock().now(),
                    LIMITS_BACKOFF_MS, LIMITS_BACKOFF_MAX_PEERS);
    }

    /**
     * <p>A hold-off that stops us dialling a peer right now: why, what the outbound
     * message is told, which stat counts it, and when we may dial again.
     */
    static class HoldOff {

        /** <p>The reason for the outbound message's failure, for the message history. */
        final String _reason;

        /** <p>The same hold-off in words for the log, with the finding before the arrow. */
        final String _finding;

        /** <p>The stat that counts this hold-off. */
        final String _stat;

        /** <p>The time we may dial them again, in ms. */
        final long _until;

        /**
         * <p>One hold-off, as reported to the message, the log and the stat.
         *
         * @param reason why the outbound message is failed, for the message history
         * @param finding the hold-off in words for the log
         * @param stat the stat that counts this hold-off
         * @param until the time we may dial them again, in ms
         */
        HoldOff(String reason, String finding, String stat, long until) {
            _reason = reason;
            _finding = finding;
            _stat = stat;
            _until = until;
        }
    }

    /**
     * <p>Which hold-off, if any, stops us dialling a peer right now, or null when
     * neither does. The session-limits hold-off is asked first: it is the peer's own
     * answer to a handshake we already sent, so it is the more specific of the two,
     * and a peer held off for both reasons is counted as the limits case. Pure and
     * map-injected so that precedence, and the fact that either hold-off alone stops
     * the dial, are testable without a router.
     *
     * @param limits peer hash to the time we may dial them again, for the
     *               session-limits hold-off
     * @param firstFails the same map for the first-message-failure hold-off
     * @param peer the peer we want to dial, null if unknown
     * @param nowMs the current time in ms
     * @return the hold-off in force, or null if we may dial them now
     * @since 0.9.72+
     */
    static HoldOff holdOffForDial(Map<Hash, Long> limits, Map<Hash, Long> firstFails,
                                  Hash peer, long nowMs) {
        long until = backoffRetryTime(limits, peer, nowMs);
        if (until > 0)
            return new HoldOff("Peer is at their session limits",
                               "Peer is at their session limits",
                               "udp.establishLimitsBackoff", until);
        until = backoffRetryTime(firstFails, peer, nowMs);
        if (until > 0)
            return new HoldOff("Peer's first outbound message went unacked",
                               "Peer's last session died on its first message",
                               "udp.establishFirstFailBackoff", until);
        return null;
    }

    /**
     * <p>Hold off on dialling a peer again after a session with them died with its
     * first outbound message unacked. Called by the peer state that destroys the
     * session, so the next message to them does not start a fresh handshake, a fresh
     * session and the same timeout 30 seconds later.
     * <p>A retry delay, not a ban: their own inbound attempt still reaches us, and a
     * peer that answers us on the next attempt is not held off again.
     *
     * @param peer the peer whose first message went unacked, null to do nothing
     * @since 0.9.72+
     */
    void markFirstMessageFailure(Hash peer) {
        markBackoff(_firstFailBackoff, peer, _context.clock().now(),
                    FIRST_FAIL_BACKOFF_MS, FIRST_FAIL_BACKOFF_MAX_PEERS);
    }

    /**
     * <p>Terminations counted since the last tally row, by tally key - see
     * {@link SSU2Util#terminationCodeToTallyKey(int)}.
     */
    private final ConcurrentHashMap<String, AtomicLong> _terminationsByReason =
        new ConcurrentHashMap<String, AtomicLong>(8);

    /** <p>Wall clock of the last termination tally row, 0 before the first one. */
    private final AtomicLong _lastTerminationTally = new AtomicLong();

    /** <p>At most one termination tally row a minute, whatever the rate. */
    static final long TERMINATION_TALLY_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>Reasons named on a tally row before the rest are collapsed into one. Four
     * is what fits on the one line the breakdown gets, alongside the collapsed
     * remainder, and SSU2 terminations come from a handful of reasons in SSU2Util.
     */
    private static final int TERMINATION_TALLY_TOP_N = 4;

    /**
     * <p>How long the reason line may run before the remaining reasons are collapsed
     * into it. The breakdown sits on one {@code *}-separated line, so the house
     * limit for an emitted line is what caps how many reasons get named.
     */
    private static final int TERMINATION_TALLY_LINE_MAX = 90;

    /** <p>The segment that carries the reasons too many or too small to name. */
    private static final String TERMINATION_TALLY_REMAINDER = "Remaining reasons: ";

    /**
     * <p>Is the termination tally row due?
     * <p>Pure, so the cadence can be pinned without a clock or a logger. The first
     * termination after startup is always reported; after that, one a minute.
     *
     * @param lastTallyMs wall clock of the previous row, 0 when none has been written
     * @param nowMs current wall clock in ms
     * @return true if a row should be written now
     * @since 0.9.72+
     */
    static boolean terminationTallyDue(long lastTallyMs, long nowMs) {
        return lastTallyMs == 0 || nowMs - lastTallyMs >= TERMINATION_TALLY_INTERVAL_MS;
    }

    /**
     * <p>Build the one row that reports a window's SSU2 terminations.
     * <p>A peer ends our handshake, or a session we already have, with a TERMINATION
     * block, and on a busy router several a minute do it for no reason worth a row
     * each: measured over 2h32m on a live router, 460 of them wrote 920 log lines,
     * 302 of those were the routine "resource limits exceeded" refusal the transport
     * already answers with a five-minute retry delay, and those 302 came from 209
     * different peers - no repeat offender a row apiece would have identified. This
     * says how many ended, and why, in one row.
     * <p>The reasons are ordered by how often they fired, and the busiest is always
     * named however long its segment is - a tally that names nothing is not a tally.
     * The keys are the short plural forms of the reasons, so the line names more of
     * them before it has to collapse the rest - see
     * {@link SSU2Util#terminationCodeToTallyKey(int)}.
     *
     * @param counts tally key to terminations, as filed by
     *               {@link #tallyTermination(int)}, non-empty
     * @return the row to log: the total, then the reasons on the same line while they
     *         fit, the overflow on continuation lines - never null
     * @since 0.9.72+
     */
    static String terminationTally(Map<String, Long> counts) {
        List<Map.Entry<String, Long>> sorted = new ArrayList<Map.Entry<String, Long>>(counts.entrySet());
        Collections.sort(sorted, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                int rv = Long.compare(b.getValue().longValue(), a.getValue().longValue());
                return rv != 0 ? rv : a.getKey().compareTo(b.getKey());
            }
        });
        long total = 0;
        for (Map.Entry<String, Long> e : sorted) {total += e.getValue().longValue();}
        List<String> segs = new ArrayList<String>(TERMINATION_TALLY_TOP_N + 1);
        long unnamed = 0;
        long namedTotal = 0;
        int named = 0;
        int reasonsLen = 0;
        for (Map.Entry<String, Long> e : sorted) {
            long n = e.getValue().longValue();
            String seg = e.getKey() + ": " + n;
            // Room for the remainder this reason may end up in, counted before the
            // reason is named rather than appended after it - the line the reader
            // gets is the one that has to fit, collapsed segment included.
            long rest = total - namedTotal - n;
            int tail = rest > 0 ?
                       TERMINATION_TALLY_REMAINDER.length() + Long.toString(rest).length() + 3 : 0;
            // The limit is spent on reasons, not on the total: the total may move to a
            // line of its own, and charging it here would cost a named reason.
            if (named < TERMINATION_TALLY_TOP_N &&
                (named == 0 || reasonsLen + seg.length() + 3 + tail <= TERMINATION_TALLY_LINE_MAX)) {
                segs.add(seg);
                reasonsLen += (named++ > 0 ? 3 : 0) + seg.length();
                namedTotal += n;
            } else {
                unnamed += n;
            }
        }
        if (unnamed > 0) {
            segs.add(TERMINATION_TALLY_REMAINDER + unnamed);
        }
        // Reasons go on the total's line while they fit inside the limit, and only the
        // overflow starts a continuation - breaking between reasons, never inside one.
        // The row used to break after the total whatever the breakdown held, so a
        // one-reason tally spent a whole second line under a 36-character head, and a
        // four-segment one left the total alone on the first line with nothing beside it.
        String head = "[SSU] Terminations received -> " + total +
                      (total == 1 ? " block" : " blocks");
        StringBuilder rv = new StringBuilder(head.length() + reasonsLen + 8);
        rv.append(head);
        int line = head.length();
        for (String seg : segs) {
            if (line + seg.length() + 3 > TERMINATION_TALLY_LINE_MAX) {
                rv.append("\n* ").append(seg);
                line = 2 + seg.length();
            } else {
                rv.append(" * ").append(seg);
                line += 3 + seg.length();
            }
        }
        return rv.toString();
    }

    /**
     * <p>Count one TERMINATION block and publish the window's tally at most once a
     * minute.
     * <p>The per-block row names the peer and is written at DEBUG; this row is what
     * the WARN level carries, because the reason a peer ended the handshake is the
     * part an operator can act on and the peer almost never repeats. Each reason's
     * count is drained as it is read, so a block that arrived while the line was
     * being built is carried into the next window instead of reported twice.
     * <p>The counts are filed under the tally key, not the sentence form of the
     * reason, because the row that prints them is a tally and a sentence used as a
     * tally key leaves the count attached to a finished sentence - "Timeout occurred:
     * 143" never says what 143 counts. See
     * {@link SSU2Util#terminationCodeToTallyKey(int)}.
     *
     * @param reason the reason code from the block, as an SSU2Util REASON constant
     * @since 0.9.72+
     */
    void tallyTermination(int reason) {
        String key = SSU2Util.terminationCodeToTallyKey(reason);
        AtomicLong counter = _terminationsByReason.get(key);
        if (counter == null) {
            _terminationsByReason.putIfAbsent(key, new AtomicLong());
            counter = _terminationsByReason.get(key);
        }
        counter.incrementAndGet();

        long now = _context.clock().now();
        long last = _lastTerminationTally.get();
        if (!terminationTallyDue(last, now))
            {return;}
        if (!_lastTerminationTally.compareAndSet(last, now))
            {return;}

        Map<String, Long> window = new HashMap<String, Long>(8);
        for (Map.Entry<String, AtomicLong> e : _terminationsByReason.entrySet()) {
            long c = e.getValue().getAndSet(0);
            if (c > 0)
                {window.put(e.getKey(), c);}
        }
        if (window.isEmpty())
            {return;}
        if (_log.shouldWarn())
            _log.warn(terminationTally(window));
    }

    /**
     * <p>Send the message to its specified recipient by establishing a connection
     * with them and sending it off.  This call does not block, and on failure,
     * the message is failed.
     * <p>
     * Note - if we go back to multiple PacketHandler threads, this may need more locking.
     *
     * @param msg the outbound message to send, queued if we are at the concurrency limit
     */
    public void establish(OutNetMessage msg) {establish(msg, true);}

    /**
     * <p>Establishes a connection to send the message, or queues it if the limit is exceeded.
     *
     * @param msg the outbound message to send, queued if we are at the concurrency limit
     * @param queueIfMaxExceeded true normally, false if called from admitQueuedOutbound so we don't loop
     * @since 0.9.2
     */
    private void establish(OutNetMessage msg, boolean queueIfMaxExceeded) {
        RouterInfo toRouterInfo = msg.getTarget();
        RouterAddress ra = _transport.getTargetAddress(toRouterInfo);
        if (ra == null) {
            _transport.failed(msg, "Peer has no address, cannot establish connection");
            return;
        }

        RouterIdentity toIdentity = toRouterInfo.getIdentity();
        Hash toHash = toIdentity.calculateHash();
        int id = toRouterInfo.getNetworkId();

        boolean isBanned = isBanlisted(_context.banlist(), toHash);
        if (isBanned) {return;}

        long now = _context.clock().now();
        String truncHash = toHash != null ? toHash.toShortBase64() : "";
        HoldOff hold = holdOffForDial(_limitsBackoff, _firstFailBackoff, toHash, now);
        if (hold != null) {
            // A second handshake inside either window buys nothing: the limits
            // hold-off is a round trip to the token request, and the first-failure
            // hold-off is a fresh session to die the same way. Measured on a live
            // router, one peer was dropped on the second of those 343 times in
            // 13h30m, in runs exactly 30s apart, 105 drops in a row across 52 minutes.
            _context.statManager().addRateData(hold._stat, 1);
            _transport.failed(msg, hold._reason);
            if (_log.shouldDebug()) {
                _log.debug("[SSU] " + hold._finding + " -> Holding off" +
                           " * Router: [" + truncHash + "] * Retry in: " +
                           DataHelper.formatDuration(hold._until - now));
            }
            return;
        }
        UDPAddress addr = new UDPAddress(ra);
        String ipPort = "UNKNOWN";
        if (addr.getHostAddress() != null) {
            ipPort = Addresses.toString(addr.getHostAddress().getAddress()) + ":" + addr.getPort();
        }
        if (isWrongNetwork(id, _networkID)) {
            if (isUnspecifiedNetwork(id)) {
                _banLogger.logBan(toHash, ipPort, "No network specified", Banlist.BANLIST_DURATION_NO_NETWORK);
                _context.banlist().banlistRouter(toHash, "No network specified", null, null,
                                                 _context.clock().now() + Banlist.BANLIST_DURATION_NO_NETWORK);
            } else {
                _banLogger.logBanForever(toHash, ipPort, "Not in our network: " + id);
                _context.banlist().banlistRouterForever(toHash, "Not in our network: " + id);
            }
            if (_log.shouldInfo()) {_log.info("Not in our network: [" + toHash.toShortBase64() + ']');}
            _transport.markUnreachable(toHash);
            _transport.failed(msg, "Peer is on the wrong network, cannot establish connection");
            return;
        }
        RemoteHostId maybeTo = null;
        InetAddress remAddr = addr.getHostAddress();
        int port = addr.getPort();

        // check for validity and existing inbound state, using the
        // claimed address (which we won't be using if indirect)
        if (isUsableUDPAddress(remAddr, port)) {
            maybeTo = new RemoteHostId(remAddr.getAddress(), port);
            String ipAddress = Addresses.toString(remAddr.getAddress());

            if (isInvalidPeerIP(_transport.isValid(maybeTo.getIP()),
                                _transport.isCurrentIPv4(maybeTo.getIP()),
                                _transport.allowLocal())) {
                _transport.failed(msg, "Peer's IP address isn't valid");
                _transport.markUnreachable(toHash);
                _context.statManager().addRateData("udp.establishBadIP", 1);
                if (toHash != null) {
                    if (!isBanned) {
                        _banLogger.logBan(toHash, ipAddress + ":" + port, "Invalid SSU address", BAN_DURATION_INVALID_ADDRESS_MS);
                        _context.banlist().banlistRouter(toHash, "Invalid SSU address", null, null,
                                                         now + BAN_DURATION_INVALID_ADDRESS_MS);
                        if (_log.shouldWarn()) {
                            _log.warn("[SSU] Banning [" + truncHash + "] for " +
                                      (BAN_DURATION_INVALID_ADDRESS_MS / (60*60*1000L)) + "h -> Invalid SSU address");
                        }
                    }
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Invalid or spoofed SSU address detected for: " + ipAddress + ":" + port);
                    }
                }
                return;
            }

            InboundEstablishState inState = _inboundStates.get(maybeTo);
            if (inState != null) {
                // we have an inbound establishment in progress, queue it there instead
                queueToInboundState(inState, msg);
                return;
            }
        }

        RemoteHostId to;
        boolean isIndirect = needsIndirect(addr.getIntroducerCount() > 0, maybeTo == null);

        byte[] maybeIP = maybeTo != null ? maybeTo.getIP() : null;
        int maybePort = maybeTo != null ? maybeTo.getPort() : 0;
        String ipAddress = maybeTo != null ? Addresses.toString(maybeIP) : "";
        if (isIndirect) {to = new RemoteHostId(toHash);}
        else {to = maybeTo;}

        OutboundEstablishState state = null;
        int deferred = 0;
        boolean rejected = false;
        // Which cap refused the message - this peer's own queue or the global one.
        // Different reason, log row and stat, so they are not collapsed.
        boolean perPeerFull = false;
        int queueCount = 0;

        state = lookupOutboundState(to, toHash);
        if (state == null) {
            if (shouldQueueOutbound(queueIfMaxExceeded, _outboundStates.size(), getMaxConcurrentEstablish())) {
                if (shouldRejectQueue(_queuedOutbound.containsKey(to), _queuedOutbound.size(), MAX_QUEUED_OUTBOUND)) {
                    _context.statManager().addRateData("udp.queuedOutbound.size", _queuedOutbound.size(), MAX_QUEUED_OUTBOUND);
                    rejected = true;
                } else {
                    // Use a bounded LinkedBlockingQueue to enforce MAX_QUEUED_PER_PEER atomically
                    LinkedBlockingQueue<OutNetMessage> queued = _queuedOutbound.computeIfAbsent(
                        to,
                        k -> new LinkedBlockingQueue<>(MAX_QUEUED_PER_PEER)
                    );

                    // The cap is tested before the message goes in, not after it.
                    // Testing the size once the offer has landed fails the message
                    // that is sitting in the queue, and the queue is drained into
                    // the next state, so that message is both failed and sent.
                    // offer() is atomic, so a race with another thread that fills
                    // the queue in between lands in the last arm instead.
                    if (queueAtCapacity(queued.size(), MAX_QUEUED_PER_PEER)) {
                        perPeerFull = true;
                    } else if (queued.offer(msg)) {
                        queueCount = queued.size(); // O(1), safe
                        if (_log.shouldInfo()) {
                            _log.info("[SSU] Queueing an outbound establishment -> Waiting for a free slot" +
                                      "\n* Address: " + to + " * Queued: " + queueCount);
                        }
                    } else {
                        perPeerFull = true;
                    }
                    rejected = perPeerFull;
                    deferred = _queuedOutbound.size();
                }
            } else {
                state = createOutboundState(msg, to, maybeTo, toIdentity, isIndirect, addr, ra,
                                            toHash, truncHash, ipAddress, maybePort, now, isBanned);
                if (state == null) {return;}
            }
        }
        if (state != null) {
            if (!state.addMessage(msg)) {
                // Redundant - our RouterInfo is in the handshake - but the job
                // that offered it is still waiting to hear anything at all
                _transport.failed(msg, "RouterInfo goes in the handshake");
            }
            LinkedBlockingQueue<OutNetMessage> queued = _queuedOutbound.remove(to);
            if (queued != null) {
                // Drain all messages safely — no sync needed
                for (OutNetMessage m : queued) {
                    if (!state.addMessage(m)) {
                        _transport.failed(m, "RouterInfo goes in the handshake");
                    }
                }
            }
        }
        if (rejected) {
            if (perPeerFull) {
                if (_log.shouldWarn())
                    _log.warn("[SSU] Too many messages queued for one peer -> Failing the message" +
                              "\n* Address: " + to + " * Queued: " + MAX_QUEUED_PER_PEER);
                _transport.failed(msg, "Too many pending messages for the given peer");
                _context.statManager().addRateData("udp.establishOverflow", MAX_QUEUED_PER_PEER, deferred);
            } else {
                if (_log.shouldWarn())
                    _log.warn("[SSU] Too many pending outbound establishments -> " +
                              "Failing the message * Address: " + to);
                _transport.failed(msg, "Too many pending outbound connections");
                _context.statManager().addRateData("udp.establishRejected", deferred);
            }
            return;
        }

        if (deferred > 0) {msg.timestamp("Too many deferred establishers");}
        else if (state != null) {msg.timestamp("Establish state already waiting");}
        notifyActivity();
    }

    /**
     * <p>Queue the message on an inbound establish state that's already in progress,
     * or send/fail it immediately if the state is already complete or failed.
     *
     * @param inState non-null
     * @param msg the outbound message to queue on the state, or send or fail
     *            right away if the state is already finished
     */
    private void queueToInboundState(InboundEstablishState inState, OutNetMessage msg) {
        synchronized (inState) {
            switch (inState.getState()) {
              case IB_STATE_UNKNOWN:
              case IB_STATE_REQUEST_RECEIVED:
              case IB_STATE_CREATED_SENT:
              case IB_STATE_CONFIRMED_PARTIALLY:
              case IB_STATE_CONFIRMED_COMPLETELY:
              case IB_STATE_TOKEN_REQUEST_RECEIVED:
              case IB_STATE_REQUEST_BAD_TOKEN_RECEIVED:
              case IB_STATE_RETRY_SENT:
                // queue it
                inState.addMessage(msg);
                if (_log.shouldDebug())
                    _log.debug("[SSU] Outbound message queued to InboundEstablishState");
                break;

              case IB_STATE_COMPLETE:
                // race, send it out (but don't call _transport.send() again and risk a loop)
                _transport.sendIfEstablished(msg);
                break;

              case IB_STATE_FAILED:
                // race, failed
                _transport.failed(msg, "Outbound message failed during InboundEstablish");
                break;
            }
        }
    }

    /**
     * <p>Look up an existing outbound establish state for the peer, first by
     * address, then by hash (for indirect connections).
     *
     * @param to the claimed address or hash key the state is filed under
     * @param toHash the peer's router hash, the fallback key tried when the
     *               address key misses
     * @return the state, or null if none
     */
    private OutboundEstablishState lookupOutboundState(RemoteHostId to, Hash toHash) {
        OutboundEstablishState state = _outboundStates.get(to);
        if (state == null) {
            state = _outboundByHash.get(toHash);
            if (state != null && _log.shouldInfo())
                _log.info("[SSU] Found by hash: " + state);
        }
        return state;
    }

    /**
     * <p>Create a new outbound establish state for the peer, after verifying that
     * its introducers, MTU, and introduction key are usable.  On failure, marks
     * the peer unreachable and fails the message, banning the peer if it isn't
     * already banned.
     *
     * @param msg the outbound message to fail if the peer turns out to be
     *            unusable
     * @param to the key in _outboundStates: the claimed address (direct) or the hash (indirect)
     * @param maybeTo the claimed address, or null if indirect
     * @param toIdentity the peer's router identity, stored in the new state
     * @param isIndirect true to reach the peer through an introducer, so a
     *                   valid v2 introducer is required
     * @param addr the peer's parsed SSU address options, source of the MTU and
     *             the introducer list
     * @param ra the peer's router address entry, source of the SSU version,
     *           transport style and introduction key option
     * @param toHash the peer's router hash, used for bans and unreachable
     *               marking
     * @param truncHash the first 6 base64 chars of toHash, for logging only
     * @param ipAddress the claimed IP as text, empty when there is no claimed
     *                  address
     * @param maybePort the claimed port, 0 when there is no claimed address
     * @param now the current time in ms, used for the introducer validity check
     * @param isBanned true if the peer is already banlisted, so no new ban is
     *                 added
     * @return the new state, or null if the message was failed
     */
    private OutboundEstablishState createOutboundState(OutNetMessage msg, RemoteHostId to,
                                                       RemoteHostId maybeTo, RouterIdentity toIdentity,
                                                       boolean isIndirect, UDPAddress addr, RouterAddress ra,
                                                       Hash toHash, String truncHash, String ipAddress,
                                                       int maybePort, long now, boolean isBanned) {
        // must have a valid session key
        byte[] keyBytes;
        int version = _transport.getSSUVersion(ra);
        if (isIndirect && SSU2Util.isSupportedVersion(version) && ra.getTransportStyle().equals("SSU") &&
            !hasValidV2Introducer(addr, now)) {
            // need at least one valid v2 introducer to reach the peer
            _transport.markUnreachable(toHash);
            _transport.failed(msg, "No v2 Introducers");
            return null;
        }
        if (SSU2Util.isSupportedVersion(version)) {
            if (isMtuTooSmall(addr.getMTU(), _transport.getMTU(TransportUtil.isIPv6(ra)))) {
                banAndFail(msg, toHash, "MTU too small", "Invalid MTU", "Router has invalid MTU (too small)",
                           ipAddress, maybePort, truncHash, BAN_DURATION_INVALID_ADDRESS_MS, now, isBanned);
                return null;
            }
        }
        String siv = ra.getOption("i");
        if (siv != null) {keyBytes = Base64.decode(siv);}
        else {keyBytes = null;}
        if (keyBytes == null) {
            banAndFail(msg, toHash, "Peer has no key, cannot establish connection -> Marking unreachable",
                       "No Introduction key", "Received no Introduction key from",
                       ipAddress, maybePort, truncHash, 60*60*1000L, now, isBanned);
            return null;
        }
        SessionKey sessionKey;
        try {
            sessionKey = new SessionKey(keyBytes);
        } catch (IllegalArgumentException iae) {
            banAndFail(msg, toHash, "Peer has BAD key, cannot establish connection -> Marking unreachable",
                       "Bad Introduction key", "Received Bad Introduction key from",
                       ipAddress, maybePort, truncHash, BAN_DURATION_INVALID_ADDRESS_MS, now, isBanned);
            return null;
        }
        OutboundEstablishState state;
        if (SSU2Util.isSupportedVersion(version)) {
            boolean requestIntroduction = !isIndirect && _transport.introducersMaybeRequired(TransportUtil.isIPv6(ra));
            try {
                state = new OutboundEstablishState2(_context, _transport, maybeTo, to,
                                                    toIdentity, requestIntroduction, sessionKey, ra, addr, version);
            } catch (IllegalArgumentException iae) {
                if (_log.shouldWarn()) {_log.warn("[SSU] Building outbound session state failed -> " +
                                        "Marking peer unreachable" +
                                        "\n* Target: " + msg.getTarget() + Log.errorWords(iae));}
                _transport.markUnreachable(toHash);
                _transport.failed(msg, iae.getMessage());
                return null;
            }
        } else {
            _transport.failed(msg, "Unsupported SSU version: " + version + " * Address: " + ra);
            return null;
        }
        OutboundEstablishState oldState = _outboundStates.putIfAbsent(to, state);
        boolean isNew = oldState == null;
        if (isNew) {
            if (isIndirect && maybeTo != null) {_outboundByClaimedAddress.put(maybeTo, state);}
            // Two attempts to one peer, one direct and one indirect, are keyed
            // differently in _outboundStates, so this put is the only place that
            // keeps the first attempt's hash entry from being stolen by the second
            OutboundEstablishState holder = _outboundByHash.putIfAbsent(toHash, state);
            if (_log.shouldDebug()) {
                if (holder != null)
                    _log.debug("[SSU] Another attempt to this peer holds the hash entry -> Keeping it " + holder);
                else
                    _log.debug("[SSU] Adding new Outbound connection to: " + state);
            }
        } else {
            // whoops, somebody beat us to it, throw out the state we just created
            state = oldState;
        }
        return state;
    }

    /**
     * <p>Mark the peer unreachable and fail the message.  If the peer is known
     * (has a hash) and not already banned, ban it for the given duration and
     * log a warning; otherwise warn that the claimed address is bad.
     *
     * @param msg the outbound message to fail
     * @param toHash the peer's router hash, or null when the peer cannot be
     *               named, in which case no ban is recorded
     * @param failReason reason given to the failed message
     * @param banReason reason used for the ban and the ban log
     * @param noHashWarn warning text used when the peer has no hash
     * @param ipAddress the claimed IP, may be empty for indirect peers
     * @param port the claimed port
     * @param truncHash the first 6 base64 chars of toHash, for the warning log
     * @param banDuration ban duration in ms, e.g. {@link #BAN_DURATION_INVALID_ADDRESS_MS}
     * @param now the current time in ms, the base for the ban's expiry
     * @param isBanned true if the peer is already banlisted, so no new ban is
     *                 added
     */
    private void banAndFail(OutNetMessage msg, Hash toHash, String failReason, String banReason,
                            String noHashWarn, String ipAddress, int port, String truncHash,
                            long banDuration, long now, boolean isBanned) {
        String ipPort = ipAddress + ":" + port;
        _transport.markUnreachable(toHash);
        _transport.failed(msg, failReason);
        if (toHash != null) {
            if (!isBanned) {
                _banLogger.logBan(toHash, ipPort, banReason, banDuration);
                _context.banlist().banlistRouter(toHash, banReason, null, null, now + banDuration);
                if (_log.shouldWarn()) {
                    _log.warn("[SSU] Banning [" + truncHash + "] for " + (banDuration / (60*60*1000L)) + "h -> " + banReason);
                }
            }
        } else if (!ipAddress.isEmpty() && _log.shouldWarn()) {
            _log.warn("[SSU] " + noHashWarn + ": " + ipAddress + ":" + port);
        }
    }
    /**
     * <p>How many concurrent inbound sessions to deal with.
     * @return the max inbound establishers
     */
    private int getMaxInboundEstablishers() {
        return getMaxConcurrentEstablish();
    }

    /**
     * <p>Should we allow another inbound establishment?
     *
     * @return whether allow inbound establishment
     * @since 0.9.2
     */
    public boolean shouldAllowInboundEstablishment() {
        if (_inboundStates.size() >= getMaxInboundEstablishers())
            return false;
        RateStat rs = _context.statManager().getRate("udp.inboundConn");
        if (rs == null)
            return true;
        Rate r = rs.getRate(RateConstants.ONE_MINUTE);
        if (r == null)
            return true;
        int last;
        long periodStart;
        RateAverages ra = RateAverages.getTemp();
        synchronized(r) {
            last = (int) r.getLastEventCount();
            periodStart = r.getLastCoalesceDate();
            r.computeAverages(ra, true);
        }
        // compare incoming conns per ms, min of 1 per second or 60/minute
        if (last < 15)
            last = 15;
        int total = (int) ra.getTotalEventCount();
        int current = total - last;
        if (current <= 0)
            return true;
        // getLastEventCount() is normalized to the rate, so we use the canonical period
        long lastPeriod = 60*1000L;
        int currentTime = (int) (_context.clock().now() - periodStart);
        if (currentTime <= 5*1000) {return true;}
        // compare incoming conns per ms
        // both of these are scaled by actual period in coalesce
        float lastRate = last / (float) lastPeriod;
        float currentRate = (float) (current / (double) currentTime);

        // Optimized for fast routers - don't penalize high-performance systems
        boolean isFastRouter = !SystemVersion.isSlow();
        float factor = _transport.haveCapacity(95) ? 4.0f : 0.95f;
        float minThresh = factor * lastRate;
        int maxConnections = _transport.getMaxConnections();
        int currentConnections = _transport.countPeers();

        // Dynamic thresholds based on system capabilities
        float capacityThreshold = isFastRouter ? 0.9f : 0.67f;  // Fast routers: 90% vs 66%
        float rateThreshold = isFastRouter ? 3.0f : 1.67f;     // Fast routers: 3.0x vs 1.67x

        if (currentRate > minThresh * rateThreshold &&
            (currentConnections > (maxConnections * capacityThreshold))) {

            // Fast routers get much higher acceptance probability
            int baseProb = isFastRouter ? 8 : 4;  // Fast routers: 8x vs 4x multiplier
            int probAccept = Math.max(isFastRouter ? 64 : 1,
                ((int) (baseProb * 128 * currentRate / minThresh)) - (isFastRouter ? 256 : 512));
            int percent = probAccept > 128 ? 100 : (probAccept / 128) * 100;
            if (probAccept >= 128 || _context.random().nextInt(128) < probAccept) {
                // Throttled: one per dropped Session Request.
                _log.infoThrottled("ssu-inbound-flood-drop",
                                   "[SSU] Dropping an incoming connection -> Accept chance: " +
                                   (percent >= 1 ? Math.min(percent, 100) : "1") + "%" +
                                   "\n* Connections per minute: " + last + " previous, " +
                                   (int) (currentRate * 60*1000) + " current");
                 return false;
            }
        }
        return true;
    }

    /**
     * <p>Got a SessionRequest OR a TokenRequest (initiates an inbound establishment)
     * <p>
     * SSU 2 only.
     * @param from the sender's IP and port, not yet a trusted peer identity
     * @param state as looked up in {@link PacketHandler}, but null unless retransmitted or retry sent
     * @param packet header decrypted only
     * @since 0.9.54
     */
    void receiveSessionOrTokenRequest(RemoteHostId from, InboundEstablishState2 state, UDPPacket packet) {
        if (state != null && isPeerBanned(state)) {return;}
        long now = _context.clock().now();
        byte[] fromIP = from.getIP();
        int fromPort = from.getPort();
        RemoteHostId host = new RemoteHostId(fromIP, fromPort);
        Hash fromHash = host.getPeerHash();
        boolean isBlocklisted = isBlocklisted(_context.blocklist(), fromIP);
        boolean isBanned = isBanlisted(_context.banlist(), fromHash);
        String truncHash = fromHash != null ? fromHash.toShortBase64() : "";
        if (!TransportUtil.isValidPort(from.getPort()) || !_transport.isValid(fromIP)) {
            // Throttled: one per Session Request from a source that will keep sending.
            _log.warnThrottled("ssu-sessionreq-invalid-address",
                               "[SSU] Session Request from an invalid address/port -> Dropped" +
                               " * From: " + from);
            if (fromHash != null) {
                if (!isBanned) {
                   _banLogger.logBan(fromHash, from.toString(), "Invalid address/port in Session Request", 15*60*1000L);
                   _context.banlist().banlistRouter(fromHash, "Invalid address/port in Session Request", null, null, now + 15*60*1000L);
                   if (_log.shouldWarn()) {
                      _log.warn("[SSU] Banning [" + truncHash + "] for 15m -> Invalid address/port in Session Request");
                   }
                } else if (isBanned && _log.shouldInfo()) {
                        _log.infoThrottled("ssu-sessionreq-already-banned",
                                           "[SSU] Not banning [" + truncHash + "] -> Already in the blocklist");
                }
            }
            return;
        }
        boolean isNew = false;
        if (state == null) {
            if (isBlocklisted) {
                if (_log.shouldInfo()) {
                    _log.infoThrottled("ssu-sessionreq-blocklisted",
                                       "[SSU] Session Request from a blocklisted IP address -> Dropping it" +
                                       " * From: " + from);
                } else if (isBanned && _log.shouldInfo()) {
                        _log.infoThrottled("ssu-sessionreq-banned",
                                           "[SSU] Session Request from a banned Router -> Dropping it" +
                                           " * Peer: [" + truncHash + "]");
                }
                _context.statManager().addRateData("udp.establishBadIP", 1);
                if (!_context.commSystem().isInStrictCountry())
                    sendTerminationPacket(from, packet, REASON_BANNED);
                // else drop the packet
                return;
            }
            if (!_context.commSystem().isExemptIncoming(Addresses.toString(fromIP))) {
                // Tracked limitation: this is a global admission cap, not a
                // per-source one, so a spoofed source address buys an attacker
                // nothing but it also means a single flood from one address
                // can exhaust the budget for everyone. The spoofed packet is
                // also unattributed: it is dropped and answered with a
                // termination packet, but the source is not banned because the
                // address cannot be trusted. Closing this properly needs
                // per-source rate accounting that survives address rotation.
                if (!shouldAllowInboundEstablishment()) {
                    _log.infoThrottled("ssu-sessionreq-flood-drop",
                                       "[SSU] Dropping an inbound establishment from " + Addresses.toString(fromIP) +
                                       " -> Over the inbound connection limit");
                    _context.statManager().addRateData("udp.establishDropped", 1);
                    sendTerminationPacket(from, packet, REASON_LIMITS);
                    return;
                }
                synchronized (_inboundBans) {
                    Long exp = _inboundBans.get(from);
                    if (exp != null) {
                        if (exp.longValue() >= _context.clock().now()) {
                            // this is common, finally get a packet after the IES2 timeout
                            _log.infoThrottled("ssu-sessionreq-tempbanned",
                                               "[SSU] Session Request from a temporarily banned peer -> Dropping it" +
                                               " * From: " + from);
                             _context.statManager().addRateData("udp.establishBadIP", 1);
                             // use this code for a temp ban
                             sendTerminationPacket(from, packet, REASON_MSG1);
                             return;
                        }
                        // expired
                        _inboundBans.remove(from);
                    }
                }
                if (!_transport.allowConnection()) {
                    sendTerminationPacket(from, packet, REASON_LIMITS);
                    return;
                }
            }
            // Curve25519.eval rejects a low-order X25519 point with an
            // IllegalArgumentException, and five of those points pass the
            // transport's bit-255 check, so a peer can put one in its ephemeral
            // key and reach it here. Left uncaught it escapes to the packet
            // handler's catch-all, which prints an ERROR and a stack trace per
            // packet and counts nothing.
            try {
                state = new InboundEstablishState2(_context, _transport, packet);
            } catch (GeneralSecurityException | IllegalArgumentException gse) {
                if (from != null && !isPeerBanned(from)) {
                    // Debug, not warn: a peer sending an unparseable Session
                    // Request is remote junk, and udp.establishDropped trends it.
                    // The guard said shouldDebug() and called _log.warn(), so
                    // enabling debug attached a stack trace to every junk packet.
                    if (_log.shouldDebug())
                        _log.debug("[SSU] Corrupt Session or Token Request from " + from + " -> " +
                                   DataHelper.messageOf(gse), gse);
                }
                _context.statManager().addRateData("udp.establishDropped", 1);
                return;
            }

            _context.statManager().addRateData("udp.inboundConn", 1);

            InboundEstablishState oldState = _inboundStates.putIfAbsent(from, state);
            isNew = oldState == null;
            if (!isNew) {
                state = (InboundEstablishState2) oldState;
            }
        } else {
            // Low-order X25519 point - see the first-request site above. Without
            // this arm the state stays in the map until its own expiry.
            try {
                state.receiveSessionOrTokenRequestAfterRetry(packet);
            } catch (GeneralSecurityException | IllegalArgumentException gse) {
                if (state != null && !isPeerBanned(state)) {
                    // Debug, not warn - see the first-request site above.
                    if (_log.shouldDebug())
                        _log.debug("[SSU] Corrupt Session or Token Request after retry from " + state +
                                   " -> " + DataHelper.messageOf(gse), gse);
                }
                // state called fail()
                _inboundStates.remove(state.getRemoteHostId());
                return;
            }
        }

        if (_log.shouldDebug()) {
            if (isNew)
                _log.debug("[SSU] Received NEW Session/Token Request -> Router: " + state);
            else
                _log.debug("[SSU] Received DUPLICATE Session/Token Request -> Router: " + state);
        }
        notifyActivity();
    }

    /**
     * <p>Send a Retry packet with a termination code, for a rejection
     * of a session/token request. No InboundEstablishState2 required.
     * <p>
     * SSU 2 only.
     * The inbound packet was superficially validated for type, netID, and version,
     * so we have basic probing resistance.
     * The Retry packet encryption is low-cost, chacha only.
     * <p>
     * Rate limited to MAX_TERMINATIONS per peer every FAILSAFE_INTERVAL.
     *
     * @param to the peer's address to reject, ignored if null or banlisted
     * @param fromPacket header already decrypted, must be session or token request
     * @param terminationCode SSU2 reason code placed in the Retry packet
     * @since 0.9.57
     */
    private void sendTerminationPacket(RemoteHostId to, UDPPacket fromPacket, int terminationCode) {
        if (to != null && isPeerBanned(to)) {return;}
        if (to == null) {return;}

        int count = _terminationCounter.increment(to);
        if (count > MAX_TERMINATIONS) {
            // not everybody listens or backs off... Stop answering rather than
            // banlisting: the source address of a datagram is authenticated by
            // nothing, so this counter is not evidence to ban on. Six forged
            // TokenRequests would otherwise put any address the attacker chose
            // on the no-expiry blocklist of every router that received them.
            if (_log.shouldWarn()) {
                _log.warn(terminationLimitRow(MAX_TERMINATIONS, terminationPeerSegment(to), count,
                                              DataHelper.formatDuration(Establisher.FAILSAFE_INTERVAL)));
            }
            return;
        }
        // very basic validation that this is probably in response to a good packet.
        // we don't bother to decrypt the packet, even if it's only a token request
        if (_transport.isTooClose(to.getIP())) {return;}
        DatagramPacket pkt = fromPacket.getPacket();
        int len = pkt.getLength();
        if (len < MIN_LONG_DATA_LEN) {return;}
        int off = pkt.getOffset();
        byte[] data = pkt.getData();
        int type = data[off + TYPE_OFFSET] & 0xff;
        if (type == SSU2Util.SESSION_REQUEST_FLAG_BYTE && len < MIN_SESSION_REQUEST_LEN) {return;}
        long rcvConnID = DataHelper.fromLong8(data, off);
        long sendConnID = DataHelper.fromLong8(data, off + SRC_CONN_ID_OFFSET);
        if (rcvConnID == 0 || sendConnID == 0 || rcvConnID == sendConnID) {return;}
        String why = parseReason(terminationCode);
        if (_log.shouldWarn()) {
            // One row per reason and packet type per suppression window, not one per
            // packet - see terminationThrottleKey(). The suppressor's own tally says
            // how many the one row stands for.
            _log.warnThrottled(terminationThrottleKey(why, type),
                               terminationRow(why, type, to.toString()));
        }
        UDPPacket packet = _builder2.buildRetryPacket(to, pkt.getSocketAddress(), sendConnID, rcvConnID, 2, terminationCode);
        _transport.send(packet);
    }

    /**
     * <p>The row for answering a handshake packet we hold no session for with a
     * Retry carrying a termination code. The packet's type is named in words with
     * the byte beside it: the labeler this used stopped at type 8, so a Token
     * Request - a packet this router sends itself - printed as
     * {@code Unknown Payload Type: 10}, 528 times in 11h28m on a live router.
     *
     * @param reason the termination code in words, from {@link #parseReason(int)}
     * @param type the header type byte of the packet being answered, 0 to 255
     * @param peer the address being answered, as its record renders it
     * @return the row on two lines - the finding, then the packet and the peer
     * @since 0.9.72+
     */
    static String terminationRow(String reason, int type, String peer) {
        return "[SSU] Sending termination -> " + reason +
               "\n* Packet: " + SSU2Util.headerTypeLabel(type) + " * Peer: " + peer;
    }

    /**
     * <p>The suppression key for that row: one row per reason and packet type per
     * window, not one per packet.
     * <p>A per-address counter already caps what one peer can cause, but the volume
     * here is many addresses at once - 138 of these rows in 21 minutes from about a
     * hundred different peers, all of them the routine churn of a handshake answered
     * after its session was gone. Keying on the reason and the packet type collapses
     * that flood to one row per finding while keeping the two facts that separate
     * findings: a Token Request answered late is not the same event as a Hole Punch
     * from the same address, and neither is the same event as a different reason.
     *
     * @param reason the termination code in words, from {@link #parseReason(int)}
     * @param type the header type byte of the packet being answered, 0 to 255
     * @return the throttle key, never null
     * @since 0.9.72+
     */
    static String terminationThrottleKey(String reason, int type) {
        return "ssu2-termination-" + reason + '-' + type;
    }

    /**
     * <p>Got a SessionConfirmed, should only happen as part of an inbound establishment.
     * <p>
     * SSU 2 only.
     * @param state non-null
     * @param packet header decrypted only
     * @since 0.9.54
     */
    void receiveSessionConfirmed(InboundEstablishState2 state, UDPPacket packet) {
        if (state == null) return;
        if (state != null && isPeerBanned(state)) {
            _inboundStates.remove(state.getRemoteHostId());
            return;
        }

        // The stage the confirmation arrived in is read on the way in. The handler calls
        // fail() before it rethrows, so a stage read in the catch is the failed one for
        // every rejection, and the stage that made the confirmation corrupt - the only one
        // the segment is worth printing for - never reaches the row.
        InboundEstablishState.InboundState arrived = state.getState();
        try {state.receiveSessionConfirmed(packet);}
        catch (RuntimeException e) {
            if (state != null && !isPeerBanned(state)) {
                boolean holdOff = holdsOffEndpoint(e);
                if (isLocalPolicyReject(e)) {
                    logPolicyReject(state, e);
                } else {
                    if (_log.shouldWarn() && shouldLogCorruptConfirm(_context.clock().now())) {
                        long suppressed = takeCorruptConfirmSuppressed();
                        _log.warn(corruptConfirmRow(corruptConfirmOutcome(holdOff),
                                                    Log.suppressedTally(suppressed),
                                                    state.peerAndStage(arrived),
                                                    "Reason: " + corruptConfirmReason(e)));
                    }
                    // Track probing attempts, keyed on the bare address: the
                    // blocklist takes no port, and one tracker entry per port would
                    // let a probe flood outrun the tracker before it could ban.
                    RemoteHostId probe = state.getRemoteHostId();
                    if (probe.getIP() != null) {
                        _context.banlist().badPacket(Addresses.toString(probe.getIP()), null);
                    }
                }
                // The peer's RouterInfo has no address we could ever reach it on, so
                // the next handshake from that endpoint fails the same way. Refusing
                // the request outright, with the same map the expired handshakes use,
                // answers it with a termination instead of a SessionCreated we would
                // only take back - which is what makes the peer stop.
                if (holdOff) {
                    holdOffEndpoint(state.getRemoteHostId());
                }
            }
            _inboundStates.remove(state.getRemoteHostId());
            return;
        }

        InboundEstablishState.InboundState istate = state.getState();
        if (istate == IB_STATE_CONFIRMED_COMPLETELY || istate == IB_STATE_COMPLETE) {
            handleCompletelyEstablished(state); // we are done, go right to ps2
        } else { /* ignored */ } // more RI blocks to come; nothing to do yet

        notifyActivity();
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received SessionConfirmed -> Router: " + state);
        }
    }

    /**
     * <p>Got a SessionCreated (in response to our outbound SessionRequest)
     * <p>
     * SSU 2 only.
     *
     * @param state non-null
     * @param packet header decrypted only
     * @since 0.9.54
     */
    void receiveSessionCreated(OutboundEstablishState2 state, UDPPacket packet) {
        if (state == null) return;
        if (state != null && isPeerBanned(state)) {
            _outboundStates.remove(state.getRemoteHostId());
            return;
        }

        // A low-order X25519 point in the peer's ephemeral key reaches us as an
        // IllegalArgumentException - see ownEstablishFault() for the split between
        // that and a fault in our own state.
        try {state.receiveSessionCreated(packet);}
        catch (GeneralSecurityException | IllegalArgumentException gse) {
            if (ownEstablishFault(gse)) {
                // Our own state fault: reading the SessionCreated regenerates the
                // handshake, which needs the SSU2 static key out of the
                // RouterAddress we hold for this peer. That is not remote junk and
                // does not belong at debug.
                if (_log.shouldWarn())
                    _log.warn(Log.packRow("[SSU] SessionCreated could not be read -> " +
                                          "Dropping the handshake attempt",
                                          Log.errorSegment(gse)) + state);
            } else if (_log.shouldDebug() && !shouldSuppressException(gse)) {
                // Debug, not warn: remote junk on a path a peer can trigger per
                // packet. The guard said shouldDebug() and called _log.warn().
                _log.debug("[SSU] Corrupt SessionCreated -> Dropping the handshake attempt" +
                           state, gse);
            }
            _outboundStates.remove(state.getRemoteHostId());
            RouterIdentity rid = state.getRemoteIdentity();
            if (rid != null) _outboundByHash.remove(rid.calculateHash(), state);
            return;
        }

        notifyActivity();

        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received SessionCreated -> Continuing the handshake" + state);
        }
    }

    /**
     * <p>Got a Retry (in response to our outbound SessionRequest or TokenRequest)
     * <p>
     * SSU 2 only.
     * @param state the outbound attempt that our Retry went to, null if we sent none
     * @param packet header decrypted only, the Retry itself is parsed by the state
     * @since 0.9.54
     */
    void receiveRetry(OutboundEstablishState2 state, UDPPacket packet) {
        if (state == null) return;
        if (state != null && isPeerBanned(state)) {
            _outboundStates.remove(state.getRemoteHostId());
            return;
        }

        // A low-order X25519 point in the peer's ephemeral key reaches us as an
        // IllegalArgumentException - see ownEstablishFault() for the split between
        // that and a fault in our own state. This is the path where an address that
        // lost its SSU2 static key option between the Session Request and the Retry
        // shows up.
        try {state.receiveRetry(packet);}
        catch (GeneralSecurityException | IllegalArgumentException gse) {
            if (ownEstablishFault(gse)) {
                // Our own state fault: the Retry regenerates the handshake, which
                // needs the SSU2 static key out of the RouterAddress we hold for
                // this peer. That is not remote junk and does not belong at debug.
                if (_log.shouldWarn())
                    _log.warn(Log.packRow("[SSU] Retry could not be read -> Dropping the handshake attempt",
                                              Log.errorSegment(gse)) + state);
            } else if (_log.shouldDebug() && !shouldSuppressException(gse)) {
                _log.debug("[SSU] Corrupt Retry -> Dropping the handshake attempt" + state, gse);
            }
            _outboundStates.remove(state.getRemoteHostId());
            RouterIdentity rid = state.getRemoteIdentity();
            if (rid != null) _outboundByHash.remove(rid.calculateHash(), state);
            return;
        }

        notifyActivity();
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received Retry -> Continuing the handshake" +
                       "\n* Token: " + SSU2Util.hexId(state.getToken()) + state);
        }
    }

    /**
     * <p>Got a SessionDestroy on an established conn
     * <p>
     * SSU 2.
     *
     * @param from the sender, logged only - the authenticated state decides what to drop
     * @param state the established session to tear down
     * @since 0.8.1
     */
    void receiveSessionDestroy(RemoteHostId from, PeerState state) {
        if (_log.shouldDebug())
            _log.debug("Received SessionDestroy on established connection from " + from);
        _transport.dropPeer(state, false, "Received destroy message");
    }

    /**
     * <p>Got a SessionDestroy during outbound establish
     * <p>
     * SSU 2.
     *
     * @param from the sender, which keys the outbound state to abandon
     * @param state the outbound attempt being torn down
     * @since 0.8.1
     */
    void receiveSessionDestroy(RemoteHostId from, OutboundEstablishState state) {
        if (_log.shouldDebug())
            _log.debug("Received Outbound SessionDestroy from " + from);
        _outboundStates.remove(from);
        RouterIdentity rid = state.getRemoteIdentity();
        Hash peer = rid != null ? rid.calculateHash() : null;
        if (peer == null) return;
        _outboundByHash.remove(peer, state);
        _transport.dropPeer(peer, false, "Received destroy message during Outbound establish");
    }

    /**
     * <p>Got a SessionDestroy - maybe during an inbound establish?
     * <p>
     * A SessionDestroy received before a session exists is only informational:
     * there is no state to drop, and a peer that never completed an
     * establishment has nothing to tear down. The inbound establish is
     * abandoned by its own IES2 timeout rather than by this packet, which is
     * why there is no inbound-state lookup here.
     * <p>
     * As this packet was essentially unauthenticated (i.e. intro key, not session key)
     * we just log it as it could be spoofed.
     * <p>
     * SSU 2.
     *
     * @param from the unauthenticated sender, logged only as it may be spoofed
     * @since 0.8.1
     */
    void receiveSessionDestroy(RemoteHostId from) {
        if (_log.shouldWarn())
            _log.warn("Received unauthenticated SessionDestroy from " + from);
    }

    /**
     * <p>Is the peer on the blocklist or banlist?
     *
     * @param hostId the peer's address and hash to test
     * @return true if the peer's IP is blocklisted or its hash is banlisted
     * @since 0.9.68+
     */
    private boolean isPeerBanned(RemoteHostId hostId) {
        return isPeerBanned(hostId, "peer");
    }

    /**
     * <p>Is the peer on the blocklist or banlist?
     *
     * @param hostId the peer's address and hash to test
     * @param context what to call the peer in the log line naming the match
     * @return true if the peer's IP is blocklisted or its hash is banlisted
     * @since 0.9.68+
     */
    private boolean isPeerBanned(RemoteHostId hostId, String context) {
        try {
            byte[] ip = hostId.getIP();
            if (ip != null && _context.blocklist().isBlocklisted(ip)) {
                if (_log.shouldInfo()) {
                    _log.info("Ignoring " + context + " from blocklisted IP address " + Addresses.toString(ip));
                }
                return true;
            }
            Hash hash = hostId.getPeerHash();
            if (hash != null && _context.banlist().isBanlisted(hash)) {
                if (_log.shouldInfo()) {
                    _log.info("Ignoring " + context + " from banlisted peer [" + hash.toShortBase64() + "]");
                }
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * <p>Is the peer on the blocklist or banlist?
     *
     * @param state the inbound attempt whose peer to test
     * @return true if the peer's IP is blocklisted or its hash is banlisted
     * @since 0.9.68+
     */
    private boolean isPeerBanned(InboundEstablishState2 state) {
        return isPeerBanned(state.getRemoteHostId());
    }

    /**
     * <p>Is the peer on the blocklist or banlist?
     *
     * @param state the outbound attempt whose peer to test
     * @return true if the peer's IP is blocklisted or its hash is banlisted
     * @since 0.9.68+
     */
    private boolean isPeerBanned(OutboundEstablishState2 state) {
        return isPeerBanned(state.getRemoteHostId());
    }

    /**
     * <p>Move pending outbound messages from {@link #_queuedOutbound} into active
     * outbound establishment states, and drop the queues that hold nothing worth
     * establishing any more. This admits one peer at a time until the concurrency
     * limit is reached; the rest stay queued for the next pass.
     * <p>Every queue is examined, not only the ones that fit in the free slots: a
     * queue left behind by a full slot would otherwise keep its messages, and the
     * jobs waiting on them, until the transport shut down.
     * <p>No lock is taken - {@link #_queuedOutbound} is concurrent and
     * {@link #establish(OutNetMessage)} is called from many threads. It runs from
     * the Establisher loop, which is also what admits a queued peer as soon as a
     * slot frees.
     *
     * @return number of peers admitted from the queue
     */
    private int admitQueuedOutbound() {
        if (_queuedOutbound.isEmpty()) {
            return 0;
        }
        int admitted = 0;
        int max = getMaxConcurrentEstablish();
        Iterator<Map.Entry<RemoteHostId, LinkedBlockingQueue<OutNetMessage>>> iter =
            _queuedOutbound.entrySet().iterator();

        while (iter.hasNext()) {
            Map.Entry<RemoteHostId, LinkedBlockingQueue<OutNetMessage>> entry = iter.next();
            LinkedBlockingQueue<OutNetMessage> allQueued = entry.getValue();
            List<OutNetMessage> validMessages = new ArrayList<>();

            // Filter out expired messages
            long now = _context.clock().now();
            for (OutNetMessage msg : allQueued) {
                if (queuedMessageExpired(now, msg.getExpiration())) {
                    _transport.failed(msg, "Timed out in EstablishmentManager Outbound queue");
                } else {
                    validMessages.add(msg);
                }
            }

            if (validMessages.isEmpty()) {
                // Nothing left that anyone is still waiting for - the queue goes,
                // whether or not there was room to establish anything
                iter.remove();
                continue;
            }
            if (_outboundStates.size() >= max) {
                // No slot for this peer - leave the rest queued for the next pass
                continue;
            }
            iter.remove();
            // Re-establish each valid message
            for (OutNetMessage m : validMessages) {
                m.timestamp("No longer deferred - establishing...");
                establish(m, false);
            }
            admitted++;
        }
        return admitted;
    }

    /**
     * <p>Whether a message deferred in {@link #_queuedOutbound} has run out the
     * time its sender allowed. The fudge keeps a message whose clock reading
     * landed just past the expiration from being failed a fraction of a second
     * early.
     *
     * @param now the current time in ms
     * @param expiration the time the message stops being worth sending, in ms
     * @return true if the message should be failed rather than established
     * @since 0.9.72+
     */
    static boolean queuedMessageExpired(long now, long expiration) {
        return now - Router.CLOCK_FUDGE_FACTOR > expiration;
    }

    /** <p>Records that an establishment attempt happened. */
    private void notifyActivity() {
        synchronized (_activityLock) {
            _activity++;
            _activityLock.notifyAll();
        }
    }

    /**
     * <p>Ok, fully received, add it to the established cons and queue up a
     * netDb store to them.
     *
     * @param state the inbound attempt that just completed, an SSU2 state; only
     *              the first caller to claim it gets past the claim, and the
     *              others return without touching the session
     */
    private void handleCompletelyEstablished(InboundEstablishState state) {
        // Claimed in one step, not tested then completed: this runs from a packet
        // thread with no monitor at all, and from the Establisher inside the
        // state's monitor, and a duplicate SessionConfirmed reaching both means
        // the second one adds the peer over the first and destroys it.
        if (!state.claimCompletion()) return;

        RouterIdentity remote = state.getConfirmedIdentity();
        PeerState peer;
        InboundEstablishState2 state2 = (InboundEstablishState2) state;
        peer = state2.getPeerState();
        if (peer == null) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Inbound established but no PeerState for " + state);}
            return;
        }

        if (_log.shouldDebug())
            _log.debug("Inbound SSU handle successfully established to [" + peer.getRemotePeer().toShortBase64() + "]\n* " + state);

        _transport.addRemotePeerState(peer);
        boolean isIPv6 = state.getSentIP().length == 16;
        _transport.inboundConnectionReceived(isIPv6);
        _transport.setIP(remote.calculateHash(), state.getSentIP());
        long ibLifetime = state.getLifetime();
        _context.statManager().addRateData("udp.inboundEstablishTime", ibLifetime);
        if (ibLifetime >= SLOW_ESTABLISH_MS) {
            _context.statManager().addRateData("udp.inboundEstablishSlow", ibLifetime);
        }
        sendInboundComplete(peer);
        OutNetMessage msg;
        while ((msg = state.getNextQueuedMessage()) != null) {
            if (_context.clock().now() - Router.CLOCK_FUDGE_FACTOR > msg.getExpiration()) {
                msg.timestamp("took too long but established...");
                _transport.failed(msg, "Took too long to establish, but it was established");
            } else {
                msg.timestamp("session fully established and sent");
                _transport.send(msg);
            }
        }
        state.complete();
    }

    /**
     * <p>Send our info immediately, bundled with the ACK of packet 0.
     * <p>
     * The two messages share a packet, so this stays separate from
     * sendAck0() rather than being folded into it: sendAck0() may run before
     * the PeerState exists, and only this path needs the peer's RouterInfo.
     *
     * @param peer the newly established peer to send our RouterInfo to
     */
    private void sendInboundComplete(PeerState peer) {
        if (_log.shouldDebug()) {_log.debug("Completing initial handshake with " + peer);}
        // SSU 2 uses an ACK of packet 0

        Hash hash = peer.getRemotePeer();
        if ((hash != null) && (!_context.banlist().isBanlisted(hash)) && (!_transport.isUnreachable(hash))) {
            // bundle the two messages together for efficiency
            DatabaseStoreMessage dbsm = getOurInfo();
            _transport.send(dbsm, peer);
        }
    }

    /**
     * <p>Ok, fully received, add it to the established cons and send any
     * queued messages.
     *
     * @param state the outbound attempt that just completed, an SSU2 state
     * @return the new PeerState, or null if the state has no remote identity
     */
    private PeerState handleCompletelyEstablished(OutboundEstablishState state) {
        if (state.complete()) {
            RouterIdentity rem = state.getRemoteIdentity();
            if (rem != null) {return _transport.getPeerState(rem.getHash());}
        }

        long now = _context.clock().now();
        RouterIdentity remote = state.getRemoteIdentity();
        if (remote == null) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Outbound established but no remote identity for " + state);}
            return null;
        }
        // only if == state
        RemoteHostId claimed = state.getClaimedAddress();
        if (claimed != null) {_outboundByClaimedAddress.remove(claimed, state);}
        _outboundByHash.remove(remote.calculateHash(), state);
        OutboundEstablishState2 state2 = (OutboundEstablishState2) state;
        // OES2 sets PS2 MTU
        PeerState peer = state2.getPeerState();
        peer.setTheyRelayToUsAs(state.getReceivedRelayTag());

        if (_log.shouldDebug()) {
            _log.debug("Outbound SSU handle successfully established to [" +
                       peer.getRemotePeer().toShortBase64() + "]\n* " + state);
        }

        _transport.addRemotePeerState(peer);
        _transport.setIP(remote.calculateHash(), state.getSentIP());

        long obLifetime = state.getLifetime(now);
        _context.statManager().addRateData("udp.outboundEstablishTime", obLifetime);
        if (obLifetime >= SLOW_ESTABLISH_MS) {
            _context.statManager().addRateData("udp.outboundEstablishSlow", obLifetime);
        }
        DatabaseStoreMessage dbsm = null;

        List<OutNetMessage> msgs = new ArrayList<>(8);
        OutNetMessage msg;
        while ((msg = state.getNextQueuedMessage()) != null) {
            if (now - Router.CLOCK_FUDGE_FACTOR > msg.getExpiration()) {
                msg.timestamp("took too long but established...");
                _transport.failed(msg, "Took too long to establish, but it was established");
            } else {
                msg.timestamp("session fully established and sent");
                msgs.add(msg);
            }
        }
        _transport.send(dbsm, msgs, peer);
        return peer;
    }

    /**
     * <p>A database store message with our router info.
     * @return non-null
     * @since 0.9.24 split from sendOurInfo(), public since 0.9.55 for UDPTransport
     */
    public DatabaseStoreMessage getOurInfo() {
        DatabaseStoreMessage m = new DatabaseStoreMessage(_context);
        m.setEntry(_context.router().getRouterInfo());
        m.setMessageExpiration(_context.clock().now() + DATA_MESSAGE_TIMEOUT.get());
        return m;
    }

    /** <p>The relay tag is a 4-byte field in the protocol. */
    public static final long MAX_TAG_VALUE = 0xFFFFFFFFL;

    /**
     * <p>This handles both initial send and retransmission of Session Created,
     * and, for SSU2, send of Retry.
     * Retry is never retransmitted except in response to a retransmitted Token Request.
     * <p>
     * This may be called more than once.
     * <p>
     * Caller must synch on state.
     *
     * @param state the inbound attempt to answer, an SSU2 state whose current
     *              inbound state selects which packet is sent
     */
    private void sendCreated(InboundEstablishState state) {
        UDPPacket pkt;
        InboundEstablishState2 state2 = (InboundEstablishState2) state;
        InboundEstablishState.InboundState istate = state2.getState();
        switch (istate) {
            case IB_STATE_CREATED_SENT:
                if (_log.shouldInfo())
                    _log.info("[SSU] ResendSessionCreated packet sent to: " + state);
                // if already sent, get from the state to retx
                pkt = state2.getRetransmitSessionCreatedPacket();
                break;

              case IB_STATE_REQUEST_RECEIVED:
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending SessionCreated to: " + state);
                pkt = _builder2.buildSessionCreatedPacket(state2);
                break;

              case IB_STATE_TOKEN_REQUEST_RECEIVED:
              case IB_STATE_REQUEST_BAD_TOKEN_RECEIVED:
              case IB_STATE_RETRY_SENT:     // got a retransmitted token request
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending Retry to: " + state);
                pkt = _builder2.buildRetryPacket(state2, 0);
                break;

              default:
                if (_log.shouldWarn())
                    _log.warn("[SSU] Unhandled introduction state -> Dropping the handshake"
                              + " * State: " + istate + " * Peer: " + peerTag(state.getRemoteHostId()));
                return;
        }

        if (pkt == null) {
            if (_log.shouldWarn())
                _log.warn("[SSU] Introduction failed -> Peer sent an invalid IP address"
                          + " * Peer: " + peerTag(state.getRemoteHostId()));
            _inboundStates.remove(state.getRemoteHostId());
            state.fail();
            // Nothing else fails what was queued behind the reply that never got
            // built: the expiry drain only runs for states still in the map
            failQueued(state::getNextQueuedMessage, "Failed to build the handshake reply");
            return;
        }
        _transport.send(pkt);
        // PacketBuilder2 told the state
    }

    /**
     * <p>Fails every message an establishment attempt was holding. An attempt
     * that ends without its answer has no session for those messages to go out
     * on, and once the attempt is out of the map no later pass looks at it again,
     * so the job that offered each one would wait for nothing at all.
     *
     * @param next the attempt's queued-message poller, called until it returns null
     * @param reason the reason given to each failed message
     * @since 0.9.72+
     */
    private void failQueued(Supplier<OutNetMessage> next, String reason) {
        OutNetMessage msg;
        while ((msg = next.get()) != null) {
            _transport.failed(msg, reason);
        }
    }

    /**
     * <p>This handles both initial send and retransmission of SessionRequest,
     * and, for SSU2, initial send and retransmission of Token Request.
     * <p>
     * This may be called more than once.
     * <p>
     * Caller must synch on state.
     *
     * @param state the outbound attempt to drive, an SSU2 state whose current
     *              outbound state selects whether a Token Request or a Session
     *              Request is sent
     */
    private void sendRequest(OutboundEstablishState state) {
        UDPPacket packet;

            OutboundEstablishState2 state2 = (OutboundEstablishState2) state;
            OutboundEstablishState.OutboundState ostate = state2.getState();
            switch (ostate) {
              case OB_STATE_REQUEST_SENT:
              case OB_STATE_REQUEST_SENT_NEW_TOKEN:
                if (_log.shouldInfo())
                    _log.info("[SSU] Resending Session Request packet to: " + state);
                // if already sent, get from the state to retx
                packet = state2.getRetransmitSessionRequestPacket();
                break;

              case OB_STATE_NEEDS_TOKEN:
              case OB_STATE_TOKEN_REQUEST_SENT:
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending Token Request to: " + state);
                packet = _builder2.buildTokenRequestPacket(state2);
                break;

              case OB_STATE_UNKNOWN:
              case OB_STATE_RETRY_RECEIVED:
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending Session Request to: " + state);
                packet = _builder2.buildSessionRequestPacket(state2);
                break;

              case OB_STATE_INTRODUCED:
                if (_log.shouldDebug())
                    _log.debug("[SSU] Sending Session Request after introduction to: " + state);
                packet = _builder2.buildSessionRequestPacket(state2);
                break;

              default:
                if (_log.shouldWarn())
                    _log.warn("[SSU] Unhandled state " + ostate + " on " + state);
                return;
            }

        if (packet != null) {
            _transport.send(packet);
        } else {
            if (_log.shouldWarn())
                _log.warn("[SSU] Unable to build a Session Request packet for: " + state);
        }
        // PacketBuilder2 told the state
    }

    /**
     * <p>Send RelayRequests to multiple introducers.
     * This may be called multiple times, it sets the nonce the first time only
     * Caller should probably synch on state.
     * <p>
     * SSU 2.
     *
     * @param state the outbound state to walk through the introducers of; must be
     * an {@link OutboundEstablishState2} with at least one valid v2
     * introducer
     */
    void handlePendingIntro(OutboundEstablishState state) {
        long nonce = state.getIntroNonce();
        if (nonce < 0) {
            OutboundEstablishState old;
            do {
                nonce = _context.random().nextLong(MAX_NONCE);
                old = _liveIntroductions.putIfAbsent(Long.valueOf(nonce), state);
            } while (old != null);
            state.setIntroNonce(nonce);
        }

        // walk through the state machine for each SSU2 introducer
        OutboundEstablishState2 state2 = (OutboundEstablishState2) state;
        // establish() above ensured there is at least one valid v2 introducer
        // Look for a connected peer, if found, use the first one only.
        UDPAddress addr = state.getRemoteAddress();
        int count = addr.getIntroducerCount();
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            if (h != null) {
                PeerState bob = null;
                OutboundEstablishState2.IntroState istate = state2.getIntroState(h);
                if (istate == INTRO_STATE_INIT || istate == INTRO_STATE_CONNECTING || istate == INTRO_STATE_CONNECTED) {
                    bob = _transport.getPeerState(h);
                    istate = nextIntroStateforPeerCheck(istate, bob != null);
                    if (state2.getIntroState(h) != istate)
                        state2.setIntroState(h, istate);
                }
                if (bob != null && istate == INTRO_STATE_CONNECTED) {
                    if (_log.shouldDebug())
                        _log.debug("[SSU] Found connected Introducer " + bob + " for " + state);
                    long tag = addr.getIntroducerTag(i);
                    boolean ok = sendRelayRequest(tag, (PeerState2) bob, state);
                    // this transitions the state
                    if (ok)
                        state2.introSent(h);
                    else
                        state2.setIntroState(h, INTRO_STATE_DISCONNECTED);
                    return;
                }
            }
        }
        // Otherwise, look for ones we already have RIs for, attempt to connect to each.
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            if (h != null) {
                RouterInfo bob = null;
                OutboundEstablishState2.IntroState istate = state2.getIntroState(h);
                OutboundEstablishState2.IntroState oldState = istate;
                if (istate == INTRO_STATE_INIT || istate == INTRO_STATE_LOOKUP_SENT || istate == INTRO_STATE_HAS_RI) {
                    bob = _context.netDb().lookupRouterInfoLocally(h);
                    istate = nextIntroStateforLocalLookup(istate, bob != null);
                }
                if (bob != null && istate == INTRO_STATE_HAS_RI) {
                    List<RouterAddress> addrs = _transport.getTargetAddresses(bob);
                    for (RouterAddress ra : addrs) {
                        byte[] ip = ra.getIP();
                        int port = ra.getPort();
                        if (!isUsableUDPAddress(ip, port))
                            continue;
                        RemoteHostId rhid = new RemoteHostId(ip, port);
                        OutboundEstablishState oes = _outboundStates.get(rhid);
                        if (oes != null) {
                            if (_log.shouldDebug())
                                _log.debug("[SSU] Awaiting pending connection to Introducer " + oes + " for " + state);
                            // The connection is in flight, not finished. Left at HAS_RI,
                            // the rejection below would drop this introducer and the
                            // pass would expire the whole establishment.
                            istate = INTRO_STATE_CONNECTING;
                            break;
                        }
                        int version = _transport.getSSUVersion(ra);
                        if (SSU2Util.isSupportedVersion(version)) {
                            if (_log.shouldDebug())
                                _log.debug("[SSU] Connecting to Introducer " + bob + " for " + state);
                            // arbitrary message because we have no way to connect for no reason
                            DatabaseLookupMessage dlm = new DatabaseLookupMessage(_context);
                            dlm.setSearchKey(h);
                            dlm.setSearchType(DatabaseLookupMessage.Type.RI);
                            long now = _context.clock().now();
                            dlm.setMessageExpiration(now + 10*1000);
                            dlm.setFrom(_context.routerHash());
                            OutNetMessage m = new OutNetMessage(_context, dlm, now + 10*1000, OutNetMessage.PRIORITY_MY_NETDB_LOOKUP, bob);
                            establish(m);
                            istate = INTRO_STATE_CONNECTING;
                            // for now, just wait until this method is called again,
                            // hopefully somebody has connected
                            break;
                        }
                    }
                }
                // if we didn't try to connect, it must have had a bad RI
                if (istate == INTRO_STATE_HAS_RI)
                    istate = INTRO_STATE_REJECTED;
                if (oldState != istate) {state2.setIntroState(h, istate);}
            }
        }
        // Otherwise, look up the RIs first.
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            if (h != null) {
                OutboundEstablishState2.IntroState istate = state2.getIntroState(h);
                if (istate == INTRO_STATE_INIT) {
                    if (_log.shouldDebug())
                        _log.debug("[SSU] Looking up Introducer [" + h.toShortBase64() + "] for " + state);
                    istate = INTRO_STATE_LOOKUP_SENT;
                    state2.setIntroState(h, istate);
                    // No success job: the reply is handled by the next
                    // rescan pass, which re-reads the introducer state and
                    // picks up a RouterInfo that has since arrived. The lookup
                    // itself is fire-and-forget, and it does not start the
                    // introduction deadline - only a relay request has one. The
                    // lookup keeps the network's own timeout because its result
                    // is shared: the next attempt at this peer, or another peer
                    // behind the same introducer, reads the same RouterInfo.
                    _context.netDb().lookupRouterInfo(h, null, null, 10*1000L);
                }
            }
        }
        // Anything still in flight - a lookup just sent, a connection just
        // started, a relay request awaiting its answer - means the introduction
        // is progressing, not finished. Expiring here threw away the connection
        // started a moment ago and marked the peer unreachable for it.
        if (introductionInFlight(state2, addr))
            state.introductionPending();
        else {
            if (_log.shouldDebug()) {_log.debug("[SSU] No valid Introducers for " + state);}
            processExpired(state);
        }
    }

    /**
     * <p>Is an introduction to this peer still being set up, in the sense that some
     * introducer is in a state a later pass acts on - a RouterInfo lookup we have
     * sent, a RouterInfo we hold but have not connected to yet, a connection in
     * flight, a session we have, a relay request awaiting its response, or an
     * introduction the introducer has accepted and not finished?
     * <p>
     * The alternative is to expire the establishment, which fails every queued
     * message and marks the peer unreachable, so a lookup or a connection that
     * simply has not landed yet must not read as a rejection.
     *
     * @param istate the per-introducer state to test
     * @return true if work is outstanding for that introducer
     * @since 0.9.72+
     */
    static boolean isIntroInFlight(OutboundEstablishState2.IntroState istate) {
        return istate == INTRO_STATE_LOOKUP_SENT || istate == INTRO_STATE_HAS_RI ||
               istate == INTRO_STATE_CONNECTING || istate == INTRO_STATE_CONNECTED ||
               istate == INTRO_STATE_RELAY_REQUEST_SENT || istate == INTRO_STATE_RELAY_CHARLIE_ACCEPTED;
    }

    /**
     * <p>Is any introducer named in Charlie's address still in flight?
     *
     * @param state2 the outbound state, whose per-introducer states are read
     * @param addr Charlie's address, whose introducer list is walked
     * @return true if any introducer has outstanding work
     * @since 0.9.72+
     */
    static boolean introductionInFlight(OutboundEstablishState2 state2, UDPAddress addr) {
        int count = addr.getIntroducerCount();
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            if (h != null && isIntroInFlight(state2.getIntroState(h)))
                return true;
        }
        return false;
    }

    /**
     * <p>We are Alice, send a RelayRequest to Bob.
     * <p>
     * SSU 2 only.
     *
     * @param tag the per-tunnel introducer tag taken from Charlie's address
     *            entry, echoed in the signed request data
     * @param bob the already-connected introducer's session to ask
     * @param charlie must be SSU2
     * @return true if the RelayRequest was queued; false if we have no address to
     *         send from or the payload could not be signed or written
     * @since 0.9.55
     */
    private boolean sendRelayRequest(long tag, PeerState2 bob, OutboundEstablishState charlie) {
        // pick our IP based on what address we're connecting to
        UDPAddress cra = charlie.getRemoteAddress();
        RouterAddress ourra;
        if (cra.isIPv6()) {
            ourra = _transport.getCurrentExternalAddress(true);
            if (ourra == null) {ourra = _transport.getCurrentExternalAddress(false);}
        } else {ourra = _transport.getCurrentExternalAddress(false);}
        if (ourra == null) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Building the relay request failed -> No external address");}
            return false;
        }
        byte[] ourIP = ourra.getIP();
        if (ourIP == null) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Building the relay request failed -> No IP in the external address");}
            return false;
        }
        // Bob should already have our RI, especially if we just connected; we do not resend it here.
        // Charlie has to reach us on the port we are seen from, not the local
        // socket port, and it can differ per family - see advertisedPort().
        int ourPort = _transport.advertisedPort(ourra, ourIP.length == 16);
        byte[] data = SSU2Util.createRelayRequestData(_context, bob.getRemotePeer(), charlie.getRemoteIdentity().getHash(),
                                                      charlie.getIntroNonce(), tag, ourIP, ourPort,
                                                      _context.keyManager().getSigningPrivateKey());
        if (data == null) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Signature failure (no data)");}
            return false;
        }
        UDPPacket packet;
        try {packet = _builder2.buildRelayRequest(data, bob);}
        catch (IOException ioe) {return false;}
        if (_log.shouldDebug()) {_log.debug("[SSU] Sending RelayRequest to " + bob + " for " + charlie);}
        _transport.send(packet);
        bob.setLastSendTime(_context.clock().now());
        return true;
    }

    /**
     * <p>We are Alice, we sent a RelayRequest to Bob and got a RelayResponse back.
     * Time and version already checked by caller.
     * <p>
     * SSU 2 only.
     *
     * @param bob the introducer's established session, we are answering its relay
     * @param nonce matches the live introduction we sent, keys the pending outbound state
     * @param code 0 if Charlie accepted, 1-63 if the introducer rejected, 64+ if Charlie rejected
     * @param data including nonce, including token if code == 0
     * @since 0.9.55
     */
    void receiveRelayResponse(PeerState2 bob, long nonce, int code, byte[] data) {
        // don't remove unless rejected by charlie - an accepted introduction is
        // spent by the HolePunch that proves the endpoint, not by this answer,
        // and a bob rejection leaves the attempt alive for another introducer,
        // see endsIntroduction()
        OutboundEstablishState charlie;
        Long lnonce = Long.valueOf(nonce);
        if (endsIntroduction(code)) {charlie = _liveIntroductions.remove(lnonce);}
        else {charlie = _liveIntroductions.get(lnonce);}
        if (charlie == null) {
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Duplicate or unknown RelayResponse: " + nonce);
            }
            return; // already established, or we were Bob and got a dup from Charlie
        }
        OutboundEstablishState2 charlie2 = (OutboundEstablishState2) charlie;
        long token;
        if (code == 0) {
            token = SSU2Util.getRelayResponseToken(data);
            data = SSU2Util.trimRelayResponseToken(data);
        } else {token = 0;}
        Hash bobHash = bob.getRemotePeer();
        Hash charlieHash = charlie.getRemoteIdentity().getHash();
        RouterInfo charlieRI = _context.netDb().lookupRouterInfoLocally(charlieHash);
        Hash signer;
        if (isBobRelayReject(code)) {signer = bobHash;}
        else {signer = charlieHash;}
        OutboundEstablishState2.IntroState istate = relayResponseIntroState(code);
        RouterInfo signerRI = _context.netDb().lookupRouterInfoLocally(signer);
        if (signerRI != null) {
            // validate signed data
            SigningPublicKey spk = signerRI.getIdentity().getSigningPublicKey();
            if (!SSU2Util.validateSig(_context, SSU2Util.RELAY_RESPONSE_PROLOGUE,
                                     bobHash, null, data, spk)) {
                if (_log.shouldWarn()) {
                    // The signer by hash, not by its RouterInfo: toString() is a
                    // multi-line block and the finding would land on its last line.
                    _log.warn("[SSU] RelayResponse signature failed -> Rejecting it" +
                              " * Signer: [" + signer.toShortBase64() + "]" +
                              "\n* Reason: " + parseReason(code));
                }
                istate = INTRO_STATE_FAILED;
                charlie2.setIntroState(bobHash, istate);
                charlie.fail();
                return;
            }
        } else {
            if (_log.shouldWarn()) {
                // A full digest is 43 characters of base64 the log viewer cannot link;
                // the bracketed 6-character form is what it parses as a router.
                _log.warn("[SSU] RelayResponse from an unknown router -> Dropping it" +
                          " * Signer: [" + signer.toShortBase64() + "]");
            }
            return;
        }
        if (code == 0) {
            int iplen = SSU2Util.getRelayDataAddrLen(data);
            if (!SSU2Util.isValidRelayDataAddrLen(iplen)) {
                if (_log.shouldWarn()) {
                    // The peer by hash, not the state object: its toString() is a
                    // multi-line block and the length would land on its last line.
                    _log.warn("[SSU] RelayResponse has a bad address length -> Failing the session" +
                              "\n* Address length: " + iplen + " bytes" +
                              " * Peer: [" + charlieHash.toShortBase64() + "]");
                }
                istate = INTRO_STATE_FAILED;
                charlie2.setIntroState(bobHash, istate);
                charlie.fail();
                return;
            }
            int port = SSU2Util.getRelayDataPort(data);
            byte[] ip = SSU2Util.getRelayDataIP(data, iplen);
            // validate
            if (isBadRelayDataAddress(TransportUtil.isValidPort(port),
                                      _transport.isValid(ip),
                                      _transport.isTooClose(ip),
                                      DataHelper.eq(ip, bob.getRemoteIP()),
                                      _context.blocklist().isBlocklisted(ip))) {
                if (_log.shouldWarn()) {
                    // A ban follows, so the warning is the operator's signal.
                    // The peer is named by hash, not by its state object: that
                    // toString() is a multi-line block, and "for 1h -> ..." was
                    // glued onto its last line.
                    _log.warn("[SSU] Banning [" + charlieHash.toShortBase64() +
                              "] -> Bad Introduction data in RelayResponse"
                              + " * Address: " + Addresses.toString(ip, port));
                }
                istate = INTRO_STATE_FAILED;
                charlie2.setIntroState(bobHash, istate);
                _context.statManager().addRateData("udp.relayBadIP", 1);
                _banLogger.logBan(charlieHash, Addresses.toString(ip, port), "Bad Introduction data", 60*60*1000L, charlieRI);
                _context.banlist().banlistRouter(charlieHash, "Bad Introduction data", null, null, _context.clock().now() + 60*60*1000L);
                charlie.fail();
                return;
            }
            if (_log.shouldDebug()) {
                _log.debug("Received RelayResponse from " + charlie + " - they are on " + Addresses.toString(ip, port));
            }
            if (charlieRI == null) {
                // Debug: it may show up later, and the caller retries.
                if (_log.shouldDebug()) {_log.debug("[SSU] Charlie's RouterInfo not found for " + charlie);}
                charlie2.setIntroState(bobHash, istate);
                // maybe it will show up later
                return;
            }
            synchronized (charlie) {
                RemoteHostId oldId = charlie.getRemoteHostId();
                if (oldId.getIP() == null) {
                    // relay response before hole punch
                    ((OutboundEstablishState2) charlie).introduced(ip, port, token);
                    RemoteHostId newId = charlie.getRemoteHostId();
                    addOutboundToken(newId, token, _context.clock().now() + 10*1000);
                    // Swap out the RemoteHostId the state is indexed under.
                    // It was a Hash, change it to a IP/port.
                    // Remove the entry in the byClaimedAddress map as it's now in main map.
                    // Add an entry in the byHash map so additional OB pkts can find it.
                    _outboundByHash.put(charlieHash, charlie);
                    RemoteHostId claimed = charlie.getClaimedAddress();
                    if (!oldId.equals(newId)) {
                        _outboundStates.remove(oldId);
                        _outboundStates.put(newId, charlie);
                        if (_log.shouldLog(Log.INFO)) {
                            _log.info("[SSU] RelayResponse replaced " + oldId + " with " + newId + ", claimed address was " + claimed);
                        }
                    }
                    // the map is keyed by the address Charlie claimed, not by the
                    // id the attempt was keyed by before the switch
                    if (claimed != null) {_outboundByClaimedAddress.remove(claimed, charlie);} // only if == state
                }
                // Tracked limitation: the IP/port Charlie claims is not compared
                // against the address the HolePunch actually came from. Charlie
                // is reached through Bob's relay, so the two addresses are
                // legitimately different and the comparison would reject valid
                // relays; the claimed address is only used as a map key below.
            }
            charlie2.setIntroState(bobHash, istate);
            notifyActivity();
        } else if (code >= 64) {
            // that's it
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Received RelayResponse rejection (" + parseReason(code) + ") from Charlie " + charlie);
            }
            charlie2.setIntroState(bobHash, istate);
            if (code == RELAY_REJECT_CHARLIE_BANNED) {
                _banLogger.logBan(charlieHash, _context, "They banned us", 60*60*1000L);
                _context.banlist().banlistRouter(charlieHash, "They banned us", null, null, _context.clock().now() + 60*60*1000L);
            }
            charlie.fail();
            _liveIntroductions.remove(lnonce);
        } else {
            // don't give up, maybe more bobs out there.
            // Tracked limitation: rejections are not counted per Bob, so
            // there is no backoff or give-up based on how many Bobs refused.
            // The state is retried on the next rescan pass instead.
            if (_log.shouldDebug()) {
                _log.debug("[SSU] Received RelayResponse rejection (" + parseReason(code) + ") from Bob " + bob);
            }
            charlie2.setIntroState(bobHash, istate);
            notifyActivity();
        }
    }

    /**
     * <p>Called from PacketHandler.
     * Accelerate response to RelayResponse if we haven't sent it yet.
     * <p>
     * SSU 2 only.
     *
     * @param id non-null
     * @param packet header already decrypted
     * @since 0.9.55
     */
    void receiveHolePunch(RemoteHostId id, UDPPacket packet) {
        DatagramPacket pkt = packet.getPacket();
        int off = pkt.getOffset();
        int len = pkt.getLength();
        byte[] data = pkt.getData();
        long rcvConnID = DataHelper.fromLong8(data, off);
        int type = data[off + TYPE_OFFSET] & 0xff;
        if (type != HOLE_PUNCH_FLAG_BYTE) {return;}
        byte[] introKey = _transport.getSSU2StaticIntroKey();
        ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
        chacha.initializeKey(introKey, 0);
        long n = DataHelper.fromLong(data, off + PKT_NUM_OFFSET, 4);
        chacha.setNonce(n);
        HPCallback cb = new HPCallback(id, _log);
        long now = _context.clock().now();
        long nonce;
        try {
            // decrypt in-place
            chacha.decryptWithAd(data, off, LONG_HEADER_SIZE,
                                 data, off + LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE, len - LONG_HEADER_SIZE);
            int payloadLen = len - (LONG_HEADER_SIZE + MAC_LEN);
            SSU2Payload.processPayload(_context, cb, data, off + LONG_HEADER_SIZE, payloadLen, false, null);
            if (!isValidHolePunchResponse(cb, rcvConnID, now, id)) {return;}
            nonce = DataHelper.fromLong(cb._respData, 0, 4);
            // check signature below
        } catch (Exception e) {
            if (_log.shouldDebug() && !shouldSuppressException(e)) {
                // Debug, not warn: an unparseable HolePunch response is remote
                // junk, triggerable per packet, and the frames are our own
                // receive path.
                _log.debug("[SSU] Unparseable HolePunch packet from " + id + " -> Dropping it, " + len +
                           " bytes, " + DataHelper.messageOf(e), e);
            }
            return;
        } finally {chacha.destroy();}

        OutboundEstablishState state = findHolePunchState(id, nonce);
        if (state == null) {return;}
        OutboundEstablishState2 state2 = (OutboundEstablishState2) state;
        byte[] signedData = verifyIntroducerSignature(state, state2, cb);
        if (signedData == null) {return;}
        int port = validateHolePunchAddress(state, id, signedData);
        if (port < 0) {return;}
        // The introduction is spent here, not at the lookup: the ChaChaPoly tag
        // on a HolePunch is keyed by a key we publish, so until the introducer's
        // signature has been checked, a spoofed punch carrying a guessed nonce
        // would have deleted the live introduction and left Charlie's real one
        // nowhere to land.
        _liveIntroductions.remove(Long.valueOf(nonce), state);
        long token = SSU2Util.getRelayResponseToken(cb._respData);
        updateHolePunchState(state, state2, signedData, port, now, token);
    }

    /**
     * <p>Not a protocol code: what the hole-punch callback holds when the HolePunch
     * payload never carried a RelayResponse block at all, so there is no
     * peer-supplied reason to report.
     */
    static final int RESP_CODE_NONE = 999;

    /**
     * <p>Why a HolePunch response was refused, in words a console reader can act on -
     * the introducer's own reason, or the fact that the payload carried none.
     *
     * @param code the response code from the RelayResponse block, or
     *             {@link #RESP_CODE_NONE} when no block was present
     * @return the reason, never null
     * @since 0.9.72+
     */
    static String holePunchReason(int code) {
        if (code == RESP_CODE_NONE)
            return "No relay response in the payload (999)";
        return SSU2Util.relayCodeLabel(code);
    }

    /**
     * <p>Validate the decrypted HolePunch payload: response code, clock skew,
     * the nonce echoing the receiving connection ID, the response time, and
     * the version.
     *
     * @param cb payload callback results
     * @param rcvConnID connection ID this packet was sent to
     * @param now the packet receipt time in milliseconds
     * @param id the {@link RemoteHostId} of the sending peer
     * @return true if all checks pass
     */
    private boolean isValidHolePunchResponse(HPCallback cb, long rcvConnID, long now, RemoteHostId id) {
        if (cb._respCode != SSU2Util.RELAY_ACCEPT) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Hole Punch rejected -> " + holePunchReason(cb._respCode));}
            return false;
        }
        long skew = cb._timeReceived - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            if (_log.shouldWarn())
                _log.warn(SSU2Util.skewRow("Hole punch", "Discarding the punch", skew,
                                          "Address: " + id));
            return false;
        }
        long nonce = DataHelper.fromLong(cb._respData, 0, 4);
        if (nonce != (rcvConnID & 0xFFFFFFFFL) ||
            nonce != ((rcvConnID >> 32) & 0xFFFFFFFFL)) {
            if (_log.shouldWarn()) {_log.warn("[SSU] BAD nonce in HolePunch from " + id);}
            return false;
        }
        long time = DataHelper.fromLong(cb._respData, 4, 4) * 1000;
        skew = time - now;
        if (skew > MAX_SKEW || skew < 0 - MAX_SKEW) {
            if (_log.shouldWarn())
                _log.warn(SSU2Util.skewRow("Hole punch", "Discarding the punch", skew,
                                          "Address: " + id));
            return false;
        }
        int ver = cb._respData[8] & 0xff;
        if (ver != 2) {
            if (_log.shouldWarn()) {_log.warn("[SSU] BAD HolePunch version (" + ver + ") from " + id);}
            return false;
        }
        return true;
    }

    /**
     * <p>Find the outbound establish state this HolePunch belongs to, without
     * consuming the introduction - the caller removes it once the punch is
     * authenticated.
     *
     * @param id the {@link RemoteHostId} of the sending peer
     * @param nonce the nonce from the validated response
     * @return the state, or null if unknown
     */
    private OutboundEstablishState findHolePunchState(RemoteHostId id, long nonce) {
        OutboundEstablishState state = findIntroduction(_outboundStates, _liveIntroductions, id, nonce);
        if (state == null) {
            if (_log.shouldInfo()) {_log.info("[SSU] No state found for SSU2 HolePunch from " + id);}
            return null;
        }
        if (_outboundStates.get(id) == state) {
            if (_log.shouldInfo()) {_log.info("[SSU] HolePunch after RelayResponse from " + state);}
        } else {
            // The usual case is the HolePunch (1 1/2 RTT) arriving before the
            // RelayResponse (2 RTT), so it is keyed by nonce. It is also the
            // only way a punch that arrives later can be found when Charlie's
            // NAT maps a different source port for us than the one Bob relayed.
            if (_log.shouldInfo()) {_log.info("[SSU] HolePunch before RelayResponse from " + state);}
        }
        return state;
    }

    /**
     * <p>Validate the introducer signature on the HolePunch, by trying each
     * introducer in a state that may have signed it.
     *
     * @param state outbound establish state
     * @param state2 SSU2-specific state, for intro bookkeeping
     * @param cb payload callback results
     * @return the signed portion of the response data (everything but the
     *         trailing token), or null if Charlie's RouterInfo is unknown or
     *         no introducer signature validated
     */
    private byte[] verifyIntroducerSignature(OutboundEstablishState state, OutboundEstablishState2 state2, HPCallback cb) {
        Hash charlieHash = state.getRemoteIdentity().getHash();
        RouterInfo charlieRI = _context.netDb().lookupRouterInfoLocally(charlieHash);
        if (charlieRI == null) {
            // Debug: it may show up later, and the caller retries. The state's
            // toString carries two 19-digit signed IDs that name nothing a human
            // can use, so name the peer by its hash.
            if (_log.shouldDebug())
                _log.debug("[SSU] Charlie's RouterInfo not found [" + charlieHash.toShortBase64() + ']');
            return null;
        }
        // validate signed data, but we don't necessarily know which Bob
        SigningPublicKey spk = charlieRI.getIdentity().getSigningPublicKey();
        UDPAddress addr = state.getRemoteAddress();
        int count = addr.getIntroducerCount();
        byte[] data = SSU2Util.trimRelayResponseToken(cb._respData);
        for (int i = 0; i < count; i++) {
            Hash h = addr.getIntroducerHash(i);
            // only introducers that may have signed the response
            if (h != null && canBeSigner(state2.getIntroState(h))) {
                if (SSU2Util.validateSig(_context, SSU2Util.RELAY_RESPONSE_PROLOGUE,
                                         h, null, data, spk)) {
                    if (_log.shouldInfo()) {
                        _log.info("[SSU] GOOD signature with HolePunch, credit [" + h.toShortBase64() + "] on " + state);
                    }
                    state2.setIntroState(h, INTRO_STATE_SUCCESS);
                    return data;
                }
            }
        }
        if (_log.shouldWarn()) {_log.warn("[SSU] Signature failed HolePunch on " + state);}
        return null;
    }

    /**
     * <p>Ban the peer and fail the outbound establish state for bad
     * introduction data.
     *
     * @param state the outbound establish state
     * @param reason the human-readable cause recorded in the banlist and the ban log
     * @param banDuration ban duration in ms
     */
    private void banAndFailState(OutboundEstablishState state, String reason, long banDuration) {
        Hash h = state.getRemoteIdentity().getHash();
        _context.statManager().addRateData("udp.relayBadIP", 1);
        _banLogger.logBan(h, _context, reason, banDuration);
        _context.banlist().banlistRouter(h, reason, null, null, _context.clock().now() + banDuration);
        state.fail();
        failQueued(state::getNextQueuedMessage, reason);
    }

    /**
     * <p>The row for a HolePunch we refused - the reason, what the sender claimed, and who
     * sent it when a peer state is held for that address.
     * <p>The packer lays the segments out so a claimed address of either family cannot run
     * the reason off the line.
     *
     * @param reason why the punch was refused, in words
     * @param segments the labelled parts of the refusal; null or empty entries are skipped
     * @return the row, every line inside the log page
     * @since 0.9.72+
     */
    static String holePunchRow(String reason, String... segments) {
        return Log.packRow("[SSU] HolePunch rejected -> " + reason, segments);
    }

    /**
     * <p>The {@code Peer:} segment for the sender of a handshake packet, or an empty string
     * when no peer state is held for it. A hole punch arrives from a relay we have no
     * session with, so the lookup answers "None" for its sender every time: 42 rows in one
     * 78-minute window carried a label whose only content was that nothing was found, while
     * the address being checked is already on the line.
     *
     * @param tag the sender's tag, from
     *            {@link PeerLogFormatter#routerHashTag(Hash, Hash)}, null when there is none
     * @return the segment, empty when the tag says there is no peer
     * @since 0.9.72+
     */
    static String peerSegment(String tag) {
        return tag == null || PeerLogFormatter.NONE.equals(tag) ? "" : "Peer: " + tag;
    }

    /**
     * <p>Validate the IP and port Charlie claims in the signed data.
     * A port mismatch is tolerated (use the source port, Charlie may be
     * behind a symmetric NAT); an invalid source port is not.
     *
     * @param state the outbound establish state
     * @param id the actual sender of the HolePunch
     * @param data the signed portion of the response
     * @return the validated port (possibly the sender's source port), or -1
     *         if the data is invalid
     */
    private int validateHolePunchAddress(OutboundEstablishState state, RemoteHostId id, byte[] data) {
        int iplen = SSU2Util.getRelayDataAddrLen(data);
        if (!SSU2Util.isValidRelayDataAddrLen(iplen)) {
            if (_log.shouldWarn()) {
                _log.warn(holePunchRow("Bad relay address length",
                                       "Length: " + iplen + " bytes",
                                       peerSegment(peerTag(state.getRemoteHostId()))));
            }
            banAndFailState(state, "Bad Introduction data", BAN_DURATION_INVALID_ADDRESS_MS);
            return -1;
        }
        int port = SSU2Util.getRelayDataPort(data);
        byte[] ip = SSU2Util.getRelayDataIP(data, iplen);
        // validate
        if (!TransportUtil.isValidPort(port) || !_transport.isValid(ip) ||
            _transport.isTooClose(ip) || !DataHelper.eq(ip, id.getIP()) /* IP mismatch */ ||
            _context.blocklist().isBlocklisted(ip)) {
            if (_log.shouldWarn()) {
                _log.warn(holePunchRow("Bad introduction data",
                                       "Claimed: " + Addresses.toString(ip, port),
                                       peerSegment(peerTag(id))));
            }
            banAndFailState(state, "Bad Introduction data", BAN_DURATION_INVALID_ADDRESS_MS);
            return -1;
        }
        int fromPort = id.getPort();
        if (port != fromPort) {
            // if port mismatch only, use the source port as charlie doesn't know
            // his port or is behind a symmetric NAT
            // Debug, not warn: a peer behind a symmetric NAT publishes a port it
            // is not using, and we use the source port. Expected, self-correcting,
            // and nothing for the operator to do.
            if (_log.shouldDebug()) {
                _log.debug("[SSU] HolePunch from " + id + " -> Published port " + port +
                           " is not the source port" +
                           "\n* Using the source port instead");
            }
            if (!TransportUtil.isValidPort(fromPort)) {
                banAndFailState(state, "Bad Introduction data", 6*60*60*1000L);
                return -1;
            }
            port = fromPort;
        } else {
            if (_log.shouldDebug())
                _log.debug("[SSU] Received HolePunch from " + state + " - they are on " +
                           Addresses.toString(ip, port));
        }
        return port;
    }

    /**
     * <p>Update the state with the validated Charlie address, and swap the
     * RemoteHostId the state is indexed under if this was a HolePunch
     * before the RelayResponse.
     *
     * @param state the outbound establish state
     * @param state2 SSU2-specific state
     * @param data the signed portion of the response
     * @param port the validated port
     * @param now the packet receipt time in milliseconds
     * @param token the token from the end of the full response
     */
    private void updateHolePunchState(OutboundEstablishState state, OutboundEstablishState2 state2, byte[] data, int port, long now, long token) {
        int iplen = SSU2Util.getRelayDataAddrLen(data);
        byte[] ip = SSU2Util.getRelayDataIP(data, iplen);
        synchronized (state) {
            RemoteHostId oldId = state.getRemoteHostId();
            if (oldId.getIP() == null) {
                // hole punch before relay response
                state2.introduced(ip, port, token);
                RemoteHostId newId = state.getRemoteHostId();
                addOutboundToken(newId, token, now + 10*1000);
                // Swap out the RemoteHostId the state is indexed under.
                // It was a Hash, change it to a IP/port.
                // Remove the entry in the byClaimedAddress map as it's now in main map.
                // Add an entry in the byHash map so additional OB pkts can find it.
                _outboundByHash.put(state.getRemoteIdentity().getHash(), state);
                RemoteHostId claimed = state.getClaimedAddress();
                if (!oldId.equals(newId)) {
                    _outboundStates.remove(oldId);
                    _outboundStates.put(newId, state);
                    if (_log.shouldLog(Log.INFO))
                        _log.info("[SSU] HolePunch replaced " + oldId + " with " + newId + ", claimed address was " + claimed);
                }
                // keyed by the address Charlie claimed, not the id used until now
                if (claimed != null)
                    _outboundByClaimedAddress.remove(claimed, state);  // only if == state
            } else {
                // The RelayResponse came first and keyed the attempt to the
                // address Charlie named. The punch is signed proof of where
                // Charlie's NAT put them for us, so follow it.
                repointState(state, state2, ip, port, now, token);
            }
        }
        boolean sendNow = state.receiveHolePunch();
        if (sendNow) {
            if (_log.shouldInfo()) {_log.info("[SSU] Send Session Request after HolePunch from " + state);}
            notifyActivity();
        }
    }

    /**
     * <p>Follow a validated HolePunch to the address it came from, when the
     * RelayResponse arrived first and keyed the attempt to the address Charlie
     * named in it. Charlie publishes a mapping it observed through the
     * introducer, and a NAT that maps a different source port per destination
     * puts our session on a port nothing is listening on: the handshake then
     * keeps pointing at the named port, their SessionCreated arrives from the
     * mapped one, and the attempt times out. The punch carries the source it
     * really left, it is signed by the introducer, and the handshake keys and
     * token do not depend on the endpoint, so only the destination moves.
     * <p>
     * Caller holds the state's lock.
     *
     * @param state the outbound establish state
     * @param state2 SSU2-specific state, to re-point the handshake itself
     * @param ip the validated IP address the punch came from
     * @param port the validated port the punch came from
     * @param now the packet receipt time in milliseconds
     * @param token the token from the end of the full response
     */
    private void repointState(OutboundEstablishState state, OutboundEstablishState2 state2,
                              byte[] ip, int port, long now, long token) {
        RemoteHostId oldId = state.getRemoteHostId();
        if (port == oldId.getPort() && DataHelper.eq(ip, oldId.getIP()))
            return;
        if (!canRepointEndpoint(state.getState())) {
            // Their SessionCreated has been authenticated, so the session is
            // keyed by the address we are already using. Moving it now would
            // strand the session that just came up.
            if (_log.shouldDebug()) {
                _log.debug("[SSU] HolePunch named another endpoint -> Handshake too far advanced to move" +
                           " * Punch: " + Addresses.toString(ip, port));
            }
            return;
        }
        // Another live attempt can already be keyed at the endpoint the punch
        // names - we are establishing to Charlie's mapped address directly as
        // well. The map holds one state per endpoint and every other mutation of
        // it is value-checked; moving ours on top of the other one drops it from
        // this map while leaving it in the byHash and byClaimedAddress maps, so
        // it lingers until the failsafe sweep and misses every SessionCreated
        // and Retry aimed at it. That attempt is already keyed exactly where the
        // endpoint's packets arrive, so it keeps the endpoint and ours times out
        // as if the punch had never come.
        RemoteHostId newId = new RemoteHostId(ip, port);
        if (endpointTaken(_outboundStates.get(newId), state)) {
            if (_log.shouldInfo()) {
                _log.info("[SSU] HolePunch named another endpoint -> Endpoint already held" +
                          " * Punch: " + Addresses.toString(ip, port));
            }
            return;
        }
        state2.holePunchAddress(ip, port);
        _outboundStates.remove(oldId, state);  // only if == state
        _outboundStates.put(newId, state);
        // The token is keyed by the address we connect from, so a later attempt
        // has to find it under the mapped port, not the named one.
        addOutboundToken(newId, token, now + 10*1000);
        if (_log.shouldInfo()) {
            _log.info("[SSU] HolePunch corrected the endpoint -> RelayResponse named " + oldId + " * Now: " + newId);
        }
    }

    /**
     * <p>Are IP and port valid? This is only for checking the relay response.
     * Allow IPv6 as of 0.9.50.
     * Refuse anybody in the same /16.
     * @param ip the address from the relay response, IPv4 or IPv6, may be null
     * @param port the claimed port, must be a valid 1-65535
     * @return true if the address is routable, blocklist-free and not in our own /16
     * @since 0.9.3, pkg private since 0.9.45 for PacketBuider
     */
    boolean isValid(byte[] ip, int port) {
        return TransportUtil.isValidPort(port) &&
               ip != null &&
               _transport.isValid(ip) &&
               (!_transport.isTooClose(ip)) &&
               (!_context.blocklist().isBlocklisted(ip));
    }

    /**
     * <p>SSU 2.
     * For SSU 2, it contains a full router info, so it may be fragmented.
     * <p>
     * Caller must synch on state.
     *
     * @param state the outbound attempt to confirm, an SSU2 state, failed if
     *              its SessionCreated does not validate
     */
    private void sendConfirmation(OutboundEstablishState state) {
        boolean valid = state.validateSessionCreated();
        if (!valid) {
            // validate clears fields on failure
            if (_log.shouldWarn()) {_log.warn("[SSU] SessionCreated failed validation -> " + state);}
            return;
        }

        byte[] ip = state.getReceivedIP();
        int port = state.getReceivedPort();
        // don't need to revalidate the remoteHostID IP, we did that before we started
        // not isValidPort() because we could be snatted
        if (!_transport.isValid(ip) || port < 1024) {
            state.fail();
            failQueued(state::getNextQueuedMessage, "Invalid address in the handshake");
            return;
        }

        // gives us the opportunity to "detect" our external addr
        _transport.externalAddressReceived(state.getRemoteIdentity().calculateHash(), state.getSentIP(), ip, port);
        OutboundEstablishState2 state2 = (OutboundEstablishState2) state;
        OutboundEstablishState.OutboundState ostate = state2.getState();
        // shouldn't happen, we go straight to confirmed after sending
        if (ostate == OB_STATE_CONFIRMED_COMPLETELY) {return;}
        UDPPacket[] packets = _builder2.buildSessionConfirmedPackets(state2, _context.router().getRouterInfo());
        if (packets == null) {
            state.fail();
            failQueued(state::getNextQueuedMessage, "Failed to build the handshake reply");
            return;
        }

        if (_log.shouldDebug()) {_log.debug("[SSU] Sending SessionConfirmed to: " + state);}

        for (int i = 0; i < packets.length; i++) {_transport.send(packets[i]);}

        // save for retx
        // PacketBuilder2 told the state
        //state2.confirmedPacketsSent(packets);
        // we are done, go right to ps2
        handleCompletelyEstablished(state2);
    }

    /**
     * <p>Drive through the inbound establishment states, adjusting one of them
     * as necessary. Called from Establisher thread only.
     * @return next requested time or Long.MAX_VALUE
     */
    private long handleInbound() {
        long now = _context.clock().now();
        long nextSendTime = Long.MAX_VALUE;
        InboundEstablishState inboundState = null;
        boolean expired = false;

        boolean isRetrySent = false;
        for (Iterator<InboundEstablishState> iter = _inboundStates.values().iterator(); iter.hasNext(); ) {
            InboundEstablishState cur = iter.next();
            InboundEstablishState.InboundState istate = cur.getState();
            if (istate == IB_STATE_CONFIRMED_COMPLETELY) {
                // completely received (though the signature may be invalid)
                iter.remove();
                inboundState = cur;
                break;
            } else if (hasInboundEstablishExpired(cur.getLifetime(now),
                                                  isRetrySent = istate == IB_STATE_RETRY_SENT,
                                                  MAX_IB_ESTABLISH_TIME.get(),
                                                  IB_RETRY_SENT_MAX_TIME)) {
                // Name the deadline that actually applied: inbound expiry has two
                // branches, and a retried attempt lives longer than the base one.
                long budget = inboundEstablishBudget(isRetrySent, MAX_IB_ESTABLISH_TIME.get(),
                                                     IB_RETRY_SENT_MAX_TIME);
                if (_log.shouldWarn() && shouldLogInboundGiveup(_context.clock().now())) {
                    _log.warn(inboundGiveupRow(cur.getRemoteHostId().toString(), budget, istate,
                                               takeInboundGiveupSuppressed()));
                }
                iter.remove(); // took too long
                inboundState = cur;
                expired = true;
                break;
            } else if (istate == IB_STATE_FAILED || istate == IB_STATE_COMPLETE) {
                iter.remove();
            } else {
                long next = cur.getNextSendTime(); // this will always be > 0
                if (isSendDue(next, now)) {
                    inboundState = cur; // our turn...
                    break;
                } else {
                    // nothin' to do but wait for them to send us stuff,
                    // so let's move on to the next one being established
                    if (next < nextSendTime) {nextSendTime = next;}
                }
            }
        }

        if (inboundState != null) {
            synchronized (inboundState) {
                InboundEstablishState.InboundState istate = inboundState.getState();
                switch (istate) {
                  case IB_STATE_REQUEST_RECEIVED:
                  case IB_STATE_TOKEN_REQUEST_RECEIVED: // SSU2
                  case IB_STATE_REQUEST_BAD_TOKEN_RECEIVED: // SSU2
                    if (expired) {processExpired(inboundState);}
                    else {sendCreated(inboundState);}
                    break;

                  // SSU2 only in practice, should only get here if expired
                  case IB_STATE_CONFIRMED_PARTIALLY:
                    if (expired) {processExpired(inboundState);}
                    break;

                  case IB_STATE_CREATED_SENT: // fallthrough
                  case IB_STATE_RETRY_SENT: // SSU2
                    if (expired) {processExpired(inboundState);}
                    else if (isSendDue(inboundState.getNextSendTime(), now)) {sendCreated(inboundState);} // resend created or retry
                    break;

                  case IB_STATE_CONFIRMED_COMPLETELY:
                    RouterIdentity remote = inboundState.getConfirmedIdentity();
                    if (remote != null) {
                        Hash remoteHash = remote.calculateHash();
                        if (isBanlisted(_context.banlist(), remoteHash)) {
                            _log.warnThrottled("inbound-banlisted-" + remoteHash.toShortBase64(),
                                               "Dropping inbound connection -> Banlisted peer [" +
                                               remoteHash.toShortBase64() + ']' +
                                               " * Peer: " + Addresses.toString(inboundState.getSentIP()) +
                                               ':' + inboundState.getSentPort());
                            // So next time we will not accept the con, rather than doing the whole handshake
                            _context.blocklist().add(inboundState.getSentIP());
                            processExpired(inboundState);
                        } else {handleCompletelyEstablished(inboundState);}
                    } else {
                        // really shouldn't be this state
                        if (_log.shouldWarn()) {_log.warn("Inbound peer confirmed from an unexpected state -> Expiring the state" +
                                                          "\n* State: " + inboundState);}
                        processExpired(inboundState);
                    }
                    break;

                  case IB_STATE_COMPLETE: // fall through
                  case IB_STATE_FAILED:
                    // Nothing to do: processExpired() and the failure paths in the
                    // state itself have already released what the attempt held and
                    // taken it out of the map, so a state picked up in either of
                    // these two has no packets and no queued messages left.
                    break;

                  case IB_STATE_UNKNOWN:
                    // Can't happen, always call receiveSessionRequest() before putting in map
                    if (_log.shouldError()) {_log.error("Establishment state unknown for " +
                                                        inboundState);}
                    break;

                  default:
                    if (_log.shouldWarn()) {_log.warn("Unhandled state on " + inboundState);}
                    break;
                }
            }
            // ok, since there was something to do, we want to loop again
            nextSendTime = now;
        }
        return nextSendTime;
    }

    /**
     * <p>Drive through the outbound establishment states, adjusting one of them
     * as necessary. Called from Establisher thread only.
     * @return next requested time or Long.MAX_VALUE
     */
    private long handleOutbound() {
        long now = _context.clock().now();
        long nextSendTime = Long.MAX_VALUE;
        OutboundEstablishState outboundState = null;
        for (Iterator<OutboundEstablishState> iter = _outboundStates.values().iterator(); iter.hasNext();) {
            OutboundEstablishState cur = iter.next();
            OutboundEstablishState.OutboundState state = cur.getState();
            if (isTerminalOutboundState(state)) {
                iter.remove();
                outboundState = cur;
                break;
            } else if (hasOutboundEstablishExpired(cur.getLifetime(now), cur.hasRetried(),
                                                   MAX_OB_ESTABLISH_TIME.get(), OB_RETRY_EXTRA_MS)) {
                // took too long. Record it: without this the give-up is only visible via
                // processExpired()'s DEBUG line, which is conditional on a live introduction
                // having been removed and is off at any sane log level. A build that dies here
                // is booked against the peer as a timeout, so an unrecorded give-up makes our
                // own impatience look like a slow peer.
                if (_log.shouldWarn()) {
                    long budget = MAX_OB_ESTABLISH_TIME.get()
                                  + (cur.hasRetried() ? OB_RETRY_EXTRA_MS : 0);
                    _log.warn("[SSU] Giving up on outbound establishment -> Timed out after " +
                              DataHelper.formatDuration(budget) +
                              "\n* Address: " + cur.getRemoteAddress() +
                              "\n* State: " + Log.capitalized(OutboundEstablishState.stateWords(state)) +
                              " * Retried: " + (cur.hasRetried() ? "Yes" : "No"));
                }
                iter.remove();
                outboundState = cur;
                break;
            } else {
                // this will be 0 for a new OES that needs sending, > 0 for others
                long next = cur.getNextSendTime();
                if (isSendDue(next, now)) {
                    // our turn...
                    outboundState = cur;
                    break;
                } else {
                    // nothin' to do but wait for them to send us stuff,
                    // so let's move on to the next one being established
                    if (next < nextSendTime) {nextSendTime = next;}
                }
            }
        }

        if (outboundState != null) {
            synchronized (outboundState) {
                // The same grace the selection loop applied, or an attempt kept
                // alive by it is classified expired the moment it is picked up
                boolean expired = hasOutboundEstablishExpired(outboundState.getLifetime(now),
                                                              outboundState.hasRetried(),
                                                              MAX_OB_ESTABLISH_TIME.get(),
                                                              OB_RETRY_EXTRA_MS);
                switch (outboundState.getState()) {
                    case OB_STATE_UNKNOWN:  // fall thru
                    case OB_STATE_INTRODUCED:
                    case OB_STATE_NEEDS_TOKEN: // SSU2 only
                        if (expired) {processExpired(outboundState);}
                        else {sendRequest(outboundState);}
                        break;

                    case OB_STATE_REQUEST_SENT:
                    case OB_STATE_TOKEN_REQUEST_SENT: // SSU2 only
                    case OB_STATE_RETRY_RECEIVED: // SSU2 only
                    case OB_STATE_REQUEST_SENT_NEW_TOKEN: // SSU2 only
                        // no response yet (or it was invalid), let's retry
                        long rtime = outboundState.getRequestSentTime();
                        if (shouldFailObState(expired, rtime, OB_MESSAGE_TIMEOUT, now)) {
                            processExpired(outboundState);
                        } else if (isSendDue(outboundState.getNextSendTime(), now)) {
                            sendRequest(outboundState);
                        }
                        break;

                    case OB_STATE_CREATED_RECEIVED:
                        if (expired) {processExpired(outboundState);}
                        else if (isSendDue(outboundState.getNextSendTime(), now)) {sendConfirmation(outboundState);}
                        break;

                    case OB_STATE_CONFIRMED_PARTIALLY:
                        long ctime = outboundState.getConfirmedSentTime();
                        if (shouldFailObState(expired, ctime, OB_MESSAGE_TIMEOUT, now)) {
                            processExpired(outboundState);
                        } else if (isSendDue(outboundState.getNextSendTime(), now)) {
                            sendConfirmation(outboundState);
                        }
                        break;

                    case OB_STATE_CONFIRMED_COMPLETELY:
                        if (expired) {processExpired(outboundState);}
                        else {handleCompletelyEstablished(outboundState);}
                        break;

                    case OB_STATE_PENDING_INTRO:
                        long itime = outboundState.getIntroSentTime();
                        if (shouldFailObState(expired, itime, OB_MESSAGE_TIMEOUT, now)) {
                            processExpired(outboundState);
                        } else if (isSendDue(outboundState.getNextSendTime(), now)) {handlePendingIntro(outboundState);}
                        break;

                    case OB_STATE_VALIDATION_FAILED:
                        processExpired(outboundState);
                        break;

                    default:
                        if (_log.shouldWarn()) {_log.warn("Unhandled state on " + outboundState);}
                        break;
                }
            }
            // ok, since there was something to do, we want to loop again
            nextSendTime = now;
        }
        return nextSendTime;
    }

    /**
     * <p>Caller should probably synch on outboundState.
     *
     * @param outboundState the outbound attempt that timed out; dropped from
     *                      the pending maps, and its queued messages failed
     *                      unless the session is already confirmed
     */
    private void processExpired(OutboundEstablishState outboundState) {
        long nonce = outboundState.getIntroNonce();
        if (nonce >= 0) {
            // remove only if value == state
            boolean removed = _liveIntroductions.remove(Long.valueOf(nonce), outboundState);
            if (removed) {
                if (_log.shouldDebug())
                    _log.debug("RelayRequest for " + outboundState + " timed out");
                // An accepted introduction stays in the map until the HolePunch
                // spends it, so an attempt that got its RelayResponse and then
                // never got punched is not a relay request timing out.
                if (outboundState.getState() == OB_STATE_PENDING_INTRO)
                    _context.statManager().addRateData("udp.sendIntroRelayTimeout", 1);
            }
        }
        // only if == state
        RemoteHostId claimed = outboundState.getClaimedAddress();
        if (claimed != null)
            _outboundByClaimedAddress.remove(claimed, outboundState);
        _outboundByHash.remove(outboundState.getRemoteIdentity().calculateHash(), outboundState);
        // should have already been removed in handleOutbound() above
        // remove only if value == state
        _outboundStates.remove(outboundState.getRemoteHostId(), outboundState);
        if (outboundState.getState() != OB_STATE_CONFIRMED_COMPLETELY) {
            if (_log.shouldDebug())
                _log.debug("Session expired during establishment -> Lifetime: " +
                           DataHelper.formatDuration(outboundState.getLifetime()) +
                           "\n* " + outboundState);
            OutNetMessage msg;
            while ((msg = outboundState.getNextQueuedMessage()) != null) {
                _transport.failed(msg, "Expired during failed establishment attempt");
            }
            String err = "Took too long to establish Outbound connection, state is " + outboundState.getState();
            Hash peer = outboundState.getRemoteIdentity().calculateHash();
            _transport.markUnreachable(peer);
            _transport.dropPeer(peer, false, err);
            outboundState.fail();
        } else {
            OutNetMessage msg;
            while ((msg = outboundState.getNextQueuedMessage()) != null) {
                _transport.send(msg);
            }
        }
    }


    /**
     * <p>Ends an inbound attempt that ran out of time: the attempt is marked
     * failed, its queued messages are failed, and its address is added to the
     * inbound ban map unless the attempt never got past the token exchange.
     * <p>Marking it failed is what releases the data packets queued for it.
     * {@link InboundEstablishState2#fail()} returns each one to the packet pool
     * and aborts the bandwidth request it was holding, and
     * {@link InboundEstablishState2#queuePossibleDataPacket} refuses to queue
     * anything once the state is failed. An attempt that timed out with early
     * data arriving kept up to ten pooled packets, and the limiter kept
     * accounting for their requests, until the state was collected.
     * <p>Caller must synch on inboundState: the fail above destroys the Noise
     * handshake state, and every path that reads it holds that monitor.
     *
     * @param inboundState the inbound attempt that timed out
     * @since 0.9.2
     */
    private void processExpired(InboundEstablishState inboundState) {
        RemoteHostId id = inboundState.getRemoteHostId();
        byte[] fromIP = id.getIP();
        // only if value == state - a newer attempt from this endpoint may have
        // replaced the one we are expiring while it sat around
        _inboundStates.remove(id, inboundState);
        // A peer that never reached a cryptographically verified step - a lost
        // token request, a stale token after its NAT mapping changed, or a lost
        // retry - has spent nothing worth defending, and banning the endpoint for
        // IB_BAN_TIME keeps it from reconnecting at all. Anything past that has
        // done the DH work, and the ban is what keeps that work off the CPU.
        boolean verified = handshakeVerified(inboundState.getState());
        // after the read above, which this replaces
        inboundState.fail();
        if (_log.shouldInfo() && fromIP != null && !_context.blocklist().isBlocklisted(fromIP)) {
            _log.info("Expired inbound establish from " + Addresses.toString(fromIP) +
                      (verified ? " -> Endpoint banned" : " -> No ban, no verified handshake"));
        }
        if (verified) {
            Long exp = Long.valueOf(_context.clock().now() + IB_BAN_TIME);
            synchronized (_inboundBans) {_inboundBans.put(id, exp);}
        }
        OutNetMessage msg;
        while ((msg = inboundState.getNextQueuedMessage()) != null) {
            _transport.failed(msg, "Expired during failed establish");
        }
    }

    /**
     * <p>Whether an inbound attempt that stopped in this state had completed a
     * cryptographically verified step, and so has handshake work worth
     * defending with a ban on the endpoint.
     *
     * @param state the state the attempt stopped in
     * @return true if the attempt got past the token exchange and did the DH work
     * @since 0.9.72+
     */
    static boolean handshakeVerified(InboundEstablishState.InboundState state) {
        switch (state) {
            case IB_STATE_TOKEN_REQUEST_RECEIVED:
            case IB_STATE_REQUEST_BAD_TOKEN_RECEIVED:
            case IB_STATE_RETRY_SENT:
                return false;
            default:
                return true;
        }
    }


    /**
     * <p>Remember a token that can be used later to connect to the peer.
     *
     * @param peer the peer's address and port, which keys the stored token
     * @param token nonzero token value to store
     * @param expires absolute expiry as milliseconds since the epoch
     * @since 0.9.54
     */
    public void addOutboundToken(RemoteHostId peer, long token, long expires) {
        long now = _context.clock().now();
        if (expires < now || token == 0) {return;}
        if (expires > now + 2*60*1000) {
            // don't save if symmetric natted
            byte[] ip = peer.getIP();
            if (ip != null && ip.length == 4 && _transport.isSymNatted()) {return;}
        }
        Token tok = new Token(token, expires, now);
        synchronized(_outboundTokens) {_outboundTokens.put(peer, tok);}
    }

    /**
     * <p>Token to connect to the peer.
     *
     * @param peer the peer's address and port, consuming any stored token
     * @return 0 if none available
     * @since 0.9.54
     */
    public long getOutboundToken(RemoteHostId peer) {
        Token tok;
        synchronized(_outboundTokens) {tok = _outboundTokens.remove(peer);}
        if (tok == null) {return 0;}
        if (tok.getExpiration() < _context.clock().now()) {return 0;}
        return tok.getToken();
    }

    /**
     * <p>Check if an outbound SSU handshake is in progress for the given peer.
     *
     * @param dest the remote RouterIdentity hash, as stored in the outbound-by-hash map
     * @return true if we are currently trying to establish an outbound connection
     */
    public boolean isConnecting(Hash dest) {
        return _outboundByHash.containsKey(dest);
    }

    /**
     * <p>Remove our tokens for this length.
     *
     * @param isIPv6 true if the new address is 16 bytes, false if 4
     * @since 0.9.54
     */
    public void ipChanged(boolean isIPv6) {
        if (_log.shouldWarn()) {
            _log.warn("[SSU] IP address changed (" + (isIPv6 ? "IPv6" : "IPv4") + ")");
        }
        int len = isIPv6 ? 16 : 4;
        // expire while we're at it
        long now = _context.clock().now();
        synchronized(_outboundTokens) {
            for (Iterator<Map.Entry<RemoteHostId, Token>> iter = _outboundTokens.entrySet().iterator(); iter.hasNext(); ) {
                Map.Entry<RemoteHostId, Token> e = iter.next();
                if (dropTokenAfterAddressChange(e.getKey().getIP(), len,
                                                e.getValue().getExpiration(), now)) {
                    iter.remove();
                }
            }
        }
        synchronized(_inboundTokens) {
            for (Iterator<Map.Entry<RemoteHostId, Token>> iter = _inboundTokens.entrySet().iterator(); iter.hasNext(); ) {
                Map.Entry<RemoteHostId, Token> e = iter.next();
                if (dropTokenAfterAddressChange(e.getKey().getIP(), len,
                                                e.getValue().getExpiration(), now))
                    iter.remove();
            }
        }
    }

    /**
     * <p>Whether an address change drops a stored token: the token belongs to the
     * family whose address changed, or it has run out.
     * <p>The family test guards the address, which is null for a peer keyed by
     * hash only, and the expiry test is made on the accessor, not the field -
     * {@link Token} stores the expiry in 1024 ms units, so the raw field is
     * smaller than a clock reading by three orders of magnitude and reads as
     * expired whatever the token is worth.
     *
     * @param ip the address the token is keyed by, null if it is keyed by hash
     * @param ipLen byte length of the family whose address changed, 4 or 16
     * @param expiration the token's expiry in ms since the epoch
     * @param now the current time in ms since the epoch
     * @return true if the token should be dropped
     * @since 0.9.72+
     */
    static boolean dropTokenAfterAddressChange(byte[] ip, int ipLen, long expiration, long now) {
        return (ip != null && ip.length == ipLen) || expiration < now;
    }

    /**
     * <p>Remove all tokens.
     *
     * @since 0.9.54
     */
    public void portChanged() {
        synchronized(_outboundTokens) {_outboundTokens.clear();}
        synchronized(_inboundTokens) {_inboundTokens.clear();}
    }

    /**
     * <p>Resolves the "{@code udp.inboundTokenLifetime}" RateStat, caching the handle.
     * <p>
     * The stat is created in this class's constructor and never replaced, so
     * after the first successful lookup this is a single volatile read. A
     * stat that is not registered yet is not cached, so a later call retries.
     *
     * @return the cached stat, or null if it is not registered yet
     * @since 0.9.71+
     */
    private RateStat inboundTokenLifetimeStat() {
        RateStat rv = _inboundTokenLifetimeStat;
        if (rv != null) {return rv;}
        RateStat rs = _context.statManager().getRate("udp.inboundTokenLifetime");
        if (rs != null) {_inboundTokenLifetimeStat = rs;}
        return rs;
    }

    /**
     * <p>Token that can be used later for the peer to connect to us.
     *
     * @param peer the peer's address and port, at most one live token per peer
     * @return the inbound token
     * @since 0.9.54
     */
    public Token getInboundToken(RemoteHostId peer) {
        return getInboundToken(peer, IB_TOKEN_EXPIRATION);
    }

    /**
     * <p>Token that can be used later for the peer to connect to us.
     *
     * @param peer the peer's address and port, at most one live token per peer
     * @param expiration time from now, will be reduced if necessary based on cache eviction time.
     * @return non-null
     * @since 0.9.55
     */
    public Token getInboundToken(RemoteHostId peer, long expiration) {
        long token;
        do {
            token = _context.random().nextLong();
        } while (token == 0);
        long now = _context.clock().now();
        // shorten expiration based on average eviction time
        RateStat rs = inboundTokenLifetimeStat();
        if (rs != null) {
            Rate r = rs.getRate(RateConstants.TEN_MINUTES);
            if (r != null) {
                long lifetime = (long) (r.getAverageValue() * 0.9d); // margin
                if (lifetime > 0) {
                    if (lifetime < 2*60*1000L)
                        lifetime = 2*60*1000L;
                    if (lifetime < expiration)
                        expiration = lifetime;
                }
            }
        }
        long expires = now + expiration;
        Token tok = new Token(token, expires, now);
        synchronized(_inboundTokens) {
            Token old = _inboundTokens.put(peer, tok);
            if (old != null && old.getExpiration() > expires - 2*60*1000L) {
                // reuse for the case where we're retransmitting terminations
                // and it expires no sooner than 2 minutes earlier
                if (_log.shouldDebug()) {_log.debug("[SSU] Resending Inbound " + old + " for " + peer);}
                _inboundTokens.put(peer, old); // put it back
                return old;
            }
        }
        if (_log.shouldDebug()) {_log.debug("[SSU] Added Inbound " + tok + " for " + peer);}
        return tok;
    }

    /**
     * <p>Is the token from this peer valid?
     *
     * @param peer the peer's address and port, keying the stored token
     * @param token the offered value, a match consumes the stored token; 0 always fails
     * @return true if it matched and has not expired
     * @since 0.9.54
     */
    public boolean isInboundTokenValid(RemoteHostId peer, long token) {
        if (token == 0) {return false;}
        Token tok;
        synchronized(_inboundTokens) {
            tok = _inboundTokens.get(peer);
            if (tok == null) {return false;}
            if (tok.getToken() != token) {return false;}
            _inboundTokens.remove(peer);
        }
        boolean rv = tok.getExpiration() >= _context.clock().now();
        if (rv && _log.shouldDebug()) {_log.debug("[SSU] Using Inbound " + tok + " for " + peer);}
        return rv;
    }

    /**
     * <p>Token used for SSU2 session establishment and validation.
     * Contains expiration time and validation data.
     */
    @SuppressWarnings("PMD.AvoidFieldNameMatchingTypeName")
    public static class Token {
        /** <p>The token value itself. */
        private final long token;
        /** <p>When the token expires, in ms since the epoch. */
        private final long expires;
        /** <p>When the token was added, in ms since the epoch. */
        private final long added;

        /**
         * <p>Token for the given value and expiration.
         *
         * @param tok nonzero value we later match an inbound request against
         * @param exp absolute time, not relative to now
         * @param now absolute time the token was issued, for expiry reporting
         */
        public Token(long tok, long exp, long now) {
            token = tok;
            // kept in ms, not in 1024 ms units to fit an int - an int of those
            // units runs past its range in 2039, and the unsigned read back
            // makes every token look later, not expired
            expires = exp;
            added = now;
        }
        /**
         * <p>The token value.
         *
         * @return the opaque value we match an incoming request against
         */
        public long getToken() {return token;}
        /**
         * <p>The expiration time.
         *
         * @return the absolute time in ms since the epoch after which the token
         *         is no longer accepted
         */
        public long getExpiration() {return expires;}
        /**
         * <p>When this token was added.
         *
         * @return the absolute time in ms since the epoch the token was issued
         */
        public long getWhenAdded() {return added;}
        /** <p>String representation. */
        public String toString() {
            return "Token [" + token + "]\n* Added: " + DataHelper.formatTime(getWhenAdded()) +
                   "\n* Expires: " + DataHelper.formatTime(getExpiration());
        }
    }

    /**
     * <p>Not threaded, because we're holding the token cache locks anyway.
     * <p>
     * Format:
     * <pre>
     *  4 ourIPv4addr ourIPv4port
     *  6 ourIPv6addr ourIPv6port
     *  I addr port token exp
     *  O addr port token exp
     * </pre>
     *
     * @since 0.9.55
     */
    private void loadTokens() {
        File f = new File(_context.getConfigDir(), TOKEN_FILE);
        if (!f.exists()) {
            if (_log.shouldDebug()) {_log.debug("[SSU] Token file does not exist yet, skipping load");}
            return;
        }
        String ourV4Port = Integer.toString(_transport.getExternalPort(false));
        String ourV6Port = Integer.toString(_transport.getExternalPort(true));
        String ourV4Addr;
        RouterAddress addr = _transport.getCurrentExternalAddress(false);
        if (addr != null) {ourV4Addr = addr.getHost();}
        else {ourV4Addr = null;}
        String ourV6Addr;
        addr = _transport.getCurrentExternalAddress(true);
        if (addr != null) {ourV6Addr = addr.getHost();}
        else {ourV6Addr = null;}
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Loading tokens for " + ourV4Addr + ' ' + ourV4Port + ' ' + ourV6Addr + ' ' + ourV6Port);
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            boolean v4Match = false;
            boolean v6Match = false;
            long now = _context.clock().now();
            int count = 0;
            synchronized(_inboundTokens) {
                synchronized(_outboundTokens) {
                    String line;
                    while ((line = DataHelper.readLine(in)) != null) {
                        if (line.startsWith("#")) {continue;}
                        String[] s = DataHelper.split(line, " ", 5);
                        if (s.length < 3) {continue;}
                        if (s[0].equals("4")) {
                            v4Match = s[1].equals(ourV4Addr) && s[2].trim().equals(ourV4Port);
                        } else if (s[0].equals("6")) {
                            v6Match = s[1].equals(ourV6Addr) && s[2].trim().equals(ourV6Port);
                        } else if ((s[0].equals("I") || s[0].equals("O"))  && s.length == 5) {
                            boolean isV6 = s[1].contains(":");
                            if ((isV6 && !v6Match) || (!isV6 && !v4Match)) {continue;}
                            try {
                                long exp = Long.parseLong(s[4].trim());
                                if (exp > now) {
                                    byte[] ip = Addresses.getIPOnly(s[1]);
                                    if (ip != null) {
                                        int port = Integer.parseInt(s[2]);
                                        long tok = Long.parseLong(s[3]);
                                        RemoteHostId id = new RemoteHostId(ip, port);
                                        Token token = new Token(tok, exp, now);
                                        if (s[0].equals("I")) {_inboundTokens.put(id, token);}
                                        else {_outboundTokens.put(id, token);}
                                        count++;
                                    }
                                }
                            } catch (NumberFormatException nfe) { /* ignored */ }
                        }
                    }
                }
            }
            if (_log.shouldDebug()) {_log.debug("[SSU] Loaded " + count + " tokens");}
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Reading token file failed -> Starting with no tokens" +
                                    " * File: " + f + Log.errorWords(ioe));}
        }
        f.delete();
    }

    /**
     * <p>Write unused intro tokens to disk.
     *
     * @since 0.9.55
     */
    private void saveTokens() {
        File f = new File(_context.getConfigDir(), TOKEN_FILE);
        try (PrintWriter out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new SecureFileOutputStream(f), StandardCharsets.UTF_8)))) {
            out.println("# SSU2 tokens, format: IPv4/IPv6/In/Out Address Port Token Expiration");
            RouterAddress addr = _transport.getCurrentExternalAddress(false);
            if (addr != null) {
                String us = addr.getHost();
                if (us != null) {out.println("4 " + us + ' ' + _transport.getExternalPort(false));}
            }
            addr = _transport.getCurrentExternalAddress(true);
            if (addr != null) {
                String us = addr.getHost();
                if (us != null) {out.println("6 " + us + ' ' + _transport.getExternalPort(true));}
            }
            long now = _context.clock().now();
            int count = 0;
            // Roughly speaking, the LHMCache will iterate oldest-first, but to be sure, sort them
            // by expiration oldest-first so loadTokens() will put them in the LHMCache in the right order.
            TokenComparator comp = new TokenComparator();
            List<Map.Entry<RemoteHostId, Token>> tmp;
            synchronized(_inboundTokens) {
                tmp = new ArrayList<>(_inboundTokens.entrySet());
            }
            Collections.sort(tmp, comp);
            for (Map.Entry<RemoteHostId, Token> e : tmp) {
                Token token = e.getValue();
                long exp = token.getExpiration();
                if (exp <= now) {continue;}
                RemoteHostId id = e.getKey();
                out.println("I " + Addresses.toString(id.getIP()) + ' ' + id.getPort() + ' ' + token.getToken() + ' ' + exp);
                count++;
            }
            tmp.clear();
            synchronized(_outboundTokens) {tmp.addAll(_outboundTokens.entrySet());}
            Collections.sort(tmp, comp);
            for (Map.Entry<RemoteHostId, Token> e : tmp) {
                Token token = e.getValue();
                long exp = token.getExpiration();
                if (exp <= now) {continue;}
                RemoteHostId id = e.getKey();
                out.println("O " + Addresses.toString(id.getIP()) + ' ' + id.getPort() + ' ' + token.getToken() + ' ' + exp);
                count++;
            }
            if (out.checkError()) {throw new IOException("Failed write SSUS2 tokens to: " + f);}
            if (_log.shouldDebug()) {_log.debug("[SSU] Stored " + count + " tokens to " + f);}
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {_log.warn("[SSU] Writing token file failed -> Tokens are not saved" +
                                    " * File: " + f + Log.errorWords(ioe));}
        }
    }

    /**
     * <p>Soonest expiration first.
     * @since 0.9.57
     */
    private static class TokenComparator implements Comparator<Map.Entry<RemoteHostId, Token>>, Serializable {
        /** <p>Orders hosts by how many tokens they hold. */
        private TokenComparator() {}

        /**
         * <p>Compare the two entries by expiration, soonest first.
         */
        @Override
        public int compare(Map.Entry<RemoteHostId, Token> l, Map.Entry<RemoteHostId, Token> r) {
             long le = l.getValue().expires;
             long re = r.getValue().expires;
             if (le < re) return -1;
             if (le > re) return 1;
             return 0;
        }
    }

    /**
     * <p>For inbound tokens only, to record eviction time in a stat,
     * for use in setting expiration times.
     *
     * @since 0.9.57
     */
    private class InboundTokens extends LHMCache<RemoteHostId, Token> {

        /**
         * <p>Creates the inbound token cache.
         *
         * @param max the maximum number of tokens held
         */
        public InboundTokens(int max) {super(max);}

        /**
         * <p>Remove the eldest entry, recording its eviction time.
         */
        @Override
        protected boolean removeEldestEntry(Map.Entry<RemoteHostId, Token> eldest) {
            boolean rv = super.removeEldestEntry(eldest);
            if (rv) {
                long lifetime = _context.clock().now() - eldest.getValue().getWhenAdded();
                _context.statManager().addRateData("udp.inboundTokenLifetime", lifetime);
                if (_log.shouldDebug())
                    _log.debug("[SSU] Removed oldest Inbound " + eldest.getValue() + " for " + eldest.getKey());
            }
            return rv;
        }
    }

    /**
     * <p>Process SSU2 hole punch payload.
     *
     * @since 0.9.55
     */
    private static class HPCallback implements SSU2Payload.PayloadCallback {
        /** <p>The host whose handshake failed. */
        private final RemoteHostId _from;
        /** <p>Logger for this callback, may be null. */
        private final Log _log;

        /** <p>Time the hole punch request was received. */
        public long _timeReceived;
        /** <p>Alice's IP from the Address block. */
        public byte[] _aliceIP;
        /** <p>Alice's port from the Address block. */
        public int _alicePort;
        /** <p>Response code from the RelayResponse block. */
        public int _respCode = RESP_CODE_NONE;
        /** <p>Payload from the RelayResponse block. */
        public byte[] _respData;

        /**
         * <p>Creates the hole punch callback.
         *
         * @param from the host whose handshake failed
         * @param log the logger to use, may be null
         */
        public HPCallback(RemoteHostId from, Log log) {
            _from = from;
            _log = log;
        }

        /**
         * <p>Got a DateTime block.
         */
        public void gotDateTime(long time) {
            _timeReceived = time;
        }

        /**
         * <p>Got an Options block.
         */
        public void gotOptions(byte[] options, boolean isHandshake) {
            // Options are allowed in HolePunch (but ignored)
        }

        /**
         * <p>Got an RI block.
         */
        public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) {
            warn("Unexpected RouterInfo block in HolePunch");
        }

        /**
         * <p>Got an RI fragment block.
         */
        public void gotRIFragment(byte[] data, boolean isHandshake, boolean flood, boolean isGzipped, int frag, int totalFrags) {
            warn("Unexpected RouterInfo fragment block in HolePunch");
        }

        /**
         * <p>Got an Address block.
         */
        public void gotAddress(byte[] ip, int port) {
            _aliceIP = ip;
            _alicePort = port;
        }

        /**
         * <p>Got a RelayTagRequest block.
         */
        public void gotRelayTagRequest() {
            warn("Unexpected RelayTagRequest block in HolePunch");
        }

        /**
         * <p>Got a RelayTag block.
         */
        public void gotRelayTag(long tag) {
            warn("Unexpected RelayTag block in HolePunch");
        }

        /**
         * <p>Got a RelayRequest block.
         */
        public void gotRelayRequest(byte[] data) {
            warn("Unexpected RelayRequest block in HolePunch");
        }

        /**
         * <p>Got a RelayResponse block.
         */
        public void gotRelayResponse(int status, byte[] data) {
            if (data == null || data.length < 12) {
                warn("Invalid RelayResponse data in HolePunch");
                return;
            }
            _respCode = status;
            _respData = data;
        }

        /**
         * <p>Got a RelayIntro block.
         */
        public void gotRelayIntro(Hash aliceHash, byte[] data) {
            warn("Unexpected RelayIntro block in HolePunch");
        }

        /**
         * <p>Got a PeerTest block.
         */
        public void gotPeerTest(int msg, int status, Hash h, byte[] data) {
            warn("Unexpected PeerTest block in HolePunch");
        }

        /**
         * <p>Got a Token block.
         */
        public void gotToken(long token, long expires) {
            warn("Unexpected Token block in HolePunch");
        }

        /**
         * <p>Got an I2NP block.
         */
        public void gotI2NP(I2NPMessage msg) {
            warn("Unexpected I2NP block in HolePunch");
        }

        /**
         * <p>Got a Fragment block.
         */
        public void gotFragment(byte[] data, int off, int len, long messageId, int frag, boolean isLast) {
            warn("Unexpected Fragment block in HolePunch");
        }

        /**
         * <p>Got an ACK block.
         */
        public void gotACK(long ackThru, int acks, byte[] ranges) {
            warn("Unexpected ACK block in HolePunch");
        }

        /**
         * <p>Got a Termination block.
         */
        public void gotTermination(int reason, long count) {
            warn("Unexpected Termination block in HolePunch");
        }

        /**
         * <p>Got a PathChallenge block.
         */
        public void gotPathChallenge(RemoteHostId from, byte[] data) {
            warn("Unexpected PathChallenge block in HolePunch");
        }

        /**
         * <p>Got a PathResponse block.
         */
        public void gotPathResponse(RemoteHostId from, byte[] data) {
            warn("Unexpected PathResponse block in HolePunch");
        }

        /**
         * <p>Logs a hole punch warning naming the host.
         *
         * @param msg the message to log
         */
        private void warn(String msg) {
            // Throttled: six callers, all on a packet path a peer controls at will.
            if (_log != null)
                _log.warnThrottled("ssu2-holepunch-unexpected",
                                   "[SSU] " + msg + " -> Ignoring it * From: " + _from);
        }
    }



    /**
     * <p>Driving thread, processing up to one step for an inbound peer and up to
     * one step for an outbound peer.  This is prodded whenever any peer's state
     * changes as well.
     */
    private class Establisher implements Runnable {
        /**
         * <p>Builds the runner for the establish loop; the thread is started
         * elsewhere in this class.
         */
        private Establisher() {}
        @Override
        public void run() {
            while (_alive) {
                try {doPass();}
                catch (RuntimeException re) {
                    if (re.toString().contains("unsupported address type")) {
                       if (_log.shouldWarn()) {
                           _log.warn("Establish loop hit an unsupported address type -> The next pass starts in 500ms");
                       }
                    } else {_log.error("Establishing SSU sessions failed", re);}
                    // don't loop too fast
                    try {Thread.sleep(500);} catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
            _inboundStates.clear();
            _outboundStates.clear();
            _queuedOutbound.clear();
            _outboundByClaimedAddress.clear();
            _outboundByHash.clear();
            // the relay states the passes above were driving - each holds an
            // outbound state with its session key and queued messages
            _liveIntroductions.clear();
        }

        /** <p>When the failsafe pass last ran. */
        private long _lastFailsafe;
        /** <p>Interval between failsafe passes. */
        private static final long FAILSAFE_INTERVAL = 3*60*1000L;

        /** <p>When the establishment state was last printed. */
        private long _lastPrinted;
        /** <p>Interval between establishment state prints. */
        private static final long PRINT_INTERVAL = 5*1000L;

        /** <p>Prints the active establishment counts if the interval passed. */
        private void doPass() {
            long now = _context.clock().now();
            if (_log.shouldDebug() && _lastPrinted + PRINT_INTERVAL < now) {
                _lastPrinted = now;
                int iactive = _inboundStates.size();
                int oactive = _outboundStates.size();
                if (iactive > 0 || oactive > 0) {
                    int queued = _queuedOutbound.size();
                    int live = _liveIntroductions.size();
                    int claimed = _outboundByClaimedAddress.size();
                    int hash = _outboundByHash.size();
                    _log.debug("Establishment states -> Inbound: " + iactive + " * Outbound: " + oactive +
                               " * Queued: " + queued
                               + "\n* Introductions: " + live + " * Claimed: " + claimed +
                               " * Tracked by hash: " + hash);
                }
            }
            // notifyActivity() increments under this monitor and the wait below
            // reads it under the monitor, so resetting it outside loses both
            synchronized (_activityLock) {
                _activity = 0;
            }
            // A deferred establishment needs a free slot to be admitted and a
            // pass like this one to age out the messages nobody is waiting for
            // any more; nothing else does either, so a queue left by a full slot
            // would hold its messages until the transport shut down.
            if (!_queuedOutbound.isEmpty())
                admitQueuedOutbound();
            if (_lastFailsafe + FAILSAFE_INTERVAL < now) {
                _lastFailsafe = now;
                doFailsafe(now);
            }

            long nextSendTime = Math.min(handleInbound(), handleOutbound());
            long delay = nextSendTime - now;
            if (delay > 0) {
                if (delay > 1000) {delay = 1000;}
                try {
                    synchronized (_activityLock) {
                        if (_activity > 0) {return;}
                        _activityLock.wait(delay);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /**
         * <p>Perform failsafe cleanup of stale establishment states.
         *
         * @param now the current time
         */
        private void doFailsafe(long now) {
            long limit = 2 * MAX_OB_ESTABLISH_TIME.get();
            dropStaleStates(_liveIntroductions, "introductions", now, limit);
            dropStaleStates(_outboundByClaimedAddress, "claimed-address sessions", now, limit);
            dropStaleStates(_outboundByHash, "hash-tracked sessions", now, limit);
            if (_inboundTokens != null) {
                // SSU2 only
                int count = 0;
                synchronized(_inboundTokens) {
                    for (Iterator<Token> iter = _inboundTokens.values().iterator(); iter.hasNext(); ) {
                        Token tok = iter.next();
                        if (tok.getExpiration() < now) {
                            iter.remove();
                            count++;
                        }
                    }
                }
                if (count > 0 && _log.shouldDebug()) {_log.debug("Expired " + count + " inbound tokens");}
                count = 0;
                synchronized(_outboundTokens) {
                    for (Iterator<Token> iter = _outboundTokens.values().iterator(); iter.hasNext(); ) {
                        Token tok = iter.next();
                        if (tok.getExpiration() < now) {
                            iter.remove();
                            count++;
                        }
                    }
                }
                if (count > 0 && _log.shouldDebug()) {_log.debug("Expired " + count + " outbound tokens");}
                _terminationCounter.clear();
                _transport.getIntroManager().cleanup();
            }
        }

        /**
         * <p>How many peers one failsafe row names before it reports only the count.
         */
        private static final int NAMED_PEERS = 6;

        /**
         * <p>Drop the establishment states in one map that have outlived twice the
         * establishment timeout, and report the sweep as one row.
         * <p>One row per map per pass, not one per state: the sweep runs every
         * {@link #FAILSAFE_INTERVAL}, and a live router removed 145 states in 117
         * minutes with five or six of them sharing a timestamp, so the reader saw a
         * burst of single-router warnings with nothing saying they were one pass, how
         * many there were, or how stale they had got.
         *
         * @param states the map of establishment states to sweep
         * @param what what the map holds, for the row
         * @param now the current time
         * @param limit the lifetime a state may reach before this sweep removes it
         * @since 0.9.72+
         */
        private void dropStaleStates(Map<?, OutboundEstablishState> states, String what,
                                     long now, long limit) {
            int removed = 0;
            long oldest = 0;
            List<String> hashes = new ArrayList<String>(NAMED_PEERS);
            for (Iterator<OutboundEstablishState> iter = states.values().iterator(); iter.hasNext(); ) {
                OutboundEstablishState state = iter.next();
                long lifetime = state.getLifetime(now);
                if (lifetime <= limit) {continue;}
                iter.remove();
                removed++;
                if (lifetime > oldest) {oldest = lifetime;}
                if (hashes.size() < NAMED_PEERS) {
                    RouterIdentity id = state.getRemoteIdentity();
                    if (id != null)
                        hashes.add('[' + id.getHash().toShortBase64() + ']');
                }
            }
            if (removed == 0 || !_log.shouldWarn()) {return;}
            if (_log.shouldWarn())
                _log.warn(failsafeRemovalRow(what, limit, removed, oldest, hashes));
        }
    }

    /**
     * <p>The row for a peer that has been sent the termination limit and will not be sent
     * another - the counter is a send cap, not evidence to ban on, so the outcome is silence
     * rather than a ban.
     * <p>The address is a segment. It used to sit in the middle of the sentence, which put a
     * 21-character IPv4 endpoint past the page on a 102-character row and would put an IPv6
     * endpoint there outright; 137 of these rows in one 592-minute window were over the page.
     *
     * @param limit the send cap that was reached
     * @param peer the peer segment from {@link #terminationPeerSegment(RemoteHostId)}
     * @param sent how many terminations were sent to it
     * @param window the interval those sends fall in, already formatted with its unit
     * @return the row, every emitted line inside the log page
     * @since 0.9.72+
     */
    static String terminationLimitRow(int limit, String peer, int sent, String window) {
        return Log.packRow("[SSU] Termination limit of " + limit +
                           " reached -> Not sending any more terminations",
                           peer,
                           "Sent: " + sent + " in " + window);
    }

    /**
     * <p>The peer of a termination limit, as one labelled segment.
     * <p>A {@link RemoteHostId} is either an endpoint or a hash, never both, and its own
     * {@code toString()} says which it is holding - a bare {@code ip:port} and a bare
     * base64 hash render identically. The key names the value, and the hash keeps the
     * bracketed six-character form the console linkifier parses.
     *
     * @param peer the peer the limit was reached for, not null
     * @return one labelled segment, never empty
     * @since 0.9.72+
     */
    static String terminationPeerSegment(RemoteHostId peer) {
        if (peer.getIP() != null) {
            return "Address: " + peer;
        }
        Hash hash = peer.getPeerHash();
        return "Router: [" + (hash != null ? hash.toShortBase64() : "unknown") + "]";
    }


    /**
     * <p>One failsafe sweep's row for one map: the event, the limit it applied, then
     * how many states went, how stale the stalest was, and who they were.
     * <p>Split out so the row can be pinned without a running transport.
     *
     * @param what what the swept map holds
     * @param limitMs the lifetime a state may reach before the sweep removes it
     * @param removed how many states the sweep removed, 1 or more
     * @param oldestMs the lifetime of the stalest removed state
     * @param hashes the peers, in the bracketed six-character form the console
     *               linkifier parses, already capped at {@code NAMED_PEERS}
     * @return the row, with one continuation line
     * @since 0.9.72+
     */
    static String failsafeRemovalRow(String what, long limitMs, int removed, long oldestMs,
                                     List<String> hashes) {
        StringBuilder buf = new StringBuilder(96);
        buf.append("Failsafe removal of stalled ").append(what).
           append(" -> No reply within ").append(DataHelper.formatDuration(limitMs)).
           append("\n* States: ").append(removed).
           append(" * Oldest: ").append(DataHelper.formatDuration(oldestMs));
        if (!hashes.isEmpty()) {
            buf.append(" * Peers:");
            for (String hash : hashes) {buf.append(' ').append(hash);}
        }
        return buf.toString();
    }

    /**
     * <p>Determines whether the given Throwable (or any of its causes)
     * contains a message that should be suppressed from logging.
     *
     * @param t the Throwable to check
     * @return true if the exception should be suppressed, false otherwise
     * @since 0.9.68+
     */
    static boolean shouldSuppressException(Throwable t) {
        Set<String> suppressionPatterns = new HashSet<>(Arrays.asList(
            "Old and slow",
            "RouterInfo store fail"
        ));

        while (t != null) {
            String message = t.getMessage();
            if (message != null) {
                for (String pattern : suppressionPatterns) {
                    if (message.contains(pattern)) {
                        return true;
                    }
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * <p>The reason string for an SSU termination code.
     *
     * @param reasonCode the 1-byte termination code, one of the SSU2Util.REASON_ constants
     * @return the reason text, or "Unknown error" for an unrecognized code
     */
    public static String parseReason(int reasonCode) {
        switch (reasonCode) {
            case SSU2Util.REASON_UNSPEC: return "Unspecified";
            case SSU2Util.REASON_TERMINATION: return "Termination";
            case SSU2Util.REASON_TIMEOUT: return "Timeout";
            case SSU2Util.REASON_SHUTDOWN: return "Shutdown";
            case SSU2Util.REASON_AEAD: return "AEAD error";
            case SSU2Util.REASON_OPTIONS: return "Options error";
            case SSU2Util.REASON_SIGTYPE: return "Signature type error";
            case SSU2Util.REASON_SKEW: return "Excessive clock skew";
            case SSU2Util.REASON_PADDING: return "Padding error";
            case SSU2Util.REASON_FRAMING: return "Framing error";
            case SSU2Util.REASON_PAYLOAD: return "Payload error";
            case SSU2Util.REASON_MSG1: return "Handshake request failed";
            case SSU2Util.REASON_MSG2: return "Handshake response failed";
            case SSU2Util.REASON_MSG3: return "Handshake confirmation failed";
            case SSU2Util.REASON_FRAME_TIMEOUT: return "Frame timeout";
            case SSU2Util.REASON_SIGFAIL: return "Signature error";
            case SSU2Util.REASON_S_MISMATCH: return "Session keys do not match";
            case SSU2Util.REASON_BANNED: return "Router is banned";
            case SSU2Util.REASON_TOKEN: return "Token error";
            case SSU2Util.REASON_LIMITS: return "Peer at its connection limit";
            case SSU2Util.REASON_VERSION: return "Incompatible version";
            case SSU2Util.REASON_NETID: return "Wrong network ID";
            case SSU2Util.REASON_REPLACED: return "Connection replaced";
            default: return "Unknown error";
        }
    }

}
