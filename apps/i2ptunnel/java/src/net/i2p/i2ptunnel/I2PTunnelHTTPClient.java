/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PushbackInputStream;
import java.io.Writer;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.i2p.I2PException;
import net.i2p.app.ClientApp;
import net.i2p.app.ClientAppManager;
import net.i2p.app.Outproxy;
import net.i2p.client.I2PSession;
import net.i2p.client.LookupResult;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketManager;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.i2cp.HostReplyMessage;
import net.i2p.i2ptunnel.localServer.LocalHTTPServer;
import net.i2p.util.ConvertToHash;
import net.i2p.util.DNSOverHTTPS;
import net.i2p.util.EventDispatcher;
import net.i2p.util.I2PThread;
import net.i2p.util.InternalSocket;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;

import java.nio.charset.StandardCharsets;
/**
 * <p>HTTP proxy that tunnels requests through I2P.
 * <p>
 * Handles various request formats and forwards through I2P:
 * <pre>
 *   $method http://$site[$port]/$path $protocolVersion
 *   $method $path $protocolVersion\nHost: $site
 *   $method http://i2p/$b64key/$path $protocolVersion
 *   $method /$site/$path $protocolVersion
 *   (deprecated) $method /eepproxy/$site/$path $protocolVersion
 * </pre>
 * <p>
 * CONNECT (HTTPS) supported since 0.9.11.
 * Note: http://i2p/$b64key/... and /eepproxy/$site/... not recommended
 * for browsers due to broken relative links and cookies.
 * http://$b64key/... and http://$b64key.i2p/... unsupported (illegal characters).
 * Rewrite as http://i2p/$b64key/...
 * <p>
 * Directs I2P-resolved sites to destinations, others to outproxy (typically "squid.i2p").
 * Supports HTTP and HTTPS only. GET and POST tested; other methods should work.
 */
public class I2PTunnelHTTPClient extends I2PTunnelHTTPClientBase implements Runnable {

    /**
     * <p>Longest address helper this proxy remembers, in characters. A helper is a
     * base64 destination, optionally padded, and the address book puts the same ceiling
     * on one: anything longer is not a destination but whatever the eepsite put in its
     * {@code i2paddresshelper} query parameter, and caching it holds the peer's filler
     * for the life of the connection.
     */
    static final int MAX_AHELPER_LENGTH = 616;

    /**
     * <p>Most host-name-to-helper pairs one connection remembers. An eepsite chooses
     * the helper links it sends, so an unbounded map is memory the peer sizes.
     */
    static final int MAX_AHELPER_ENTRIES = 256;

    /**
     * <p>Map of host name to base64 destination for destinations collected
     * via address helper links.
     * <p>Bounded and least-recently-used, so the helpers the links on a page still
     * point at are kept and the ones from links no longer there are what gets dropped.
     */
    private final Map<String, String> addressHelpers = newAddressHelperCache();

    /**
     * <p>The bounded, least-recently-used map holding the address helpers collected
     * for one connection. Synchronized because the request loop and the response
     * rewriting both read and write it.
     *
     * @return an empty helper cache holding at most {@link #MAX_AHELPER_ENTRIES} entries
     * @since 0.9.72+
     */
    static Map<String, String> newAddressHelperCache() {
        return Collections.synchronizedMap(new LHMCache<String, String>(MAX_AHELPER_ENTRIES));
    }

    /**
     * <p>Is this helper short enough to be worth remembering? An over-long one is still
     * used for the request that carried it, and still checked against a trusted
     * destination, it is only not cached.
     *
     * @param helper the helper as the eepsite sent it, non-null
     * @return true to cache it against the host name
     * @since 0.9.72+
     */
    static boolean cacheableAddressHelper(String helper) {
        return helper.length() <= MAX_AHELPER_LENGTH;
    }

    /**
     * <p>Used to protect actions via http://proxy.i2p/
     */
    private final String _pageNonce;

    /** <p>HTTP authentication realm for HTTP proxy. */
    public static final String AUTH_REALM = "I2P HTTP Proxy";
    /** <p>User-Agent header sent to I2P sites. */
    private static final String UA_I2P = "User-Agent: " + "MYOB/6.66 (AN/ON)" + "\r\n";
    /** <p>User-Agent header sent to clearnet sites. */
    private static final String UA_CLEARNET = "User-Agent: " + DNSOverHTTPS.UA_CLEARNET + "\r\n";
    /** <p>Config key overriding the I2P user agent. */
    private static final String PROP_UA_I2P = "httpclient.userAgent.i2p";
    /** <p>Config key overriding the clearnet user agent. */
    private static final String PROP_UA_CLEARNET = "httpclient.userAgent.outproxy";
    /** <p>Config key to enable browser-side keepalive. */
    public static final String OPT_KEEPALIVE_BROWSER = "keepalive.browser";
    /** <p>Config key to enable I2P-side keepalive. */
    public static final String OPT_KEEPALIVE_I2P = "keepalive.i2p";
    /** <p>Config key: max reconnects on a zero-byte (empty) upstream response for GET/HEAD. */
    public static final String OPT_EMPTY_RETRIES = "i2p.emptyResponseRetries";
    /**
     * <p>Config key: open a second, empty I2P socket alongside each GET/HEAD so a
     * retry does not have to handshake cold. Off by default - the destination
     * sees two streams per request, the second one idle until the first ends,
     * which marks the proxy to every eepsite and doubles what each request
     * costs the server.
     * @since 0.9.72+
     */
    public static final String OPT_SPECULATIVE_WARM = "i2p.speculativeWarm";

    /** <p>How long to wait for another request on the same socket. */
    static final int BROWSER_KEEPALIVE_TIMEOUT = 2*60*1000;
    /** <p>Default keep-alive setting for browser connections. */
    private static final boolean DEFAULT_KEEPALIVE_BROWSER = true;
    /** <p>Total connect attempts before the client stops retrying and fails the request. */
    static final int I2P_CONNECT_MAX_RETRIES = 6;
    /** <p>Backoff floor and per-attempt multiply base for I2P connect retries. */
    static final long I2P_CONNECT_RETRY_BASE_DELAY = 1000;
    /** <p>Default keep-alive setting for I2P connections. */
    private static final boolean DEFAULT_KEEPALIVE_I2P = true;
    /** <p>Default reconnects on an empty upstream response before giving up. */
    private static final int DEFAULT_EMPTY_RETRIES = 9;
    /** <p>Whether a second empty stream is opened per GET/HEAD unless configured. */
    private static final boolean DEFAULT_SPECULATIVE_WARM = false;
    /**
     * <p>Wall-clock ceiling on one {@code openEmptyReconnect} retry loop (ms).
     * <p>The attempt budget bounds how many connects may be tried, but each
     * attempt plus its backoff sleep can be slow on a churned fabric, so the
     * loop's worst case in the unit the browser waits in was unbounded. This
     * deadline is checked between attempts — never mid-connect, which has
     * its own failover deadline — so a wedged pool surfaces the
     * empty-response error to the caller instead of outliving its patience.
     * <p>Sized to hold two attempt windows rather than a duration, and a loop that
     * fits one attempt plus a remainder cannot retry at all — it surfaces the error of
     * a single handshake.
     *
     * @since 0.9.72+
     */
    static final int EMPTY_RECONNECT_WALK_WINDOWS = 2;

    /**
     * <p>Walk windows one reconnect loop that already holds body bytes has to be able
     * to make.
     * <p>Three. The loop is bounded by a wall clock and the gate that ends it is the
     * walk's leg floor: a ceiling that covers fewer windows spends itself on the
     * handshakes it fits and then stops, which is how a 151.3 MB resume ended at
     * 15.8 MB on attempt 3 of an 81-attempt budget.
     * <p>A count, not a duration, so widening the walk window cannot silently shrink
     * the handshakes a resume gets — and the count is of the window the walk actually
     * holds, see {@link #emptyReconnectDeadlineMs(long, int)}.
     *
     * @since 0.9.72+
     */
    static final int MIN_RESUME_WALK_WINDOWS = 3;

    /**
     * <p>The wall-clock ceiling for one reconnect loop, scaled to what is at stake and
     * counted in the windows the walk actually holds.
     * <p>A loop with no body bytes yet is a browser waiting on a first response, and
     * {@link #EMPTY_RECONNECT_WALK_WINDOWS} windows is the right bound for it. A loop
     * resuming an entity that has already delivered bytes is a different trade: the
     * server has served them, the browser is holding them, and giving up truncates the
     * transfer, so that loop also gets the budget the request's first connect was
     * given, {@link I2PTunnelClientBase#REQUEST_CONNECT_DEADLINE_MS}, whichever is
     * larger.
     * <p>The window comes from {@link I2PTunnelClientBase#walkWindowMs(int)} for this
     * tunnel's configured count, not from
     * {@link I2PTunnelClientBase#MAX_CONNECT_ATTEMPT_MS}. That constant is the window
     * for the four-leg minimum, and a walk tries every tunnel in the pool: measured on
     * a live router on 2026-12-24 against an eight-tunnel client pool, one attempt
     * spent 121s of its 132s window, so a ceiling of three four-leg windows (204s)
     * bought 1.55 handshakes and three separate body resumes of 158.6 MB, 131.2 MB and
     * 84.5 MB each ended at attempt 3 of an 81-attempt budget with 4-10s left. The
     * attempt count was never the limit - the ceiling was, at a unit the ceiling did
     * not account for.
     *
     * @param bodyReceived bytes of the entity already delivered on this request
     * @param tunnelCount legs the walk has to hold, from {@link #configuredTunnelCount()}
     * @return the ceiling for one reconnect loop, in ms
     * @since 0.9.72+
     */
    static long emptyReconnectDeadlineMs(long bodyReceived, int tunnelCount) {
        long windowMs = I2PTunnelClientBase.walkWindowMs(tunnelCount);
        return bodyReceived > 0
               ? Math.max(I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS,
                          MIN_RESUME_WALK_WINDOWS * windowMs)
               : EMPTY_RECONNECT_WALK_WINDOWS * windowMs;
    }

    /**
     * <p>Whether the time left can pay for one more connect leg.
     * <p>Mirrors the gate {@link #legConnectTimeoutMs(long, long, long, int)} applies
     * inside the walk: below streaming's connect-window floor the leg is skipped, and if
     * no leg has run yet the walk throws rather than trying. A caller that starts the
     * attempt anyway spends a loop iteration and reports a connect failure that never
     * reached the network - 19 such rows in three log shards, all at attempt 3 or 4 of 81.
     *
     * @param remainingMs ms left before the loop's deadline
     * @return true when a connect leg can actually be attempted
     * @since 0.9.72+
     */
    static boolean canPayForConnectLeg(long remainingMs) {
        return remainingMs >= I2PTunnelClientBase.MIN_CONNECT_LEG_MS;
    }
    /**
     * <p>How long a body resume waits for an emptied client tunnel pool to start
     * rebuilding, before the download is given up on (ms).
     * <p>An empty pool is not a dead one: the pool replaces its own tunnels on a
     * scheduled pass, so between the pass that let the last tunnel expire and the
     * pass that builds its replacement it reports no valid tunnels and no builds
     * in progress - the state {@link #poolState()} calls dead. A first connect
     * should not wait for that pass, but a resume that has already carried part
     * of the entity has bytes the browser is holding and a server that already
     * served them, so the wait is the cheaper side.
     *
     * @since 0.9.72+
     */
    static final long POOL_REBUILD_WAIT_MS = 5 * 1000;
    /**
     * <p>In-session b32/b33 naming lookup budget, clamped to the shared
     * request connect deadline so naming cannot outlive the request.
     * @since 0.9.71+
     */
    static final long NAMING_IN_SESSION_TIMEOUT_MS = 20 * 1000;
    /**
     * <p>Naming-service lookup budget for out-of-session and hostname lookups,
     * clamped to the shared request connect deadline.
     * @since 0.9.71+
     */
    static final long NAMING_SERVICE_TIMEOUT_MS = 30 * 1000;

    /**
     * <p>How long one destination's failed lookup goes before it is reported again.
     * <p>A destination that cannot be resolved stays unresolvable, and the browser
     * in front of the proxy retries it on every refresh: measured live, one
     * destination wrote 16 identical WARN rows in four minutes and three
     * destinations wrote 54 rows over the log window, with no backoff at all. The
     * lookup itself is not throttled - only the row.
     *
     * @since 0.9.72+
     */
    static final long RESOLVE_WARN_INTERVAL_MS = 15L * 60 * 1000;

    /**
     * <p>When each destination's failed lookup was last reported, in ms, for the
     * rate limit above. Bounded by {@link #RESOLVE_WARN_TRACKED_MAX}.
     *
     * @since 0.9.72+
     */
    private static final Map<String, Long> _lastResolveWarn = new ConcurrentHashMap<>();

    /**
     * <p>Destinations remembered between resolve-failure reports before the map is
     * pruned, so a proxy that visits many one-off addresses does not accumulate
     * them forever.
     *
     * @since 0.9.72+
     */
    static final int RESOLVE_WARN_TRACKED_MAX = 200;

    /**
     * <p>Pure decision: whether a destination's failed lookup earns a row now.
     *
     * @param now current time in ms
     * @param lastWarn when the same destination was last reported, or 0 when never
     * @return true to write the row, false to leave the repeat unreported
     * @since 0.9.72+
     */
    static boolean shouldWarnResolveFailure(long now, long lastWarn) {
        return lastWarn == 0 || now - lastWarn >= RESOLVE_WARN_INTERVAL_MS;
    }

    /**
     * <p>Whether this destination's failed lookup is reported, recording the report
     * when it is.
     *
     * @param destination the address that could not be resolved, may be null
     * @param now current time in ms
     * @return true to write the row
     * @since 0.9.72+
     */
    private static boolean shouldReportResolveFailure(String destination, long now) {
        String key = destination != null ? destination : "";
        Long last = _lastResolveWarn.get(key);
        if (shouldWarnResolveFailure(now, last != null ? last.longValue() : 0L)) {
            if (_lastResolveWarn.size() >= RESOLVE_WARN_TRACKED_MAX) {
                _lastResolveWarn.clear();
            }
            _lastResolveWarn.put(key, Long.valueOf(now));
            return true;
        }
        return false;
    }

    /**
     * <p>Pure decision: is this address one that is resolved by finding a LeaseSet in
     * the network, rather than by asking the naming service to translate a name?
     * <p>The two resolve failures are different faults and need separate counters. A
     * base32 or blinded address needs no translation at all - the hash is the address -
     * so failing on one means the network holds no LeaseSet for it: the destination is
     * down, unpublished, or published with leases nobody can reach. A nickname failing
     * is a naming-service fault, a lookup that returned nothing or ran past its
     * deadline. Counting them together would make a dead eepsite and a slow naming
     * service the same number.
     *
     * @param destination the address that could not be resolved, may be null
     * @return true when the lookup was a LeaseSet lookup
     * @since 0.9.72+
     */
    static boolean isLeaseSetAddress(String destination) {
        return destination != null &&
               (NamingService.isB32Host(destination) || NamingService.isBlindedHost(destination));
    }

    /**
     * <p>How a resolve-failure row names the destination it could not resolve.
     * <p>A base32 or blinded address is 60 to 77 characters, and the row printed the
     * first 15 of them followed by an ellipsis. That is not the form the console
     * linkifier parses, so the one identifier a reader could act on was dead text,
     * and the ellipsis said nothing. A base32 address is rendered in the house
     * 8-character bracketed form, which links to the destination; a nickname is
     * printed as written.
     *
     * @param destination the address that could not be resolved, may be null
     * @return the name for the log row, never null
     * @since 0.9.72+
     */
    static String resolveFailureTarget(String destination) {
        if (destination == null) {return "an unknown destination";}
        if (isLeaseSetAddress(destination)) {
            return '[' + destination.substring(0, 8) + ']';
        }
        return destination;
    }

    /**
     * <p>Per-destination concurrent outbound connection limit.
     * Caps the number of simultaneous I2P sockets the HTTP proxy opens to the
     * same destination.  Without any gate, a misbehaving client page-load can
     * fire many parallel requests that each independently call
     * {@code createI2PSocket()}, creating a SYN storm to the remote server
     * (20+ simultaneous SYNs observed).  The server's inbound SYN-burst gate
     * ({@code ConnectionManager.checkSynBurst}) records a strike for exceeding
     * {@code tempBanSynBurst} SYNs in {@code tempBanSynRate} ms and autobans
     * on a second strike within 60 seconds.
     * <p>The gate is pure insurance: browsers already self-limit parallel
     * connections per host (typically 6 over HTTP/1.1, fewer under HTTP/2),
     * and keep-alive means steady-state concurrency per destination is low.
     * The cap is therefore set high enough that a legitimate page-load burst
     * can never hit it -- being tied to the same destination means kicking a
     * 5th+ parallel request would make a browser asset silently fail -- while
     * still bounding an out-of-control client (hundreds of connections) far
     * below the network-path burst that trips the remote SYN-burst gate.
     * <p>A permit is acquired before {@code createI2PSocket()} and released when
     * the I2P socket is actually discarded — after the tunnel-runner completes
     * for a non-keepalive connection, or when an I2P-keepalive socket is closed
     * or replaced.  With I2P keepalive the socket (and its permit) persist
     * across the request loop, so a long-lived connection is counted against
     * the cap for exactly as long as it occupies one.  A dual-race secondary
     * socket holds an extra permit only until the race settles.  At the cap a
     * request queues for a slot for up to {@link #PERMIT_WAIT_MAX_MS} before it
     * is refused, so the cap sheds a burst instead of refusing a request that
     * would have found a slot moments later.
     *
     * @since 0.9.71+
     */
    static final int MAX_CONNS_PER_DEST = 32;

    /**
     * <p>Active outbound I2P socket count per destination hash.
     * {@link AtomicInteger} values; incremented
     * before {@code createI2PSocket()}, decremented when the socket closes.
     *
     * @since 0.9.71+
     */
    private static final ConcurrentHashMap<Hash, AtomicInteger> _activeConns =
        new ConcurrentHashMap<>(8);

    /**
     * <p>Per-remote-dest race token bucket for empty-response dual-race opens.
     * Values are {@code long[2]} = {@code {tokensMilli, lastRefillMs}}, shared
     * across all parallel requests to the same dest so the SYN budget is a
     * property of the remote (one source dest from their view), not of a
     * single browser request. See {@link I2PTunnelRunner#tryConsumeRaceBudget}.
     *
     * @since 0.9.71+
     */
    private static final ConcurrentHashMap<Hash, long[]> _raceBudget =
        new ConcurrentHashMap<>(8);

    /**
     * <p>Try to acquire a concurrent-connection permit for {@code dest}.
     * The acquire is a per-key atomic remap on {@link #_activeConns}: on
     * rejection the map value is left untouched at the limit (never a
     * sentinel), so the count can never be corrupted by writes of -1/0 and
     * over-admission is impossible even under heavy parallel load.
     *
     * @param dest the destination to take a permit for, null always acquires
     * @return true if the permit was acquired, false if the destination is at
     *         its connection limit
     * @since 0.9.71+
     */
    static boolean tryAcquireConnPermit(Hash dest) {
        if (dest == null) {return true;}
        AtomicBoolean acquired = new AtomicBoolean(false);
        _activeConns.compute(dest, (key, existing) -> {
            AtomicInteger count =
                (existing != null) ? existing : new AtomicInteger();
            if (count.get() >= MAX_CONNS_PER_DEST) {return existing;}
            count.incrementAndGet();
            acquired.set(true);
            return count;
        });
        return acquired.get();
    }

    /**
     * <p>Longest a request will queue for a free per-destination permit (ms).
     * <p>The cap is a burst gate, not a capacity limit: 32 live sockets to one
     * destination is well past what a browser keeps open, so a request turned
     * away at the cap is almost always one that would have found a slot a
     * moment later. Refusing it costs a 504 in under 2ms with no SYN sent and
     * no streaming connection, and the browser's own retry lands behind the
     * same wall — which is how one busy destination stays bricked for minutes.
     * Three seconds is a third of one connect attempt, short enough that a
     * genuinely saturated destination still fails inside the request's own
     * budget.
     *
     * @since 0.9.72+
     */
    static final long PERMIT_WAIT_MAX_MS = 3 * 1000;
    /** <p>Spacing between permit re-checks while a request queues for a slot (ms). */
    static final long PERMIT_WAIT_POLL_MS = 150;

