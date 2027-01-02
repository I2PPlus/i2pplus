package net.i2p.router.networkdb.kademlia;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.crypto.EncType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.kademlia.KBucketSet;
import net.i2p.kademlia.XORComparator;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.Job;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.router.util.RandomIterator;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Log;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.SystemVersion;

/**
 * <p>Traditional Kademlia iterative search with enhanced robustness.
 * <p>
 * Continues searching when initial lookup fails by iteratively querying
 * closer-to-the-key peers returned in DatabaseSearchReplyMessages. Unlike traditional
 * Kademlia, doesn't stop when no closer keys are available - keeps searching
 * until timeout or maximum search limit is reached.
 * <p>
 * Key differences from {@link FloodOnlySearchJob}:
 * - Chases peers in DSRM immediately rather than waiting
 * - Searches one peer at a time with individual per-search timeouts
 * - Uses total timeout rather than per-search timeouts
 * - Longer overall timeout for better success rates
 * - Reduces search traffic by half compared to parallel approaches
 * <p>
 * Advantages over flood-only approaches:
 * - More robust in large networks with incomplete floodfill knowledge
 * - Better success rates through sequential searching
 * - Reduced network traffic through single-peer queries.
 *
 * @since 0.8.9
 */
public class IterativeSearchJob extends FloodSearchJob {
    /** <p>Peers not sent to yet, sorted closest-to-the-routing-key. */
    private final SortedSet<Hash> _toTry;
    /** <p>Query sent, no reply yet. */
    private final Set<Hash> _unheardFrom;
    /** <p>Query sent, failed, timed out, or got DSRM. */
    private final Set<Hash> _failedPeers;
    /** <p>True once any peer replied (DSRM); distinguishes definitive fails from pure timeouts. */
    private volatile boolean _sawReply;
    /** <p>The time the query was sent to a peer, which we need to update profiles correctly. */
    private final Map<Hash, Long> _sentTime;
    /** <p>The routing key. */
    private final Hash _rkey;
    /** <p>This is a marker to register with the MessageRegistry, it is never sent. */
    private OutNetMessage _out;
    /** <p>The local destination to search from, null if none. */
    private final Hash _fromLocalDest;
    /** <p>Hash to always query first, set from a router property for testing. */
    private static Hash _alwaysQueryHash;
    /** <p>Max number of peers to query. */
    private final int _totalSearchLimit;
    /**
     * <p>Masked-IP keys, ports and family options of the peers already queried by
     * this search, used to avoid querying several peers of one entity. The
     * three key spaces stay separate, so a masked IP can never collide with a
     * port or a family. See {@link #collectFingerprint} for the encoding.
     */
    private final Set<Long> _maskedIPs;
    /** <p>The service ports the results must match. */
    private final Set<Integer> _ports;
    /** <p>The families the results must match. */
    private final Set<String> _families;
    /**
     * <p>Scratch buffers for one candidate's keys, filled by
     * {@link #collectFingerprint} and consumed by {@link #fingerprintClaimed} /
     * {@link #claimFingerprint}. The IP and port key spaces are counted
     * separately, so neither array can hold a stale entry from the previous
     * candidate. Sized by {@link #MAX_FINGERPRINT_ENTRIES}, a hard cap on the
     * keys any one peer can contribute. Reused across candidates.
     */
    private final long[] _fingerprintIPs;
    /** <p>Ports used for the fingerprint matching. */
    private final int[] _fingerprintPorts;
    /** <p>The one family option of the current candidate, or null. */
    private String _fingerprintFamily;
    /** <p>Number of entries used in {@link #_fingerprintIPs}. */
    private int _fingerprintIPCount;
    /** <p>Number of entries used in {@link #_fingerprintPorts}. */
    private int _fingerprintPortCount;
    /**
     * <p>The peers left out of the search, at either gate: the soft-signal gate in
     * {@link #retry()}, and the hard checks inside {@link #sendQuery} that
     * decided not to ask this candidate at all. Membership here means "no lookup
     * message ever went to this peer", which is what keeps a passed-over
     * candidate out of the query budget and off the negative-lookup cache.
     */
    private final Set<Hash> _skippedPeers;
    /** <p>Floodfill peers we've sent queries to in this search — for active-query tracking. */
    private final Set<Hash> _queriedFloodfills;
    /** <p>Set once the candidate set has been widened for beta confirmation. Guarded by this. @since 0.9.71+. */
    private boolean _widened;
    /**
     * <p>Why the search stopped of its own accord - expired window, spent query
     * allowance - or null when it ended by timeout or drop. Read only by
     * {@link #failed()} to put the reason in the failure log line, and written
     * immediately before that call, so it needs no lock.
     *
     * @since 0.9.72+
     */
    private volatile String _giveUpReason;

    /**
     * <p>Index into {@link #_skipReasons}: the candidate is too old to store a
     * reply to, so it cannot answer a LeaseSet lookup at all.
     *
     * @since 0.9.72+
     */
    static final int SKIP_TOO_OLD = 0;
    /**
     * <p>Index into {@link #_skipReasons}: the client whose tunnels the search uses
     * has no keys in the key manager, so there is nothing to encrypt the reply to.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_CLIENT_KEYS = 1;
    /**
     * <p>Index into {@link #_skipReasons}: no RouterInfo for the candidate, so its
     * reply capabilities cannot be checked.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_PEER_ROUTERINFO = 2;
    /**
     * <p>Index into {@link #_skipReasons}: neither the client nor the candidate
     * supports a reply this router can decrypt - typically a post-quantum client
     * and a floodfill that predates ratchet replies.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_REPLY_SUPPORT = 3;
    /**
     * <p>Index into {@link #_skipReasons}: no inbound tunnel to receive the reply on.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_REPLY_TUNNEL = 4;
    /**
     * <p>Index into {@link #_skipReasons}: no outbound or inbound tunnel at all, the
     * path that used to end the search without writing a single line.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_TUNNEL = 5;
    /**
     * <p>Index into {@link #_skipReasons}: the peer cannot do an AEAD reply and this
     * search cannot fall back to an unencrypted one, so the query was built and
     * then dropped.
     *
     * @since 0.9.72+
     */
    static final int SKIP_NO_AEAD = 6;
    /**
     * <p>Index into {@link #_skipReasons}: a client's LeaseSet lookup with no
     * RouterInfo for the candidate, so the query cannot be garlic-encrypted to it,
     * and the unencrypted lookup that would go instead carries the client's
     * destination hash through the client's own tunnels.
     *
     * @since 0.9.72+
     */
    static final int SKIP_UNENCRYPTED_LS = 7;
    /** <p>How many skip reasons are tallied. */
    static final int SKIP_REASON_COUNT = 8;

    /**
     * <p>How many candidates were passed over for each reason, indexed by the
     * {@code SKIP_*} constants. A diagnostic tally: the searches that set it and
     * the one that reads it are the same search, and a lost increment only makes
     * the line understate, so it is not synchronised.
     *
     * @since 0.9.72+
     */
    private final int[] _skipReasons = new int[SKIP_REASON_COUNT];

    /**
     * <p>Lookup messages actually put on a tunnel by this search. Zero means the
     * search ended without ever asking anyone, which is a different finding from
     * a search that asked and was told no - and it is the only case the caller
     * cannot already see from its own elapsed time.
     * <p>This is also the number the search's own limits are measured against:
     * the query budget in {@link #retry()}, the beta-confirmation widening gate,
     * and the negative-lookup cache guard in {@link #failed()}. A candidate
     * passed over without a query must not advance any of the three, or a search
     * whose candidates are all unqueryable spends its budget, satisfies beta,
     * and records a definitive "no such destination" without having asked.
     * <p>
     * Atomic because one search is driven from several job-queue runners at
     * once: {@link #retry()} runs from {@link #runJob()}, from a reply
     * ({@link #failed(Hash, boolean)}) and from {@code newPeerToTry()}, and the
     * timeout sweep reaches the same instance from another thread. A plain
     * {@code ++} on a {@code volatile int} loses updates between those threads,
     * and every lost update is a query that spent a tunnel and was not counted
     * against the budget that stops the search.
     *
     * @since 0.9.72+
     */
    private final AtomicInteger _queriesSent = new AtomicInteger();

    /**
     * <p>Candidates named in the search's opening line. The set is counted, not
     * listed in full: a live router wrote 15,332 of those lines at 600 to 1,370
     * characters each, because every candidate went out as a full 43-character
     * base64 hash - and an unbracketed string that long is dead text in the log
     * viewer, while a bracketed one of that length is linkified as a lease set
     * rather than the router it is. Ten is the point where the names still fit on
     * one line beside their count, the tail counting the rest joining that same
     * line, so the whole list reads in one pass.
     */
    private static final int MAX_LOGGED_PEERS = 10;

    /** <p>Most non-floodfill peers queried. */
    private static final int MAX_NON_FF = 5;
    /** <p>Max number of peers to query. */
    private static final int TOTAL_SEARCH_LIMIT = 32;
    /** <p>Max number of peers to query if we are ff. */
    private static final int TOTAL_SEARCH_LIMIT_WHEN_FF = 24;
    /** <p>Extra peers to get from peer selector, as we may discard some before querying. */
    private static final int EXTRA_PEERS = 2;
    /** <p>Leading IP bytes counted as close. */
    private static final int IP_CLOSE_BYTES = 3;
    /**
     * <p>Kademlia's beta: before a search may die with candidates exhausted,
     * at least this many of the closest known peers must have been actually
     * queried. When candidates run out first, the candidate set is widened
     * once (see {@link #widenCandidatesLocked}).
     *
     * @since 0.9.71+
     */
    private static final int BETA_CONFIRM = 3;

    /**
     * <p>Failure-log reason: the search's window ran out before its next pass.
     * Package-visible so the test can pin the strings the log actually emits.
     *
     * @since 0.9.72+
     */
    static final String GIVE_UP_WINDOW = "Search window expired";

    /**
     * <p>Failure-log reason: under a second of the window is left, too little for
     * another query to be worth sending.
     *
     * @since 0.9.72+
     */
    static final String GIVE_UP_NO_TIME = "Too little time left to ask another peer";

    /**
     * <p>Failure-log reason: the search spent its whole query allowance with nothing
     * outstanding - the common ending for a destination nobody has.
     *
     * @since 0.9.72+
     */
    static final String GIVE_UP_BUDGET = "Query budget exhausted";

    /** <p>Config key for the total search time cap. */
    public static final String PROP_MAX_SEARCH_TIME = "netdb.maxSearchTime";
    /** <p>Default total search time cap (15s). */
    private static final long MAX_SEARCH_TIME_DEFAULT = 15*1000;
    /** <p>Total search time cap - dynamically loadable. */
    private static volatile long _maxSearchTime = MAX_SEARCH_TIME_DEFAULT;

    /**
     * <p>Skip policy for candidate floodfill peers: a peer is skipped only when
     * at least one other candidate remains, so a starved search always makes
     * progress. Cooldown, overload, and IP-closeness are soft signals.
     *
     * @param recentlyQueried true if the peer was queried within the cooldown period
     * @param overloaded true if the peer already has MAX_CONCURRENT_PER_FLOODFILL active queries
     * @param ipClose true if the peer shares IPs with an already-queried peer
     * @param remainingCandidates number of candidate peers left after this one is removed
     * @return true if the peer should be skipped
     */
    static boolean shouldSkipPeer(boolean recentlyQueried, boolean overloaded, boolean ipClose, int remainingCandidates) {
        return (recentlyQueried || overloaded || ipClose) && remainingCandidates > 1;
    }

    /**
     * <p>Pure decision: is the concurrent-query cap what stopped this search from
     * asking another peer?
     * <p>The cap binds only while peers remain to ask. A search that has run out
     * of candidates is held by its candidate list, not by the cap, and counting
     * that as a cap event sizes the cap from a queue that never existed.
     *
     * @param pending queries out with no reply yet
     * @param maxConcurrent the concurrent-query cap in effect
     * @param candidatesWaiting peers still queued to be asked
     * @return true when the cap, not an empty candidate list, is the constraint
     * @since 0.9.72+
     */
    static boolean fanoutCapped(int pending, int maxConcurrent, int candidatesWaiting) {
        return pending >= maxConcurrent && candidatesWaiting > 0;
    }

    /**
     * <p>Upper bound on the keys one peer can contribute: the comm system's
     * address plus at most {@link #MAX_RI_ADDRESSES} netDb addresses. RouterInfo
     * rejects a longer parsed or assigned address list, so this is a hard cap.
     *
     * @since 0.9.71+
     */
    private static final int MAX_RI_ADDRESSES = 16;
    /**
     * <p>Fingerprint entries we can store in a reply.
     *
     * @since 0.9.71+
     */
    private static final int MAX_FINGERPRINT_ENTRIES = 1 + MAX_RI_ADDRESSES;

    /**
     * <p>Look up a peer's RouterInfo in the router's main NetDb, skipping the full
     * validation performed by
     * {@link net.i2p.router.NetworkDatabaseFacade#lookupRouterInfoLocally(Hash)}.
     * The main NetDb is used rather than this job's facade, which may be a client
     * NetDb.
     *
     * @param ctx the router context
     * @param peer the peer hash
     * @return the RouterInfo, or null if not held as a RouterInfo
     * @since 0.9.71+
     */
    private static RouterInfo lookupRIUnvalidated(RouterContext ctx, Hash peer) {
        DatabaseEntry ds = ctx.netDb().lookupLocallyWithoutValidation(peer);
        if (ds != null && ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)
            return (RouterInfo) ds;
        return null;
    }

    /**
     * <p>Collect one candidate's fingerprint keys into the reusable scratch
     * buffers, without claiming them.
     * <p>Masked IPs are packed into a {@code long} via
     * {@link FloodfillPeerSelector#maskedIPKey(byte[], int)} (whose IPv4/IPv6
     * marker bit keeps the address families apart), ports into an {@code int},
     * and the family option kept as the String it is.
     *
     * @param ctx the router context
     * @param peer hash of the candidate to fingerprint
     * @param mask byte count to match
     * @since 0.9.71+
     */
    private void collectFingerprint(RouterContext ctx, Hash peer, int mask) {
        int ipCount = 0;
        int portCount = 0;
        byte[] commIP = ctx.commSystem().getIP(peer);
        if (commIP != null) {
            _fingerprintIPs[ipCount++] = FloodfillPeerSelector.maskedIPKey(commIP, mask);
        }
        RouterInfo info = lookupRIUnvalidated(ctx, peer);
        String family = null;
        if (info != null) {
            for (RouterAddress pa : info.getAddresses()) {
                byte[] ip = pa.getIP();
                if (ip == null) continue;
                _fingerprintIPs[ipCount++] = FloodfillPeerSelector.maskedIPKey(ip, mask);
                // Routers with a common port may be run by a single entity
                // with a common configuration
                int port = pa.getPort();
                if (port > 0) _fingerprintPorts[portCount++] = port;
            }
            family = info.getOption("family");
        }
        _fingerprintIPCount = ipCount;
        _fingerprintPortCount = portCount;
        _fingerprintFamily = family;
    }

    /**
     * <p>Is any key of the candidate collected by {@link #collectFingerprint}
     * already claimed by a peer this search has queried?
     * <p>Test-only: the caller may still reject the candidate on other
     * grounds and must then claim nothing.
     *
     * @return true if any key was already claimed
     * @since 0.9.71+
     */
    private boolean fingerprintClaimed() {
        for (int i = 0; i < _fingerprintIPCount; i++) {
            if (_maskedIPs.contains(_fingerprintIPs[i])) {return true;}
        }
        for (int i = 0; i < _fingerprintPortCount; i++) {
            if (_ports.contains(_fingerprintPorts[i])) {return true;}
        }
        return _fingerprintFamily != null && _families.contains(_fingerprintFamily);
    }

    /**
     * <p>Claim every key collected by {@link #collectFingerprint}, so later
     * candidates of the same entity are skipped.
     *
     * @since 0.9.71+
     */
    private void claimFingerprint() {
        for (int i = 0; i < _fingerprintIPCount; i++) {
            _maskedIPs.add(_fingerprintIPs[i]);
        }
        for (int i = 0; i < _fingerprintPortCount; i++) {
            _ports.add(_fingerprintPorts[i]);
        }
        if (_fingerprintFamily != null) _families.add(_fingerprintFamily);
    }

    /**
     * <p>The current total search time cap.
     * @return the cap in ms
     * @since 0.9.71+
     */
    public static long getMaxSearchTime() { return _maxSearchTime; }

    /**
     * <p>The total search time cap this class ships with, before any tuned value
     * is applied - what the cap means when nothing has touched it. The tuner
     * needs that figure as its revert target: the live value is the static its
     * own applyValue writes, so reading that instead makes a cap an earlier pass
     * moved the default the parameter heals back to.
     *
     * @return the shipped cap in ms, 15s
     * @since 0.9.72+
     */
    public static int getDefaultMaxSearchTimeMs() { return (int) MAX_SEARCH_TIME_DEFAULT; }

    /**
     * <p>Total search time cap. Tuner may call this.
     *
     * @param val ms, clamped to [10s, 30s]
     * @since 0.9.71+
     */
    public static void setMaxSearchTime(int val) {
        _maxSearchTime = Math.max(10*1000, Math.min(30*1000, val));
    }

    /** <p>Cache size for recently completed peer replies to avoid false positive bans. */
    private static final int COMPLETED_CACHE_SIZE = 8192;
    /** <p>Config key for the late reply grace period. */
    private static final String PROP_LATE_REPLY_GRACE = "netDb.lateReplyGracePeriod";
    /** <p>Default grace period for late replies (5 min). */
    private static final long LATE_REPLY_GRACE_PERIOD_DEFAULT = 5L*60*1000;
    /** <p>Grace period for late replies - dynamically loadable. */
    private static volatile long _lateReplyGracePeriod = LATE_REPLY_GRACE_PERIOD_DEFAULT;

/**
 * <p>Reload grace period from properties (for dynamic tuning).
 * Console may call this.
 * @param ctx router context for property lookup
 * @return current grace period in ms
 */
    public static long reloadGracePeriod(RouterContext ctx) {
        long period = ctx.getProperty(PROP_LATE_REPLY_GRACE, LATE_REPLY_GRACE_PERIOD_DEFAULT);
        _lateReplyGracePeriod = period;
        return period;
    }
    /**
     * <p>Reads the grace period for late replies.
     *
     * @return the period, in ms
     */
    private static long getGracePeriod() {
        return _lateReplyGracePeriod;
    }
    /** <p>Static cache of recently completed searches: peer hash -&gt; expiration timestamp. */
    private static final ConcurrentHashMap<Hash, Long> _recentlyCompleted = new ConcurrentHashMap<>(COMPLETED_CACHE_SIZE);
    /**
     * <p>
     * The time before we give up and start a new search - much shorter than the message's expire time
     * Longer than the typ. response time of 1.0 - 1.5 sec, but short enough that we move
     * on to another peer quickly.
     */
    private final long _singleSearchTime;

    /**
     * <p>The default single search time.
     */
    private static final long SINGLE_SEARCH_TIME = 6L*1000;
    /** <p>Smallest single search time, in ms. */
    private static final long MIN_SINGLE_SEARCH_TIME = 1000;

    /** <p>The actual expire time for a search message. */
    private static final long SINGLE_SEARCH_MSG_TIME = 15L*1000;

    /**
     * <p>Use instead of CONCURRENT_SEARCHES in super() which is final.
     * For now, we don't do concurrent, but we keep SINGLE_SEARCH_TIME very short,
     * so we have effective concurrency in that we fail a search quickly.
     */
    private int _maxConcurrent;
    /**
     * <p>The default _maxConcurrent, 4 on a slow system, otherwise 16.
     */
    private static volatile int _maxConcurrentDefault = SystemVersion.isSlow() ? 4 : 16;

    /**
     * <p>Maximum concurrent default value.
     *
     * @return the max concurrent default
     * @since 0.9.70+
     */
    public static int getMaxConcurrentDefault() { return _maxConcurrentDefault; }

    /**
     * <p>Maximum concurrent default value, clamped to [1, 64].
     *
     * @param val the new default
     * @since 0.9.70+
     */
    public static void setMaxConcurrentDefault(int val) { _maxConcurrentDefault = Math.max(1, Math.min(64, val)); }

    /**
     * <p>Adaptive deadline cap (ms) for LeaseSet lookups only.
     * RouterInfo lookups continue to use {@link #getMaxSearchTime}.
     * Tuned live by the Tuner toward ~4x the observed {@code netDb.successTime},
     * floored so healthy-but-slow searches aren't abandoned. Defaults to
     * the max search time so behavior is unchanged until the Tuner adjusts it.
     * @since 0.9.70+
     */
    private static volatile int _maxLeaseSetLookupTime = (int) MAX_SEARCH_TIME_DEFAULT;

    /**
     * <p>Adaptive deadline cap (ms) for RouterInfo lookups.
     * Used for transit next-hop lookups, where a message is held until the
     * lookup completes or times out; a long hold during a spike tanks transit
     * throughput. Defaults to a shorter cap than the max search time so a missing
     * or unreachable RouterInfo fails fast and the source can reroute. Tuned
     * live by the Tuner toward ~4x the observed {@code netDb.successTime}.
     * @since 0.9.70+
     */
    private static volatile int _maxRouterInfoLookupTime = 5*1000;

    /**
     * <p>The RouterInfo lookup deadline cap in effect, adjusted live by the Tuner.
     * @return the current RouterInfo lookup deadline cap in ms
     * @since 0.9.70+
     */
    public static int getMaxRouterInfoLookupTime() { return _maxRouterInfoLookupTime; }

    /**
     * <p>Set the RouterInfo lookup deadline cap, normally called by the Tuner.
     * @param val RouterInfo lookup deadline cap in ms, clamped to [5000, max search time]
     * @since 0.9.70+
     */
    public static void setMaxRouterInfoLookupTime(int val) {
        _maxRouterInfoLookupTime = Math.max(5000, Math.min((int) getMaxSearchTime(), val));
    }