    /**
     * <p>Queue for a free per-destination permit rather than refusing at once.
     * Clamped to the request's shared connect deadline with
     * {@link I2PTunnelClientBase#clampToDeadlineMs(long, long, long)}, so the
     * wait can never spend budget the connect itself still needs.
     *
     * @param dest the destination to take a permit for, null always acquires
     * @param deadlineMs the request's connect deadline, or
     *                   {@link I2PTunnelClientBase#NO_DEADLINE} for none
     * @return the milliseconds waited when the permit was taken, 0 if it was
     *         free at once, -1 if the budget ran out first
     * @since 0.9.72+
     */
    static long waitForConnPermit(Hash dest, long deadlineMs) {
        if (tryAcquireConnPermit(dest)) {return 0;}
        long start = System.currentTimeMillis();
        long budget = clampToDeadlineMs(PERMIT_WAIT_MAX_MS, deadlineMs, start);
        long waited = 0;
        while (waited < budget) {
            try {
                Thread.sleep(Math.min(PERMIT_WAIT_POLL_MS, budget - waited));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            waited = System.currentTimeMillis() - start;
            if (tryAcquireConnPermit(dest)) {return waited;}
        }
        return -1;
    }

    /**
     * <p>Release a concurrent-connection permit for {@code dest}.
     * Per-key atomic remap: the entry is removed from {@link #_activeConns}
     * exactly when the count reaches zero, so the map cannot grow without
     * bound over the lifetime of the process.  Safe to call with null or when
     * the count is already zero (underflow-guarded).
     *
     * @param dest the destination to release one permit for, null does nothing
     * @since 0.9.71+
     */
    static void releaseConnPermit(Hash dest) {
        if (dest == null) {return;}
        _activeConns.computeIfPresent(dest, (key, count) -> {
            if (count.decrementAndGet() <= 0) {
                count.set(0);
                return null;
            }
            return count;
        });
    }

    /**
     * <p>How many concurrent-connection permits this destination currently holds.
     * A diagnostic read for the tests and for anyone tracing a permit that never
     * came back: a destination pinned at {@link #MAX_CONNS_PER_DEST} refuses
     * every further connection, and only a permit that was dropped without being
     * released gets it there.
     *
     * @param dest the destination to read, null reads zero
     * @return the permits held against this destination, never negative
     * @since 0.9.72+
     */
    static int activeConnPermits(Hash dest) {
        if (dest == null) {return 0;}
        AtomicInteger count = _activeConns.get(dest);
        return count != null ? Math.max(0, count.get()) : 0;
    }

    /**
     * <p>These are backups if the xxx.ht error page is missing.
     */
    private final static String ERR_REQUEST_DENIED =
        "HTTP/1.1 403 Access Denied\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: REQUEST DENIED</H1>" +
        "The requested address appears to be invalid.<BR>";

    /** <p>Error response for a sub-resource a page on the other network tried to load. */
    private final static String ERR_CROSS_NETWORK =
        "HTTP/1.1 403 Access Denied\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: CROSS-NETWORK REQUEST DENIED</H1>" +
        "A page on one network (I2P or the clearnet) tried to load a sub-resource " +
        "(image, icon, favicon, script, stylesheet, font) from the other network. " +
        "This was blocked to keep the visit private and to stop the two networks' " +
        "activity being correlated.<BR>";

    /** <p>Error response for a blacklisted address. */
    private final static String ERR_BLACKLISTED =
        "HTTP/1.1 403 Address Blacklisted\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: ADDRESS BLACKLISTED</H1>" +
        "The requested address has been blacklisted.<BR>";

    /** <p>Error response when no outproxy is configured. */
    private final static String ERR_NO_OUTPROXY =
        "HTTP/1.1 503 Service Unavailable\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: No outproxy found</H1>" +
        "Your request was for a site outside of I2P, but you have no " +
        "HTTP outproxy configured. Please configure an outproxy in I2PTunnel";

    /** <p>Error response for an address helper key conflict. */
    private final static String ERR_AHELPER_CONFLICT =
        "HTTP/1.1 409 Conflict\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: Destination key conflict</H1>" +
        "The addresshelper link you followed specifies a different destination key " +
        "than a host entry in your host database. " +
        "Someone could be trying to impersonate another website, " +
        "or people have given two websites identical names.<p>" +
        "You can resolve the conflict by considering which key you trust, " +
        "and either discarding the addresshelper link, " +
        "discarding the host entry from your host database, " +
        "or naming one of them differently.<p>";

    /** <p>Error response for an unresolvable helper key. */
    private final static String ERR_AHELPER_NOTFOUND =
        "HTTP/1.1 404 Not Found\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: Helper key not resolvable.</H1>" +
        "The helper key you put for i2paddresshelper= is not resolvable. " +
        "It seems to be garbage data, or a mistyped b32. Check your URL " +
        "to try and fix the helper key to be either a b32 or a base64.";

    /** <p>Error response for a new address helper host. */
    private final static String ERR_AHELPER_NEW =
        "HTTP/1.1 409 New Address\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>New Host Name with Address Helper</H1>" +
        "The address helper link you followed is for a new host name that is not in your addressbook. " +
        "You may either save the destination for this host name to your addressbook, or remember it only until your router restarts. " +
        "If you save it to your addressbook, you will not see this message again. " +
        "If you do not wish to visit this host, click the \"back\" button on your browser.";

    /** <p>Error response for a non-HTTP request protocol. */
    private final static String ERR_BAD_PROTOCOL =
        "HTTP/1.1 403 Bad Protocol\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: NON-HTTP PROTOCOL</H1>" +
        "The request uses a bad protocol. " +
        "The I2P HTTP Proxy supports HTTP and HTTPS requests only. Other protocols such as FTP are not allowed.<BR>";

    /** <p>Error response for an invalid request URI. */
    private final static String ERR_BAD_URI =
        "HTTP/1.1 403 Bad URI\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: INVALID REQUEST URI</H1>" +
        "The request URI is invalid, and probably contains illegal characters. " +
        "If you clicked e.g. a forum link, check the end of the URI for any characters the browser has mistakenly added on.<BR>";

    /** <p>Error response for a localhost request through the proxy. */
    private final static String ERR_LOCALHOST =
        "HTTP/1.1 403 Access Denied\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: REQUEST DENIED</H1>" +
        "Your browser is misconfigured. Do not use the proxy to access the router console or other localhost destinations.<BR>";

    /** <p>Error response for SSL requested to an I2P address. */
    private final static String ERR_INTERNAL_SSL =
        "HTTP/1.1 403 SSL Rejected\r\n" +
        "Content-Type: text/html; charset=iso-8859-1\r\n" +
        "Cache-Control: no-cache\r\n" +
        "Connection: close\r\n"+
        "\r\n" +
        "<html lang=en><head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
        "</head><body><H1>I2P ERROR: SSL to I2P address rejected</H1>" +
        "SSL to .i2p addresses denied by configuration." +
        "You may change the configuration in I2PTunnel";

    /**
     * <p>This constructor always starts the tunnel (ignoring the {@code i2cp.delayOpen} option).
     * It is used to add a client to an existing socket manager.
     * <p>
     * As of 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call {@link #startRunning()} for that.
     *
     * @param localPort the local port to bind to
     * @param l the logger inherited from the parent tunnel
     * @param sockMgr the existing socket manager
     * @param tunnel the parent I2PTunnel instance
     * @param notifyThis event dispatcher for notifications
     * @param clientId the client identifier
     */
    public I2PTunnelHTTPClient(int localPort, Logging l, I2PSocketManager sockMgr, I2PTunnel tunnel, EventDispatcher notifyThis, long clientId) {
        super(localPort, l, sockMgr, tunnel, notifyThis, clientId);
        updateCachedOptions();
        _pageNonce = Long.toString(_context.random().nextLong());
        setName("HTTPProxy");
        notifyEvent("openHTTPClientResult", "ok");
    }

    /**
     * <p>Create an HTTP proxy client on the given local port.
     * <p>
     * Since 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call startRunning() for that.
     *
     * @param localPort the local port to bind to
     * @param l the logger inherited from the parent tunnel
     * @param ownDest whether to use our own destination
     * @param wwwProxy comma-separated list of outproxy URLs to forward through,
     *                 or null for no outproxying
     * @param notifyThis event dispatcher for notifications
     * @param tunnel the parent I2PTunnel instance
     * @throws IllegalArgumentException if the I2PTunnel does not contain
     *                                  valid config to contact the router
     */
    public I2PTunnelHTTPClient(int localPort, Logging l, boolean ownDest,
                               String wwwProxy, EventDispatcher notifyThis,
                               I2PTunnel tunnel) throws IllegalArgumentException {
        super(localPort, ownDest, l, notifyThis, "HTTP Proxy on " + tunnel.listenHost + ':' + localPort, tunnel);
        updateCachedOptions();
        _pageNonce = Long.toString(_context.random().nextLong());

        if (wwwProxy != null) {
            StringTokenizer tok = new StringTokenizer(wwwProxy, ", ");
            while (tok.hasMoreTokens()) {
                _proxyList.add(tok.nextToken().trim());
            }
        }

        setName("HTTPProxy");
        notifyEvent("openHTTPClientResult", "ok");
    }

    /**
     * <p>Execute a runnable task inline.
     *
     * @param task Thread task to execute
     */
    private void executeTask(Thread task) {
        task.run();
    }

    /**
     * <p>Create the default options (using the default timeout, etc).
     * Warning, this does not make a copy of I2PTunnel's client options,
     * it modifies them directly.
     * @return the default options
     */
    @Override
    protected I2PSocketOptions getDefaultOptions() {
        Properties defaultOpts = getTunnel().getClientOptions();
        if (!defaultOpts.contains(I2PSocketOptions.PROP_READ_TIMEOUT)) {
            defaultOpts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "" + DEFAULT_READ_TIMEOUT);
        }
        // delayed start
        verifySocketManager();
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT)) {
            opts.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT);
        }
        return opts;
    }

    /**
     * <p>Create the default options (using the default timeout, etc).
     * Warning, this does not make a copy of I2PTunnel's client options,
     * it modifies them directly.
     * Do not use overrides for per-socket options.
     * @return the default options
     */
    @Override
    protected I2PSocketOptions getDefaultOptions(Properties overrides) {
        Properties defaultOpts = getTunnel().getClientOptions();
        defaultOpts.putAll(overrides);
        if (!defaultOpts.contains(I2PSocketOptions.PROP_READ_TIMEOUT)) {
            defaultOpts.setProperty(I2PSocketOptions.PROP_READ_TIMEOUT, "" + DEFAULT_READ_TIMEOUT);
        }
        if (!defaultOpts.contains("i2p.streaming.inactivityTimeout")) {
            defaultOpts.setProperty("i2p.streaming.inactivityTimeout", "" + DEFAULT_READ_TIMEOUT);
        }
        // delayed start
        verifySocketManager();
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT)) {
            opts.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT);
        }
        return opts;
    }
    /** <p>Socket runner for private mode, null otherwise. */
    private InternalSocketRunner isr;

    /**
     * <p>Why the last reconnect refused, in words, for the row the runner writes when it
     * declines to resume a body. Written by the reconnect callback and by {@link
     * #openEmptyReconnect} and read back by the runner on the same thread - the runner
     * calls {@code reconnect()} and then asks for this - so it needs no synchronisation.
     * Null means no reason was recorded and the row falls back to its generic clause.
     *
     * @since 0.9.72+
     */
    private String _lastReconnectDecline;

    /**
     * <p>Actually start working on incoming connections.
     * Overridden to start an internal socket too.
     */
    @Override
    public void startRunning() {
        // following are for HTTPResponseOutputStream
        super.startRunning();
        if (open) {
            this.isr = new InternalSocketRunner(this);
            this.isr.start();
            int port = getLocalPort();
            _context.portMapper().register(PortMapper.SVC_HTTP_PROXY, getTunnel().listenHost, port);
            _context.portMapper().register(PortMapper.SVC_HTTPS_PROXY, getTunnel().listenHost, port);
        }
    }

    /**
     * <p>Overridden to close internal socket too.
     */
    @Override
    public boolean close(boolean forced) {
        int port = getLocalPort();
        int reg = _context.portMapper().getPort(PortMapper.SVC_HTTP_PROXY);
        if (reg == port) {
            _context.portMapper().unregister(PortMapper.SVC_HTTP_PROXY);
        }
        reg = _context.portMapper().getPort(PortMapper.SVC_HTTPS_PROXY);
        if (reg == port) {
            _context.portMapper().unregister(PortMapper.SVC_HTTPS_PROXY);
        }
        boolean rv = super.close(forced);
        if (this.isr != null) {
            this.isr.stopRunning();
        }
        return rv;
    }

    /**
     * <p>Authentication realm for the proxy.
     *
     * @since 0.9.4
     */
    @Override
    protected String getRealm() {
        return AUTH_REALM;
    }

    /** <p>URL parameter carrying an address helper. */
    private static final String HELPER_PARAM = "i2paddresshelper";
    /** <p>Local HTTP proxy server hostname. */
    public static final String LOCAL_SERVER = "proxy.i2p";
    /** <p>Default setting for gzipping responses. */
    private static final boolean DEFAULT_GZIP = true;
    /** <p>All default to false. */
    public static final String PROP_REFERER = "i2ptunnel.httpclient.sendReferer";
    /**
     * <p>Config key: true, the default, refuses a sub-resource that a page on one network
     * asks the browser to load from the other - an image, icon, favicon, script,
     * stylesheet or font - which would tell that network the page was visited.
     * Top-level navigations are never refused.
     *
     * @since 0.9.72+
     */
    public static final String PROP_BLOCK_CROSS_NETWORK = "i2ptunnel.httpclient.blockCrossNetwork";
    /** <p>Cross-network sub-resources are refused unless the tunnel says otherwise. @since 0.9.72+ */
    private static final boolean DEFAULT_BLOCK_CROSS_NETWORK = true;
    /** <p>Config key to enable sending User-Agent header. */
    public static final String PROP_USER_AGENT = "i2ptunnel.httpclient.sendUserAgent";
    /** <p>Config key to enable sending Via header. */
    public static final String PROP_VIA = "i2ptunnel.httpclient.sendVia";
    /** <p>Config key for jump server list. */
    public static final String PROP_JUMP_SERVERS = "i2ptunnel.httpclient.jumpServers";
    /** <p>Config key to disable address helper. */
    public static final String PROP_DISABLE_HELPER = "i2ptunnel.httpclient.disableAddressHelper";
    /**
     * <p>Config key: false, the default, replaces the browser's Accept header with a
     * generic value for the content types it names; true forwards it unchanged.
     *
     * @since 0.9.14
     */
    public static final String PROP_ACCEPT = "i2ptunnel.httpclient.sendAccept";
    /**
     * <p>Config key: false denies SSL to I2P destinations, but only once PROP_SSL_SET
     * shows the user configured SSL by hand. Defaults to true (allow) either way.
     *
     * @since 0.9.14, overridden to true as of 0.9.35 unless PROP_SSL_SET is set
     */
    public static final String PROP_INTERNAL_SSL = "i2ptunnel.httpclient.allowInternalSSL";
    /**
     * <p>Config key: set when the user configures SSL by hand. Its presence is the
     * gate that lets PROP_INTERNAL_SSL deny internal SSL.
     *
     * @since 0.9.35
     */
    public static final String PROP_SSL_SET = "sslManuallySet";

    /**
     * <p>Per-tunnel options resolved into fields so a proxied request does not
     * take the synchronized client-options Properties ~20 times. Refreshed in
     * {@link #updateCachedOptions()}, called from the constructors and from
     * {@link #optionsUpdated(I2PTunnel)} on every tunnel option change.
     * Parse semantics and defaults are those of the original lookups.
     *
     * @since 0.9.72+
     */
    private volatile boolean _sendReferer;
    /** <p>Cached i2ptunnel.httpclient.blockCrossNetwork, true when unset. @since 0.9.72+ */
    private volatile boolean _blockCrossNetwork = DEFAULT_BLOCK_CROSS_NETWORK;
    /** <p>Cached i2ptunnel.httpclient.sendUserAgent. @since 0.9.72+ */
    private volatile boolean _sendUserAgent;
    /** <p>Cached i2ptunnel.httpclient.sendAccept. @since 0.9.72+ */
    private volatile boolean _sendAccept;
    /** <p>Cached i2ptunnel.httpclient.sendVia. @since 0.9.72+ */
    private volatile boolean _sendVia;
    /** <p>Cached i2ptunnel.httpclient.disableAddressHelper. @since 0.9.72+ */
    private volatile boolean _disableAddressHelper;
    /** <p>Cached i2ptunnel.gzip, true when unset. @since 0.9.72+ */
    private volatile boolean _gzip = DEFAULT_GZIP;
    /** <p>Cached i2ptunnel.useLocalOutproxy, true when unset. @since 0.9.72+ */
    private volatile boolean _useLocalOutproxy = true;
    /** <p>Cached i2ptunnel.httpclient.allowInternalSSL, true when unset. @since 0.9.72+ */
    private volatile boolean _allowInternalSSL = true;
    /** <p>Cached presence of sslManuallySet. @since 0.9.72+ */
    private volatile boolean _sslManuallySet;
    /** <p>Cached outproxyAuth. @since 0.9.72+ */
    private volatile boolean _outproxyAuth;
    /** <p>Cached outproxyUsername, the default outproxy user. @since 0.9.72+ */
    private volatile String _outproxyUser;
    /** <p>Cached outproxyPassword, the default outproxy password. @since 0.9.72+ */
    private volatile String _outproxyPw;
    /** <p>Cached httpclient.userAgent.outproxy, null for the built-in string. @since 0.9.72+ */
    private volatile String _uaClearnet;
    /** <p>Cached httpclient.userAgent.i2p, null for the built-in string. @since 0.9.72+ */
    private volatile String _uaI2P;
    /** <p>Cached i2ptunnel.httpclient.jumpServers, null for the defaults. @since 0.9.72+ */
    private volatile String _jumpServers;
    /** <p>Cached keepalive.browser, true when unset. @since 0.9.72+ */
    private volatile boolean _keepAliveBrowser = DEFAULT_KEEPALIVE_BROWSER;
    /** <p>Cached keepalive.i2p, true when unset. @since 0.9.72+ */
    private volatile boolean _keepAliveI2P = DEFAULT_KEEPALIVE_I2P;
    /** <p>Cached i2p.emptyResponseRetries. @since 0.9.72+ */
    private volatile int _emptyRetries = DEFAULT_EMPTY_RETRIES;
    /** <p>Cached i2p.speculativeWarm, false when unset. @since 0.9.72+ */
    private volatile boolean _speculativeWarm = DEFAULT_SPECULATIVE_WARM;

    /**
     * <p>Resolve the per-tunnel options read on the request path into fields.
     * Called from the constructors and from {@link #optionsUpdated(I2PTunnel)},
     * never from the request path.
     *
     * @since 0.9.72+
     */
    private void updateCachedOptions() {
        Properties opts = getTunnel().getClientOptions();
        _sendReferer = Boolean.parseBoolean(opts.getProperty(PROP_REFERER));
        String blockCross = opts.getProperty(PROP_BLOCK_CROSS_NETWORK);
        _blockCrossNetwork = blockCross == null ? DEFAULT_BLOCK_CROSS_NETWORK
                                                : Boolean.parseBoolean(blockCross);
        _sendUserAgent = Boolean.parseBoolean(opts.getProperty(PROP_USER_AGENT));
        _sendAccept = Boolean.parseBoolean(opts.getProperty(PROP_ACCEPT));
        _sendVia = Boolean.parseBoolean(opts.getProperty(PROP_VIA));
        _disableAddressHelper = Boolean.parseBoolean(opts.getProperty(PROP_DISABLE_HELPER));
        String gzip = opts.getProperty("i2ptunnel.gzip");
        _gzip = gzip == null ? DEFAULT_GZIP : Boolean.parseBoolean(gzip);
        _useLocalOutproxy = Boolean.parseBoolean(opts.getProperty(PROP_USE_OUTPROXY_PLUGIN, "true"));
        _allowInternalSSL = Boolean.parseBoolean(opts.getProperty(PROP_INTERNAL_SSL, "true"));
        _sslManuallySet = opts.getProperty(PROP_SSL_SET) != null;
        _outproxyAuth = Boolean.parseBoolean(opts.getProperty(PROP_OUTPROXY_AUTH));
        _outproxyUser = opts.getProperty(PROP_OUTPROXY_USER);
        _outproxyPw = opts.getProperty(PROP_OUTPROXY_PW);
        _uaClearnet = opts.getProperty(PROP_UA_CLEARNET);
        _uaI2P = opts.getProperty(PROP_UA_I2P);
        _jumpServers = opts.getProperty(PROP_JUMP_SERVERS);
        _keepAliveBrowser = getBooleanOption(OPT_KEEPALIVE_BROWSER, DEFAULT_KEEPALIVE_BROWSER);
        _keepAliveI2P = getBooleanOption(OPT_KEEPALIVE_I2P, DEFAULT_KEEPALIVE_I2P);
        _emptyRetries = parseEmptyRetries(opts.getProperty(OPT_EMPTY_RETRIES, "" + DEFAULT_EMPTY_RETRIES));
        _speculativeWarm = parseSpeculativeWarm(opts.getProperty(OPT_SPECULATIVE_WARM, ""));
    }

    /**
     * <p>Parse the i2p.speculativeWarm option. Unset, blank or unparseable means
     * off: the second empty stream is what makes each GET cost the destination
     * two accepted streams instead of one, so it has to be asked for.
     *
     * @param value the configured text, "" when unset
     * @return true only when the option says true
     * @since 0.9.72+
     */
    static boolean parseSpeculativeWarm(String value) {
        return value != null && Boolean.parseBoolean(value.trim());
    }

    /**
     * <p>Re-resolve the cached per-tunnel options, then call super.
     *
     * @param tunnel tunnel that was updated; ignored unless it is the tunnel we serve
     * @since 0.9.72+
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel) {return;}
        updateCachedOptions();
        super.optionsUpdated(tunnel);
    }

    /**
     * <p>Write an error page and drain any remaining request data.
     *
     * @param out the output stream
     * @param reader reads the browser's request data
     * @param page the error page type
     * @param body the error body
     */
    private void writeErrorPage(OutputStream out, InputReader reader, String page, String body) {
        try {
            out.write(getErrorPage(page, body).getBytes(StandardCharsets.UTF_8));
            writeFooter(out);
            reader.drain();
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>The destination a request was aimed at, for the row naming a connection
     * that was not reused. A request that failed before its URI parsed has no
     * host, and a bare {@code null:80} reads like a value rather than like a gap.
     *
     * @param host the host from the request URI, or null when there was none
     * @param port the port the request was aimed at
     * @return non-null {@code host:port}, or {@code unknown} with no host to name
     * @since 0.9.72+
     */
    static String destForLog(String host, int port) {
        return host == null ? "unknown" : host + ':' + port;
    }

    /**
     *
     * <p>Note: This does not handle RFC 2616 header line splitting,
     * which is obsoleted in RFC 7230.
     */
    @Override
    protected void clientConnectionRun(Socket s) {
        OutputStream out = null;

        // The URL after fixup, always starting with http:// or https://
        String targetRequest = null;

        // in-net outproxy
        boolean usingWWWProxy = false;
        // local outproxy plugin
        boolean usingInternalOutproxy = false;
        Outproxy outproxy = null;
        boolean usingInternalServer = false;
        String internalPath = null;
        String internalRawQuery = null;
        String currentProxy = null;
        long requestId = __requestId.incrementAndGet();
        boolean shout = false;
        boolean isConnect = false;
        boolean isHead = false;
        boolean plus = false;
        I2PSocket i2ps = null;
        Hash heldPermitDest = null;
        // Speculative secondary connect for GET/HEAD body-resume failover;
        // created per request iteration, retired in the loop end and finally.
        WarmSlot warmSlot = null;
        try {
            s.setSoTimeout(INITIAL_SO_TIMEOUT);
            out = s.getOutputStream();
            // Pushback so a peer-closed probe during I2P connect retries can
            // unread a pipelined byte instead of consuming it.
            InputReader reader = new InputReader(new PushbackInputStream(s.getInputStream(), 64));
            int requestCount = 0;
            // HTTP Persistent Connections (RFC 2616)
            // for the local browser-to-client-proxy socket.
            // Keep it very simple.
            // Will be set to false for non-GET/HEAD, non-HTTP/1.1,
            // Connection: close, InternalSocket,
            // or after analysis of the response headers in HTTPResponseOutputStream,
            // or on errors in I2PTunnelRunner.
            boolean keepalive = _keepAliveBrowser &&
                                !(s instanceof InternalSocket);

          do {   // while (keepalive)

            // Track whether we hold a per-dest connection permit for this
            // iteration's I2P socket.  Released when the socket closes (after
            // the tunnel-runner completes) or on connection-failure cleanup.

            if (requestCount > 0) {
                try {
                    s.setSoTimeout(BROWSER_KEEPALIVE_TIMEOUT);
                } catch (IOException ioe) {
                    if (_log.shouldInfo()) {
                        _log.info("Socket closed (timeout) before connection #" + requestCount + " completed");
                    }
                    return;
                }
                if (_log.shouldDebug()) {
                    _log.debug("KeepAlive, awaiting request #" + requestCount);
                }
            }

            String line;
            String method = null;
            String protocol = null;
            String host = null;
            String destination = null;
            String hostLowerCase = null;
            StringBuilder newRequest = new StringBuilder();
            boolean ahelperPresent = false;
            boolean ahelperNew = false;
            String ahelperKey = null;
            String userAgent = null;
            String authorization = null;
            int remotePort = 0;
            String referer = null;
            // Fetch Metadata: the browser's own words for what kind of request this
            // is, used below to tell a navigation the user asked for from a
            // sub-resource the page loaded by itself
            String secFetchDest = null;
            String secFetchMode = null;
            // the browser's own word for what kind of thing it is asking for, used
            // only when neither Fetch Metadata header above was sent
            String accept = null;
            URI origRequestURI = null;
            boolean preserveConnectionHeader = false;
            boolean allowGzip = true;

            while((line = reader.readLine()) != null) {
                line = line.trim();
                if (_log.shouldDebug() && line != null) {
                    _log.debug(getPrefix(requestId) + "Request header -> " +
                               HttpHeaderFormatter.shortValue(line));
                }

                String lowercaseLine = line.toLowerCase(Locale.US);

                if (method == null) {
                    // first line GET/POST/etc.
                    if (_log.shouldDebug()) {
                        _log.debug(getPrefix(requestId) + "Starting request #" + requestCount +
                                   " -> " + HttpHeaderFormatter.shortRequest(
                                       HttpHeaderFormatter.stripLineBreaks(line)));
                    }

                    String[] params = DataHelper.split(line, " ", 3);
                    if (params.length != 3) {
                        break;
                    }
                    String request = params[1];

                    // various obscure fixups
                    if (request != null && request.startsWith("/eepproxy/")) {
                        // Deprecated
                        // /eepproxy/foo.i2p/bar/baz.html
                        String subRequest = request.substring("/eepproxy/".length());
                        if (subRequest.indexOf('/') == -1) {
                            subRequest = subRequest.concat("/");
                        }
                        request = "http://" + subRequest;
                    }

                    method = params[0].toUpperCase(Locale.US);
                    if (method.equals("HEAD")) {
                        isHead = true;
                    } else if (method.equals("CONNECT")) {
                        // this makes things easier later, by spoofing a
                        // protocol so the URI parser finds the host and port
                        // For in-net outproxy, will be fixed up below
                        request = "https://" + request + '/';
                        isConnect = true;
                        keepalive = false;
                    } else if (!method.equals("GET")) {
                        // POST, PUT, ...
                        keepalive = false;
                    }

                     // Now use the Java URI parser
                     // This will be the incoming URI but will then get modified
                     // to be the outgoing URI (with http:// if going to outproxy, otherwise without)
                     URI requestURI = null;
                     try {
                         requestURI = fixupURI(request);
                         origRequestURI = requestURI;
                        if (requestURI.getRawUserInfo() != null || requestURI.getRawFragment() != null) {
                            // these should never be sent to the proxy in the request line
                            if (_log.shouldWarn()) {
                                _log.warn(getPrefix(requestId) + "Removing userinfo or fragment from " + request);
                            }
                            requestURI = changeURI(requestURI, null, 0, null);
                        }
                        if (requestURI.getPath() == null || requestURI.getPath().length() <= 0) {
                            // Add a path
                            if (_log.shouldDebug()) {
                                _log.debug(getPrefix(requestId) + "Adding / path to " + request);
                            }
                            requestURI = changeURI(requestURI, null, 0, "/");
                        }
                    } catch(URISyntaxException use) {
                        if (_log.shouldWarn()) {
                            _log.warn(getPrefix(requestId) +
                                      "Parsing request line failed -> Sending error page" +
                                      "\n* Request: " + sanitizeLogValue(request) + Log.errorWords(use));
                        }
                        try {
                            out.write(getErrorPage("baduri", ERR_BAD_URI).getBytes(StandardCharsets.UTF_8));
                            String msg = use.getLocalizedMessage();
                            if (msg != null) {
                                out.write(DataHelper.getASCII("<p>\n"));
                                out.write(DataHelper.getUTF8(DataHelper.escapeHTML(msg)));
                                out.write(DataHelper.getASCII("</p>\n"));
                            }
                            out.write(DataHelper.getASCII("</div>\n"));
                            writeFooter(out);
                            reader.drain();
                        } catch (IOException ioe) {
                            // ignore
                        }
                        return;
                    }

                    String protocolVersion = params[2];
                    if (!protocolVersion.equals("HTTP/1.1")) {
                        keepalive = false;
                    }

                    protocol = requestURI.getScheme();
                    host = requestURI.getHost();
                    if (protocol == null || host == null) {
                        if (_log.shouldWarn())
                            _log.warn("[HTTPClient] Null protocol or host: " + request + ' ' + protocol + ' ' + host);
                        method = null;
                        break;
                    }

                    int port = requestURI.getPort();

                    // Go through the various types of host names, set
                    // the host and destination variables accordingly,
                    // and transform the first line.
                    // For all i2p network hosts, ensure that the host is a
                    // Base 32 hostname so that we do not reveal our name for it
                    // in our addressbook (all naming is local),
                    // and it is removed from the request line.

                    hostLowerCase = host.toLowerCase(Locale.US);
                    if (hostLowerCase.equals(LOCAL_SERVER)) {
                        // so we don't do any naming service lookups
                        destination = host;
                        usingInternalServer = true;
                        internalPath = requestURI.getPath();
                        internalRawQuery = requestURI.getRawQuery();
                    } else if (hostLowerCase.equals("i2p")) {
                        // pull the b64 _dest out of the first path element
                        String oldPath = requestURI.getPath().substring(1);
                        int slash = oldPath.indexOf('/');
                        if (slash < 0) {
                            slash = oldPath.length();
                            oldPath = oldPath.concat("/");
                        }
                        String dest = oldPath.substring(0, slash);
                        if (slash >= 516 && !dest.contains(".")) {
                            // possible alternative:
                            // redirect to b32
                            destination = dest;
                            host = getHostName(destination);
                            targetRequest = requestURI.toASCIIString();
                            String newURI = oldPath.substring(slash);
                            String query = requestURI.getRawQuery();
                            if (query != null) {
                                newURI = newURI.concat("?").concat(query);
                            }
                            try {
                                requestURI = new URI(newURI);
                            } catch(URISyntaxException use) {
                                // shouldnt happen
                                if (_log.shouldWarn())
                                    _log.warn(getPrefix(requestId) +
                                              "Rebuilding request URI failed -> Dropping request" +
                                              "\n* Request: " + sanitizeLogValue(request) + Log.errorWords(use));
                                method = null;
                                break;
                            }
                        } else {
                            if (_log.shouldWarn())
                                _log.warn("[HTTPClient] Bad I2P / B64 destination: " + request);
                            host = null;
                            break;
                        }
                    } else if (NamingService.isI2PHost(hostLowerCase)) {
                        destination = host; // Destination gets the host name
                        host = getHostName(destination); // Host becomes the destination's "{b32}.b32.i2p" string, or "i2p" on lookup failure

                        int rPort = requestURI.getPort();
                        if (rPort > 0) {remotePort = rPort;} // Save it to put in the I2PSocketOptions
                        else if ("https".equals(protocol) || isConnect) {remotePort = 443;}
                        else {remotePort = 80;}

                        String query = requestURI.getRawQuery();
                        if (query != null) {
                            boolean ahelperConflict = false;

                            // Try to find an address helper in the query
                            String[] helperStrings = removeHelper(query);
                            if (helperStrings != null && !_disableAddressHelper) {
                                query = helperStrings[0];
                                if (query.isEmpty()) {
                                    query = null;
                                }
                                try {
                                    requestURI = replaceQuery(requestURI, query);
                                } catch(URISyntaxException use) {
                                    // shouldn't happen
                                    if (_log.shouldWarn())
                                        _log.warn(getPrefix(requestId) +
                                                  "Replacing query failed -> Dropping request" +
                                                  "\n* Request: " + sanitizeLogValue(request) + Log.errorWords(use));
                                    method = null;
                                    break;
                                }
                                ahelperKey = helperStrings[1];
                                // Key contains data, lets not ignore it
                                if (!ahelperKey.isEmpty()) {
                                    if (ahelperKey.endsWith(".i2p")) {
                                        // allow i2paddresshelper=<b32>.b32.i2p syntax.
                                        /*
                                        also i2paddresshelper=name.i2p for aliases
                                        i.e. on your eepsite put
                                        <a href="?i2paddresshelper=name.i2p">This is the name I want to be called.</a>
                                         */
                                        Destination dest = _context.namingService().lookup(ahelperKey);
                                        if (dest == null) {
                                            if (_log.shouldWarn()) {
                                                _log.warn(getPrefix(requestId) + "Could not find destination for " + ahelperKey);
                                            }
                                            String header = getErrorPage("ahelper-notfound", ERR_AHELPER_NOTFOUND);
                                            try {
                                                out.write(header.getBytes(StandardCharsets.UTF_8));
                                                out.write(("<p>" + _t("This seems to be a bad destination:") + " " + DataHelper.escapeHTML(ahelperKey) + " " +
                                                           _t("i2paddresshelper cannot help you with a destination like that!") +
                                                           "</p>").getBytes(StandardCharsets.UTF_8));
                                                writeFooter(out);
                                                reader.drain();
                                            } catch (IOException ioe) {
                                                // ignore
                                            }
                                            return;
                                        }
                                        ahelperKey = dest.toBase64();
                                    }

                                    ahelperPresent = true;
                                    // ahelperKey will be validated later
                                    if (host == null || "i2p".equals(host)) {
                                        // Host lookup failed - resolvable only with addresshelper
                                        // Store in local HashMap unless there is conflict.
                                        // An over-long helper is not a destination, so it is
                                        // not cached - but the cached one for this name is
                                        // still read, so a conflict with a trusted destination
                                        // is reported either way.
                                        String old = cacheableAddressHelper(ahelperKey) ?
                                                     addressHelpers.putIfAbsent(destination.toLowerCase(Locale.US), ahelperKey) :
                                                     addressHelpers.get(destination.toLowerCase(Locale.US));
                                        ahelperNew = old == null;
                                        // inr address helper links without trailing '=', so omit from comparison
                                        if ((!ahelperNew) && !old.replace("=", "").equals(ahelperKey.replace("=", ""))) {
                                            // Conflict: handle when URL reconstruction done
                                            ahelperConflict = true;
                                            if (_log.shouldWarn()) {
                                                _log.warn(getPrefix(requestId) +
                                                        "Addresshelper key conflict for " + destination +
                                                        " -> Using the addressbook destination" +
                                                        "\n* Trusted key: " + old.length() +
                                                        " bytes * Specified key: " + ahelperKey.length() + " bytes");
                                            }
                                        }
                                    } else {
                                        // If the host is resolvable from database, verify addresshelper key
                                        // Silently bypass correct keys, otherwise alert
                                        Destination hostDest = _context.namingService().lookup(destination);
                                        if (hostDest != null) {
                                            String destB64 = hostDest.toBase64();
                                            if (destB64 != null && !destB64.equals(ahelperKey)) {
                                                // Conflict: handle when URL reconstruction done
                                                ahelperConflict = true;
                                                if (_log.shouldWarn()) {
                                                    _log.warn(getPrefix(requestId) +
                                                            "Addresshelper key conflict for " + destination +
                                                            " -> Using the addressbook destination" +
                                                            "\n* Trusted key: " + destB64.length() +
                                                            " bytes * Specified key: " + ahelperKey.length() + " bytes");
                                                }

                                            }
                                        }
                                    }
                                } // ahelperKey
                            } // helperstrings

                            // Did addresshelper key conflict?
                            if (ahelperConflict) {
                               try {
                                    // convert ahelperKey to b32
                                    String alias = getHostName(ahelperKey);
                                    if (alias.equals("i2p")) {
                                        // bad ahelperKey
                                        String header = getErrorPage("dnfb", ERR_DESTINATION_UNKNOWN);
                                        writeErrorMessage(header, out, targetRequest, false, destination);
                                    } else {
                                        // Escaped for the page: URI keeps the quotes and the angles out
                                        // of the value it hands us, but the ampersand survives, and an
                                        // unescaped one in a query string is read by the browser as an
                                        // entity, sending the link somewhere else.
                                        String trustedURL = DataHelper.escapeHTML(requestURI.toASCIIString());
                                        URI conflictURI;
                                        try {
                                            conflictURI = changeURI(requestURI, alias, 0, null);
                                        } catch(URISyntaxException use) {
                                            // shouldn't happen
                                            if (_log.shouldWarn())
                                                _log.warn(getPrefix(requestId) +
                                                          "Building redirect link failed -> Dropping request" +
                                                          "\n* Request: " + sanitizeLogValue(request) +
                                                          Log.errorWords(use));
                                            method = null;
                                            break;
                                        }
                                        String conflictURL = DataHelper.escapeHTML(conflictURI.toASCIIString());
                                        String header = getErrorPage("ahelper-conflict", ERR_AHELPER_CONFLICT);
                                        out.write(header.getBytes(StandardCharsets.UTF_8));
                                        out.write("<p>".getBytes(StandardCharsets.UTF_8));
                                        out.write(_t("To visit the destination in your addressbook, click <a href=\"{0}\">here</a>. " +
                                                     "To visit the conflicting addresshelper destination, click <a href=\"{1}\">here</a>.",
                                                    trustedURL, conflictURL).getBytes(StandardCharsets.UTF_8));
                                        out.write("</p>".getBytes(StandardCharsets.UTF_8));
                                        Hash h1 = ConvertToHash.getHash(requestURI.getHost());
                                        Hash h2 = ConvertToHash.getHash(ahelperKey);
                                        if (h1 != null && h2 != null) {
                                            String conURL = _context.portMapper().getConsoleURL();
                                            out.write(("\n<table id=destConflict><tr><th class=center>" +
                                                       "<a href=\"" + trustedURL + "\">").getBytes(StandardCharsets.UTF_8));
                                            out.write(_t("Destination for {0} in addressbook",
                                                        DataHelper.escapeHTML(requestURI.getHost()))
                                                    .getBytes(StandardCharsets.UTF_8));
                                            out.write(("</a></th>\n<th class=center>" +
                                                       "<a href=\"" + conflictURL + "\">").getBytes(StandardCharsets.UTF_8));
                                            out.write(_t("Conflicting address helper destination").getBytes(StandardCharsets.UTF_8));
                                            out.write(("</a></th></tr>\n").getBytes(StandardCharsets.UTF_8));
                                            if (_context.portMapper().isRegistered(PortMapper.SVC_IMAGEGEN)) {
                                                out.write(("<tr><td class=center>" +
                                                       "<a href=\"" + trustedURL + "\">" +
                                                       "<img src=\"" +
                                                       conURL + "imagegen/id?s=160&amp;c=" +
                                                       h1.toBase64().replace("=", "%3d") +
                                                      "\" width=160 height=160></a>\n" +
                                                      "</td>\n<td class=center>" +
                                                       "<a href=\"" + conflictURL + "\">" +
                                                       "<img src=\"" +
                                                       conURL + "imagegen/id?s=160&amp;c=" +
                                                       h2.toBase64().replace("=", "%3d") +
                                                       "\" width=160 height=160></a>\n" +
                                                       "</td></tr>").getBytes(StandardCharsets.UTF_8));
                                            }
                                            out.write("</table>".getBytes(StandardCharsets.UTF_8));
                                        }
                                        out.write("</div>".getBytes(StandardCharsets.UTF_8));
                                        writeFooter(out);
                                    }
                                    reader.drain();
                                } catch (IOException ioe) {
                                    // ignore
                                }
                                return;
                            }
                        }  // end query processing

                        String addressHelper = addressHelpers.get(destination);
                        if (addressHelper != null) {
                            host = getHostName(addressHelper);
                        }

                        targetRequest = requestURI.toASCIIString();
                        if (!isConnect) {
                            // now strip everything but path and query from URI
                            String newURI = requestURI.getRawPath();
                            if (query != null) {newURI = newURI.concat("?").concat(query);}
                            // strip :80 from request if we are http://
                            if (newURI.contains(":80/")) {newURI = newURI.replace(":80/", "/");}
                            try {requestURI = new URI(newURI);}
                            catch (URISyntaxException use) { // shouldnt happen
                                if (_log.shouldWarn())
                                    _log.warn(getPrefix(requestId) +
                                              "Rebuilding request path failed -> Dropping request" +
                                              "\n* Request: " + sanitizeLogValue(request) + Log.errorWords(use));
                                method = null;
                                break;
                            }
                        }

                    // end of (host endsWith(".i2p"))

                    } else if (isBlockedLocalAddress(host)) {
                        writeErrorPage(out, reader, "localhost", ERR_LOCALHOST);
                        return;
                    } else if (host.contains(".") || host.startsWith("[")) {
                        if (_useLocalOutproxy) {
                            ClientAppManager mgr = _context.clientAppManager();
                            if (mgr != null) {
                                ClientApp op = mgr.getRegisteredApp(Outproxy.NAME);
                                if (op != null) {
                                    outproxy = (Outproxy) op;
                                    int rPort = requestURI.getPort();
                                    if (rPort > 0) {
                                        remotePort = rPort;
                                    } else if ("https".equals(protocol) || isConnect) {
                                        remotePort = 443;
                                    } else {
                                        remotePort = 80;
                                    }
                                    usingInternalOutproxy = true;
                                    targetRequest = requestURI.toASCIIString();
                                    if (_log.shouldDebug()) {
                                        _log.debug(getPrefix(requestId) + "via outproxy -> " + host);
                                    }
                                }
                            }
                        }
                        if (!usingInternalOutproxy) {
                            if (port >= 0) {
                                host = host + ':' + port;
                            }
                            // The request must be forwarded to a WWW proxy
                            if (_log.shouldDebug()) {
                                _log.debug("[HTTPClient] Forwarding request for " + host + " to outproxy");
                            }
                            if ("https".equals(protocol) || isConnect) {
                                currentProxy = selectSSLProxy(hostLowerCase);
                                String outproxyName = currentProxy;
                                if (currentProxy != null && currentProxy.length() > 20) {
                                    outproxyName = currentProxy.substring(0,12) + "...";
                                }
                                if (_log.shouldDebug()) {
                                    _log.debug("[HTTPClient] Selected SSL outproxy " + outproxyName + " for " + host);
                                }
                            } else {
                                currentProxy = selectProxy(hostLowerCase);
                                String outproxyName = currentProxy;
                                if (currentProxy != null && currentProxy.length() > 20) {
                                    outproxyName = currentProxy.substring(0,12) + "...";
                                }
                                if (_log.shouldDebug()) {
                                    _log.debug("[HTTPClient] Selected outproxy " + outproxyName + " for " + host);
                                }
                            }
                            if (currentProxy == null) {
                                if (_log.shouldWarn()) {
                                    _log.warn("[HTTPClient] Cannot connect to site -> No outproxy configured\n* Request: " + requestURI);
                                }
                                writeErrorPage(out, reader, "noproxy", ERR_NO_OUTPROXY);
                                return;
                            }
                            destination = currentProxy;
                            usingWWWProxy = true;
                            targetRequest = requestURI.toASCIIString();
                            String outproxyName = destination;
                            if (destination != null && destination.length() > 20) {
                                outproxyName = destination.substring(0,15) + "...";
                            }
                            if (_log.shouldDebug()) {
                                _log.debug(getPrefix(requestId) + " forwarded to " + host +
                           " via outproxy " + outproxyName);
                            }
                        }
                    } else {
                        // Reached only for a host that is not an I2P name, not a
                        // loopback or private-LAN address, and has neither a dot nor
                        // an IPv6 bracket, so nothing above resolved it. The proxy
                        // does no name resolution of its own; deny rather than guess.
                        if (_log.shouldWarn()) {
                            _log.warn("[HTTPClient] Malformed hostname " + request + " - aborting");
                        }
                        writeErrorPage(out, reader, "denied", ERR_REQUEST_DENIED);
                        return;
                    }   // end host name processing

                    boolean isValid = usingInternalOutproxy || usingWWWProxy ||
                                      usingInternalServer || isSupportedAddress(protocol);
                    if (!isValid) {
                        if (_log.shouldInfo()) {
                            _log.info(getPrefix(requestId) + "Host is not a valid proxy target -> Dropping request\n* Host: " + host);
                        }
                        method = null;
                        destination = null;
                        break;
                    }

                    if (isConnect) {
                        // fix up the change to requestURI above to get back to the original host:port
                        if (usingInternalOutproxy || usingWWWProxy) {
                            line = method + ' ' + requestURI.getHost() + ':' + requestURI.getPort() + ' ' + protocolVersion;
                        } else {
                            line = method + ' ' + host + ':' + remotePort + ' ' + protocolVersion;
                        }
                    } else {
                        line = method + ' ' + requestURI.toASCIIString() + ' ' + protocolVersion;
                    }

                    if (_log.shouldDebug()) {
                        _log.debug(getPrefix(requestId) + "Rewriting the request line -> " +
                                   HttpHeaderFormatter.shortRequest(line) +
                                   "\n* Original target: " + request + " * Request URI: " + requestURI +
                                   "\n* Host: " + host + " * Remote port: " + remotePort +
                                   " * Destination: " + destination);
                    }

                // end first line processing

                } else {
                    if (lowercaseLine.startsWith("connection:")) {
                        if (lowercaseLine.contains("upgrade")) {
                            // pass through for websocket
                            preserveConnectionHeader = true;
                            keepalive = false;
                        } else if (lowercaseLine.contains("keep-alive")) {
                            // pass through
                            if (!keepalive) {
                                continue;
                            }
                            // pass through
                            preserveConnectionHeader = true;
                        } else {
                            if (lowercaseLine.contains("close")) {
                                keepalive = false;
                            }
                            continue;
                        }
                    } else if (lowercaseLine.startsWith("keep-alive:") ||
                               lowercaseLine.startsWith("proxy-connection:")) {
                        if (lowercaseLine.contains("close")) {
                            keepalive = false;
                        }
                        continue;
                    } else if (lowercaseLine.startsWith("host:") && !usingWWWProxy && !usingInternalOutproxy) {
                        // Note that we only pass the original Host: line through to the outproxy
                        // But we don't create a Host: line if it wasn't sent to us
                        line = "Host: " + host;
                        if (_log.shouldDebug()) {
                            _log.debug(getPrefix(requestId) + "Setting Host: " + host);
                        }
                    } else if (lowercaseLine.startsWith("user-agent:")) {
                        // save for deciding whether to offer address book form
                        userAgent = headerValue(lowercaseLine, "user-agent");
                        if (!_sendUserAgent) {
                            line = null;
                            continue;
                        }
                    } else if (lowercaseLine.startsWith("accept:")) {
                        // captured before any spoofing below rewrites it, for the
                        // cross-network check when no Fetch Metadata was sent
                        accept = headerValue(lowercaseLine, "accept");
                        if (!_sendAccept) {
                            // Replace with a standard one if possible
                            boolean html = lowercaseLine.indexOf("text/html") > 0;
                            boolean css = lowercaseLine.indexOf("text/css") > 0;
                            boolean img = lowercaseLine.indexOf("image") > 0;
                            if (html && !img && !css) {
                                // firefox, tor browser
                                line = "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
                            } else if (img && !html && !css) {
                                // chrome
                                line = "Accept: image/webp,image/apng,image/*,*/*;q=0.8";
                            } else if (css && !html && !img) {
                                // chrome, firefox
                                line = "Accept: text/css,*/*;q=0.1";
                            }  // else allow as-is
                        }
                    } else if (lowercaseLine.startsWith("accept")) {
                        // strip the accept-blah headers, as they vary dramatically from
                        // browser to browser
                        // But allow Accept-Encoding: gzip, deflate
                        if (lowercaseLine.startsWith("accept-encoding:")) {
                            allowGzip = lowercaseLine.contains("gzip");
                        } else if (!_sendAccept) {
                            line = null;
                            continue;
                        }
                    } else if (lowercaseLine.startsWith("referer:")) {
                        // save for address helper form below
                        referer = headerValue(line, "referer");
                        if (!_sendReferer) {
                            try {
                                // Either strip or rewrite the referer line
                                URI refererURI = new URI(referer);
                                String origHost = origRequestURI.getHost();
                                String refererHost = refererURI.getHost();
                                if (refererHost != null) {
                                    if (!refererHost.equals(origHost) ||
                                        refererURI.getPort() != origRequestURI.getPort() ||
                                        !DataHelper.eq(refererURI.getScheme(), origRequestURI.getScheme())) {
                                        line = null;
                                        continue; // completely strip the line if everything doesn't match
                                    }
                                    // Strip to a relative URI, to hide the original host name
                                    StringBuilder buf = new StringBuilder();
                                    buf.append("Referer: ");
                                    String refererPath = refererURI.getRawPath();
                                    buf.append(refererPath != null ? refererPath : "/");
                                    String refererQuery = refererURI.getRawQuery();
                                    if (refererQuery != null) {
                                        buf.append('?').append(refererQuery);
                                    }
                                    line = buf.toString();
                                } // else relative URI, leave in
                            } catch (URISyntaxException use) {
                                line = null;
                                continue; // completely strip the line
                            }
                        } // else allow
                    } else if (lowercaseLine.startsWith("sec-fetch-dest:")) {
                        // captured for the cross-network check below, and forwarded as-is
                        secFetchDest = headerValue(lowercaseLine, "sec-fetch-dest");
                    } else if (lowercaseLine.startsWith("sec-fetch-mode:")) {
                        secFetchMode = headerValue(lowercaseLine, "sec-fetch-mode");
                    } else if (lowercaseLine.startsWith("via:") && !_sendVia) {
                        line = null;
                        continue; // completely strip the line
                    } else if (lowercaseLine.startsWith("from:")) {
                        line = null;
                        continue; // completely strip the line
                    } else if (isNtlmAuthorization(lowercaseLine)) {
                        // Block Windows NTLM after 401
                        line = null;
                        continue;
                    } else if (lowercaseLine.startsWith("proxy-authorization:")) {
                        // This should be for us. It is a
                        // hop-by-hop header, and we definitely want to block Windows NTLM after a far-end 407.
                        // Response to far-end shouldn't happen, as we
                        // strip Proxy-Authenticate from the response in HTTPResponseOutputStream
                        authorization = headerValue(line, "proxy-authorization");
                        line = null;
                        continue;
                    } else if (lowercaseLine.startsWith("icy")) {
                        // icecast/shoutcast, We need to leave the user-agent alone.
                        shout = true;
                    }
                    String origHost = origRequestURI.getHost();
                    if (origHost != null && (origHost.startsWith("skank.i2p") || origHost.endsWith(".skank.i2p"))) {
                        plus = true;
                    }
                }

                if (line.isEmpty()) {
                    // No more headers, add our own and break out of the loop
                    if (_gzip && !usingInternalServer && !isConnect && !usingInternalOutproxy) {
                        // according to rfc2616 s14.3, this *should* force identity, even if
                        // an explicit q=0 for gzip doesn't.  tested against orion.i2p, and it
                        // seems to work.
                        newRequest.append("X-Accept-Encoding: x-i2p-gzip;q=1.0, identity;q=0.5, deflate;q=0, gzip;q=0, *;q=0\r\n");
                    }
                    if (!shout && !isConnect && !_sendUserAgent) {
                            // let's not advertise to external sites that we are from I2P
                            String ua;
                            if (usingWWWProxy || usingInternalOutproxy) {
                                ua = _uaClearnet;
                                if (ua != null) {
                                    ua = "User-Agent: " + ua + "\r\n";
                                } else {
                                    ua = UA_CLEARNET;
                                }
                            } else {
                                ua = _uaI2P;
                                if (plus) {
                                    ua = "User-Agent: I2P+\r\n";
                                } else if (ua != null) {
                                    ua = "User-Agent: " + ua + "\r\n";
                                } else {
                                    ua = UA_I2P;
                                }
                            }
                            newRequest.append(ua);
                        }
                    // Add Proxy-Authentication header for next hop (outproxy)
                    if (usingWWWProxy && _outproxyAuth) {
                        // specific for this proxy
                        String user = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_USER_PREFIX + currentProxy);
                        String pw = getTunnel().getClientOptions().getProperty(PROP_OUTPROXY_PW_PREFIX + currentProxy);
                        if (user == null || pw == null) {
                            // if not, look at default user and pw
                            user = _outproxyUser;
                            pw = _outproxyPw;
                        }
                        if (user != null && pw != null) {
                            newRequest.append("Proxy-Authorization: Basic ")
                                    .append(Base64.encode((user + ':' + pw).getBytes(StandardCharsets.UTF_8), true)) // true = use standard alphabet
                                    .append("\r\n");
                        }
                    }
                    if (preserveConnectionHeader) {
                        newRequest.append("\r\n");
                    } else {
                        newRequest.append("Connection: close\r\n\r\n");
                    }
                    s.setSoTimeout(BROWSER_READ_TIMEOUT);
                    break;
                } else {
                    newRequest.append(line).append("\r\n"); // HTTP spec
                }
            } // end header processing

            if (newRequest.length() > 0 && _log.shouldDebug()) {
                _log.debug(getPrefix(requestId) + "Forwarding request headers" +
                           HttpHeaderFormatter.formatBlockForLog(newRequest));
            }

            if (method == null || (destination == null && !usingInternalOutproxy)) {
                if (requestCount > 0) {
                    // SocketTimeout, normal to get here for persistent connections,
                    // because DataHelper.readLine() returns null on EOF
                    return;
                }
                if (_log.shouldDebug()) {
                    _log.debug("No " + (method == null ? "HTTP method" : "destination") + " found in the request");
                }
                try {
                    if (protocol != null && "http".equals(protocol.toLowerCase(Locale.US))) {
                        out.write(getErrorPage("denied", ERR_REQUEST_DENIED).getBytes(StandardCharsets.UTF_8));
                    } else {
                        out.write(getErrorPage("protocol", ERR_BAD_PROTOCOL).getBytes(StandardCharsets.UTF_8));
                    }
                    writeFooter(out);
                } catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            if (_log.shouldDebug()) {
                _log.debug(getPrefix(requestId) + "Destination: " + destination);
            }

            // Authorization
            // Yes, this is sent and checked for every request on a persistent connection
            AuthResult result = authorize(s, requestId, method, authorization);
            if (result != AuthResult.AUTH_GOOD) {
                if (_log.shouldWarn()) {
                    if (authorization != null) {
                        _log.warn(getPrefix(requestId) + "Auth failed, sending 407 again");
                    } else {
                        _log.warn(getPrefix(requestId) + "Auth required, sending 407");
                    }
                }
                try {
                    out.write(getAuthError(result == AuthResult.AUTH_STALE).getBytes(StandardCharsets.UTF_8));
                    writeFooter(out);
                } catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            // Privacy: refuse a sub-resource that a page on the other network asked
            // the browser to load. An eepsite embedding a clearnet image, icon, script
            // or font gets it fetched through this proxy and out the outproxy, which
            // tells that clearnet host which eepsite was just visited; the same trick
            // works the other way, as a probe for whether a clearnet visitor browses
            // I2P at all. A navigation the user asked for is never refused. The
            // internal proxy.i2p server is exempt - it supplies the error pages' own
            // styling and favicon, so refusing it would strip those pages.
            if (!usingInternalServer && _blockCrossNetwork) {
                boolean targetIsClearnet = usingWWWProxy || usingInternalOutproxy;
                if (isCrossNetworkResourceRequest(referer, secFetchDest, secFetchMode, accept, targetIsClearnet)) {
                    if (_log.shouldWarn()) {
                        _log.warn(getPrefix(requestId) +
                                  "Blocked a cross-network sub-resource request" +
                                  " -> Loaded by a page on the " + refererNetworkForLog(referer) + " network" +
                                  "\n* Target network: " + (targetIsClearnet ? "clearnet" : "I2P") +
                                  " * Host: " + host +
                                  " * Fetch destination: " + metadataForLog(secFetchDest) +
                                  " * Fetch mode: " + metadataForLog(secFetchMode));
                    }
                    try {
                        out.write(getErrorPage("crossnet", ERR_CROSS_NETWORK).getBytes(StandardCharsets.UTF_8));
                        writeFooter(out);
                    } catch (IOException ioe) { /* ignored */ } // ignore
                    return;
                }
            }

            // Serve local proxy files (images, css linked from error pages)
            // Ignore all the headers
            if (usingInternalServer) {
                try {
                    // disable the add form if address helper is disabled
                    if (internalPath.equals("/add") && _disableAddressHelper) {
                        out.write(ERR_HELPER_DISABLED.getBytes(StandardCharsets.UTF_8));
                    } else {
                        LocalHTTPServer.serveLocalFile(_context, sockMgr, out, method, internalPath, internalRawQuery, _pageNonce, allowGzip);
                    }
                } catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            // no destination, going to outproxy plugin
            if (usingInternalOutproxy) {
                Socket outSocket = outproxy.connect(host, remotePort);
                OnTimeout onTimeout = new OnTimeout(s, s.getOutputStream(), targetRequest, usingWWWProxy, currentProxy, requestId);
                byte[] data;
                byte[] response;
                if (isConnect) {
                    data = null;
                    response = SUCCESS_RESPONSE.getBytes(StandardCharsets.UTF_8);
                } else {
                    data = newRequest.toString().getBytes(StandardCharsets.ISO_8859_1);
                    response = null;
                }
                Thread t = new I2PTunnelOutproxyRunner(s, outSocket, sockLock, data, response, onTimeout);
                // Execute task (inline when called from unlimited thread pool)
                executeTask(t);
                return;
            }

            // One wall-clock budget for this request: naming, the connect
            // failover walk, retry sleeps, and outer re-walks all draw from
            // the same deadline instead of stacking independent limits.
            // Non-final: one grace extension may be granted if the deadline
            // runs out while the outbound pool is still building.
            long connectDeadline = connectDeadlineFrom(System.currentTimeMillis());
            boolean deadlineExtended = false;

            // LOOKUP
            // If the host is "i2p", the getHostName() lookup failed, don't try to
            // look it up again as the naming service does not do negative caching
            // so it will be slow.
            Destination clientDest = null;
            String addressHelper = addressHelpers.get(destination.toLowerCase(Locale.US));
            if (addressHelper != null) {
                clientDest = _context.namingService().lookup(addressHelper);
                if (clientDest == null) {
                    // remove bad entries
                    addressHelpers.remove(destination.toLowerCase(Locale.US));
                    // A cached address helper is a name lookup, so it counts on the
                    // naming side - see the registrations in I2PTunnelClientBase.
                    _context.statManager().addRateData("i2ptunnel.resolveFailedName", 1);
                    if (_log.shouldWarn()) {
                        _log.warn(getPrefix(requestId) + "Could not find destination for " + addressHelper);
                    }
                    String header = getErrorPage("ahelper-notfound", ERR_AHELPER_NOTFOUND);
                    try {
                        writeErrorMessage(header, out, targetRequest, false, destination);
                    } catch (IOException ioe) { /* ignored */ } // ignore
                    return;
                }
            } else if ("i2p".equals(host)) {clientDest = null;}
            else if (NamingService.isB32Host(destination)) {
                int len = destination.length();
                if (len < 60 || (len >= 61 && len <= 63)) {
                    // 8-59 or 61-63 chars, this won't work
                    String header = getErrorPage("b32", ERR_DESTINATION_UNKNOWN);
                    try {writeErrorMessage(header, _t("Corrupt Base32 address"), out, targetRequest, false, destination);}
                    catch (IOException ioe) { /* ignored */ } // ignore
                    return;
                }
                if (NamingService.isBlindedHost(destination)) {
                    // catch b33 errors before session lookup
                    try {
                        BlindData bd = Blinding.decode(_context, destination);
                        if (_log.shouldWarn()) {
                            _log.warn("[HTTPClient] Resolved b33: " + bd);
                        }
                    } catch (IllegalArgumentException iae) {
                        if (_log.shouldWarn() &&
                            shouldReportResolveFailure(destination, _context.clock().now())) {
                            _log.warn("[HTTPClient] Unable to resolve blinded address " +
                                      resolveFailureTarget(destination) + Log.errorWords(iae));
                        }
                        // b33 error page
                        String header = getErrorPage("b32", ERR_DESTINATION_UNKNOWN);
                        try {
                            writeErrorMessage(header, iae.getMessage(), out, targetRequest, false, destination);
                        } catch (IOException ioe) { /* ignored */ }  // ignore
                        return;
                    }
                }
                // use existing session to look up for efficiency
                verifySocketManager();
                I2PSession sess = sockMgr.getSession();
                if (!sess.isClosed()) {
                    // Clamped so naming can never spend budget the connect
                    // still needs; <= 0 skips the lookup and lets the
                    // unreachable-destination error page fire.
                    long lookupMs = clampToDeadlineMs(NAMING_IN_SESSION_TIMEOUT_MS,
                                                      connectDeadline, System.currentTimeMillis());
                    if (len == 60) {
                        byte[] hData = Base32.decode(destination.substring(0, 52));
                        if (hData != null) {
                            if (_log.shouldInfo()) {
                                _log.info("[HTTPClient] Looking up base32 address in-session: " +
                                          destination);
                            }
                            Hash hash = Hash.create(hData);
                            clientDest = lookupMs > 0 ? sess.lookupDest(hash, lookupMs) : null;
                        } else {
                            clientDest = null;
                        }
                    } else if (len >= 64 && lookupMs > 0) {
                        if (_log.shouldInfo()) {
                            _log.info("[HTTPClient] Lookup b33 in-session " + destination);
                        }
                        LookupResult lresult = sess.lookupDest2(destination, lookupMs);
                        clientDest = lresult.getDestination();
                        int code = lresult.getResultCode();
                        if (code != LookupResult.RESULT_SUCCESS) {
                            if (_log.shouldWarn() &&
                                shouldReportResolveFailure(destination, _context.clock().now())) {
                                _log.warn("[HTTPClient] Unable to resolve blinded address " +
                                          resolveFailureTarget(destination) + " -> " +
                                          HostReplyMessage.getResultString(code) +
                                          " (Status: " + code + ')');
                            }
                            if (code != LookupResult.RESULT_FAILURE) {
                                // form to supply missing data
                                writeB32SaveForm(out, destination, code, targetRequest);
                                return;
                            }
                            // fall through to standard destination unreachable error page
                        }
                    }
                } else {
                    if (_log.shouldInfo()) {
                        _log.info("[HTTPClient] B32 lookup out of session for: " + destination);
                    }
                    // lookupWithTimeout returns null on failure or timeout;
                    // fall through to the standard destination unreachable error page
                    long lookupMs = clampToDeadlineMs(NAMING_SERVICE_TIMEOUT_MS,
                                                      connectDeadline, System.currentTimeMillis());
                    clientDest = lookupMs > 0 ? lookupWithTimeout(destination, lookupMs) : null;
                    if (clientDest == null) {
                        if (_log.shouldWarn()) {
                            _log.warn("[HTTPClient] B32 lookup failed or timed out for: " + destination);
                        }
                    }
                }
            } else {
                String destName = destination;
                if (destination != null && destination.length() > 20) {
                    destName = destination.substring(0,15) + "...";
                }
                if (_log.shouldInfo()) {
                    _log.info("[HTTPClient] Looking up hostname: " + destName);
                }
                long lookupMs = clampToDeadlineMs(NAMING_SERVICE_TIMEOUT_MS,
                                                  connectDeadline, System.currentTimeMillis());
                clientDest = lookupMs > 0 ? lookupWithTimeout(destination, lookupMs) : null;
                if (clientDest == null) {
                    if (_log.shouldWarn()) {
                        _log.warn("[HTTPClient] Hostname lookup failed or timed out: " + destName);
                    }
                }
            }

            // Check if the requested destination is blacklisted
            if (clientDest != null && destination != null) {
                BlacklistBean blacklist = new BlacklistBean();
                if (blacklist.isBlacklisted(destination)) {
                    if (_log.shouldWarn()) {
                        _log.warn("[HTTPClient] Blacklisted destination access denied: " + destination);
                    }
                    try {
                        out.write(getErrorPage("blacklist", ERR_BLACKLISTED).getBytes(StandardCharsets.UTF_8));
                        writeFooter(out);
                        reader.drain();
                        out.close();
                    } catch (IOException ioe) { /* ignored */ } // ignore
                    return;
                }
            }

            if (clientDest == null) {
                // Counted on every failure, not on the row: the row is throttled per
                // destination, so the log understates how often a site could not be
                // reached at all - 16 rows in one ring window was a floor, not a count.
                _context.statManager().addRateData(
                        isLeaseSetAddress(destination) ? "i2ptunnel.resolveFailedLeaseSet"
                                                       : "i2ptunnel.resolveFailedName", 1);
                if (_log.shouldWarn() &&
                    shouldReportResolveFailure(destination, _context.clock().now())) {
                    _log.warn("[HTTPClient] Unable to resolve " + resolveFailureTarget(destination) +
                              (usingWWWProxy ? " (Outproxy)" : "") + "\n* Request: " + targetRequest);
                }
                String header;
                String jumpServers = null;
                String extraMessage = null;
                if (usingWWWProxy) {header = getErrorPage("dnfp", ERR_DESTINATION_UNKNOWN);}
                else if (ahelperPresent) {header = getErrorPage("dnfb", ERR_DESTINATION_UNKNOWN);}
                else if (NamingService.isB32Host(destination)) {
                    header = getErrorPage("nols", ERR_DESTINATION_UNKNOWN);
                    extraMessage = _t("Destination LeaseSet not found");
                } else {
                    header = getErrorPage("dnfh", ERR_DESTINATION_UNKNOWN);
                    jumpServers = _jumpServers;
                    if (jumpServers == null) {jumpServers = DEFAULT_JUMP_SERVERS;}
                    int jumpDelay = 400 + _context.random().nextInt(256);
                    try {Thread.sleep(jumpDelay);}
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                try {writeErrorMessage(header, extraMessage, out, targetRequest, usingWWWProxy, destination, jumpServers);}
                catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            // as of 0.9.35, allowInternalSSL defaults to true, and overridden to true unless PROP_SSL_SET is set
            if (isConnect && !usingWWWProxy && _sslManuallySet && !_allowInternalSSL) {
                try {writeErrorMessage(ERR_INTERNAL_SSL, out, targetRequest, false, destination);}
                catch (IOException ioe) { /* ignored */ }  // ignore
                if (_log.shouldWarn()) {_log.warn("SSL to I2P destinations denied by configuration: " + targetRequest);}
                return;
            }

            // Address helper response form
            // This will only load once - the second time it won't be "new"
            // Don't do this for eepget, which uses a user-agent of "Wget"
            if (ahelperNew && "GET".equals(method) &&
                    (userAgent == null || !userAgent.startsWith("Wget")) &&
                    !_disableAddressHelper) {
                try {writeHelperSaveForm(out, destination, ahelperKey, targetRequest, referer);}
                catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            // Redirect to non-addresshelper URL to not clog the browser address bar
            // and not pass the parameter to the eepsite.
            // This also prevents the not-found error page from looking bad
            // Syndie can't handle a redirect of a POST
            if (ahelperPresent && !"POST".equals(method) && !"PUT".equals(method)) {
                String uri = targetRequest;
                // Validate redirect is internal (no CRLF injection / open redirect)
                if (uri == null || uri.indexOf('\n') >= 0 || uri.indexOf('\r') >= 0 ||
                    (uri.startsWith("http://") && !uri.contains(".i2p")) ||
                    (uri.startsWith("https://") && !uri.contains(".i2p"))) {
                    if (_log.shouldWarn()) {_log.warn("[HTTPClient] Blocked redirect to: " + uri);}
                    return;
                }
                if (_log.shouldDebug()) {_log.debug("[HTTPClient] Auto redirecting to " + uri);}
                try {
                    out.write(("HTTP/1.1 301 Address Helper Accepted\r\n" +
                        "Location: " + uri + "\r\n" +
                        "Connection: close\r\n"+
                        "\r\n").getBytes(StandardCharsets.UTF_8));
                } catch (IOException ioe) { /* ignored */ } // ignore
                return;
            }

            // Close persistent I2PSocket if destination or port changes
            // and open a new one.
            // We do not maintain a pool of open I2PSockets or look for
            // an available one. Keep it very simple.
            // As long as the traffic keeps going to the same place
            // we will keep reusing it.
            // While we should be able to reuse it if only the port changes,
            // that should be extremely rare, so don't bother.
            // For common use patterns including outproxy use,
            // this should still be quite effective.
            boolean needNewSocket = false;
            if (i2ps == null || i2ps.isClosed() ||
                remotePort != i2ps.getPort() ||
                !clientDest.equals(i2ps.getPeerDestination())) {
                needNewSocket = true;
            } else {
                // Health check: verify the socket is still alive before reuse.
                // getInputStream() throws on dead sockets, which means the
                // underlying tunnel or connection has failed.
                try {
                    int avail = i2ps.getInputStream().available();
                    if (avail > 0) {
                        // Server-side bug workaround: unread data on kept-alive socket
                        if (_log.shouldWarn()) {
                            byte[] tmp = new byte[avail];
                            i2ps.getInputStream().read(tmp);
                            _log.warn("Kept-alive socket has unread data -> Discarding it and resetting the socket"
                                      + "\n* Bytes discarded: " + avail);
                        }
                        try { i2ps.reset(); } catch (IOException ioe) { /* ignored */ }
                    }
                } catch (IOException ioe) {
                    // Socket is dead (tunnel expired, connection lost, etc.)
                    if (_log.shouldInfo()) {
                        _log.info("I2P socket health check failed, opening new one");
                    }
                    try { i2ps.close(); } catch (IOException ioe2) { /* ignored */ }
                    needNewSocket = true;
                }
            }

            if (needNewSocket) {

                // An I2P-keepalive socket carries its permit across the request
                // loop, and the loop boundary hands it back only when the socket is
                // dropped outright. Reaching here means the socket is being
                // replaced instead - another destination, another port, or a failed
                // health check - so hand the old permit back before taking another.
                // Overwriting the holder instead leaves the previous destination
                // counted for the life of the browser connection, and a destination
                // that flaps walks one slot per replacement to the cap.
                if (heldPermitDest != null) {
                    releaseConnPermit(heldPermitDest);
                    heldPermitDest = null;
                }

                // Per-destination concurrent connection limit: prevent SYN storms
                // when the browser fires many parallel requests to the same I2P
                // destination (20+ simultaneous SYNs observed without this gate).
                Hash destHash = clientDest.calculateHash();
                long queuedMs = waitForConnPermit(destHash, connectDeadline);
                if (queuedMs < 0) {
                    if (_log.shouldWarn()) {
                        _log.warn(getPrefix(requestId) + "Connection limit reached for [" +
                                  destHash.toShortBase32() +
                                  "] -> Refusing the request (" + MAX_CONNS_PER_DEST + " concurrent)");
                    }
                    throw new IOException("Too many concurrent connections to [" +
                                          destHash.toShortBase32() + "]");
                }
                if (queuedMs > 0 && _log.shouldInfo()) {
                    _log.info(getPrefix(requestId) + "Connection limit reached for [" +
                              destHash.toShortBase32() + "] -> Queued " +
                              DataHelper.formatDuration(queuedMs) + " for a free slot");
                }
                heldPermitDest = destHash;

                Properties opts = new Properties();
                I2PSocketOptions sktOpts;
                try {sktOpts = getDefaultOptions(opts);}
                catch (RuntimeException re) {
                    // tunnel build failure
                    if (heldPermitDest != null) {
                        releaseConnPermit(heldPermitDest);
                        heldPermitDest = null;
                    }
                    writeServiceUnavailable(out, re.getMessage());
                    return;
                }
                if (remotePort > 0) {sktOpts.setPort(remotePort);}
                // Retry on transient connection failures (tunnel build failure,
                // temporary no-routes). NoRouteToHostException is thrown when the
                // destination is unreachable or tunnels fail to build.
                // Fail fast when the client tunnel pool provably has no tunnels
                // and none are being built - further retries cannot succeed.
                int connectAttempts = 0;
                int timeoutConnectAttempts = 0;
                // Wall clock of the attempt in flight, so a handshake that gave up
                // quickly is charged what it actually cost when sizing the retry
                // ceiling, not the whole loop's accumulated time.
                long attemptStartMs = System.currentTimeMillis();
                while (true) {
                    try {
                        attemptStartMs = System.currentTimeMillis();
                        // One failover walk may not spend the whole connect
                        // budget: cap the walk so a handshake that fails leaves
                        // the retry loop attempts to make against fresh tunnels
                        // and a fresh pool state.
                        i2ps = createI2PSocket(clientDest, sktOpts,
                                               attemptDeadlineMs(connectDeadline, attemptStartMs,
                                                                 configuredTunnelCount()));
                        break;
                    } catch (IOException ioe) {
                        connectAttempts++;
                        boolean timedOut = isConnectTimeout(ioe);
                        if (timedOut) {timeoutConnectAttempts++;}
                        // Do not burn the remaining connect budget on a browser that
                        // already hung up (CLOSE-WAIT): free the thread and permit now.
                        if (isBrowserPeerClosed(s, reader, method)) {
                            if (_log.shouldInfo()) {
                                _log.info(getPrefix(requestId) +
                                          "Browser closed during I2P connect -> Aborting the retries");
                            }
                            if (heldPermitDest != null) {
                                releaseConnPermit(heldPermitDest);
                                heldPermitDest = null;
                            }
                            throw ioe;
                        }
                        // createI2PSocket already failover-ed across all tunnel
                        // legs. One pool reading per failure feeds the decision so
                        // a single failure never mixes two pool observations, and
                        // the shared deadline stops re-walks outright. If the
                        // deadline ran out with the pool still building, grant
                        // the one-shot grace first — the legs never had a
                        // tunnel to ride.
                        int poolSnapshot = poolState();
                        long nowMs = System.currentTimeMillis();
                        long extendedMs = extendDeadlineForBuildingPool(connectDeadline, nowMs,
                                                                        poolSnapshot, deadlineExtended);
                        if (extendedMs != connectDeadline) {
                            connectDeadline = extendedMs;
                            deadlineExtended = true;
                            if (_log.shouldInfo()) {
                                _log.info(getPrefix(requestId) +
                                          "Extending the connect deadline -> Outbound pool still building");
                            }
                        }
                        boolean deadlineExpired = isDeadlineExpired(connectDeadline, nowMs);
                        int maxTimeoutRetries = maxTimeoutConnectRetries(connectDeadline - nowMs,
                                                                         nowMs - attemptStartMs,
                                                                         poolSnapshot == 0);
                        if (!shouldOuterRetryConnect(connectAttempts, timeoutConnectAttempts,
                                                     timedOut, poolSnapshot, deadlineExpired,
                                                     maxTimeoutRetries)) {
                            if (_log.shouldWarn() && (timedOut || deadlineExpired)) {
                                _log.warn(getPrefix(requestId) +
                                          (deadlineExpired
                                           ? "Connect deadline expired after " + connectAttempts +
                                             " attempt(s) -> Not retrying"
                                           : "Connect timed out after " + timeoutConnectAttempts +
                                             " attempt(s) -> Not retrying" +
                                             (poolSnapshot == 0 ? " (pool still building)" : "")));
                            }
                            if (heldPermitDest != null) {
                                releaseConnPermit(heldPermitDest);
                                heldPermitDest = null;
                            }
                            throw ioe;
                        }
                        if (_log.shouldInfo()) {
                            _log.info(getPrefix(requestId) + "Retrying after connection failure -> " + DataHelper.messageOf(ioe));
                        }
                        long sleepMs = connectRetrySleepMs(getConnectAttemptDelayMs(connectAttempts),
                                                          connectCooldownMs(ioe), connectDeadline,
                                                          System.currentTimeMillis());
                        if (sleepMs < 0) {
                            // No budget left for another attempt; fail now rather than
                            // start a walk the deadline would cut off. A 0 here means
                            // the ladder asked for no pause, not that the budget is
                            // gone, so it must fall through to the retry.
                            if (heldPermitDest != null) {
                                releaseConnPermit(heldPermitDest);
                                heldPermitDest = null;
                            }
                            throw ioe;
                        }
                        if (sleepMs > 0) {
                            try {Thread.sleep(sleepMs);} catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw ioe;
                            }
                        }
                    }
                }
            }

            I2PTunnelRunner t;
            I2PTunnelHTTPClientRunner hrunner = null;
            if (isConnect) {
                byte[] data;
                byte[] response;
                if (usingWWWProxy) {
                    data = newRequest.toString().getBytes(StandardCharsets.ISO_8859_1);
                    response = null;
                } else {
                    data = null;
                    response = SUCCESS_RESPONSE.getBytes(StandardCharsets.UTF_8);
                }
                // Can't send HTTP error after SUCCESS_RESPONSE (browser expects TLS),
                // but close the socket so the browser's TLS handshake fails fast.
                final boolean useOutproxy = usingWWWProxy;
                final String proxyHost = hostLowerCase;
                final String proxyAddr = currentProxy;
                t = new I2PTunnelRunner(s, i2ps, sockLock, data, response, mySockets,
                    (e) -> {
                        if (useOutproxy && proxyHost != null) {
                            noteProxyResult(proxyAddr, proxyHost, false, false);
                        }
                        closeSocket(s);
                    });
            } else {
                byte[] data = newRequest.toString().getBytes(StandardCharsets.ISO_8859_1);
                OnTimeout onTimeout = new OnTimeout(s, s.getOutputStream(), targetRequest, usingWWWProxy,
                                                    currentProxy, requestId, hostLowerCase, isConnect);
                boolean keepaliveI2P = keepalive && _keepAliveI2P;
                hrunner = new I2PTunnelHTTPClientRunner(s, i2ps, sockLock, data, mySockets, onTimeout,
                                                        keepaliveI2P, keepalive, isHead);
                // Transparent reconnect for request-body-free (GET/HEAD) requests on a
                // fresh I2P socket (new tunnel), keeping the browser socket open:
                //  1) empty-response retry — first attempt yields zero bytes (browser
                //     would see NS_ERROR_NET_EMPTY_RESPONSE);
                //  2) mid-body Range resume — headers + partial Content-Length body
                //     already delivered, upstream died before the entity completed;
                //     the runner re-sends with Range: bytes=N- to fetch only the rest.
                // Wired only for GET/HEAD because we hold the full request (line +
                // headers) and resending is idempotent; the runner further guards
                // empty retry to transfers with no request-body forwarder.
                final int emptyBudget = _emptyRetries;
                final String reconnectMethod = method;
                if (("GET".equals(method) || "HEAD".equals(method)) && emptyBudget > 0) {
                    final WarmSlot slot = new WarmSlot(I2PTunnelHTTPClient::releaseConnPermit);
                    warmSlot = slot;
                    final Destination reconnectDest = clientDest;
                    final int reconnectPort = remotePort;
                    final Hash reconnectHash = reconnectDest.calculateHash();
                    // Secondary-socket permit for a dual race; held only until the
                    // runner settles the race (releaseRacePermit).
                    final AtomicReference<Hash> racePermit = new AtomicReference<>();
                    // hrunner is reassigned across keepalive iterations, so the
                    // callback captures this effectively-final alias instead.
                    final I2PTunnelHTTPClientRunner resumeRunner = hrunner;
                    hrunner.setReconnectCallback(new I2PTunnelRunner.ReconnectCallback() {
                        @Override
                        public I2PSocket reconnect(Exception cause) {
                            _lastReconnectDecline = null;
                            // Once the browser has hung up nobody is waiting for the
                            // rest of the body, and a server that declares more than
                            // it sends can keep the resume loop opening streams to
                            // itself. Stop here instead, and leave the reason for the
                            // row the runner writes over the truncated body.
                            if (isBrowserPeerClosed(s, reader, reconnectMethod)) {
                                _lastReconnectDecline = "The browser closed the connection";
                                return null;
                            }
                            I2PSocket warm = slot.take(reconnectHash, reconnectPort);
                            if (warm != null) {
                                // Hand the warm socket over as the request's primary.
                                // take() already returned the warm permit, since
                                // heldPermitDest covers this request; replenish a
                                // fresh speculative connect in background.
                                openSpeculativeWarm(reconnectDest, reconnectPort, emptyBudget,
                                                    requestId, slot);
                                if (_log.shouldInfo()) {
                                    _log.info(getPrefix(requestId) +
                                              "Body-resume took speculative warm socket");
                                }
                                return warm;
                            }
                            // Body-resume: headers already delivered, so the
                            // verified Content-Length ramps the attempt budget.
                            // Empty-response retry sees no headers (-1) and
                            // keeps the configured budget unchanged.
                            I2PTunnelRunner.BodyProgress bp = resumeRunner.getBodyProgress();
                            long expectedLength = bp != null ? bp.contentLength : -1;
                            long delivered = bp != null ? bp.bodyReceived : 0;
                            return openEmptyReconnect(reconnectDest, reconnectPort,
                                    scaledEmptyReconnectBudget(emptyBudget, expectedLength),
                                    requestId, false, delivered);
                        }

                        /**
                         * <p>The reason the reconnect above refused, for the runner's
                         * row over the truncated body.
                         */
                        @Override
                        public String reconnectDeclineReason() {
                            return _lastReconnectDecline;
                        }

                        @Override
                        public I2PSocket[] reconnectPair(Exception cause) {
                            // The early race asks for a pair directly: it races
                            // fresh sockets against a live-but-silent primary, a
                            // different bet from the empty-response retry, so it
                            // always gets the pair.
                            return reconnectPair(true, cause);
                        }

                        @Override
                        public I2PSocket[] reconnectPair(boolean mayRace, Exception cause) {
                            // Same as the single reconnect: a browser that has hung
                            // up is not waiting for a retry, let alone two.
                            if (isBrowserPeerClosed(s, reader, reconnectMethod)) {
                                if (_log.shouldInfo()) {
                                    _log.info(getPrefix(requestId) +
                                              "Browser closed before the empty-response retry -> Not reconnecting");
                                }
                                return null;
                            }
                            Hash destHash = reconnectDest.calculateHash();
                            long now = System.currentTimeMillis();
                            if (!mayRace && _log.shouldInfo()) {
                                _log.info(getPrefix(requestId) +
                                          "Empty-response retry opening one socket -> This attempt already spent its race");
                            }
                            long[] budget = _raceBudget.computeIfAbsent(destHash,
                                    k -> new long[]{I2PTunnelRunner.RACE_TOKENS_MAX * 1000L, now});
                            boolean wantRace;
                            synchronized (budget) {
                                wantRace = mayRace && I2PTunnelRunner.tryConsumeRaceBudget(budget, now,
                                        I2PTunnelRunner.RACE_COST_TOKENS);
                            }
                            if (!wantRace) {
                                I2PSocket single = openEmptyReconnect(reconnectDest, reconnectPort,
                                        emptyBudget, requestId, false);
                                return single == null ? null : new I2PSocket[]{single};
                            }
                            // Race needs an extra permit for the second socket; the first
                            // socket rides the request's existing heldPermitDest. Fail open
                            // to single-socket when at MAX_CONNS_PER_DEST.
                            if (!tryAcquireConnPermit(destHash)) {
                                if (_log.shouldInfo()) {
                                    _log.info(getPrefix(requestId) + "Empty-race at connection cap, falling back to single");
                                }
                                I2PSocket single = openEmptyReconnect(reconnectDest, reconnectPort,
                                        emptyBudget, requestId, false);
                                return single == null ? null : new I2PSocket[]{single};
                            }
                            try {
                                I2PSocket first = openEmptyReconnect(reconnectDest, reconnectPort,
                                        emptyBudget, requestId, true);
                                if (first == null) {
                                    releaseConnPermit(destHash);
                                    return null;
                                }
                                sleepQuietly(I2PTunnelRunner.RACE_STAGGER_MS);
                                I2PSocket second = openEmptyReconnect(reconnectDest, reconnectPort,
                                        emptyBudget, requestId, false);
                                if (second == null) {
                                    closeQuietly(first);
                                    releaseConnPermit(destHash);
                                    return null;
                                }
                                racePermit.set(destHash);
                                if (_log.shouldInfo()) {
                                    _log.info(getPrefix(requestId) + "Empty-race opened dual sockets to [" +
                                              destHash.toShortBase32() + "]");
                                }
                                return new I2PSocket[]{first, second};
                            } catch (RuntimeException re) {
                                releaseConnPermit(destHash);
                                throw re;
                            }
                        }

                        @Override
                        public void releaseRacePermit() {
                            Hash h = racePermit.getAndSet(null);
                            if (h != null) {releaseConnPermit(h);}
                        }
                    });
                    // Open one secondary I2P socket while the primary is healthy so a
                    // mid-body stall/failure can fail over without a cold handshake.
                    // Off by default: the destination sees two streams per request,
                    // the second empty until the first ends, which marks the proxy to
                    // every eepsite and doubles what a request costs the server. An
                    // outproxy sees it on every clearnet page, so it is skipped there
                    // whatever the option says.
                    if (_speculativeWarm && !usingWWWProxy) {
                        openSpeculativeWarm(reconnectDest, reconnectPort, emptyBudget, requestId, slot);
                    }
                }
                t = hrunner;
            }
            t.setExecutor(_executor);
            if (usingWWWProxy) {
                t.setSuccessCallback(new OnProxySuccess(currentProxy, hostLowerCase, isConnect));
            }
            // Execute task (inline when called from unlimited thread pool)
            String name = Thread.currentThread().getName();
            executeTask(t);

            // I2PTunnelHTTPClientRunner spins off the browser-to-i2p thread and keeps
            // the i2p-to-socket copier in-line. So we won't get here until the i2p socket is closed.
            Thread.currentThread().setName(name);

            cancelWarmSlot(warmSlot);
            warmSlot = null;

            // check if whatever was in the response does not allow keepalive
            if (keepalive && hrunner != null && !hrunner.getKeepAliveSocket()) {
                if (_log.shouldInfo() &&
                    hrunner.getKeepAliveDropReason() != HTTPResponseOutputStream.KEEPALIVE_KEPT)
                    _log.info(Log.packRow("Browser connection not reused -> " +
                                          hrunner.keepAliveDropWords(),
                                          "Destination: " + destForLog(host, remotePort)));
                break;
            }
            // The old I2P socket was closed, null it out so we'll get a new one
            // next time around. The per-dest permit is released only here — with
            // I2P keepalive the socket stays open across the loop boundary, and
            // releasing the permit while holding the socket let the steady-state
            // keepalive connection run uncounted against the SYN-storm cap.
            if (hrunner != null && !hrunner.getKeepAliveI2P()) {
                if (keepalive && _log.shouldInfo() &&
                    hrunner.getKeepAliveDropReason() != HTTPResponseOutputStream.KEEPALIVE_KEPT)
                    _log.info("I2P stream not reused -> " + hrunner.keepAliveDropWords() +
                              " * Destination: " + destForLog(host, remotePort));
                i2ps = null;
                if (heldPermitDest != null) {
                    releaseConnPermit(heldPermitDest);
                    heldPermitDest = null;
                }
            }
            // go around again
            requestCount++;

          } while (keepalive);

        } catch(IOException ex) {
            // This is normal for keepalive when the browser closed the socket,
            // or a SocketTimeoutException if we gave up first
            if (_log.shouldInfo()) {
                _log.info(getPrefix(requestId) + "Error trying to connect\n" + errorMessage(ex));
            }
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } catch(I2PException ex) {
            if (_log.shouldInfo()) {
                _log.info(getPrefix(requestId) + "Error trying to connect\n" + errorMessage(ex));
            }
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } catch(OutOfMemoryError oom) {
            IOException ex = new IOException("OOM");
            _log.error(getPrefix(requestId) + "Error trying to connect\n" + errorMessage(oom));
            handleClientException(ex, out, targetRequest, usingWWWProxy, currentProxy, requestId);
        } catch(RuntimeException ex) {
            // e.g. IllegalArgumentException from verifySocketManager() while rebuilding
            // the shared client session, or a tunnel build failure.
            // Without this the browser gets a dead connection instead of an error page.
            if (_log.shouldWarn()) {
                _log.warn(getPrefix(requestId) + "Error trying to connect\n" + errorMessage(ex));
            }
            writeServiceUnavailable(out, ex.getMessage());
        } finally {
            // Release any held connection permit — the inner loop releases on
            // normal paths, but an interrupt during a connect-retry sleep can
            // escape the do-while without reaching those release points.
            if (heldPermitDest != null) {
                releaseConnPermit(heldPermitDest);
                heldPermitDest = null;
            }
            cancelWarmSlot(warmSlot);
            // only because we are running it inline
            closeSocket(s);
            if (i2ps != null) {
                try { i2ps.close(); } catch (IOException ioe) { /* ignored */ }
            }
        }
    }

    /**
     * <p>The reason an exception carries, for a log row that deliberately prints no
     * stack trace. An exception with no message - an OutOfMemoryError usually
     * has none - is named by its class instead, so the row never ends with the
     * bare word null.
     *
     * @param t the exception whose message is the finding
     * @return its message, or its simple class name when it carries none
     * @since 0.9.72+
     */
    static String errorMessage(Throwable t) {
        String msg = t.getMessage();
        return msg != null ? msg : t.getClass().getSimpleName();
    }

    /**
     * <p>Write a minimal 503 response and close the connection.
     * The socket close in the caller's finally block flushes the response.
     *
     * @param out the output stream for the error response
     * @param message the reason, or null
     */
    static void writeServiceUnavailable(OutputStream out, String message) {
        if (out == null) {return;}
        StringBuilder buf = new StringBuilder(128);
        buf.append("HTTP/1.1 503 Service Unavailable");
        if (message != null && !message.isEmpty()) {buf.append(" - ").append(message);}
        buf.append("\r\nConnection: close\r\n\r\n");
        try {out.write(buf.toString().getBytes(StandardCharsets.UTF_8));}
        catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Probe whether the browser peer has closed while we wait on I2P connect.
     * Only meaningful for GET/HEAD (no request body still unread). A timed
     * read returns -1 on FIN (peer closed), times out when still open, or
     * yields a pipelined byte which is pushed back so it is not lost.
     *
     * @param s      the browser-facing socket, which may be null
     * @param reader the request reader wrapping a PushbackInputStream
     * @param method HTTP method, or null
     * @return true if the peer has closed (or the socket is unusable)
     * @since 0.9.71+
     */
    static boolean isBrowserPeerClosed(Socket s, InputReader reader, String method) {
        if (s == null || reader == null) {return false;}
        if (method != null && !("GET".equals(method) || "HEAD".equals(method))) {
            // Request body may still be unread; probing would steal bytes.
            return false;
        }
        return reader.peerClosed(s);
    }

    /**
     * <p>Request-scoped state machine for one speculative warm socket.
     * <p>
     * The slot leases a per-destination connection permit from
     * {@link #open(Hash, int, Hash)} until the socket is handed to the
     * request by {@link #take(Hash, int)} or the attempt is abandoned by
     * {@link #releaseLease} / {@link #cancel}; the releaser callback
     * fires at most once per acquisition. Each attempt carries a generation
     * so a background connect that completes after the slot moved on cannot
     * install its socket or leak its permit into a later attempt — the
     * failure modes of a plain holder: late install after teardown, handing
     * a socket to a different destination, and double or missing permit
     * release. All state is guarded by one lock because the background
     * connect races request teardown.
     *
     * @since 0.9.71+
     */
    static final class WarmSlot {

        /**
         * <p>Slot lifecycle. Only {@link #OPEN} may start an attempt or hold an
         * installed socket; {@link #CANCELLED} is terminal for the request.
         */
        enum State {
            /** <p>Idle, or an attempt in flight (see {@code isIdle()}). */
            OPEN,
            /** <p>A socket is installed and waiting to be taken. */
            FULL,
            /** <p>Retired for this request; no reuse, no further permits. */
            CANCELLED
        }

        /** <p>Lock for the connection state below. */
        private final Object _lock = new Object();
        /** <p>Callback releasing the destination's connection permit. */
        private final Consumer<Hash> _releaser;
        /** <p>Current connection generation number. */
        private long _generation;
        /** <p>Generation of the connection attempt in flight. */
        private long _attemptGen;
        /** <p>The destination being connected to. */
        private Hash _dest;
        /** <p>The destination port being connected to. */
        private int _port;
        /** <p>The destination holding our connection permit. */
        private Hash _permit;
        /** <p>The socket currently in use, null until connected. */
        private I2PSocket _sock;
        /** <p>Current state of this connection. */
        private State _state = State.OPEN;

        /**
         * <p>At most once per permit the slot has held.
         *
         * @param releaser callback that returns a permit to the pool; invoked
         */
        WarmSlot(Consumer<Hash> releaser) {
            _releaser = releaser;
        }

        /**
         * <p>Begin a warm-connect attempt, taking a lease on {@code permit}.
         * The lease is owned by the attempt until it installs, fails, or is
         * rejected — {@link #install(long, I2PSocket)} on success,
         * {@link #releaseLease} otherwise.
         *
         * @param destHash destination the attempt will connect to
         * @param port remote port (0 = default)
         * @param permit connection permit this attempt leases
         * @return the attempt generation, or -1 when the slot is not idle
         * (cancelled, full, or another attempt in flight); on -1 the
         * caller keeps ownership of {@code permit}
         * @since 0.9.71+
         */
        long open(Hash destHash, int port, Hash permit) {
            synchronized (_lock) {
                if (_state != State.OPEN || _attemptGen != 0) {return -1;}
                _generation++;
                _attemptGen = _generation;
                _dest = destHash;
                _port = port;
                _permit = permit;
                return _generation;
            }
        }

        /**
         * <p>Install the socket produced by the attempt for {@code gen}.
         * Rejects a stale generation (the attempt already failed or the slot
         * was cancelled) so a late completion can never surface as the
         * request's socket. The caller must close {@code sock} and call
         * {@link #releaseLease} when this returns false.
         *
         * @param gen generation returned by {@link #open(Hash, int, Hash)}
         * @param sock the connected socket
         * @return true when installed (slot is now {@link State#FULL}),
         * false when the attempt is stale or the slot retired
         * @since 0.9.71+
         */
        boolean install(long gen, I2PSocket sock) {
            synchronized (_lock) {
                if (_state != State.OPEN || gen <= 0 || gen != _attemptGen) {return false;}
                _state = State.FULL;
                _sock = sock;
                _attemptGen = 0;
                return true;
            }
        }

        /**
         * <p>Take an installed socket for the request.
         * On a destination/port match the socket is returned and its lease
         * is released. The request already holds its own permit
         * ({@code heldPermitDest}), so keeping the warm one would
         * double-count. On a mismatch the socket is discarded rather than
         * handed to a request it was not opened for, and the slot returns to
         * {@link State#OPEN} so a fresh attempt can be opened.
         *
         * @param destHash destination the caller needs
         * @param port remote port the caller needs (0 = default)
         * @return the installed socket, or null when the slot is not full or
         * the installed socket was for a different destination/port
         * @since 0.9.71+
         */
        I2PSocket take(Hash destHash, int port) {
            I2PSocket sock;
            Hash permit;
            boolean matched;
            synchronized (_lock) {
                if (_state != State.FULL) {return null;}
                sock = _sock;
                permit = _permit;
                matched = destHash != null && destHash.equals(_dest) && port == _port;
                _sock = null;
                _permit = null;
                _dest = null;
                _port = 0;
                _attemptGen = 0;
                _state = State.OPEN;
            }
            if (permit != null) {_releaser.accept(permit);}
            if (!matched) {
                closeQuietly(sock);
                return null;
            }
            return sock;
        }

        /**
         * <p>Give back the lease held by the current attempt (failed, rejected,
         * or interrupted connect). No-op while a socket is installed. The
         * installed connection keeps its permit until taken or cancelled —
         * and no-op when nothing is held, so it is safe to call from every
         * attempt exit path without counting.
         *
         * @since 0.9.71+
         */
        void releaseLease() {
            Hash permit;
            synchronized (_lock) {
                if (_state == State.FULL) {return;}
                permit = _permit;
                _permit = null;
                _attemptGen = 0;
                _dest = null;
                _port = 0;
            }
            if (permit != null) {_releaser.accept(permit);}
        }

        /**
         * <p>Retire the slot: close an installed socket if any and release the
         * permit the slot still holds. An attempt still in flight keeps its
         * lease — it releases it itself when {@link #install(long,
         * I2PSocket)} rejects it. Idempotent.
         *
         * @since 0.9.71+
         */
        void cancel() {
            I2PSocket sock = null;
            Hash permit = null;
            synchronized (_lock) {
                if (_state == State.CANCELLED) {return;}
                if (_state == State.FULL) {
                    sock = _sock;
                    permit = _permit;
                    _sock = null;
                    _permit = null;
                }
                // OPEN with an attempt in flight keeps _permit/_attemptGen;
                // that attempt's releaseLease() returns it.
                _state = State.CANCELLED;
            }
            if (sock != null) {closeQuietly(sock);}
            if (permit != null) {_releaser.accept(permit);}
        }

        /**
         * <p>Whether the slot is free to start a warm connect: still OPEN, with no
         * attempt in flight and no socket installed.
         *
         * @return true when the slot is OPEN, no attempt is in flight, and no
         *         installed socket is held
         * @since 0.9.71+
         */
        boolean isIdle() {
            synchronized (_lock) {
                return _state == State.OPEN && _attemptGen == 0 && _sock == null;
            }
        }

        /**
         * <p>The slot's lifecycle state, for tests and diagnostics.
         *
         * @return the current lifecycle state
         * @since 0.9.71+
         */
        State getState() {
            synchronized (_lock) {
                return _state;
            }
        }

        /**
         * <p>The generation of the most recent warm-connect attempt, which is how a
         * late completion is matched against the attempt that is still current.
         *
         * @return the last issued attempt generation, or 0 before any open
         * @since 0.9.71+
         */
        long getGeneration() {
            synchronized (_lock) {
                return _generation;
            }
        }
    }

    /**
     * <p>Retire a request's warm slot: closes an installed socket, releases the
     * permit the slot still holds, and rejects an attempt still in flight
     * (its thread releases the lease when the install is refused). Idempotent
     * and null-safe. Called from per-iteration cleanup and the request's
     * finally block, where either may already have run.
     *
     * @param slot the warm slot to retire, or null
     * @since 0.9.71+
     */
    static void cancelWarmSlot(WarmSlot slot) {
        if (slot != null) {slot.cancel();}
    }

    /**
     * <p>Open one secondary I2P socket in the background while the primary is
     * healthy. Fail-open: if the slot is not idle, the per-dest permit is
     * unavailable, or the connect fails, no warm socket is installed and
     * resume falls back to a cold open. Skipped when
     * {@link #poolIsDefinitivelyDown} so a dead outbound pool does not
     * accumulate speculative connect storms. The attempt is tagged with the
     * slot's generation, so a completion that races teardown is refused and
     * its permit released by this thread instead of leaking.
     *
     * @param dest the destination to warm; its hash keys the per-dest connection permit
     * @param port remote port (0 = default)
     * @param emptyBudget connect attempt budget for the secondary
     * @param requestId logging prefix id
     * @param slot request-scoped warm slot, or null
     * @since 0.9.71+
     */
    private void openSpeculativeWarm(final Destination dest, final int port,
                                     final int emptyBudget, final long requestId,
                                     final WarmSlot slot) {
        if (slot == null || !slot.isIdle()) {return;}
        // Do not open warm sockets while the outbound pool is provably dead;
        // each warm open is a full createI2PSocket (failover × timeout).
        if (poolIsDefinitivelyDown()) {
            if (_log.shouldDebug()) {
                _log.debug(getPrefix(requestId) + "Skipping the speculative warm socket -> Pool down");
            }
            return;
        }
        final Hash destHash = dest.calculateHash();
        if (!tryAcquireConnPermit(destHash)) {
            // At cap; resume will cold-open if it can (fail-open).
            return;
        }
        final long gen = slot.open(destHash, port, destHash);
        if (gen < 0) {
            // Slot went busy or cancelled between the idle check and open();
            // it never took the lease, so hand the permit straight back.
            releaseConnPermit(destHash);
            return;
        }
        I2PThread t = new I2PThread(new Runnable() {
            @Override
            public void run() {
                I2PSocket s = null;
                boolean installed = false;
                try {
                    // Skip a connect that would be pointless: the request already
                    // retired the slot (or another attempt finished installing).
                    if (slot.getState() != WarmSlot.State.OPEN) {return;}
                    s = openEmptyReconnect(dest, port, emptyBudget, requestId, true);
                    if (s == null) {return;}
                    if (slot.install(gen, s)) {
                        installed = true;
                        s = null;
                        if (_log.shouldInfo()) {
                            _log.info(getPrefix(requestId) +
                                      "Opened speculative warm socket to [" + destHash.toShortBase32() + "]");
                        }
                    }
                } finally {
                    if (!installed) {
                        closeQuietly(s);
                        // Rejected (cancelled / stale) or failed: return the lease.
                        slot.releaseLease();
                    }
                }
            }
        }, "SpecWarmConnect");
        t.setDaemon(true);
        t.start();
    }

    /**
     * <p>Open a single fresh I2P socket for an empty-response / body-resume
     * reconnect, with the standard attempt budget and dead-pool fail-fast.
     * Shared by the {@code reconnect()} and {@code reconnectPair()} legs of
     * the callback so both paths get identical backoff and stop conditions.
     * <p>The whole loop is additionally bounded by
     * {@link #emptyReconnectDeadlineMs(long, int)}, checked between attempts, so a
     * slow-but-alive pool cannot stretch one reconnect cycle past the
     * caller's patience.
     *
     * @param dest the destination to open the fresh socket to
     * @param port remote port (0 = default)
     * @param emptyBudget max connect attempts for this request
     * @param requestId logging prefix id
     * @param quiet when true, suppress per-attempt Info logs (used for the
     *              staggered first race leg so the second leg's log is the pair marker)
     * @return a connected socket, or null if the budget / deadline / dead pool stopped us
     * @since 0.9.71+
     */
    private I2PSocket openEmptyReconnect(Destination dest, int port, int emptyBudget,
                                         long requestId, boolean quiet) {
        return openEmptyReconnect(dest, port, emptyBudget, requestId, quiet, 0);
    }

    /**
     * <p>Open a fresh I2P socket for a reconnect, with the bytes already delivered
     * to the browser taken into account.
     * <p>Only the body-resume caller passes a non-zero {@code bodyReceived}. For
     * it an emptied client pool is waited out rather than treated as terminal -
     * see {@link #reconnectRetryDelayMs(int, long, long, long)} - because the
     * alternative is handing the browser a truncated entity.
     *
     * @param dest the destination to open the fresh socket to
     * @param port remote port (0 = default)
     * @param emptyBudget max connect attempts for this request
     * @param requestId logging prefix id
     * @param quiet when true, suppress per-attempt Info logs
     * @param bodyReceived entity bytes already handed to the browser, 0 for a
     *                     first connect or an empty-response retry
     * @return a connected socket, or null if the budget / deadline / dead pool stopped us
     * @since 0.9.72+
     */
    private I2PSocket openEmptyReconnect(Destination dest, int port, int emptyBudget,
                                         long requestId, boolean quiet, long bodyReceived) {
        long deadlineBudgetMs = emptyReconnectDeadlineMs(bodyReceived,
                                                         configuredTunnelCount());
        final long deadlineMs = System.currentTimeMillis() + deadlineBudgetMs;
        for (int attempt = 1; attempt <= emptyBudget; attempt++) {
            long now = System.currentTimeMillis();
            if (isDeadlineExpired(deadlineMs, now)) {
                if (!quiet && _log.shouldInfo()) {
                    _log.info(getPrefix(requestId) + "Empty-reconnect deadline reached -> Giving up"
                              + "\n* Attempt: " + attempt + " of " + emptyBudget
                              + " * Deadline: " + DataHelper.formatDuration(deadlineBudgetMs));
                }
                _lastReconnectDecline = "The reconnect deadline of " +
                                        DataHelper.formatDuration(deadlineBudgetMs) +
                                        " passed";
                return null;
            }
            // Stop here rather than starting an attempt the walk refuses to make.
            // Below streaming's connect-window floor the walk sends no SYN at all
            // and throws, so the loop spent its last seconds on attempts that never
            // reached the network: 19 rows read "Connect deadline expired before
            // first attempt" at attempt 3 or 4 of 81, and the decline the browser
            // was given named a connect failure that never happened.
            long remainingMs = deadlineMs - now;
            if (!canPayForConnectLeg(remainingMs)) {
                if (!quiet && _log.shouldInfo()) {
                    _log.info(getPrefix(requestId) +
                              "Empty-reconnect stopped -> The time left cannot pay for one connect leg"
                              + "\n* Attempt: " + attempt + " of " + emptyBudget
                              + " * Left: " + DataHelper.formatDuration(remainingMs)
                              + " * Leg floor: " +
                              DataHelper.formatDuration(I2PTunnelClientBase.MIN_CONNECT_LEG_MS));
                }
                _lastReconnectDecline = "The reconnect deadline has only " +
                                        DataHelper.formatDuration(remainingMs) + " left";
                return null;
            }
            try {
                I2PSocketOptions opts = getDefaultOptions();
                if (port > 0) {opts.setPort(port);}
                // Give this attempt the same walk budget the first connect gets.
                // The loop's own deadline is not a per-attempt one: passed through
                // as-is, streaming sized each leg from its own 30s default, so the
                // same destination was asked to connect in 15,000ms on the first
                // attempt and 30,000ms on every reconnect - 62 log lines at one
                // timeout and 48 at the other in a single request - and the longer
                // leg left room for half as many retries.
                I2PSocket fresh = createI2PSocket(dest, opts,
                                                  attemptDeadlineMs(deadlineMs,
                                                                    System.currentTimeMillis(),
                                                                    configuredTunnelCount()));
                if (!quiet && _log.shouldInfo()) {
                    // Shared callback serves both empty-response retry and
                    // mid-body Range resume; the runner already logged which
                    // path is active at Info before invoking us.
                    _log.info(getPrefix(requestId) + "I2P reconnect attempt " + attempt + '/' + emptyBudget +
                              " to [" + dest.calculateHash().toShortBase32() + "]");
                }
                return fresh;
            } catch (IOException ioe) {
                if (!quiet && _log.shouldInfo()) {
                    _log.info(getPrefix(requestId) + "I2P reconnect failed (attempt " + attempt +
                              '/' + emptyBudget + "): " + DataHelper.messageOf(ioe));
                }
                // Fail fast once the client outbound pool is provably dead:
                // no further attempt can succeed, so return null to surface a
                // swift empty-response error instead of stalling the browser
                // across the whole backoff budget. A resume that has already
                // delivered body bytes waits for the pool's own rebuild pass
                // instead, while its deadline can cover one (see
                // reconnectRetryDelayMs).
                long delayMs = reconnectRetryDelayMs(poolState(), bodyReceived,
                                                     deadlineMs - System.currentTimeMillis(),
                                                     getConnectRetryDelayMs(attempt));
                if (delayMs < 0) {
                    if (!quiet && _log.shouldWarn()) {
                        _log.warn(getPrefix(requestId) + "Empty-reconnect stopped -> Client tunnel pool has no tunnels"
                                  + "\n* Attempt: " + attempt + " of " + emptyBudget
                                  + " * Body delivered: " + bodyReceived + " bytes");
                    }
                    _lastReconnectDecline = "The client tunnel pool has no tunnels";
                    return null;
                }
                if (!sleepQuietly(delayMs)) {
                    _lastReconnectDecline = "The reconnect wait was interrupted";
                    return null;
                }
            } catch (I2PException ie) {
                long delayMs = reconnectRetryDelayMs(poolState(), bodyReceived,
                                                     deadlineMs - System.currentTimeMillis(),
                                                     getConnectRetryDelayMs(attempt));
                if (delayMs < 0) {
                    _lastReconnectDecline = "The client tunnel pool has no tunnels";
                    return null;
                }
                if (!sleepQuietly(delayMs)) {
                    _lastReconnectDecline = "The reconnect wait was interrupted";
                    return null;
                }
            }
        }
        _lastReconnectDecline = "The connect budget of " + emptyBudget + " attempts ran out";
        return null;
    }

    /**
     * <p>Closes a socket, ignoring any error.
     *
     * @param sock the socket to close, may be null
     */
    private static void closeQuietly(I2PSocket sock) {
        if (sock == null) {return;}
        try {sock.close();} catch (IOException ioe) {/* ignored */}
    }

    /**
     * <p>Sleep for the given delay, restoring the interrupt flag if interrupted.
     *
     * @param delayMs the delay in ms
     * @return false if the current thread was interrupted during the sleep
     * @since 0.9.62
     */
    static boolean sleepQuietly(long delayMs) {
        if (delayMs <= 0) {return true;}
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * <p>The value of a request header line, with the whitespace between the colon
     * and the value removed. RFC 9112 5.3 allows any number of spaces and tabs
     * there, and none at all, so a header is matched on its name and colon and
     * the value starts after the colon - a fixed offset past "name: " reads the
     * value of a compact header from the middle of the word.
     * <p>
     * Pure function - no context access, safe for unit tests.
     *
     * @param line the header line, in the case the client sent it where the
     *             value is forwarded
     * @param name the header name, lower case, without its colon
     * @return the value, trimmed; empty when the client sent none
     * @since 0.9.72+
     */
    static String headerValue(String line, String name) {
        return line.substring(name.length() + 1).trim();
    }

    /**
     * <p>Whether a request line is an NTLM Authorization, which is blocked after a
     * far-end 401. The value is what is matched, not the literal
     * {@code "authorization: ntlm "}: a client that writes its headers compact
     * is still blocked, and a Basic header whose base64 happens to contain
     * "ntlm" is not.
     * <p>
     * Pure predicate - no context access, safe for unit tests.
     *
     * @param lowercaseLine the request line, lower-cased by the caller
     * @return true if the line is an Authorization header whose value starts
     *         with ntlm
     * @since 0.9.72+
     */
    static boolean isNtlmAuthorization(String lowercaseLine) {
        return lowercaseLine.startsWith("authorization:") &&
               headerValue(lowercaseLine, "authorization").startsWith("ntlm");
    }

    /**
     * <p>Parse the empty-response retry count from a client option value.
     * <p>Clamps to {@code >= 0}; malformed or negative input falls back to 0.
     * Pure decision — no context access, safe for unit tests.
     *
     * @param value the raw property value, may be null
     * @return the retry count: 0 (never retry) on null, empty, or unparseable input
     * @since 0.9.62
     */
    static int parseEmptyRetries(String value) {
        if (value == null) {return 0;}
        try {
            int n = Integer.parseInt(value.trim());
            return n >= 0 ? n : 0;
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    /**
     * <p>Scale the reconnect attempt budget by the entity size already verified
     * from this exchange's Content-Length header.
     * <p>Body-resume reconnects run after response headers have arrived, so
     * the size is known and verifiable; the budget gains one attempt per
     * {@link I2PTunnelRunner#RETRY_RAMP_UNIT_BYTES} of entity, capped at 9x
     * the configured budget so a large file cannot pin the runner across an
     * unbounded connect-retry marathon.  The 9x cap saturates at the same
     * entity size as the original 3x cap at 4MB granularity (8MB per base
     * attempt).  Unknown length (empty-response
     * retry with no headers, or a sub-1MB entity) returns the base budget
     * unchanged.  Pure decision — no context access, safe for unit tests.
     *
     * @param baseBudget configured attempt budget for this request
     * @param contentLength entity Content-Length in bytes, or -1 if unknown
     * @return the scaled attempt budget; never below 0
     * @since 0.9.71+
     */
    static int scaledEmptyReconnectBudget(int baseBudget, long contentLength) {
        if (baseBudget <= 0 || contentLength <= 0) {return Math.max(0, baseBudget);}
        long ramp = contentLength / I2PTunnelRunner.RETRY_RAMP_UNIT_BYTES;
        return (int) Math.min((long) baseBudget + ramp, (long) baseBudget * 9);
    }

    /**
     * <p>Exponential backoff delay (in ms) before the given connect retry.
     * The first retry waits {@link #I2P_CONNECT_RETRY_BASE_DELAY} (1s), doubling
     * per attempt up to a hard cap of 8s.  During a tunnel-pool stall the capped
     * backoff gives the pool time to recover instead of hammering it every 2s,
     * and it still fails fast once {@link #poolIsDefinitivelyDown} trips.
     * Pure decision — no context access, safe for unit tests.
     *
     * @param attempt the 1-based connect failure count (how many failures so far)
     * @return the delay in ms: 0 for attempt &lt;= 0, else 1000 &lt;&lt; (attempt-1)
     * bounded to 8000
     * @since 0.9.72+
     */
    static long getConnectRetryDelayMs(int attempt) {
        if (attempt <= 0) {return 0;}
        return Math.min(8 * I2P_CONNECT_RETRY_BASE_DELAY,
                        I2P_CONNECT_RETRY_BASE_DELAY << Math.min(attempt - 1, 3));
    }

    /**
     * <p>Delay before a connect-loop retry, with the first retry taken immediately.
     * <p>The shared ladder starts at 1s, which was calibrated for attempts that
     * each burn most of a 30s connect timeout, where the pause is noise. A
     * handshake that gives up on a stalled outbound tunnel now fails in a few
     * seconds, and the retry that replaces it is measured to open in 596ms to
     * the same peer — so a 1s pause costs more than the attempt it precedes, and
     * the measured four-attempt request ran to 25s. Shift the ladder one step
     * down: first retry now, then 1s, 2s, 4s.
     *
     * @param attempt the 1-based connect failure count (how many failures so far)
     * @return the delay in ms: 0 for the first retry, then the shared ladder
     * @since 0.9.72+
     */
    static long getConnectAttemptDelayMs(int attempt) {
        if (attempt <= 1) {return 0;}
        return getConnectRetryDelayMs(attempt - 1);
    }

    /**
     * <p>How long to wait before the next connect attempt, told apart from whether
     * another attempt fits at all. Pure decision — no clock access, safe for
     * unit tests.
     * <p>Clamping the ladder's delay to the deadline cannot answer both
     * questions: {@link #getConnectAttemptDelayMs(int)} asks for 0 for the first
     * retry, and a spent deadline clamps to 0 as well, so "retry now" and "no
     * budget left" read identically. Measured live on 2026-11-24, that made the
     * first retry impossible — a handshake that gave up at 8.8s logged
     * "Retrying after connection failure" and failed 1ms later without sending a
     * SYN, with 111s of the request's 120s connect budget unspent and three
     * tunnel legs never walked. The retry is the one that rides the fresh
     * outbound tunnel the failed handshake just replaced, so losing it converts
     * a slow network into an error page.
     *
     * @param requestedDelayMs the pause the ladder asks for, 0 to proceed at once
     * @param deadlineMs absolute deadline in ms since the epoch, or
     *                   {@link I2PTunnelClientBase#NO_DEADLINE} for no shared budget
     * @param nowMs current time in ms since the epoch
     * @return the time to wait in ms, 0 to retry immediately, or -1 when the
     *         deadline has passed and no further attempt fits
     * @since 0.9.72+
     */
    static long connectRetrySleepMs(long requestedDelayMs, long deadlineMs, long nowMs) {
        return connectRetrySleepMs(requestedDelayMs, -1, deadlineMs, nowMs);
    }

    /**
     * <p>How long to wait before the next connect attempt, with the cooldown the
     * last failure reported taken into account.
     * <p>The ladder's pause and the destination's cooldown are different facts,
     * and the ladder does not know about the cooldown. Measured on a live router
     * on 2026-11-24, one HTTP connect slept 1s, 2s, 4s, 8s, 16s and 32s — 63s —
     * against a 39s cooldown, and every attempt inside that window was refused in
     * 0 ms: the request spent its whole connect budget asleep or refused and sent
     * one SYN, never attempting again after the window lapsed. Waiting for the
     * window instead of the ladder turns those seven dead attempts into one wait
     * and one real attempt.
     * <p>When the window cannot fit inside what the request has left, with a leg
     * still startable afterwards, the answer is to stop rather than to sleep to
     * the deadline and be refused again on the way out.
     *
     * @param requestedDelayMs the pause the ladder asks for, 0 to proceed at once
     * @param cooldownMs the window the refusal reported, or -1 when the failure
     *                   was not a cooldown refusal and no window is known
     * @param deadlineMs absolute deadline in ms since the epoch, or
     *                   {@link I2PTunnelClientBase#NO_DEADLINE} for no shared budget
     * @param nowMs current time in ms since the epoch
     * @return the time to wait in ms, 0 to retry immediately, or -1 when no
     *         attempt fits once the wait is over
     * @since 0.9.72+
     */
    static long connectRetrySleepMs(long requestedDelayMs, long cooldownMs, long deadlineMs,
                                    long nowMs) {
        long wait = Math.max(0, requestedDelayMs);
        if (cooldownMs > wait) {wait = cooldownMs;}
        if (deadlineMs == NO_DEADLINE) {return wait;}
        long remainingMs = deadlineMs - nowMs;
        if (remainingMs <= 0) {return -1;}
        // Only a refusal tells us the peer is unreachable by construction; for it,
        // an attempt cannot run before the window lapses, so the leg floor has to
        // still fit afterwards or the wait buys nothing.
        if (cooldownMs >= 0 && remainingMs - wait < I2PTunnelClientBase.MIN_CONNECT_LEG_MS) {return -1;}
        return Math.min(wait, remainingMs);
    }

    /**
     * <p>Whether the empty-response reconnect loop should stop instead of trying again.
     * A connect attempt that just failed should not be re-driven when the client
     * outbound pool is provably dead ({@code poolState == -1}): no further attempt
     * can succeed, so retrying only stalls the browser for the full backoff budget
     * (~39s at the default 9 attempts) and adds load to a mesh already failing to
     * build replacement tunnels. Budget exhaustion is handled separately by the
     * loop's exit condition, so this method only answers the "should we bail early
     * on a dead pool" question.
     * <p>A {@code poolState == -2} (unknown: standalone client, or the reflective
     * check failed) deliberately does NOT fail fast — there is no live router pool
     * to observe, so the budget is the only sane bound. Mirroring the initial-connect
     * guard's {@code &lt;= -1} test here would make standalone clients (outproxy, no
     * router) abort every empty-response retry because they always read {@code -2}.
     *
     * @param poolState the {@link #poolState} value from the last failed attempt
     * @return true to stop retrying (fail to the normal empty-response error path)
     * @since 0.9.72+
     */
    static boolean shouldStopEmptyReconnect(int poolState) {
        return poolState == -1;
    }

    /**
     * <p>How long to wait before the next reconnect attempt, or whether to stop
     * trying at all. Pure decision - no context access, safe for unit tests.
     * <p>What the fail-fast gate did not know is how much of the response the
     * browser is already holding. A first connect has nothing to lose, so an
     * empty pool ends the loop. A resume that has delivered part of a
     * Content-Length body does: the measured case abandoned 300,348 of
     * 49,684,099 bytes because the client pool read empty once, fifteen seconds
     * into a sixty second budget, and the pool rebuilds its own tunnels on a
     * scheduled pass, so "no valid tunnels and none in progress" is a state the
     * pool walks through whenever a tunnel expires before its replacement's
     * build pass starts. Waiting for that pass costs seconds; the alternative is
     * a truncated file.
     * <p>The wait is only taken while the loop's own deadline can still cover a
     * rebuild plus an attempt - once it cannot, stopping is the honest answer.
     *
     * @param poolState the {@link #poolState()} read after the failed attempt
     * @param bodyReceived entity bytes already handed to the browser, 0 for a
     *                     first connect or an empty-response retry
     * @param remainingMs milliseconds left before the reconnect loop's deadline
     * @param attemptDelayMs the backoff delay the attempt count already asks for
     * @return the delay to wait before retrying, or -1 to stop retrying
     * @since 0.9.72+
     */
    static long reconnectRetryDelayMs(int poolState, long bodyReceived, long remainingMs,
                                      long attemptDelayMs) {
        if (!shouldStopEmptyReconnect(poolState)) {return attemptDelayMs;}
        if (bodyReceived <= 0) {return -1;}
        if (remainingMs <= POOL_REBUILD_WAIT_MS) {return -1;}
        return Math.max(attemptDelayMs, POOL_REBUILD_WAIT_MS);
    }

    /**
     * <p>Write the HTML form that prompts the user to save an address helper destination.
     *
     * @param outs the stream to write the page to, does nothing if null
     * @param destination the hostname echoed into the hidden form field, the page
     *                    text, and the IDN-decoded lookup
     * @param ahelperKey the base64 destination from the naming service, shown and embedded
     *                   in the save forms
     * @param targetRequest the original request URL, the action of the continue-without-saving form
     * @param referer the referring URL for a hidden field, null if none was sent
     * @throws IOException if writing the page to the output stream fails
     * @since 0.8.7
     */
    private void writeHelperSaveForm(OutputStream outs, String destination, String ahelperKey,
                                     String targetRequest, String referer) throws IOException {
        if (outs == null) {
            return;
        }
        String idn = decodeIDNHost(destination);
        Writer out = new BufferedWriter(new OutputStreamWriter(outs, StandardCharsets.UTF_8));
        String header = getErrorPage("ahelper-new", ERR_AHELPER_NEW);
        out.write(header);
        out.write("<table id=proxyNewHost>\n<tr><td class=right>" + _t("Host") +
                "</td><td>" + DataHelper.escapeHTML(idn) + "</td></tr>\n");
        try {
            String b32 = Base32.encode(SHA256Generator.getInstance().calculateHash(Base64.decode(ahelperKey)).getData());
            out.write("<tr><td class=right>" + _t("Base32") + "</td>" +
                      "<td><a href=\"http://" + b32 + ".b32.i2p/\">" + b32 + ".b32.i2p</a></td></tr>");
        } catch(Exception e) { /* ignored */ }

        out.write("<tr><td class=right>" + _t("Destination") + "</td><td><span id=b64 style=user-select:all>" + DataHelper.escapeHTML(ahelperKey) +
                  "</span></td></tr>\n</table>\n" + "<hr>\n" +

                   "<form method=GET action=\"" + DataHelper.escapeHTML(targetRequest) + "\">\n<hr>\n<div class=option>" +
                  "<h4>" + _t("Continue to {0} without saving", DataHelper.escapeHTML(idn)) + "</h4>\n<p>" +
                  _t("You can browse to the site without saving it to the addressbook. The address will be remembered until you restart your I2P router.") +
                  "</p>\n<div class=formaction><button type=submit class=go>" + _t("Continue without saving") + "</button></div>" + "\n</div>\n</form>\n" +

                  "<form method=GET action=\"http://" + LOCAL_SERVER + "/add\">\n" +
                  "<input type=hidden name=\"host\" value=\"" + DataHelper.escapeHTML(destination) + "\">\n" +
                  "<input type=hidden name=\"dest\" value=\"" + DataHelper.escapeHTML(ahelperKey) + "\">\n" +
                  "<input type=hidden name=\"nonce\" value=\"" + _pageNonce + "\">\n" +

                  "<hr>\n<div class=option>\n<h4>" + _t("Save {0} to router address book and continue to website", DataHelper.escapeHTML(destination)) + "</h4>\n<p>" +
                  _t("This address will be saved to your Router addressbook where your subscription-based addresses are stored."));

        if (_context.namingService().getName().equals("BlockfileNamingService")) {
            out.write(" " + _t("If you want to keep track of sites you have added manually, add to your Master or Private addressbook instead."));
        }
        String label = _t("Save & continue").replace("&", "&amp;");
        out.write("</p>\n<div class=formaction><button type=submit class=accept name=\"router\" value=\"router\">" +
                  label + "</button></div>\n</div>\n");

        if (_context.namingService().getName().equals("BlockfileNamingService")) {
            // only blockfile supports multiple books

            out.write("<hr>\n<div class=option>\n<h4>" + _t("Save {0} to master addressbook and continue to website", DataHelper.escapeHTML(idn)) + "</h4>\n<p>" +
                      _t("This address will be saved to your Master addressbook. Select this option for addresses you wish to keep separate from the main " +
                      "router address book, but don't mind publishing.") +
                      "</p>\n<div class=formaction><button type=submit class=accept name=\"master\" value=\"master\">" +
                      label + "</button></div>\n</div>\n");

            out.write("<hr>\n<div class=option><h4>" + _t("Save {0} to private addressbook and continue to website", DataHelper.escapeHTML(idn)) + "</h4>\n<p>" +
                      _t("This address will be saved to your Private addressbook, ensuring it is never published.") +
                      "</p>\n<div class=formaction><button type=submit class=accept name=\"private\" value=\"private\">" +
                      label + "</button></div>\n</div>\n");

        }
        // Firefox (and others?) don't send referer to meta refresh target, which is
        // what the jump servers use, so this isn't that useful.
        if (referer != null) {
            out.write("<input type=hidden name=\"referer\" value=\"" + DataHelper.escapeHTML(referer) + "\">\n");
        }
        out.write("<input type=hidden name=\"url\" value=\"" + DataHelper.escapeHTML(targetRequest) + "\">\n</form>\n</div>\n");
        writeFooter(out);
    }

    /**
     * <p>Write the HTML form that prompts the user to supply decryption/authentication data.
     *
     * @param outs the stream to write the page to, does nothing if null
     * @param destination the base32 address whose lookup needs more data
     * @param code the lookup result code naming what is required
     * @param targetRequest the original request URL, the action of the supplied form
     * @throws IOException if writing the page to the output stream fails
     * @since 0.9.43
     */
    private void writeB32SaveForm(OutputStream outs, String destination, int code,
                                     String targetRequest) throws IOException {
        if (outs == null) {
            return;
        }
        Writer out = new BufferedWriter(new OutputStreamWriter(outs, StandardCharsets.UTF_8));
        String header = getErrorPage("b32-auth", ERR_DESTINATION_UNKNOWN);
        out.write(header);
        out.write("<p>" + _t("Base32") + ": <a href=\"" + DataHelper.escapeHTML(destination) + "\">" + DataHelper.escapeHTML(destination) + "</a></p>\n" + "<hr>\n");
        String msg;
        if (code == LookupResult.RESULT_SECRET_REQUIRED) {
            msg = _t("Base32 address requires lookup password");
        } else if (code == LookupResult.RESULT_KEY_REQUIRED) {
            msg = _t("Base32 address requires encryption key");
        } else if (code == LookupResult.RESULT_SECRET_AND_KEY_REQUIRED) {
            msg = _t("Base32 address requires encryption key and lookup password");
        } else if (code == LookupResult.RESULT_DECRYPTION_FAILURE) {
            msg = _t("Base32 address decryption failure, check encryption key");
        } else {
            msg = "lookup failure code " + code;
        }
        out.write("<p><b>" + DataHelper.escapeHTML(msg) + "</b></p>");
        out.write("<form method=GET action=\"http://" + LOCAL_SERVER + "/b32\">\n" +
                  "<input type=hidden name=\"host\" value=\"" + DataHelper.escapeHTML(destination) + "\">\n" +
                  "<input type=hidden name=\"url\" value=\"" + DataHelper.escapeHTML(targetRequest) + "\">\n" +
                  "<input type=hidden name=\"code\" value=\"" + code + "\">\n" +
                  "<input type=hidden name=\"nonce\" value=\"" + _pageNonce + "\">\n");

        if (code == LookupResult.RESULT_KEY_REQUIRED || code == LookupResult.RESULT_SECRET_AND_KEY_REQUIRED) {
            String label = _t("Generate");
            out.write("<h4>" + _t("Encryption key") + "</h4>\n" +
                      "<p>" + _t("You must either enter a PSK encryption key provided by the server operator, " +
                      "or generate a DH encryption key and send that to the server operator.") +
                      ' ' + _t("Ask the server operator for help.") + "</p>\n" +
                      "<p><b>PSK:</b> " + _t("Enter PSK encryption key") + ":</p>\n" +
                      "<input type=text size=55 name=\"privkey\" value=\"\">\n" +
                      "<p><b>DH:</b> " + _t("Generate new DH encryption key") + ":</p>\n" +
                      "<div class=formaction_xx>" + "<button type=submit class=accept name=action value=\"newdh\">" +
                      label + "</button>\n</div>\n");
        }
        if (code == LookupResult.RESULT_SECRET_REQUIRED || code == LookupResult.RESULT_SECRET_AND_KEY_REQUIRED) {
            out.write("<h4>" + _t("Lookup password") + "</h4>\n" +
                      "<p>" + _t("You must enter the password provided by the server operator.") + "</p>\n" +
                      "<input type=text size=55 name=\"secret\" value=\"\">\n");
        }

        String label = _t("Save & continue").replace("&", "&amp;");
        out.write("<div class=formaction>\n" + "<button type=submit class=accept name=action value=Save>" +
                  label + "</button>\n" + "</div>\n</form>\n</div>\n");
        writeFooter(out);
    }

    /**
     * <p>Read the first line unbuffered, then subsequent lines.
     * We can't use a BufferedReader for POST because we can't have readahead,
     * since we are passing the stream on to I2PTunnelRunner for the POST data.
     * <p>
     * Warning - DataHelper limits line length.
     */
    private static class InputReader {
        /** <p>Stream the status line is read from. */
        InputStream _s;

        /**
         * <p>Reads the proxy response until the socket closes.
         *
         * @param s the input stream to wrap
         */
        public InputReader(InputStream s) {
            _s = s;
        }

        /**
         * <p>Reads one CRLF-terminated line.
         *
         * @return the line without the terminator
         * @throws IOException if the stream fails or ends early
         */
        String readLine() throws IOException {
            return DataHelper.readLine(_s);
        }

        /**
         * <p>Probe whether the peer closed during a long wait. A timed read
         * returns -1 on FIN (peer closed), times out when still open, or
         * yields a pipelined byte which is pushed back so it is not lost.
         *
         * @param sock the peer-facing socket (used only for SO_TIMEOUT)
         * @return true if the peer has closed (or the stream is unusable)
         * @since 0.9.72+
         */
        boolean peerClosed(Socket sock) {
            if (sock == null) {return false;}
            int oldTimeout;
            try {oldTimeout = sock.getSoTimeout();}
            catch (IOException ioe) {return true;}
            try {
                sock.setSoTimeout(1);
                try {
                    int b = _s.read();
                    if (b < 0) {return true;}
                    if (_s instanceof PushbackInputStream) {
                        ((PushbackInputStream) _s).unread(b);
                    }
                    return false;
                } catch (SocketTimeoutException ste) {
                    return false;
                } catch (IOException ioe) {
                    return true;
                }
            } catch (IOException ioe) {
                return true;
            } finally {
                try {sock.setSoTimeout(oldTimeout);}
                catch (IOException ioe) { /* restored best-effort */ }
            }
        }

        /**
         * <p>Read the rest of the headers, which keeps firefox
         * from complaining about connection reset after
         * an error on the first line.
         * @since 0.9.14
         */
        public void drain() {
            try {
                String line;
                do {
                    line = DataHelper.readLine(_s);
                    // \r not stripped so length == 1 is empty
                } while (line != null && line.length() > 1);
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>The hostname of the given host.
     * @param host the requested hostname, null yields null
     * @return b32hash.b32.i2p, or "i2p" on lookup failure.
     *         Prior to 0.7.12, returned b64 key
     */
    private String getHostName(String host) {
        if (host == null) {return null;}
        if (NamingService.isB32Host(host)) {return host;}
        // Bounded like every other naming lookup in this class: an uncached
        // .i2p name can pin the NetDB search for minutes, and this one runs
        // on the request thread during header parsing.
        Destination dest = lookupWithTimeout(host, NAMING_SERVICE_TIMEOUT_MS);
        if (dest == null) {return "i2p";}
        return dest.toBase32();
    }

    /**
     * <p>Whether to refuse a request as a sub-resource that a page on the other network
     * asked the browser to load.
     *
     * <p>A page on one network can embed a favicon, icon, image, script, stylesheet or
     * font hosted on the other. The browser fetches those by itself, so the fetch
     * reports to the other network that the page was visited, and lets that network
     * correlate the same user across I2P and the clearnet. A navigation the user asked
     * for - a link click or a typed address - is never refused, so ordinary browsing
     * is unaffected.
     *
     * <p>The origin network is read from the Referer. Without one that names a host,
     * the request is allowed: a site's own favicon, a same-network load and a direct
     * address all arrive that way, and none of them crosses a boundary. The decision
     * is deliberately conservative - it refuses only what it can prove crosses.
     *
     * <p>With no Fetch Metadata at all - Safari before 16, and any client or extension
     * that strips the headers - there is nothing to tell a link click from an image
     * load, and the block is a correlation guard, not access control: a false refusal
     * costs the user a site, a missed block costs nothing. There the request is
     * refused only when its Accept header says it is a sub-resource, the same test the
     * Accept spoofing below already runs.
     *
     * @param referer the raw Referer header value, or null if the browser sent none
     * @param secFetchDest the lowercased Sec-Fetch-Dest value, or null if not sent
     * @param secFetchMode the lowercased Sec-Fetch-Mode value, or null if not sent
     * @param accept the raw Accept header value, read only when neither Fetch Metadata
     *               header was sent, null if the browser sent none
     * @param targetIsClearnet true when the request is routed to an outproxy, false
     *                         when it goes to an I2P destination
     * @return true to refuse the request
     * @since 0.9.72+
     */
    static boolean isCrossNetworkResourceRequest(String referer, String secFetchDest,
                                                 String secFetchMode, String accept,
                                                 boolean targetIsClearnet) {
        // A navigation is user intent, so it is never refused. Prefer the browser's
        // own word for it when it sends one, and fall back to the destination field
        // for the browsers that send only that.
        if (secFetchMode != null) {
            if (secFetchMode.equals("navigate") || secFetchMode.equals("nested-navigate")) {
                return false;
            }
        } else if (secFetchDest != null && secFetchDest.equals("document")) {
            return false;
        } else if (isNavigationAccept(accept)) {
            // Neither header was sent. Refuse only what the Accept header proves is a
            // sub-resource; a navigation, and anything we cannot tell, goes through.
            return false;
        }
        // Only the Referer says which page the request came from.
        if (referer == null) {
            return false;
        }
        String refererHost;
        try {
            refererHost = new URI(referer.trim()).getHost();
        } catch (URISyntaxException use) {
            return false;
        }
        // A relative Referer is the same page, which cannot cross a network.
        if (refererHost == null) {
            return false;
        }
        boolean refererIsI2P = refererHost.toLowerCase(Locale.US).endsWith(".i2p");
        boolean targetIsI2P = !targetIsClearnet;
        return refererIsI2P != targetIsI2P;
    }

    /**
     * <p>Whether a request that sent no Fetch Metadata is a navigation the user asked
     * for, judged from its Accept header - the same signal the Accept spoofing uses
     * to tell a page from an image or a stylesheet. A header that names HTML is a
     * navigation; one that names only images, styles, fonts or <code>*&#47;*</code> is
     * something the page loaded by itself. No header at all counts as a navigation:
     * with nothing to go on, refusing the request is the more expensive mistake.
     *
     * @param accept the raw Accept header value, null if the browser sent none
     * @return true unless the header proves this is a sub-resource load
     * @since 0.9.72+
     */
    static boolean isNavigationAccept(String accept) {
        if (accept == null || accept.isEmpty())
            return true;
        String lower = accept.toLowerCase(Locale.US);
        return lower.contains("text/html") || lower.contains("application/xhtml+xml");
    }

    /**
     * <p>Which network a Referer belongs to - <code>i2p</code>, <code>clearnet</code>,
     * <code>relative</code>, <code>none</code> or <code>unparseable</code> - for the
     * log only. Deliberately never returns the Referer itself: its path and query would
     * keep the user's browsing in the router log, the correlation this block exists to
     * avoid.
     *
     * @param referer the raw Referer header value, or null if the browser sent none
     * @return the network name, never null
     * @since 0.9.72+
     */
    private static String refererNetworkForLog(String referer) {
        if (referer == null) {
            return "none";
        }
        String host;
        try {
            host = new URI(referer.trim()).getHost();
        } catch (URISyntaxException use) {
            return "unparseable";
        }
        if (host == null) {
            return "relative";
        }
        return host.toLowerCase(Locale.US).endsWith(".i2p") ? "i2p" : "clearnet";
    }

    /**
     * <p>A Fetch Metadata header value for the log, in words when the browser sent
     * nothing, so a reader can tell a missing header from an empty one.
     *
     * @param value the header value, or null if it was not sent
     * @return the value, or <code>not sent</code>
     * @since 0.9.72+
     */
    private static String metadataForLog(String value) {
        return value == null || value.isEmpty() ? "not sent" : value;
    }

    /** <p>Default jump server URLs. */
    public static final String DEFAULT_JUMP_SERVERS =
            "http://notbob.i2p/cgi-bin/jump.cgi?q=," +
            "http://reg.i2p/jump/," +
            "http://stats.i2p/cgi-bin/jump.cgi?a=";

    /**
     * <p>Checks whether the tunnel type serves this protocol.
     *
     * @param protocol the request protocol
     * @return true if the address type is supported
     */
    private static boolean isSupportedAddress(String protocol) {
        if (protocol == null) {return false;}
        String lc = protocol.toLowerCase(Locale.US);
        return lc.equals("http") || lc.equals("https");
    }

    /**
     * <p>Fix up a URI whose path or query holds characters that RFC 3986 reserves
     * but that browsers send unescaped: '[', ']', '|', '{' and '}'.
     * <p>
     * The scheme, host and port are left untouched, so a fixup cannot move the
     * request to a different host.
     *
     * @param request the raw URI string from the request line
     * @return the URI, percent-escaped if a fixup was required
     * @throws URISyntaxException if the URI is invalid even after fixup
     */
    static URI fixupURI(String request) throws URISyntaxException {
        try {
            return new URI(request);
        } catch (URISyntaxException use) {
            boolean error = true;
            // find 3rd /
            int idx = 0;
            for (int i = 0; i < 2; i++) {
                idx = request.indexOf('/', idx);
                if (idx < 0) {
                    break;
                }
                idx++;
            }
            if (idx > 0) {
                String schemeHostPort = request.substring(0, idx);
                String rest = request.substring(idx);
                rest = rest.replace("[", "%5B");
                rest = rest.replace("]", "%5D");
                rest = rest.replace("|", "%7C");
                rest = rest.replace("{", "%7B");
                rest = rest.replace("}", "%7D");
                String testRequest = schemeHostPort + rest;
                if (!testRequest.equals(request)) {
                    try {
                        return new URI(testRequest);
                    } catch (URISyntaxException use2) {
                        // didn't work, give up
                    }
                }
            }
            throw use;
        }
    }

    /** <p>Error response when address helpers are disabled. */
    private final static String ERR_HELPER_DISABLED =
            "HTTP/1.1 403 Disabled\r\n" +
            "Content-Type: text/plain\r\n" +
            "Connection: close\r\n"+
            "\r\n" +
            "Address helpers disabled";

    /**
     * <p>Change various parts of the URI.
     * String parameters are all non-encoded.
     * <p>
     * Scheme always preserved.
     * Userinfo always cleared.
     * Host changed if non-null.
     * Port changed if non-zero.
     * Path changed if non-null.
     * Query always preserved.
     * Fragment always cleared.
     *
     * @param uri the URI to rebuild
     * @param host the new host, null keeps the original
     * @param port the new port, 0 keeps the original
     * @param path the new path, null keeps the original
     * @return the rebuilt URI
     * @throws URISyntaxException if the replaced parts do not form a valid URI
     */
    private static URI changeURI(URI uri, String host, int port, String path) throws URISyntaxException {
        return new URI(uri.getScheme(),
                null,
                host != null ? host : uri.getHost(),
                port != 0 ? port : uri.getPort(),
                path != null ? path : uri.getPath(),
                uri.getRawQuery(),
                null);
    }

    /**
     * <p>Replace query in the URI.
     * Userinfo cleared if uri contained a query.
     * Fragment cleared if uri contained a query.
     *
     * @param uri the URI whose query is replaced
     * @param query an ENCODED query, removed if null
     * @return the URI carrying the new query, the original if it had none and none is given
     * @throws URISyntaxException if the URI assembled from the parts is not valid
     */
    private static URI replaceQuery(URI uri, String query) throws URISyntaxException {
        URI rv = uri;
        if (rv.getRawQuery() != null) {
            rv = new URI(rv.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    uri.getPath(),
                    null,
                    null);
        }
        if (query != null) {
            String newURI = rv.toASCIIString() + '?' + query;
            rv = new URI(newURI);
        }
        return rv;
    }

    /**
     * <p>Remove the address helper from an encoded query.
     *
     * @param query an ENCODED query, removed if null
     * @return rv[0] is ENCODED query with helper removed, non-null but possibly empty;
     *         rv[1] is DECODED helper value, non-null but possibly empty;
     *         rv null if no helper present
     */
    private static String[] removeHelper(String query) {
        int keystart = 0;
        int valstart = -1;
        String key = null;
        for(int i = 0; i <= query.length(); i++) {
            char c = i < query.length() ? query.charAt(i) : '&';
            if (c == ';' || c == '&') {
                // end of key or value
                if (valstart < 0) {
                    key = query.substring(keystart, i);
                }
                String decodedKey;
                try {
                    decodedKey = LocalHTTPServer.decode(key);
                } catch (IllegalArgumentException iae) {
                    // The query belongs to the destination, so an escape this
                    // server cannot read is simply not the helper parameter - the
                    // query goes on unchanged rather than failing the request
                    decodedKey = null;
                }
                if (HELPER_PARAM.equals(decodedKey)) {
                    String newQuery = keystart > 0 ? query.substring(0, keystart - 1) : "";
                    if (i < query.length() - 1) {
                        if (keystart > 0) {
                            newQuery = newQuery.concat(query.substring(i));
                        } else {
                            newQuery = newQuery.concat(query.substring(i + 1));
                        }
                    }
                    String value = valstart >= 0 ? query.substring(valstart, i) : "";
                    String helperValue;
                    try {
                        helperValue = LocalHTTPServer.decode(value);
                    } catch (IllegalArgumentException iae) {
                        // Not a helper this server can act on either, so leave the
                        // parameter where it is and let the destination have it
                        return null;
                    }
                    return new String[] {newQuery, helperValue};
                }
                keystart = i + 1;
                valstart = -1;
            } else if (c == '=' && valstart < 0) {
                // end of key
                key = query.substring(keystart, i);
                valstart = i + 1;
            }
        }
        return null;
    }


    /**
     * <p>Look up a hostname with a timeout to prevent blocking the request handler.
     * Naming service lookups can block on NetDB searches or network fetches
     * for minutes if the destination isn't cached locally.
     *
     * @param hostname the name passed to the naming service; may be an IDN or b32 address
     * @param timeoutMs maximum time to wait
     * @return resolved Destination or null if lookup failed or timed out
     * @since 0.9.70+
     */
    private Destination lookupWithTimeout(String hostname, long timeoutMs) {
        final Destination[] result = new Destination[1];
        final boolean[] done = new boolean[1];
        I2PThread lookupThread = new I2PThread("NameLookup") {
            @Override
            public void run() {
                try {
                    result[0] = _context.namingService().lookup(hostname);
                } catch (Exception e) {
                    if (_log.shouldDebug()) {
                        _log.debug("[HTTPClient] Naming lookup exception for " + hostname + ": " + DataHelper.messageOf(e));
                    }
                } finally {
                    synchronized (done) {
                        done[0] = true;
                        done.notifyAll();
                    }
                }
            }
        };
        lookupThread.setDaemon(true);
        lookupThread.start();
        synchronized (done) {
            while (!done[0]) {
                try {
                    done.wait(timeoutMs);
                } catch (InterruptedException ie) {
                    lookupThread.interrupt();
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (!done[0]) {
                    if (_log.shouldWarn()) {
                        _log.warn(namingTimeoutRow(hostname, timeoutMs));
                    }
                    lookupThread.interrupt();
                    // Brief join to let the interrupted lookup terminate cleanly
                    // and release any naming-service resources it holds.
                    try { lookupThread.join(2000); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }
            }
        }
        return result[0];
    }

    /**
     * <p>The row for a naming-service lookup that ran out of time - the name we asked for
     * and how long we waited, and what the request is left with: no destination.
     * <p>The name is the long value here. A full base32 address with its {@code .i2p}
     * suffix is 56 characters and cannot be cut without losing the part that says what
     * kind of name it was, so the finding keeps the first line and the name gets the second
     * one, rather than the row being shortened until the name is unreadable. The wait goes
     * through the house duration formatter - a five second timeout printed as
     * {@code 5000ms} is a number the reader has to divide.
     *
     * @param hostname the name handed to the naming service, an IDN or a base32 address
     * @param timeoutMs how long the lookup was allowed, in ms
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String namingTimeoutRow(String hostname, long timeoutMs) {
        return Log.packRow("[HTTPClient] Naming lookup timed out after " +
                           DataHelper.formatDuration(timeoutMs) + " -> No destination",
                           "Host: " + hostname);
    }

}