    /**
     * <p>The LeaseSet lookup deadline cap in effect, adjusted live by the Tuner.
     * @return the current LeaseSet lookup deadline cap in ms
     * @since 0.9.70+
     */
    public static int getMaxLeaseSetLookupTime() { return _maxLeaseSetLookupTime; }

    /**
     * <p>Set the LeaseSet lookup deadline cap, normally called by the Tuner.
     * @param val LeaseSet lookup deadline cap in ms, clamped to [3000, max search time]
     * @since 0.9.70+
     */
    public static void setMaxLeaseSetLookupTime(int val) {
        _maxLeaseSetLookupTime = Math.max(3000, Math.min((int) getMaxSearchTime(), val));
    }

    /**
     * <p>Property toggling encryption of the RouterInfo sent in a lookup.
     */
    public static final String PROP_ENCRYPT_RI = "router.encryptRouterLookups";

    /** <p>Only on fast boxes, for now. */
    public static final boolean DEFAULT_ENCRYPT_RI = NativeBigInteger.isNative();

    /**
     * <p>Lookup using exploratory tunnels.
     * @param ctx the router context
     * @param facade the network database the key is looked up in
     * @param key the hash to search for, a RouterInfo or LeaseSet hash
     * @param onFind run when the search returns a result
     * @param onFailed run when the search fails or the timeout expires
     * @param timeoutMs milliseconds to search for, before the per-type deadline caps are applied
     * @param isLease true to search for a LeaseSet, false for a RouterInfo
     */
    public IterativeSearchJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash key,
                              Job onFind, Job onFailed, int timeoutMs, boolean isLease) {
        this(ctx, facade, key, onFind, onFailed, timeoutMs, isLease, null);
    }

    /** <p>Tuner-set search limit, negative if unset. */
    private static volatile int _tunedSearchLimit = -1;
    /** <p>Tuner-set single search time, negative if unset. */
    private static volatile int _tunedSingleSearchTime = -1;

    /**
     * <p>Set the search limit (called by Tuner).
     * @param limit the total search request limit
     * @since 0.9.71+
     */
    public static void setSearchLimit(int limit) { _tunedSearchLimit = limit; }
    /**
     * <p>Set the single search time (called by Tuner).
     * @param ms the single-search time in milliseconds
     * @since 0.9.71+
     */
    public static void setSingleSearchTime(int ms) { _tunedSingleSearchTime = ms; }
    /**
     * <p>The per-peer reply budget this class ships with, before any operator
     * property or tuned value is applied. The tuner needs that figure as its
     * revert target - reading the live value instead makes an operator's own
     * {@code netdb.singleSearchTime} the default the parameter heals back to,
     * and a value below the tuning band then pins the revert target to the band
     * floor for the life of the install.
     *
     * @return the shipped per-peer budget in ms, 6s
     * @since 0.9.72+
     */
    public static int getDefaultSingleSearchTimeMs() { return (int) SINGLE_SEARCH_TIME; }
    /**
     * <p>The search limit in effect, tuned value if set else config.
     * @param ctx the router context
     * @param def fallback when neither tuned nor configured
     * @return the total search request limit
     * @since 0.9.71+
     */
    public static int getSearchLimit(RouterContext ctx, int def) {
        int t = _tunedSearchLimit;
        if (t >= 0) return t;
        return ctx.getProperty("netdb.searchLimit", def);
    }
    /**
     * <p>The candidate limit this class ships with, before any operator property
     * or tuned value is applied - 24 peers once a floodfill is past its first
     * hour, 32 otherwise. The auto-tuner needs that figure as its revert target:
     * reading the live value instead makes an operator's own
     * {@code netdb.searchLimit} the default the parameter heals back to, and a
     * router holding 11 there - below the tuning band's 16 - pinned the revert
     * target to the band floor, so the candidate set could only ever be cut.
     *
     * @param isFloodfill whether the facade running the search is floodfill-enabled
     * @param uptimeMs how long this router has been running, in ms
     * @return the shipped candidate limit in peers
     * @since 0.9.72+
     */
    public static int getDefaultSearchLimit(boolean isFloodfill, long uptimeMs) {
        return isFloodfill && uptimeMs > 60*60*1000 ? TOTAL_SEARCH_LIMIT_WHEN_FF : TOTAL_SEARCH_LIMIT;
    }
    /**
     * <p>The single search time in effect, tuned value if set else config.
     * @param ctx the router context
     * @param def fallback when neither tuned nor configured
     * @return the single-search time in milliseconds
     * @since 0.9.71+
     */
    public static int getSingleSearchTime(RouterContext ctx, int def) {
        int t = _tunedSingleSearchTime;
        if (t >= 0) return t;
        return ctx.getProperty("netdb.singleSearchTime", def);
    }

    /**
     * <p>Lookup using the client's tunnels.
     * Do not use for RI lookups down client tunnels,
     * as the response will be dropped in InboundMessageDistributor.
     * @param ctx the router context
     * @param facade the network database the key is looked up in
     * @param key the hash to search for, a RouterInfo or LeaseSet hash
     * @param onFind run when the search returns a result
     * @param onFailed run when the search fails or the timeout expires
     * @param timeoutMs milliseconds to search for, before the per-type deadline caps are applied
     * @param isLease true to search for a LeaseSet, false for a RouterInfo
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.10
     */
    public IterativeSearchJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash key,
                              Job onFind, Job onFailed, int timeoutMs, boolean isLease, Hash fromLocalDest) {
        super(ctx, facade, key, onFind, onFailed, timeoutMs, isLease);
        int known = ctx.netDb().getKnownRouters();
        int totalSearchLimit = getDefaultSearchLimit(facade.floodfillEnabled(), ctx.router().getUptime());
        // RouterInfo lookups are capped well below the max search time so transit
        // next-hop lookups for a missing peer fail fast instead of holding the
        // message; LeaseSet lookups use their own adaptive cap.
        _timeoutMs = Math.min(timeoutMs, _maxRouterInfoLookupTime);
        if (isLease) {_timeoutMs = Math.min(Math.min(timeoutMs * 3, (int) getMaxSearchTime()), _maxLeaseSetLookupTime);}
        _expiration = _timeoutMs + ctx.clock().now();
        _rkey = ctx.routingKeyGenerator().getRoutingKey(key);
        _toTry = new TreeSet<>(new XORComparator<>(_rkey));
        _totalSearchLimit = getSearchLimit(ctx, totalSearchLimit);
        int fpCap = 2 * (_totalSearchLimit + EXTRA_PEERS);
        _maskedIPs = new HashSet<>(fpCap);
        _ports = new HashSet<>(fpCap);
        _families = new HashSet<>(4);
        _fingerprintIPs = new long[MAX_FINGERPRINT_ENTRIES];
        _fingerprintPorts = new int[MAX_FINGERPRINT_ENTRIES];
        _fingerprintFamily = null;
        _fingerprintIPCount = 0;
        _fingerprintPortCount = 0;
        _singleSearchTime = getSingleSearchTime(ctx, (int) SINGLE_SEARCH_TIME);
        _unheardFrom = new HashSet<>(CONCURRENT_SEARCHES);
        _failedPeers = new HashSet<>(_totalSearchLimit);
        _skippedPeers = new HashSet<>(4);
        _queriedFloodfills = new HashSet<>(4);
        _sentTime = new ConcurrentHashMap<>(_totalSearchLimit);
        _fromLocalDest = fromLocalDest;
        _maxConcurrent = (ctx.router().getUptime() > 30*60*1000 || known > 1000) ? ctx.getProperty("netdb.maxConcurrent", _maxConcurrentDefault) :
                          ctx.getProperty("netdb.maxConcurrent", _maxConcurrentDefault + 1);
        if (fromLocalDest != null && !isLease && _log.shouldWarn()) {
            _log.warn("Iterative search for RouterInfo [" + key.toShortBase64() +
                         "] down client tunnel [" + fromLocalDest.toShortBase32() + "]");
        }
        // FloodSearchJob does not extend SearchJob, so increment here
        ctx.statManager().addRateData("netDb.searchCount", 1);
    }

    /**
     * <p>Execute the iterative search, selecting floodfill peers from the
     * k-buckets and sending DatabaseLookupMessages to each. Continues
     * until a reply is received or the search time expires.
     */
    @Override
    public void runJob() {
        if (_facade.isNegativeCached(_key)) {
            if (_log.shouldDebug()) {
                _log.debug("Not searching for a negative-cached " + entryKind(_isLease) + ' ' + keyTag());
            }
            cancelJob();
            return;
        }

        if (getContext().banlist().isBanlisted(_key)) {
            if (_log.shouldDebug()) {
                _log.debug("Not searching for a banlisted " + entryKind(_isLease) + ' ' + keyTag());
            }
            cancelJob();
            return;
        }

        // Resolved while this search sat in the job queue - a store or flood
        // landed the RI locally after the caller's own local check missed it.
        RouterInfo local = getContext().netDb().lookupRouterInfoLocally(_key);
        if (local != null) {
            if (_log.shouldDebug()) {
                // DEBUG and collapsed per key: 1,289 rows in 53 minutes at INFO. The entry
                // arrived while this search sat in the job queue, so no query went out -
                // a search that cost nothing is not a finding.
                _log.debugThrottled("search-local " + entryKind(_isLease) + ' ' + _key.toShortBase64(),
                                    "Search for " + entryKind(_isLease) + " " + keyTag() +
                                    " resolved locally -> Running find jobs, no query sent");
            }
            success();
            return;
        }

        long uptime = getContext().router().getUptime();

        // Pick some floodfill peers and send out the searches
        List<Hash> floodfillPeers;
        KBucketSet<Hash> ks = _facade.getKBuckets();
        if (ks != null) {
            // Ideally we would add the key to an exclude list, so we don't try to query a ff peer for itself,
            // but we're passing the rkey not the key, so we do it below instead in certain cases.
            floodfillPeers = ((FloodfillPeerSelector)_facade.getPeerSelector()).selectFloodfillParticipants(_rkey, _totalSearchLimit + EXTRA_PEERS, ks);
        } else {floodfillPeers = new ArrayList<>(_totalSearchLimit);}

        /*
         * For testing or local networks... we will pretend that the specified router is floodfill,
         * and always closest-to-the-key. May be set after startup but can't be changed or unset later.
         * Warning - experts only!
         */
        String alwaysQuery = getContext().getProperty("netDb.alwaysQuery");
        if (alwaysQuery != null && _alwaysQueryHash == null) {
            byte[] b = Base64.decode(alwaysQuery);
            if (b != null && b.length == Hash.HASH_LENGTH) {_alwaysQueryHash = Hash.create(b);}
        }

        if (floodfillPeers.isEmpty()) {
            // Ask anybody, they may not return the answer but they will return a few ff peers we can go look up,
            // so this situation should be temporary
            if (_log.shouldWarn() && uptime > 2*60*1000) {
                _log.warn("Cannot query remote floodfills -> None in NetDb we are able to ask");
            }
            List<Hash> all = new ArrayList<>(fallbackRouters(_facade.getAllRouters(),
                                                             getContext().netDb().getAllRouters()));
            if (all.isEmpty()) {
                if (_log.shouldLog(Log.ERROR) && uptime > 3*60*1000) {
                  _log.error("No peers in NetDb - reseed required");
                }
                failed();
                return;
            }
            Iterator<Hash> iter = new RandomIterator<>(all);
            // Limit non-FF to MAX_NON_FF, because we don't sort the FFs ahead of the non-FFS,
            // so once we get some FFs we want to be sure to query them
            for (int i = 0; iter.hasNext() && i < MAX_NON_FF; i++) {floodfillPeers.add(iter.next());}
        }
        final boolean empty;
        // Outside sync to avoid deadlock
        final Hash us = getContext().routerHash();
        synchronized(this) {
            _toTry.addAll(floodfillPeers);
            // Don't ask ourselves or the target
            _toTry.remove(us);
            _toTry.remove(_key);
            empty = _toTry.isEmpty();
        }
        if (empty) {
            if (_log.shouldWarn()) {
                _log.warn("Search for " + entryKind(_isLease) + " " + keyTag() +
                          " failed -> No floodfills in the NetDb");
            }
            failed(); // No floodfill peers, fail
            return;
        }
        // This OutNetMessage is never used or sent (setMessage() is never called), it's only
        // so we can register a reply selector.
        MessageSelector replySelector = new IterativeLookupSelector(getContext(), this);
        ReplyJob onReply = new FloodOnlyLookupMatchJob(getContext(), this);
        Job onTimeout = new FloodOnlyLookupTimeoutJob(getContext(), this);
        _out = getContext().messageRegistry().registerPending(replySelector, onReply, onTimeout);
        if (_log.shouldDebug()) {
            // DEBUG, and collapsed per key. At INFO this was 17,709 rows in 53 minutes,
            // 8.7% of the log - one per search pass, on a router that answers a search
            // every few hundred milliseconds. What a reader wants at INFO is how a search
            // ended, and that is on its own row; this one only says a pass started.
            _log.debugThrottled("search-start " + entryKind(_isLease) + ' ' + _key.toShortBase64(),
                                searchStartLine(entryKind(_isLease), keyTag(), routingKeyFingerprint(_rkey),
                                                _timeoutMs, _facade.toString()) +
                                PeerLogFormatter.peerList(_toTry, "Querying", _toTry.size(), MAX_LOGGED_PEERS));
        }
        retry();
    }

    /**
     * <p>Send lookups to one or more peers, up to the configured concurrent and total limits.
     */
    private void retry() {
        long now = getContext().clock().now();
        if (_expiration < now) {
            giveUp(GIVE_UP_WINDOW);
            return;
        }
        if (_expiration - MIN_SINGLE_SEARCH_TIME < now) { // not enough time left to bother
            giveUp(GIVE_UP_NO_TIME);
            return;
        }
        if (_expiration - 1500 < now)  {_expiration = now + 1500;}
        while (true) {
            Hash peer = null;
            final int asked;
            final int pend;
            synchronized (this) {
                if (_dead) {return;}
                pend = _unheardFrom.size();
                if (pend >= _maxConcurrent) {
                    if (fanoutCapped(pend, _maxConcurrent, _toTry.size()))
                        getContext().statManager().addRateData("netDb.searchFanoutCapped", pend);
                    return;
                }
                asked = _queriesSent.get();
            }
            // Only a lookup that actually left on a tunnel spends the budget.
            // A candidate rejected inside sendQuery() is recorded in
            // _skippedPeers, never in _failedPeers, so a search whose closest
            // candidates are all unqueryable still gets its full allowance of
            // real questions instead of dying with none asked.
            if (queryBudgetSpent(asked, _totalSearchLimit)) {
                // Nothing outstanding to hear back from: the allowance is spent
                // and every question came back empty, so stop now rather than
                // wait for the search timer. With replies still in flight, stop
                // asking and let them decide.
                if (pend == 0) {giveUp(GIVE_UP_BUDGET);}
                return;
            }
            // Even if pend and todo are empty, we don't fail, as there may be more peers coming via newPeerToTry()
            synchronized(this) {
                if (_alwaysQueryHash != null && !_unheardFrom.contains(_alwaysQueryHash) &&
                    !_failedPeers.contains(_alwaysQueryHash) &&
                    !_skippedPeers.contains(_alwaysQueryHash)) {
                    /*
                     * For testing or local networks... we will pretend that the specified router is floodfill,
                     * and always closest-to-the-key. May be set after startup but can't be changed or unset later.
                     * Warning - experts only!
                     */
                    peer = _alwaysQueryHash;
                } else {
                    if (_toTry.isEmpty()) {
                        // Beta confirmation: don't let the search die after
                        // one or two misses when closer-known peers remain
                        // unqueried.
                        widenCandidatesLocked();
                        if (_toTry.isEmpty()) {return;}
                    }
                    for (Iterator<Hash> iter = _toTry.iterator(); iter.hasNext(); ) {
                        Hash h = iter.next();
                        iter.remove();
                        boolean recentlyQueried = _facade.isRecentlyQueried(h);
                        boolean overloaded = _facade.isFloodfillOverloaded(h);
                        collectFingerprint(getContext(), h, IP_CLOSE_BYTES);
                        boolean ipClose = fingerprintClaimed();
                        if (shouldSkipPeer(recentlyQueried, overloaded, ipClose, _toTry.size())) {
                            // Only skip when alternatives remain - a starved search must still make progress
                            if (ipClose && _log.shouldDebug()) {
                                // DEBUG and collapsed per router: 6,471 rows in 53 minutes
                                // at INFO. The decision is routine - we already have enough
                                // routers at that address group - and it repeats for every
                                // search that touches the same cluster.
                                _log.debugThrottled("search-close " + h.toShortBase64(),
                                                    "Skipping a query to [" + h.toShortBase64() +
                                                    "] -> Too close to the peers already in the search");
                            }
                            _skippedPeers.add(h);
                            // go around again
                            continue;
                        }
                        claimFingerprint();
                        peer = h;
                        break;
                    }
                    if (peer == null) {return;}
                }
                _unheardFrom.add(peer);
            }
            sendQuery(peer, asked);
        }
    }

    /**
     * <p>When fewer than {@link #BETA_CONFIRM} peers have been queried and the
     * candidate list is exhausted, widen the candidate set once with the
     * closest known non-floodfill peers, so a failure is confirmed against
     * beta closest peers rather than declared after one or two misses.
     * One-shot: a search widens at most once. Caller must hold this lock.
     *
     * @since 0.9.71+
     */
    private void widenCandidatesLocked() {
        if (mayWidenForBeta(_widened, _dead, _queriesSent.get())) {
            _widened = true;
            // Cap so a huge netdb does not balloon the sorted set; the closest
            // 2x the search limit is far more than beta.
            addClosest(_toTry, _facade.getAllRouters(), _rkey, getContext().routerHash(), _key,
                       2 * _totalSearchLimit);
            if (_log.shouldDebug()) {
                // DEBUG and collapsed per key: 4,390 rows in 53 minutes at INFO, one per
                // search that ran out of floodfills and fell back to beta peers.
                _log.debugThrottled("search-widened " + entryKind(_isLease) + ' ' + _key.toShortBase64(),
                                    widenedLine(entryKind(_isLease), keyTag(), _toTry.size()));
            }
        }
    }

    /**
     * <p>The words for the kind of entry a search is for. The two kinds are searched
     * and reported differently, and the record has to say which one it is about -
     * the pair of records written before this one called a RouterInfo a "Router"
     * while their siblings called the same thing a "RouterInfo", so a reader
     * grepping one missed the other.
     *
     * @param isLease true when the entry is a LeaseSet, false for a RouterInfo
     * @return "LeaseSet" or "RouterInfo", never null
     * @since 0.9.72+
     */
    static String entryKind(boolean isLease) {
        return isLease ? "LeaseSet" : "RouterInfo";
    }

    /**
     * <p>The kademlia routing key for a search, as its eight-character fingerprint:
     * eight characters of its Base 64, unbracketed, the form every other key and
     * tag in the log uses. Bracketed, the console log viewer reads six characters
     * of Base 64 as a router hash and links the record to a router that does not
     * exist: the routing key is derived from the entry being searched for, and for
     * a LeaseSet it is not a router's hash at all.
     *
     * @param routingKey the routing key, or null for a search that never got one
     * @return the fingerprint to log, never null
     * @since 0.9.72+
     */
    static String routingKeyFingerprint(Hash routingKey) {
        if (routingKey == null) {return "no key";}
        String b64 = routingKey.toBase64();
        return b64 == null ? "no key" : b64.substring(0, Math.min(8, b64.length()));
    }

    /**
     * <p>The record for starting one iterative search: the entry wanted, the routing
     * key the candidate list is ordered by, how long the search may run, and which
     * database it is searching. The peers being queried are appended by the caller
     * through {@link PeerLogFormatter#peerList}.
     * <p>
     * The line written before this one pointed its arrow at the routing key - a
     * value, not an outcome - and bracketed that key, which made the log viewer
     * link it as a router.
     *
     * @param kind the entry kind, from {@link #entryKind(boolean)}
     * @param keyTag the entry's key tag, from {@link FloodSearchJob#keyTag()}
     * @param routingKeyFingerprint the routing key, from {@link #routingKeyFingerprint(Hash)}
     * @param timeoutMs how long the search may run, in ms
     * @param dbId the database being searched, as it names itself
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String searchStartLine(String kind, String keyTag, String routingKeyFingerprint, long timeoutMs,
                                  String dbId) {
        return "New search for " + kind + " " + keyTag + " -> Querying the closest peers" +
               " * Timeout: " + DataHelper.formatDuration(timeoutMs) +
               "\n* Routing key: " + routingKeyFingerprint + " * DbId: " + dbId;
    }

    /**
     * <p>The record for a search that had to widen its candidate list to confirm what
     * it found, and how many candidates it now holds.
     * <p>
     * The line written before this one said {@code widening candidates -> Beta
     * confirmation}: a gerund that never said what was widened, and an outcome
     * made of two nouns.
     *
     * @param kind the entry kind, from {@link #entryKind(boolean)}
     * @param keyTag the entry's key tag, from {@link FloodSearchJob#keyTag()}
     * @param candidates peers in the candidate list after widening
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String widenedLine(String kind, String keyTag, int candidates) {
        return "Search for " + kind + " " + keyTag +
               " widened its candidates -> Querying the beta peers closest to the key" +
               "\n* Candidates: " + candidates;
    }

    /**
     * <p>Pure decision: may this search widen its candidate set once to confirm the
     * failure against beta closest peers?
     * <p>The gate used to read {@code _failedPeers.size() + _unheardFrom.size()},
     * and every candidate rejected inside {@link #sendQuery} landed in
     * {@code _failedPeers}. A search starved of queryable peers therefore
     * satisfied the "we already asked beta peers" test with peers it had never
     * asked, and widening - the one response to a starved candidate list - was
     * switched off by the very condition that called for it. Count queries that
     * actually left instead.
     *
     * @param widened true if this search has already widened once
     * @param dead true if the search has already finished
     * @param queriesSent lookups this search actually put on a tunnel
     * @return true if the candidate set should be widened now
     * @since 0.9.72+
     */
    static boolean mayWidenForBeta(boolean widened, boolean dead, int queriesSent) {
        return !widened && !dead && queriesSent < BETA_CONFIRM;
    }

    /**
     * <p>Pure decision: has this search spent its allowance of queries?
     * <p>Measured against lookups actually dispatched, not against the peers
     * recorded as failed. A candidate rejected in {@link #sendQuery} - too old to
     * answer, no keys to encrypt a reply to, no AEAD support - was recorded as a
     * failed peer and consumed a slot of the budget, so a search whose closest
     * candidates were all unqueryable "completed" its budget without a packet
     * leaving. A live router reported 26.7 LeaseSet lookups per minute failing
     * having asked nobody, against 7 per minute failing having asked somebody.
     *
     * @param queriesSent lookups this search actually put on a tunnel
     * @param limit the search's total query allowance
     * @return true if no further query should be sent
     * @since 0.9.72+
     */
    static boolean queryBudgetSpent(int queriesSent, int limit) {
        return queriesSent >= limit;
    }

    /**
     * <p>Pure decision: does this failed search count as a definitive answer that
     * the key does not exist, so the negative lookup cache should hold that
     * verdict against it?
     * <p>The guard's own comment says a failure that contacted nobody is local and
     * must not poison the key, but it was fed {@code _unheardFrom.size() +
     * _failedPeers.size()}, and {@code _failedPeers} held every candidate
     * {@link #sendQuery} passed over without asking. A search that never put a
     * question on a tunnel therefore cleared the guard and cached "no such
     * destination" - which is how one rejected destination came to be fetched
     * 1,639 times: the cache entry expired, the same starved search ran again,
     * asked nobody, and re-cached the same wrong verdict.
     *
     * @param queriesSent lookups this search actually put on a tunnel
     * @param disconnected true if the router has no connections at all, in which
     *                     case no lookup could have arrived and a failure says
     *                     nothing about the key
     * @return true if the negative lookup cache should record this failure
     * @since 0.9.72+
     */
    static boolean poisonsNegativeCache(int queriesSent, boolean disconnected) {
        return !disconnected && NegativeLookupCache.countsAsDefinitiveFail(queriesSent);
    }

    /**
     * <p>Add the closest cap peers of allRouters, by XOR distance from rkey,
     * excluding us and key. Package private for testing.
     * <p>
     * Selects the cap closest rather than sorting everything: allRouters is the
     * whole netdb (up to 10 000 hashes) and this runs on the first failed lookup
     * of a key, so a full {@code O(n log n)} sort bought an ordering of entries
     * nobody reads. A bounded farthest-first heap keeps the cap closest in
     * {@code O(n log cap)}, and us and the target are skipped while walking
     * instead of by two {@code O(n)} list removals afterwards.
     *
     * @param candidates the search's candidate set to add to
     * @param allRouters known router hashes
     * @param rkey the routing key the search is chasing
     * @param us our router hash
     * @param key the lookup target
     * @param cap max peers to add; nothing is added when it is not positive
     */
    static void addClosest(Collection<Hash> candidates, Collection<Hash> allRouters, Hash rkey,
                           Hash us, Hash key, int cap) {
        if (cap <= 0) {return;}
        // Reverse order so the head is the farthest of the kept set and poll()
        // drops exactly the peer that should not have been kept.
        PriorityQueue<Hash> closest =
                new PriorityQueue<>(cap + 1, new XORComparator<Hash>(rkey).reversed());
        for (Hash h : allRouters) {
            if (h.equals(us) || h.equals(key)) {continue;}
            closest.offer(h);
            if (closest.size() > cap) {closest.poll();}
        }
        candidates.addAll(closest);
    }

    /**
     * <p>The peers a search may fall back to asking when it has no floodfill it is
     * able to ask.
     * <p>They come from the main NetDb, not from the facade the search happens
     * to run on. A client lookup runs on a client sub-DB facade, and
     * {@link net.i2p.router.NetworkDatabaseFacade#getAllRouters()} is empty for every client
     * DB by definition, so reading the fallback off the search's own facade
     * reads a database that can never answer. On a live router holding 6,094
     * routers, every floodfill it knew being below the 0.9.62 store gate, that
     * made this fallback dead: 270 LeaseSet searches in 12 minutes logged
     * "No peers in NetDb - reseed required" and failed in 3ms having asked
     * nobody, while the routers to ask were in the other database all along.
     *
     * @param searchDb the routers the facade this search runs on can name -
     *                 empty for a client sub-DB, the main NetDb's set otherwise
     * @param mainDb the routers the router knows as a whole, from the main NetDb
     * @return the set to choose fallback peers from, never null; empty only
     *         when the router knows no routers at all
     * @since 0.9.72+
     */
    static Set<Hash> fallbackRouters(Set<Hash> searchDb, Set<Hash> mainDb) {
        return searchDb.isEmpty() ? mainDb : searchDb;
    }

    /**
     * <p>Records that one more lookup actually left on a tunnel, and returns the
     * running total including this one. Atomic because one search is driven from
     * several job-queue runners at once - its own job, a reply and a timeout all
     * reach {@link #retry()} - and the total is what the query budget, the
     * beta-widening gate and the negative-cache guard are measured against, so a
     * lost update is a question that was asked and never counted.
     *
     * @return the lookups this search has sent, including this one
     * @since 0.9.72+
     */
    int recordQuerySent() {
        return _queriesSent.incrementAndGet();
    }

    /**
     * <p>Ask one candidate for the key. Any of the checks along the way can decide
     * the peer could not answer - it is too old to hold this key type, there is
     * no key to encrypt a reply to, no AEAD support, a zero-hop path that would
     * expose the target - and then no lookup is sent and the peer is recorded
     * with {@link #passedOver(Hash)} rather than as a failed query.
     *
     * @param peer who to send to
     * @param previouslyTried how many lookups this search has already put on a
     *                        tunnel; zero means this is the first, and the
     *                        first query picks the tunnel whose far end is
     *                        closest to the peer, later ones pick at random
     * @since 0.9.53 added previouslyTried param
     */
    private void sendQuery(Hash peer, int previouslyTried) {
        final RouterContext ctx = getContext();
        TunnelManagerFacade tm = ctx.tunnelManager();
        RouterInfo ri = ctx.netDb().lookupRouterInfoLocally(peer);
        if (ri != null && ctx.commSystem().getStatus() != Status.DISCONNECTED) {
            /*
             * Now that most of the netdb is Ed RIs and EC LSs, don't even bother
             * querying old floodfills that don't know about those sig types.
             * This is also more recent than the version that supports encrypted replies,
             * so we won't request unencrypted replies anymore either.
             */
            if (!StoreJob.shouldStoreTo(ri)) {
                _skipReasons[SKIP_TOO_OLD]++;
                passedOver(peer);
                if (_log.shouldDebug()) {
                    // One of the busiest lines in a live router's log: 100 stale
                    // peers wrote 80,499 copies in 8.7 min, because every search
                    // re-picks the same old candidates out of the reply set. The
                    // reason is a property of the peer, so the peer is the key the
                    // repeats collapse under.
                    String why = StoreJob.storeRejectReason(ri);
                    _log.debugThrottled("too-old-" + peer.toShortBase64(),
                                        "Not querying [" + peer.toShortBase64() + "] -> " +
                                        (why != null ? why : "Router too old to answer"));
                }
                return;
            }
        }
        TunnelInfo outTunnel;
        TunnelInfo replyTunnel;
        boolean isClientReplyTunnel;
        boolean isDirect;
        boolean supportsRatchet = false;
        boolean supportsElGamal = true;
        if (_fromLocalDest != null) {
            if (_isLease && ri == null) {
                // No RouterInfo means nothing to garlic-encrypt the query to, and
                // the plain query that would go instead names the client's own
                // destination hash to every hop of the client's tunnels.
                _skipReasons[SKIP_UNENCRYPTED_LS]++;
                passedOver(peer);
                if (_log.shouldInfo()) {
                    _log.info("Client search for LeaseSet " + keyTag() + " via [" +
                              peer.toShortBase64() + "] skipped -> " +
                              skipReasonText(SKIP_UNENCRYPTED_LS));
                }
                return;
            }
            // For all tunnel selections, the first time we pick the tunnel with the far-end closest
            // to the target. After that we pick a random tunnel, or else we'd pick the same tunnels every time.
            if (previouslyTried <= 0) {outTunnel = tm.selectOutboundTunnel(_fromLocalDest, peer);}
            else {outTunnel = tm.selectOutboundTunnel(_fromLocalDest);}
            if (outTunnel == null) {
                if (previouslyTried <= 0) {outTunnel = tm.selectOutboundExploratoryTunnel(peer);}
                else {outTunnel = tm.selectOutboundTunnel();}
            }
            LeaseSetKeys lsk = ctx.keyManager().getKeys(_fromLocalDest);
            supportsRatchet = lsk != null &&
                                  (lsk.isSupported(EncType.ECIES_X25519) || lsk.getPQDecryptionKey() != null) &&
                              DatabaseLookupMessage.supportsRatchetReplies(ri);
            supportsElGamal = !supportsRatchet &&
                              lsk != null &&
                              lsk.isSupported(EncType.ELGAMAL_2048);
            if (supportsElGamal || supportsRatchet) {
                // garlic encrypt to dest SKM
                if (previouslyTried <= 0) {replyTunnel = tm.selectInboundTunnel(_fromLocalDest, peer);}
                else {replyTunnel = tm.selectInboundTunnel(_fromLocalDest);}
                if (replyTunnel == null) {
                    // Fallback to exploratory inbound tunnel when client has none.
                    // The reply LS lands in the main netdb, but a stored copy is
                    // better than failing — the client can re-fetch via exploratory.
                    if (previouslyTried <= 0) {replyTunnel = tm.selectInboundExploratoryTunnel(peer);}
                    else {replyTunnel = tm.selectInboundTunnel();}
                    isClientReplyTunnel = false;
                } else {
                    isClientReplyTunnel = true;
                }
                if (replyTunnel == null) {
                    _skipReasons[SKIP_NO_REPLY_TUNNEL]++;
                    if (_log.shouldWarn())
                        _log.warn("Client search for " + (_isLease ? "LeaseSet" : "RouterInfo") +
                                  " " + keyTag() + " via [" + peer.toShortBase64() +
                                  "] failed -> No inbound tunnel to receive a reply");
                    failed();
                    return;
                }
            } else {
                // We don't have a way to request/get a ECIES-tagged reply,
                // sending reply down expl. tunnel gets the LS stored in the
                // main netdb where the client can't find it
                int reason = lsk == null ? SKIP_NO_CLIENT_KEYS :
                             ri == null ? SKIP_NO_PEER_ROUTERINFO : SKIP_NO_REPLY_SUPPORT;
                _skipReasons[reason]++;
                if (_log.shouldInfo()) {
                    _log.info("Client search for " + (_isLease ? "LeaseSet" : "RouterInfo") +
                              " " + keyTag() + " via [" + peer.toShortBase64() +
                              "] skipped -> " + skipReasonText(reason));
                }
                passedOver(peer);
                return;
            }
            isDirect = false;
        } else if ((!_isLease) && ri != null && ctx.commSystem().isEstablished(peer)) {
            /**
             * <p>
             * If it's a RI lookup, not from a client, and we're already connected, just ask directly
             * This also saves the ElG encryption for us and the decryption for the ff
             * <p>
             * There's no anonymity reason to use an expl. tunnel... the main reason is to limit
             * connections to the ffs. But if we're already connected, do it the fast and easy way.
             */
            outTunnel = null;
            replyTunnel = null;
            isClientReplyTunnel = false;
            isDirect = true;
            if (_facade.isClientDb() && _log.shouldWarn()) {
                _log.warn("Direct search selected in " + _facade + " -> Searching without a tunnel");
            }
            ctx.statManager().addRateData("netDb.RILookupDirect", 1);
        } else {
            if (previouslyTried <= 0) {
                outTunnel = tm.selectOutboundExploratoryTunnel(peer);
                replyTunnel = tm.selectInboundExploratoryTunnel(peer);
            } else {
                outTunnel = tm.selectOutboundTunnel();
                replyTunnel = tm.selectInboundTunnel();
            }
            isClientReplyTunnel = false;
            isDirect = false;
            ctx.statManager().addRateData("netDb.RILookupDirect", 0);
        }
        if ((!isDirect) && (replyTunnel == null || outTunnel == null)) {
            // This used to end the whole search without writing a line, so a
            // lookup that died in milliseconds left only the caller's duration
            // behind. The tally below is what names it.
            _skipReasons[SKIP_NO_TUNNEL]++;
            failed();
            return;
        }

        /*
         * As explained above, it's hard to keep the key itself out of the ff list, so let's just
         * skip it for now if the outbound tunnel is zero-hop. Yes, that means we aren't doing
         * double-lookup for a floodfill if it happens to be closest to itself and we are using
         * zero-hop exploratory tunnels. If we don't, the OutboundMessageDistributor ends up logging
         * errors for not being able to send to the floodfill, if we don't have an older netdb entry.
         */
        if (outTunnel != null && outTunnel.getLength() <= 1) {
            if (peer != null && peer.equals(_key)) {
                passedOver(peer);
                if (_log.shouldDebug()) {
                    _log.debug("Not sending zero-hop self-lookup of [" +
                               peer.toShortBase64() + "]");
                }
                return;
            }
            if (peer != null && _facade.lookupLocallyWithoutValidation(peer) == null) {
                passedOver(peer);
                if (_log.shouldDebug()) {
                    _log.debug("Not sending zero-hop lookup of [" +
                               peer.toShortBase64() + "] to UNKNOWN");
                }
                return;
            }
        }

        DatabaseLookupMessage dlm = new DatabaseLookupMessage(ctx, true);
        if (isDirect) {dlm.setFrom(ctx.routerHash());}
        else {
            dlm.setFrom(replyTunnel.getPeer(0));
            dlm.setReplyTunnel(replyTunnel.getReceiveTunnelId(0));
        }
        long now = ctx.clock().now();
        dlm.setMessageExpiration(now + SINGLE_SEARCH_MSG_TIME);
        dlm.setSearchKey(_key);
        dlm.setSearchType(_isLease ? DatabaseLookupMessage.Type.LS : DatabaseLookupMessage.Type.RI);

        if (_log.shouldDebug() && _key != null && peer != null) {
            // This query's ordinal: the counter is taken once the lookup is
            // dispatched, below, so this one is the next number. The two flags
            // only earn their own line when one of them is set - both were
            // false on 63% of the 153k queries in two log files.
            int attempt = _queriesSent.get() + 1;
            String tag = keyTag();
            StringBuilder buf = new StringBuilder(96);
            buf.append("Search");
            if (isDirect) {
                buf.append(" (direct)");
            }
            buf.append(" for ")
               .append(entryKind(_isLease))
               .append(isClientReplyTunnel ? " (via client reply tunnel)" : "")
               .append(' ').append(tag).append(" -> Attempt ").append(attempt)
               .append(" to [").append(peer.toShortBase64()).append(']');
            // Collapsed per search rather than written per query. A search asked
            // 46 peers on average, and this row was 499,721 of the 1,406,655 rows
            // in one ring's worth of logs - 36% of everything the router writes,
            // and the reason the ring holds barely 25 minutes. The search's own
            // summary row already says how many peers were queried, so what the
            // collapse costs us is the peer named on each of 45 identical rows.
            _log.debugThrottled("query " + tag, buf.toString());
        }
        if (peer != null) {_sentTime.put(peer, Long.valueOf(now));}
        getContext().statManager().addRateData("netDb.searchMessageCount", 1);

        EncType type = ri != null ? ri.getIdentity().getPublicKey().getType() : null;
        boolean encryptElG = ctx.getProperty(PROP_ENCRYPT_RI, DEFAULT_ENCRYPT_RI);
        I2NPMessage outMsg = null;
        if (isDirect) { /* ignored */ } // never wrap
        else if (_isLease || (encryptElG && type == EncType.ELGAMAL_2048 && ctx.jobQueue().getMaxLag() < 300) || type == EncType.ECIES_X25519) {
            /*
             * Full ElG is fairly expensive so only do it for LS lookups and for RI lookups on fast boxes.
             * If we have the ff RI, garlic encrypt it.
             */
            if (ri != null) {
                // Request encrypted reply - now covered by version check above, which is more recent
                if (!(type == EncType.ELGAMAL_2048 || (type == EncType.ECIES_X25519 && DatabaseLookupMessage.USE_ECIES_FF))) {
                    if (peer != null) {passedOver(peer);}
                    if (_log.shouldWarn()) {
                        _log.warn("Can't do encrypted lookup to [" + peer.toShortBase64() + "] with EncType " + type);
                    }
                    return;
                }

                MessageWrapper.OneTimeSession sess;
                if (isClientReplyTunnel) {
                    sess = MessageWrapper.generateSession(ctx, _fromLocalDest, SINGLE_SEARCH_MSG_TIME, !supportsRatchet);
                } else {
                    EncType ourType = ctx.keyManager().getPublicKey().getType();
                    boolean ratchet1 = ourType.equals(EncType.ECIES_X25519);
                    boolean ratchet2 = DatabaseLookupMessage.supportsRatchetReplies(ri);
                    if (ratchet1 && !ratchet2) {
                        _skipReasons[SKIP_NO_AEAD]++;
                        if (peer != null) {passedOver(peer);}
                        if (_log.shouldWarn()) {
                            _log.warn("Can't do encrypted lookup to [" + peer.toShortBase64() +
                                      "] -> Router does not support AEAD replies");
                        }
                        return;
                    }
                    supportsRatchet = ratchet1 && ratchet2;
                    sess = MessageWrapper.generateSession(ctx, ctx.sessionKeyManager(), SINGLE_SEARCH_MSG_TIME, !supportsRatchet);
                }
                String reply = "";
                if (sess != null) {
                    reply = replyClause(sess);
                    if (sess.tag != null) {
                        dlm.setReplySession(sess.key, sess.tag);
                    } else {
                        dlm.setReplySession(sess.key, sess.rtag);
                    }
                } else { // client went away, but send it anyway
                    if (_log.shouldDebug()) {_log.debug("Failed to encrypt for [" + ri.getHash().toShortBase64() + "] -> Sending anyway");}
                }

                outMsg = MessageWrapper.wrap(ctx, dlm, ri);
                // ElG can take a while so do a final check before we send it, a response may have come in.
                if (_dead) {
                    if (_log.shouldDebug()) {
                        _log.debug("Aborting send - finished while wrapping message to [" + peer.toShortBase64() + "]");
                    }
                    return;
                }
                if (_log.shouldDebug()) {
                    _log.debug("Encrypted DbLookupMsg for " + keyTag() +
                               " sent to [" + peer.toShortBase64() + ']' + reply);
                }
            }
        }
        if (outMsg == null) {outMsg = dlm;}
        if (isDirect) {
            if (_facade.isClientDb() && _log.shouldWarn()) {
                _log.warn("Sending direct search message in a client NetDb context (DbId: " + _facade + ')');
            }
            OutNetMessage m = new OutNetMessage(ctx, outMsg, outMsg.getMessageExpiration(),
                                                OutNetMessage.PRIORITY_MY_NETDB_LOOKUP, ri);
            ctx.commSystem().processMessage(m);
        } else {ctx.tunnelDispatcher().dispatchOutbound(outMsg, outTunnel.getSendTunnelId(0), peer);}
        // The search has now actually asked somebody. Everything above this point
        // is a candidate passed over without a query.
        recordQuerySent();

        // Mark as recently queried so other concurrent searches avoid this peer
        _facade.markQueried(peer);

        // Track active floodfill query count for load distribution.
        // The add and the increment must happen under the same lock as
        // releaseFloodfillQueries(): if the increment landed after a release
        // had already run, nothing would ever undo it, and since the counter
        // has no expiry sweep the floodfill would read as overloaded forever.
        if (peer != null) {
            synchronized(this) {
                if (!_dead) {
                    _queriedFloodfills.add(peer);
                    _facade.incrementActiveFloodfillQuery(peer);
                }
            }
        }

        // Set timeout based on resp. time from profile
        PeerProfile prof = getContext().profileOrganizer().getProfileNonblocking(peer);
        long exp = _singleSearchTime;
        if (prof != null && prof.getIsExpandedDB()) {
            RateStat dbrt = prof.getDbResponseTime();
            if (dbrt != null) {
                Rate r = dbrt.getRate(RateConstants.ONE_HOUR);
                if (r != null) {
                    long avg = (long) r.getAvgOrLifetimeAvg();
                    if (avg > 0) {
                        // We don't calculate RTO so just use a multiple of the RTT
                        exp = Math.min(exp, Math.max(MIN_SINGLE_SEARCH_TIME, (isDirect ? 2 : 3) * avg));
                    }
                }
            }
        }

        long expire = Math.min(_expiration, now + exp);
        // Use batched timeout instead of individual job
        _facade.registerSearchTimeout(peer, this, expire);
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue
     */
    @Override
    public String getName() {return "Start Iterative Search";}

    /**
     * <p>Names the cipher the reply to this lookup will be encrypted with, and the
     * tag that ties the answer back to this query, for the send line.
     * <p>One line says both what went out and how the answer comes back. The
     * session key itself is not printed: it is a secret, and its first six
     * characters in brackets were linkified as a router that does not exist.
     * The ElGamal session's tag is 32 bytes with nothing in the log that quotes
     * it back, so that path names the cipher only. Measured on 2026-11-26:
     * 149,277 AEAD requests in 23 minutes, each spending a second line to
     * repeat the key the query line had already named.
     *
     * @param sess the one-time reply session, may be null
     * @return {@code " -> ..."} clause, or an empty string when there is no
     *         session to name
     * @since 0.9.72+
     */
    static String replyClause(MessageWrapper.OneTimeSession sess) {
        if (sess == null) {return "";}
        if (sess.tag != null) {return " -> ElGamal reply";}
        return " -> AEAD reply tag: " + sess.rtag.toBase64();
    }

    /**
     * <p>Note that a peer replied (DSRM processed); subsequent total failure
     * counts as definitive toward the negative cache, not a pure timeout.
     * @since 0.9.71+
     */
    void markSawReply() { _sawReply = true; }

    /**
     * <p>Note that the peer did not respond with a DSM (either a DSRM, timeout, or failure).
     * This is not necessarily a total failure of the search.
     * @param peer the peer that failed
     * @param timedOut if true, will blame the peer's profile
     */
    void failed(Hash peer, boolean timedOut) {
        boolean isNewFail;
        if (_dead || getContext().banlist().isBanlisted(peer)) {return;}
        synchronized (this) {
            _unheardFrom.remove(peer);
            _queriedFloodfills.remove(peer);
            isNewFail = _failedPeers.add(peer);
        }
        _facade.decrementActiveFloodfillQuery(peer);
        if (isNewFail) {
            boolean isKnown = _facade.lookupLocallyWithoutValidation(peer) != null;
            if (timedOut) {
                getContext().profileManager().dbLookupFailed(peer);
                // One peer not answering a lookup is an ordinary event, and this
                // line was written 46,886 times in the 25 minutes the log ring
                // holds — the single largest message in it, and what pushes the
                // classes that matter out. Throttled on the condition rather than
                // the peer, so a burst collapses to a line that still says how
                // large it was; the per-peer blame is already in the profile.
                String timeoutMsg = peer != null
                                    ? "Search for " + (isKnown ? "known " : "") + "Router [" +
                                      peer.toShortBase64() + "] timed out"
                                    : "Search for a Router we have never seen timed out";
                _log.infoThrottled("lookup timeout", timeoutMsg);
            } else {
                // The peer answered and simply did not have the key - the
                // ordinary outcome of one hop of an iterative lookup, and it was
                // written once per peer per search at INFO: 205,711 lines in two
                // log files, some 360 MB a day, beside the search's own summary
                // line that already reports how many peers were asked.
                if (_log.shouldDebug()) {
                    if (peer != null) {
                        _log.debug("Search reply from [" + peer.toShortBase64() +
                                   "] held no match for " + keyTag() +
                                   (isKnown ? "" : " -> Router not known locally"));
                    } else {
                        _log.debug("Search reply from an unknown router held no match for " + keyTag());
                    }
                }
            }
        }
        retry();
    }

    /**
     * <p>A candidate this search decided not to ask: every check between picking the
     * peer and dispatching the lookup that found a reason the query could not be
     * answered - too old to hold the key type, no keys to encrypt a reply to, no
     * AEAD support, a zero-hop path that would leak the target.
     * <p>Record it as passed over, not as a failed query. {@link #failed(Hash,
     * boolean)} puts the peer in {@code _failedPeers}, and that set is what the
     * query budget, the beta-confirmation widening gate and the negative-lookup
     * cache guard all read, so a peer we never asked spent a slot of the budget,
     * counted toward "we asked beta peers", and let the search record a
     * definitive "no such destination" for a key it had never put a question to.
     * A passed-over peer is also not blamed in the profile manager: it never had
     * the chance to answer.
     *
     * @param peer the candidate we decided not to query, null for none
     * @since 0.9.72+
     */
    private void passedOver(Hash peer) {
        if (_dead || peer == null || getContext().banlist().isBanlisted(peer)) {return;}
        synchronized (this) {
            _unheardFrom.remove(peer);
            // The floodfill query counter is taken only once a lookup is
            // dispatched, so there is nothing to release here - but a peer that
            // was claimed and then rejected must not stay in the set, or
            // releaseFloodfillQueries() would decrement a count never taken.
            _queriedFloodfills.remove(peer);
            _skippedPeers.add(peer);
        }
        retry();
    }

    /**
     * <p>A new (floodfill) peer was discovered that may have the answer.
     * @param peer may not actually be new
     */
    void newPeerToTry(Hash peer) {
        // Don't ask ourselves or the target
        if (peer.equals(getContext().routerHash()) || peer.equals(_key) || getContext().banlist().isBanlisted(peer)) {
            if (getContext().banlist().isBanlisted(peer) && _log.shouldInfo()) {
                _log.info("Not querying banlisted peer [" + peer.toShortBase64() + "] received from DbSearchReplyMsg");
            }
            return;
        }
        RouterInfo ri = getContext().netDb().lookupRouterInfoLocally(peer);
        if (ri != null && !FloodfillNetworkDatabaseFacade.isFloodfill(ri)) {
            if (_log.shouldInfo()) {_log.info("Not querying non-Floodfill peer [" + peer.toShortBase64() + "] received from DbSearchReplyMsg");}
            return;
        }
        synchronized (this) {
            if (_failedPeers.contains(peer) || _unheardFrom.contains(peer) || _skippedPeers.contains(peer)) {return;} // already tried or skipped
            if (!_toTry.add(peer)) {return;} // already in the list
        }
        if (_log.shouldDebug()) {
            // One row either way, collapsed per router and outcome. The "already known"
            // case was 45,340 of the 46,611 lines this site wrote, and the "new to us"
            // case beside it is no finding either: 2,525 rows in 53 minutes, on a router
            // that relearns the same handful of floodfills from every search reply.
            _log.debugThrottled("search-peer " + peer.toShortBase64() + (ri != null ? " known" : " new"),
                                "Router [" + peer.toShortBase64() + "] in a DbSearchReplyMsg -> " +
                                (ri != null ? "Already known, added to the peers to try"
                                            : "New to us, added to the peers to try"));
        }
        retry();
    }

    /**
     * <p>Hash of the dest this query is from.
     * @return null for router
     * @since 0.9.13
     */
    public Hash getFromHash() {return _fromLocalDest;}

    /**
     * <p>Did we send a request to this peer?
     * @param peer the peer hash to check
     * @return true if a query was sent to this peer
     * @since 0.9.13
     */
    public boolean wasQueried(Hash peer) {
        synchronized (this) {return _unheardFrom.contains(peer) || _failedPeers.contains(peer);}
    }

    /**
     * <p>Was this peer recently queried (within grace period)?
     * Used to avoid false positive bans for late but legitimate replies.
     * @param peer the peer hash to check
     * @return true if the peer was queried recently and is in the grace period
     * @since 0.9.67
     */
    public static boolean wasRecentlyQueried(Hash peer) {
        Long expiration = _recentlyCompleted.get(peer);
        return expiration != null && expiration > System.currentTimeMillis();
    }

    /**
     * <p>Clear peer from grace period cache (received their response).
     * @param peer the peer hash to forget
     * @since 0.9.67
     */
    public static void clearRecentlyQueried(Hash peer) {
        _recentlyCompleted.remove(peer);
    }

    /**
     * <p>When did we send the query to the peer?
     * @param peer the peer to check
     * @return context time, or -1 if never sent
     */
    long timeSent(Hash peer) {
        Long rv = _sentTime.get(peer);
        return rv == null ? -1 : rv.longValue();
    }

    /**
     * <p>Cancels the search and delivers failure to all registered waiters, with no
     * stat, no negative cache and no blame - the key is already known, so the
     * search learned nothing and nothing failed. That is the only reason left to
     * cancel: a search that ran out of window or of query allowance ends through
     * {@link #giveUp(String)} instead, because that is a failed lookup and has to
     * be counted as one.
     * @since 0.9.65+
     */
    void cancelJob() {
        synchronized (this) {
            if (_dead) {return;}
            _dead = true;
        }
        _facade.complete(_key);
        releaseFloodfillQueries();
        for (Job j : _onFailed) {getContext().jobQueue().addJob(j);}
        _onFailed.clear();
    }

    /**
     * <p>Ends the search as a failure and records what made it stop.
     * <p>These endings went through {@link #cancelJob()}, which fires the
     * onFailed jobs and nothing else: no {@code netDb.lookupsFailed*} sample, no
     * negative-lookup cache entry, no {@code dbLookupFailed} blame for the peers
     * that never answered, and no log line. A search that spent its whole query
     * allowance and heard nothing back was invisible in every counter that
     * measures failing lookups, and its key stayed un-cached, so the caller asked
     * for the same destination again on its next pass.
     *
     * @param reason what made the search stop, for the failure log line
     * @since 0.9.72+
     */
    private void giveUp(String reason) {
        _giveUpReason = reason;
        failed();
    }

    /**
     * <p>Pure decision: the reason half of a search's failure log line.
     * <p>A search that stopped by its own decision says why; one that timed out
     * or was dropped says only whether it ever got as far as asking somebody,
     * because that is the difference the caller can act on.
     *
     * @param giveUpReason the reason recorded by {@link #giveUp}, null otherwise
     * @param neverQueried true when no lookup message ever left on a tunnel
     * @return the reason text, always capitalized and never empty
     * @since 0.9.72+
     */
    static String failureReason(String giveUpReason, boolean neverQueried) {
        if (giveUpReason != null)
            return giveUpReason;
        return neverQueried ? "No peer was ever queried" : "Every peer queried failed";
    }

    /**
     * <p>Decrement active floodfill query counters for all peers queried
     * by this search.  Called when the search completes, fails, or cancels.
     * @since 0.9.70+
     */
    private void releaseFloodfillQueries() {
        Set<Hash> toRelease;
        synchronized (this) {
            if (_queriedFloodfills.isEmpty())
                return;
            toRelease = new HashSet<>(_queriedFloodfills);
            _queriedFloodfills.clear();
        }
        for (Hash h : toRelease) {
            _facade.decrementActiveFloodfillQuery(h);
        }
    }

    /**
     * <p>Dropped by the job queue.
     * @since 0.9.31
     */
    @Override
    public void dropped() {failed();}

    /**
     * <p>Total failure.
     */
    @Override
    void failed() {
        synchronized (this) {
            if (_dead) {return;}
            _dead = true;
        }
        _facade.complete(_key);
        releaseFloodfillQueries();
        int tries;
        final List<Hash> unheard;
        final boolean sawReply;
        final boolean disconnected;
        synchronized(this) {
            // What we actually asked, not what we recorded as failed: a candidate
            // passed over without a query is neither.
            tries = _queriesSent.get();
            unheard = new ArrayList<>(_unheardFrom);
            sawReply = _sawReply;
        }
        disconnected = getContext().commSystem().getStatus() == Status.DISCONNECTED;
        if (poisonsNegativeCache(tries, disconnected)) {
            // Zero-try failures are local (no peer contacted) and must not poison the
            // key. Pure timeouts use a higher threshold so a brief tunnel outage
            // doesn't lock out a live destination.
            if (sawReply) {_facade.lookupFailed(_key);}
            else {_facade.lookupTimeout(_key);}
            // Same guard: a run of these is what the arrival row later measures, and
            // a failure that never reached the network opens no run.
            if (_isLease) {_facade.noteLeaseSetSearchFailed(_key);}
        }
        // A failed search reopens the key whatever the negative cache decides: the
        // entry we hold is no longer the network's latest answer, so the next send
        // asks again rather than waiting out the window of an older fetch.
        if (_isLease) {_facade.forgetLeaseSetFetched(_key);}
        getContext().messageRegistry().unregisterPending(_out);
        // Blame the unheard-from (others already blamed in failed() above)
        for (Hash h : unheard) {getContext().profileManager().dbLookupFailed(h);}
        long time = System.currentTimeMillis() - _created;
        // A search that stopped by its own decision names why; one that timed out
        // says only whether it got as far as asking somebody, and only that second
        // case is invisible to the caller, whose own line carries the duration.
        boolean neverQueried = _queriesSent.get() == 0;
        if (neverQueried ? _log.shouldWarn() : _log.shouldInfo()) {
            long timeRemaining = _expiration - getContext().clock().now();
            String kind = entryKind(_isLease);
            String reason = failureReason(_giveUpReason, neverQueried);
            String msg = searchFailedRow(kind, keyTag(), reason, neverQueried, tries, time,
                                         Math.max(0, timeRemaining), _skipReasons);
            // The reason is the finding, not which destination hit it: a router
            // with no tunnels yet fails every pending search in the same second,
            // and 36 of these rows went out in one second of one startup. One
            // line per reason, counting the rest.
            String key = "netdb-search-failed:" + kind + ':' + reason;
            if (neverQueried) {_log.warnThrottled(key, msg);}
            else {_log.infoThrottled(key, msg);}
        }
        if (tries > 0) {
            // Don't bias the stats with immediate fails
            getContext().statManager().addRateData("netDb.failedTime", time);
            getContext().statManager().addRateData("netDb.failedRetries", (long) tries - 1);
        }
        // The counter the console names "zero peers queried" used to key on the peers
        // recorded as failed, and a candidate passed over without a query is recorded
        // as a failed peer. A live router therefore reported no zero-try failures at
        // all beside 28 lookups that died in under 5 ms. What decides is whether a
        // query ever left on a tunnel.
        if (_queriesSent.get() > 0) {
            getContext().statManager().addRateData(
                _isLease ? "netDb.lookupsFailedLeaseSet" : "netDb.lookupsFailedRouterInfo", 1);
        } else {
            // Nothing was asked: no usable candidate, no tunnel, or the job was
            // dropped. Keep these out of the iterative-fail counters.
            getContext().statManager().addRateData(
                _isLease ? "netDb.lookupsFailedLeaseSetZeroTry" : "netDb.lookupsFailedRouterInfoZeroTry", 1);
        }
        for (Job j : _onFailed) {getContext().jobQueue().addJob(j);}
        _onFailed.clear();
    }

    /**
     * <p>The words for one {@code SKIP_*} reason, for the lines that report a
     * candidate passed over without a query.
     *
     * @param reason one of the {@code SKIP_*} constants
     * @return a prose reason, capitalized, never null
     * @since 0.9.72+
     */
    static String skipReasonText(int reason) {
        switch (reason) {
            case SKIP_TOO_OLD:             return "Router too old to answer";
            case SKIP_NO_CLIENT_KEYS:      return "No client keys to encrypt a reply to";
            case SKIP_NO_PEER_ROUTERINFO:  return "No RouterInfo for the peer";
            case SKIP_NO_REPLY_SUPPORT:    return "No ratchet or ElGamal reply support";
            case SKIP_NO_REPLY_TUNNEL:     return "No inbound tunnel to receive a reply";
            case SKIP_NO_TUNNEL:           return "No tunnel to send the query on";
            case SKIP_NO_AEAD:             return "Router cannot do an AEAD reply";
            case SKIP_UNENCRYPTED_LS:      return "Cannot encrypt the LeaseSet lookup";
            default:                       return "Reason unknown";
        }
    }

    /**
     * <p>How many candidates this search passed over without querying, in the log
     * form of {@link #skipTally(int[])}.
     *
     * @return the tally segments with their leading separators, or an empty string
     * @since 0.9.72+
     */
    String skipTally() {
        return skipTally(_skipReasons);
    }

    /**
     * <p>Formats a per-reason skip tally as a flat <code> * Skipped: N</code> total
     * followed by one <code> * Reason: N</code> segment per non-zero reason, in
     * {@code SKIP_*} index order. Empty when nothing was skipped, so a search that
     * queried everybody it considered keeps its line unchanged.
     * <p>
     * The total is kept flat and the reasons sit beside it rather than nested under
     * the {@code Skipped} label, so every segment of the emitted line is a
     * <code>key: value</code> pair at the same level.
     *
     * @param reasons counts indexed by the {@code SKIP_*} constants, at least
     *                {@link #SKIP_REASON_COUNT} long, never null
     * @return the tally segments with their leading separators, or an empty string
     * @since 0.9.72+
     */
    static String skipTally(int[] reasons) {
        List<String> segs = skipSegments(reasons);
        if (segs.isEmpty()) {return "";}
        StringBuilder buf = new StringBuilder(64 + 40 * SKIP_REASON_COUNT);
        for (String seg : segs) {buf.append(" * ").append(seg);}
        return buf.toString();
    }

    /**
     * <p>The same tally as the segments themselves, for a caller laying its row out with
     * {@link Log#packRow(String, List)} - the packer writes the separators, and a segment
     * that arrives carrying one is written twice.
     *
     * @param reasons counts indexed by the {@code SKIP_*} constants, at least
     *                {@link #SKIP_REASON_COUNT} long, never null
     * @return the {@code Skipped} total followed by one entry per non-zero reason, empty
     *         when nothing was skipped, never null
     * @since 0.9.72+
     */
    static List<String> skipSegments(int[] reasons) {
        List<String> segs = new ArrayList<>(SKIP_REASON_COUNT + 1);
        int total = 0;
        for (int i = 0; i < SKIP_REASON_COUNT; i++) {total += reasons[i];}
        if (total == 0) {return segs;}
        segs.add("Skipped: " + total);
        for (int i = 0; i < SKIP_REASON_COUNT; i++) {
            if (reasons[i] > 0) {segs.add(skipReasonText(i) + ": " + reasons[i]);}
        }
        return segs;
    }

    /**
     * <p>The row for a search that ended with no answer: the key, the reason, and how far
     * the search got.
     * <p>The count of peers asked was on every row, and on the row where nobody was asked it
     * said the head twice - {@code "No peer was ever queried"} beside {@code "Peers queried:
     * 0"} - while being the segment that ran the line to 101 columns, past the page. The
     * segments are packed rather than joined by hand, because the skip tally is one segment
     * per reason and the row's width depends on how many of them are non-zero.
     *
     * @param kind what was searched for, as {@code entryKind} names it
     * @param keyTag the key, in the bracketed short form the log page links
     * @param reason why the search ended, after the arrow
     * @param neverQueried true when no peer was asked at all - the reason names that, so the
     *                     row does not also print the zero
     * @param tries how many peers were asked
     * @param elapsedMs how long the search ran
     * @param windowMs how much of the search's window was left, never negative
     * @param reasons the skip counts indexed by the {@code SKIP_*} constants
     * @return the row, on two lines for the tallies a live router writes, never null
     * @since 0.9.72+
     */
    static String searchFailedRow(String kind, String keyTag, String reason, boolean neverQueried,
                                  int tries, long elapsedMs, long windowMs, int[] reasons) {
        List<String> segs = new ArrayList<>(6);
        if (!neverQueried) {segs.add("Peers queried: " + tries);}
        segs.add("Elapsed: " + DataHelper.formatDuration(elapsedMs));
        segs.add("Window left: " + DataHelper.formatDuration(windowMs));
        segs.addAll(skipSegments(reasons));
        return Log.packRow("Search for " + kind + " " + keyTag + " failed -> " + reason, segs);
    }

    /**
     * <p>Called when the search completes successfully.
     * Credits the responding peer in the profile manager,
     * records timing stats, and queues any follow-up jobs.
     */
    @Override
    void success() {
        /*
         * Sadly, we don't know for sure which one replied.
         * If the reply is after expiration (which moves the hash from _unheardFrom to _failedPeers),
         * we will credit the wrong one.
         */
        int tries;
        Hash peer = null;
        Set<Hash> failedSnapshot;

        synchronized(this) {
            if (_dead) {return;}
            _dead = true;
            _success = true;
            tries = _queriesSent.get();
            if (_unheardFrom.size() == 1) {
                peer = _unheardFrom.iterator().next();
                _unheardFrom.clear();
            }
            failedSnapshot = new HashSet<>(_failedPeers);
        }

        _facade.complete(_key);
        releaseFloodfillQueries();
        // Add timed-out peers to grace period cache to avoid false positive bans for late replies
        // Only track peers that didn't respond (timed out) - successful responses handled differently
        long graceUntil = getContext().clock().now() + getGracePeriod();
        getContext().statManager().addRateData("netDb.lateReplyCacheSize", _recentlyCompleted.size());
        int added = 0;
        for (Hash h : failedSnapshot) {
            if (_recentlyCompleted.size() > COMPLETED_CACHE_SIZE) {
                // Clean expired entries if cache approaching capacity
                long now = getContext().clock().now();
                _recentlyCompleted.entrySet().removeIf(e -> e.getValue() < now);
            }
            Long prev = _recentlyCompleted.put(h, graceUntil);
            if (prev == null) {
                added++;  // Only count new entries
            }
        }
        if (added > 0) {
            getContext().statManager().addRateData("netDb.lateReplyTimedOut", added);
        }
        if (peer != null) {
            Long timeSent = _sentTime.get(peer);
            if (timeSent != null) {
                getContext().profileManager().dbLookupSuccessful(peer, getContext().clock().now() - timeSent.longValue());
            }
        }
        long time = System.currentTimeMillis() - _created;
        if (_log.shouldDebug()) {
            // DEBUG and collapsed per key: 14,982 rows in 53 minutes at INFO, 7.4% of the
            // log, and two physical lines each. A search succeeding is the ordinary end of
            // an ordinary search; the failures and the timeouts stay at INFO.
            _log.debugThrottled("search-ok " + entryKind(_isLease) + ' ' + _key.toShortBase64(),
                                "Search for " + entryKind(_isLease) +
                                " " + keyTag() + " succeeded -> Running find jobs" +
                                "\n* Peers queried: " + tries +
                                " * Elapsed: " + DataHelper.formatDuration(time));
        }
        getContext().statManager().addRateData("netDb.successTime", time);
        getContext().statManager().addRateData("netDb.successRetries", (long) tries - 1);
        // The entry is in the store now, so the network's answer for this key is
        // known as of this moment - see KademliaNetworkDatabaseFacade#searchIsRedundant.
        if (_isLease) {_facade.noteLeaseSetFetched(_key);}
        for (Job j : _onFind) {getContext().jobQueue().addJob(j);}
        _onFind.clear();
    }

}
