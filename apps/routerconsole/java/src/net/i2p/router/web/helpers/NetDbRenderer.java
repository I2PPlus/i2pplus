package net.i2p.router.web.helpers;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import static net.i2p.router.sybil.Util.biLog2;

import java.io.IOException;
import java.io.Writer;
import java.math.BigInteger;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.PublicKey;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.router.JobImpl;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.crypto.FamilyKeyCrypto;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.util.HashDistance;
import net.i2p.router.web.Messages;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Addresses;
import net.i2p.util.ConvertToHash;
import net.i2p.util.ObjectCounterUnsafe;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;
import net.i2p.util.VersionComparator;

/**
 * <p>Renders the network database (netdb) information for the router console.
 * Handles router and leaseset listings, search, and statistics.
 * Optimized for performance with parallel rendering and optional reverse DNS lookups.
 */
class NetDbRenderer {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Cache of router infos for the display. */
    private final NetDbRouterCache _routerCache;
    /** <p>Logger for the netdb page. */
    private final Log _log;
    /** <p>Formatter for numbers with two decimals. */
    private static final DecimalFormat TWO_DECIMALS = new DecimalFormat("#0.00");
    /**
     * <p>Formats a number with two decimals.
     *
     * @param val the number to format
     * @return the formatted text
     */
    private static String fmt(double val) { synchronized (TWO_DECIMALS) { return TWO_DECIMALS.format(val); } }

    /**
     * <p>Create a renderer bound to the given context.
     *
     * @param ctx the router context
     */
    public NetDbRenderer (RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(NetDbRenderer.class);
        _organizer = ctx.profileOrganizer();
        _routerCache = new NetDbRouterCache(ctx);
    }
    /** <p>Splits a comma or space separated list. */
    private static final Pattern COMMA_SPACE_SPLIT = Pattern.compile("[, ]+");
    /**
     * <p>How long to wait for a router lookup before giving up.
     */
    public static final int LOOKUP_WAIT = 3 * 1000;
    /**
     * <p>How long to wait for a remote lease set lookup.
     * @since 0.9.70+
     */
    public static final int LS_LOOKUP_WAIT = 10 * 1000;
    /**
     * <p>Whether the router is a floodfill.
     * @return true if this router is a floodfill
     */
    public boolean isFloodfill() {return _context.netDb().floodfillEnabled();}
    /**
     * <p>Number of local lease sets, set during lease set rendering.
     */
    public int localLSCount;
/**
 * <p>LeaseSet keys already rendered for this request, so a LeaseSet stored in
 * more than one facade is shown only once. A fresh NetDbRenderer is created
 * per request, so no reset is needed.
 */
    private final Set<Hash> _renderedLeaseSetKeys = new HashSet<>();
    /** <p>Source of the peer profiles. */
    private final ProfileOrganizer _organizer;
    /** <p>Router lookups run per batch. */
    private final int BATCH_SIZE = SystemVersion.isSlow() ? 8 : Math.max(SystemVersion.getCores() - 2, 16);
    /** <p>Bound on a single parallel render task so a stalled render thread cannot hang the netdb page. */
    private static final long RENDER_TASK_TIMEOUT = 30 * 1000L;
    /** <p>Sequence for the render pool thread names. */
    private static final AtomicInteger _renderSeq = new AtomicInteger();
    /**
     * <p>The threads a parallel netdb render runs on. Its own pool, not
     * ForkJoinPool.commonPool(): the common pool is shared with every other
     * parallel task in the JVM, its threads render as
     * ForkJoinPool.commonPool-worker-N in the log, and a page render that
     * fills it stalls unrelated work. Bounded at four so a 32-core box does
     * not pay 32 thread stacks to render one page, with CallerRunsPolicy so a
     * saturated pool runs the task on the requesting thread instead of queueing it.
     */
    private static final ThreadPoolExecutor RENDER_POOL = new ThreadPoolExecutor(
        0, 4, 60L, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(),
        r -> {
            Thread t = new Thread(r, "NetDbRdr" + ThreadNames.seq(_renderSeq.incrementAndGet()));
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.CallerRunsPolicy());
    /** <p>Filtered router lists of the /netdb search pages, shared by every request. @since 0.9.72+ */
    private static final FilterMemo _filterMemo = new FilterMemo();
    /** <p>Memo for the "{0} ago" renders of {@link #renderRouterInfo}, one per renderer. */
    private final AgoMemo _agoMemo = new AgoMemo();
    /** <p>Expensive translator behind {@link #agoMemo(String)}, bound once so the memo never sees a fresh lambda. */
    private final Function<String, String> _agoFormat = duration -> _t("{0} ago", duration);
    /** <p>Memoized result of {@link #memoryUsedMB}, -1 until first use. */
    private volatile long _memoryUsedMB = -1;
    /** <p>Whether {@link #_memoryUsedMB} holds a value for this render pass. */
    private volatile boolean _memoryUsedValid;
    /** <p>Memoized capability tooltip for this render pass, null until first use. */
    private volatile String _capTooltip;
    /** <p>The current time for the age calculations. */
    private long now;

/**
 * <p>Memoized "{0} ago" translations.
 * <p>{@link Translate#getString} rebuilds a {@code MessageFormat} and
 * re-parses the pattern on every call, and a full /netdb page asks for this
 * text once or twice per router row. Keying on the already-formatted duration
 * string is therefore exact and callers may pass dynamic ages freely.
 * <p>Entries are dropped wholesale when the UI language changes; a race
 * between two render threads can only cost a redundant translation, never a
 * wrong result.
 *
 * @since 0.9.72+
 */
    static class AgoMemo {
        /** <p>Upper bound on retained durations; formatDuration2() yields far fewer distinct strings. */
        private static final int MAX_ENTRIES = 1024;
        /** <p>UI language the entries were produced under; a change invalidates them all. */
        private String _lang;
        /** <p>Duration string to formatted text, for {@link #_lang} only. */
        private final Map<String, String> _byDuration = new ConcurrentHashMap<>();

        /**
         * <p>A memo table holding nothing; _lang stays null until the first {@link #ago} call,
         * which compares it against the current UI language and clears the table.
         */
        AgoMemo() {}

        /**
         * <p>Render an age as a localized "duration ago" string.
         *
         * @param duration the age, already run through {@link DataHelper#formatDuration2}
         * @param lang the current UI language
         * @param format the translator to memoize
         * @return the localized "&lt;duration&gt; ago", or null if either argument was null
         */
        String ago(String duration, String lang, Function<String, String> format) {
            if (duration == null || format == null) {return null;}
            if (!lang.equals(_lang)) {
                _byDuration.clear();
                _lang = lang;
            }
            String memoized = _byDuration.get(duration);
            if (memoized != null) {return memoized;}
            String formatted = format.apply(duration);
            if (_byDuration.size() < MAX_ENTRIES) {_byDuration.put(duration, formatted);}
            return formatted;
        }
    }

/**
 * <p>Memo of the router lists the /netdb search pages filter out of the cached
 * snapshot, keyed by the filter settings and stamped with the snapshot they were
 * built from.
 * <p>A filtered list is only usable while it was filtered out of the very list
 * the caller holds: {@link NetDbRouterCache} replaces its snapshot wholesale when
 * it re-reads the database, so a different instance means every filtered list
 * built from the previous one is out of date and goes. The age limit is the
 * backstop for the routers inside one snapshot, which the netdb updates in place,
 * and it matches that snapshot's own age limit.
 * <p>Each entry is a copy of the matching routers, handed out unmodifiable, so a
 * caller taking a page slice out of it cannot write through to the cache. The
 * table is a bounded LRU, one entry per set of filter settings.
 * <p>All of the state is read and written under the table's monitor, which a
 * least-recently-used map needs for its re-ordering anyway; a console request
 * thread is the only caller.
 *
 * @since 0.9.72+
 */
    static final class FilterMemo {
        /** <p>How long a filtered list is reused - the /netdb auto-refresh period. */
        static final long MEMO_PERIOD = 10 * 1000L;
        /** <p>Sets of filter settings retained at once; each entry is one page's worth of routers. */
        static final int MEMO_MAX = 8;
        /** <p>Filtered routers by filter settings, guarded by itself. */
        private final Map<String, List<RouterInfo>> _byFilter = new LHMCache<>(MEMO_MAX);
        /** <p>The sorted list every entry here was filtered out of, null once the entries are stale. */
        private List<RouterInfo> _source;
        /** <p>When the entries here stop being usable. */
        private long _until;

        /**
         * <p>A memo with nothing kept yet: no snapshot is recorded, so the first
         * lookup against any list reports a miss and the caller filters it.
         */
        FilterMemo() {
        }

        /**
         * <p>Look up the routers one set of settings kept from the current snapshot.
         *
         * @param sorted the snapshot the caller would filter
         * @param key the settings' key from {@link #filterKey}
         * @param now the current time, in ms
         * @return the memoized routers, or null to filter them again
         */
        List<RouterInfo> lookup(List<RouterInfo> sorted, String key, long now) {
            synchronized (_byFilter) {
                if (_source != sorted || now >= _until) {
                    if (!_byFilter.isEmpty()) {
                        _byFilter.clear();
                        _source = null;
                    }
                    return null;
                }
                return _byFilter.get(key);
            }
        }

        /**
         * <p>Keep the routers a set of settings matched, for as long as the snapshot
         * they came out of stays current.
         *
         * @param sorted the snapshot the routers were filtered out of
         * @param key the settings' key from {@link #filterKey}
         * @param filtered the routers that matched, in the snapshot's order
         * @param now the current time, in ms
         * @return the routers to render, an unmodifiable copy the caller may not change
         */
        List<RouterInfo> store(List<RouterInfo> sorted, String key, List<RouterInfo> filtered, long now) {
            List<RouterInfo> saved = Collections.unmodifiableList(new ArrayList<>(filtered));
            synchronized (_byFilter) {
                if (_source != sorted || now >= _until) {
                    _byFilter.clear();
                    _source = sorted;
                    _until = now + MEMO_PERIOD;
                }
                _byFilter.put(key, saved);
            }
            return saved;
        }
    }

    /**
     * <p>Whether the router matches all capability characters in the filter.
     *
     * @param ri the router to check
     * @param capabilities capability characters that must all be present (e.g. "fK")
     * @return whether the router's capability string contains every character
     */
    private static boolean matchesCapabilities(RouterInfo ri, String capabilities) {
        String caps = ri.getCapabilities();
        for (int i = 0; i < capabilities.length(); i++) {
            if (caps.indexOf(capabilities.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * <p>Renders router information matching search criteria to the given writer.
     * Supports filtering by version, country, family, capabilities, IP, port, etc.
     * Streams results to reduce memory pressure on low-memory systems.
     * Performs reverse DNS lookups in parallel if enabled.
     *
     * @param out Writer to output HTML
     * @param pageSize number of results per page
     * @param page zero-based page index
     * @param routerPrefix optional base64 hash prefix to filter routers (null for all)
     * @param version optional version string to filter routers
     * @param country optional country code(s) (comma/space separated) to filter routers
     * @param family optional router family name to filter routers
     * @param capabilities optional capability characters (e.g. "fK") to match all
     * @param ipAddress optional IPv4 address or prefix to filter routers
     * @param sybil optional; if non-null, collects hashes for Sybil analysis
     * @param port optional port or start of range (used with highPort)
     * @param highPort optional end of port range
     * @param signatureType optional signature type to filter routers
     * @param encryptionType optional encryption type to filter routers
     * @param mtu optional MTU value to filter routers
     * @param ipv6Address optional IPv6 address or prefix to filter routers
     * @param ssuCapabilities optional SSU capability characters to match
     * @param transport optional transport style (e.g., "NTCP", "SSU")
     * @param cost optional cost value to filter router addresses
     * @param introducerCount ignored, retained for signature compatibility
     * @throws IOException if writing fails
     */
    public void renderRouterInfoHTML(Writer out, int pageSize, int page, String routerPrefix, String version,
                                     String country, String family, String capabilities, String ipAddress, String sybil,
                                     int port, int highPort, SigType signatureType, EncType encryptionType, String mtu,
                                     String ipv6Address, String ssuCapabilities, String transport, int cost, int introducerCount) throws IOException {
        StringBuilder buf = new StringBuilder(4 * 1024);
        NetworkDatabaseFacade networkDatabase = _context.netDb();
        List<Hash> sybilHashes = sybil != null ? new ArrayList<>(128) : null;

        // Handle special cases (local or single router lookup)
        if (".".equals(routerPrefix)) {
            renderRouterInfo(buf, _context.router().getRouterInfo(), true);
            out.append(buf);
            return;
        } else if (routerPrefix != null && routerPrefix.length() >= 44) {
            // A whole hash: look it up directly, and remotely if we do not hold it.
            // Anything that does not decode to exactly 32 bytes falls through to the
            // filter, which reports it as no match instead of building a hash with no
            // bytes in it.
            byte[] data = Base64.decode(routerPrefix);
            if (data != null && data.length == Hash.HASH_LENGTH) {
                Hash hash = new Hash(data);
                RouterInfo routerInfo = lookupRouterInfoWithWait(networkDatabase, hash, LOOKUP_WAIT);
                if (routerInfo != null) {renderRouterInfo(buf, routerInfo, false);}
                else {buf.append("<div class=netdbnotfound>").append(_t("Router not found")).append("</div>");}
                out.append(buf);
                return;
            }
        }

        // Prepare URL for pagination
        StringBuilder urlParameters = new StringBuilder();
        appendUrlParam(urlParameters, "r", routerPrefix);
        appendUrlParam(urlParameters, "v", version);
        appendUrlParam(urlParameters, "c", country);
        appendUrlParam(urlParameters, "fam", family);
        appendUrlParam(urlParameters, "caps", capabilities);
        appendUrlParam(urlParameters, "tr", transport);
        appendUrlParam(urlParameters, "ip", ipAddress);
        if (port != 0) urlParameters.append("&amp;port=").append(port);
        appendUrlParam(urlParameters, "mtu", mtu);
        appendUrlParam(urlParameters, "ipv6", ipv6Address);
        appendUrlParam(urlParameters, "ssucaps", ssuCapabilities);
        if (cost != 0) urlParameters.append("&amp;cost=").append(cost);
        appendUrlParam(urlParameters, "sybil", sybil);

        // The unfiltered page's cached snapshot is the same netdb read, already
        // sorted by the comparator this page sorts by, and a filter cannot reorder
        // it. So a filtered request costs no netdb copy and no sort of its own, and
        // its filtered list is memoized against the snapshot it was built from.
        List<RouterInfo> sortedRouters = _routerCache.getSortedRouters();
        long memoNow = _context.clock().now();
        String key = filterKey(routerPrefix, version, country, capabilities, signatureType,
                              encryptionType, transport, family, ipAddress, port, highPort);
        List<RouterInfo> allRouters = _filterMemo.lookup(sortedRouters, key, memoNow);
        if (allRouters == null) {
            allRouters = filterRouters(sortedRouters, routerPrefix, version, country, capabilities,
                                       signatureType, encryptionType, transport, family, ipAddress,
                                       port, highPort,
                                       ri -> _context.commSystem().getCountry(ri.getIdentity().getHash()));
            allRouters = _filterMemo.store(sortedRouters, key, allRouters, memoNow);
        }
        int totalSize = allRouters.size();

        if (totalSize == 0) {
            writeNoResults(buf, routerPrefix, version, country, family, capabilities, ipAddress, port, highPort,
                           mtu, ipv6Address, ssuCapabilities, cost, signatureType, encryptionType, transport);
            out.append(buf);
            return;
        }

        // Pagination
        int fromIndex = page * pageSize;
        if (totalSize == 0 || fromIndex >= totalSize) {
            // Requested page is beyond available results or no results at all
            writeNoResults(buf, routerPrefix, version, country, family, capabilities, ipAddress, port, highPort,
                           mtu, ipv6Address, ssuCapabilities, cost, signatureType, encryptionType, transport);
            out.append(buf);
            return;
        }
        int toIndex = Math.min(fromIndex + pageSize, totalSize);
        List<RouterInfo> routersToRender = allRouters.subList(fromIndex, toIndex);

        // Reverse DNS lookups
        precacheReverseDNSLookups(routersToRender);

        renderRoutersToWriter(routersToRender, out, false, page, pageSize, false);

        if (sybil != null) {
            sybilHashes.addAll(routersToRender.stream()
                                              .map(ri -> ri.getIdentity().getHash())
                                              .collect(Collectors.toList()));
        }

        // Pagination / results UI
        paginate(buf, urlParameters, page, pageSize, toIndex < totalSize, totalSize);
        out.append(buf);

        if (sybil != null) {
            SybilRenderer.renderSybilHTML(out, _context, sybilHashes, sybil);
        }
    }

    /**
     * <p>Appends a URL parameter to the given StringBuilder if the value is not null.
     *
     * @param sb StringBuilder to append to
     * @param key URL parameter name
     * @param value parameter value, may be null
     */
    private void appendUrlParam(StringBuilder sb, String key, String value) {
        if (value != null) {
            sb.append("&amp;").append(key).append("=").append(value);
        }
    }

    /**
     * <p>Key for {@link FilterMemo}: the settings that decide which routers a request
     * keeps, and nothing that only labels the page.
     * <p>MTU, IPv6 prefix, SSU capabilities, cost and the Sybil flag arrive here as
     * display text that {@link #renderRouterInfoHTML} filters on none of, so they
     * stay out of the key and two requests differing only in those reuse one
     * filtered list. Each setting is stored with its own length, so "a" next to
     * "bc" cannot collide with "ab" next to "c".
     *
     * @param routerPrefix optional hash prefix filter, null when unset
     * @param version optional version filter
     * @param country optional country code filter
     * @param capabilities optional capability filter
     * @param signatureType optional signature type filter, null when unset
     * @param encryptionType optional encryption type filter, null when unset
     * @param transport optional transport filter
     * @param family optional family filter
     * @param ipAddress optional IPv4 or IPv6 host filter
     * @param port low end of the port range, 0 when unset
     * @param highPort high end of the port range, 0 when unset
     * @return the memo key for exactly these settings, never null
     * @since 0.9.72+
     */
    static String filterKey(String routerPrefix, String version, String country, String capabilities,
                           SigType signatureType, EncType encryptionType, String transport, String family,
                           String ipAddress, int port, int highPort) {
        StringBuilder buf = new StringBuilder(96);
        appendKeyPart(buf, routerPrefix);
        appendKeyPart(buf, version);
        appendKeyPart(buf, country);
        appendKeyPart(buf, capabilities);
        appendKeyPart(buf, signatureType != null ? signatureType.name() : null);
        appendKeyPart(buf, encryptionType != null ? encryptionType.name() : null);
        appendKeyPart(buf, transport);
        appendKeyPart(buf, family);
        appendKeyPart(buf, ipAddress);
        buf.append(port).append(',').append(highPort);
        return buf.toString();
    }

    /**
     * <p>Append one filter setting to a memo key, framed by its length so settings
     * cannot run into each other's value.
     *
     * @param buf the key being built
     * @param value the setting, or null for unset
     */
    private static void appendKeyPart(StringBuilder buf, String value) {
        if (value == null) {
            buf.append("-;");
        } else {
            buf.append(value.length()).append(':').append(value).append(';');
        }
    }

    /**
     * <p>Keep the routers every filter matches, in the order they were given.
     * <p>Keeping the order is the point: the caller hands over the sorted snapshot
     * of {@link NetDbRouterCache}, and dropping routers cannot reorder what stays,
     * so the filtered page is already in display order and needs no sort.
     * <p>What each test costs is hoisted out of the loop - the hash prefix decoded
     * once, the country list built once, the family lower-cased once - instead of
     * once per known router.
     *
     * @param routers the routers to choose from, in display order
     * @param routerPrefix optional base64 hash prefix; nothing matches if it does not decode
     * @param version optional version that must match exactly
     * @param country optional comma or space separated country codes
     * @param capabilities optional capability characters that must all be present
     * @param signatureType optional signature type the identity must use
     * @param encryptionType optional encryption type the identity must use
     * @param transport optional transport style the router must have an address for
     * @param family optional family name, matched case-insensitively
     * @param ipAddress optional host prefix to match
     * @param port low end of the port range, 0 for no port filter
     * @param highPort high end of the port range, 0 to use port alone
     * @param countryOf the country code of a router, or null when it is unknown
     * @return the routers matching every filter, in the order they were given
     * @since 0.9.72+
     */
    static List<RouterInfo> filterRouters(List<RouterInfo> routers, String routerPrefix, String version,
                                         String country, String capabilities, SigType signatureType,
                                         EncType encryptionType, String transport, String family,
                                         String ipAddress, int port, int highPort,
                                         Function<RouterInfo, String> countryOf) {
        // Matched as base64 text, not as decoded bytes: Base64.decode() returns null
        // unless its input is a multiple of four characters, so the six-character
        // prefix every log row, peer list and console table prints decoded to
        // nothing and the search reported "no routers found" for a router we hold
        // and published minutes ago.
        String prefix = routerPrefix == null ? null : routerPrefix.trim();
        boolean prefixWanted = prefix != null && !prefix.isEmpty();
        Set<String> countryCodes = country != null ?
                                   Arrays.stream(COMMA_SPACE_SPLIT.split(country)).map(String::trim).
                                           collect(Collectors.toSet()) :
                                   null;
        String familyLower = family != null ? family.toLowerCase(Locale.US) : null;
        boolean anyTransport = transport == null || transport.isEmpty();
        int low = port;
        int high = highPort > 0 ? highPort : port;
        List<RouterInfo> rv = new ArrayList<>(Math.min(routers.size(), 64));
        for (RouterInfo ri : routers) {
            if (prefixWanted && !matchesHashPrefix(ri.getIdentity().getHash(), prefix)) {
                continue;
            }
            if (version != null && !version.equals(ri.getVersion())) {
                continue;
            }
            if (countryCodes != null) {
                String routerCountry = countryOf.apply(ri);
                if (routerCountry == null || !countryCodes.contains(routerCountry.toLowerCase(Locale.US))) {
                    continue;
                }
            }
            if (capabilities != null && !capabilities.isEmpty() && !matchesCapabilities(ri, capabilities)) {
                continue;
            }
            if (signatureType != null && ri.getIdentity().getSigType() != signatureType) {
                continue;
            }
            if (encryptionType != null && ri.getIdentity().getEncType() != encryptionType) {
                continue;
            }
            if (transport != null && ri.getTargetAddress(transport) == null) {
                continue;
            }
            if (familyLower != null) {
                String fam = ri.getOption("family");
                if (fam == null || !fam.toLowerCase(Locale.US).contains(familyLower)) {
                    continue;
                }
            }
            if (ipAddress != null && !matchesHost(ri, ipAddress)) {
                continue;
            }
            if (port != 0 && !matchesPort(ri, transport, anyTransport, low, high)) {
                continue;
            }
            rv.add(ri);
        }
        return rv;
    }

    /**
     * <p>Does this router hash begin with the prefix as someone typed it?
     * <p>Compared as base64 text, because {@link Base64#decode(String)} returns null
     * unless its input is a multiple of four characters: a six-character prefix - the
     * form every log row, peer list and console table prints, and the thing a reader
     * pastes when they follow a hash out of the logs - decoded to nothing, and the
     * search answered "no routers found" for a router held in the NetDb and published
     * six minutes earlier. Text matching takes the whole prefix at any length, padded
     * or not, and does no decoding at all.
     *
     * @param hash the router hash to test, null if the router has no hash
     * @param prefix the base64 prefix as typed, from one character to the full form
     * @return true if the hash's base64 form begins with the prefix
     * @since 0.9.72+
     */
    static boolean matchesHashPrefix(Hash hash, String prefix) {
        if (prefix == null || prefix.isEmpty()) {return true;}
        if (hash == null || hash.getData() == null) {return false;}
        String b64 = hash.toBase64();
        return b64 != null && b64.startsWith(prefix);
    }

    /**
     * <p>Whether one of the router's addresses is on the given host.
     *
     * @param ri the router to check
     * @param ipAddress the host prefix to match
     * @return true if an address has a host starting with the prefix
     */
    private static boolean matchesHost(RouterInfo ri, String ipAddress) {
        for (RouterAddress addr : ri.getAddresses()) {
            String host = addr.getHost();
            if (host != null && host.startsWith(ipAddress)) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Whether one of the router's addresses falls in the port range.
     *
     * @param ri the router to check
     * @param transport the transport style to insist on, or null to allow any
     * @param anyTransport true when the transport does not matter, as decided once per request
     * @param low the lowest port of the range
     * @param high the highest port of the range
     * @return true if an address is in range, and of the transport when one is set
     */
    private static boolean matchesPort(RouterInfo ri, String transport, boolean anyTransport, int low, int high) {
        for (RouterAddress addr : ri.getAddresses()) {
            int p = addr.getPort();
            if (p < low || p > high) {
                continue;
            }
            if (anyTransport || addr.getTransportStyle().equals(transport)) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Writes a message indicating no routers matched the search criteria.
     *
     * @param buf buffer the "no routers matched" HTML is appended to
     * @param routerPrefix optional router hash prefix
     * @param version optional version string
     * @param country optional country code
     * @param family optional family name
     * @param capabilities optional capability string
     * @param ipAddress optional IPv4 address
     * @param port optional port or start of range
     * @param highPort optional end of port range
     * @param mtu optional MTU value
     * @param ipv6Address optional IPv6 address
     * @param ssuCapabilities optional SSU capabilities
     * @param cost optional address cost
     * @param signatureType optional signature type
     * @param encryptionType optional encryption type
     * @param transport optional transport style
     */
    private void writeNoResults(StringBuilder buf, String routerPrefix, String version, String country, String family,
                                String capabilities, String ipAddress, int port, int highPort, String mtu,
                                String ipv6Address, String ssuCapabilities, int cost, SigType signatureType,
                                EncType encryptionType, String transport) {
        buf.append("<div class=netdbnotfound>").append(_t("No routers with")).append(' ');
        if (routerPrefix != null) buf.append("Hash prefix ").append(routerPrefix).append(' ');
        if (version != null) buf.append("Version ").append(version).append(' ');
        if (country != null) buf.append("Country ").append(country).append(' ');
        if (family != null) buf.append("Family ").append(family).append(' ');
        if (ipAddress != null) buf.append("IPv4 ").append(ipAddress).append(' ');
        if (ipv6Address != null) buf.append("IPv6 ").append(ipv6Address).append(' ');
        if (port != 0) {
            buf.append("Port ").append(port);
            if (highPort > 0) buf.append('-').append(highPort);
            buf.append(' ');
        }
        if (mtu != null) buf.append("MTU ").append(mtu).append(' ');
        if (cost != 0) buf.append("Cost ").append(cost).append(' ');
        if (signatureType != null) buf.append("SigType ").append(signatureType).append(' ');
        if (encryptionType != null) buf.append("EncType ").append(encryptionType).append(' ');
        if (capabilities != null) buf.append("Caps ").append(capabilities).append(' ');
        if (ssuCapabilities != null) buf.append("SSU Caps ").append(ssuCapabilities).append(' ');
        if (transport != null) buf.append("Transport ").append(transport).append(' ');
        buf.append(_t("found in the network database")).append(".</div>");
    }

    /**
     * <p>Renders pagination controls.
     *
     * @param buf buffer the pagination HTML is appended to
     * @param ubuf URL parameters for links
     * @param page current page (0-based)
     * @param pageSize results per page
     * @param morePages true if there are more pages after this one
     * @param sz total number of results
     * @since 0.9.64
     */
    private void paginate(StringBuilder buf, StringBuilder ubuf, int page, int pageSize, boolean morePages, int sz) {
        int totalPages = (int) Math.ceil((double) sz / pageSize);
        if (sz > 4) {
            String results = "<span id=results" + (sz > pageSize ? " class=more" : "") + ">" + sz + " " + _t("results") + "</span>\n";
            buf.append("<div id=pagenav>\n").append(results);
            if (sz > pageSize) {
                buf.append("<span class=navbuttons>");
                if (sz > pageSize) {
                    int current = page + 1;
                    if (page == 0) {page++;}
                    if (current > 1) {
                        buf.append("<a href=\"/netdb?pg=").append(page).append("&amp;ps=").append(pageSize).append(ubuf)
                           .append("\" title=\"").append(_t("Previous Page")).append("\"><span id=prevPage class=pageLink>‹</span></a>");
                    } else {
                        buf.append("<span id=prevPage class=\"pageLink disabled\">‹</span>" );
                    }
                    for (int i = 1; i <= totalPages; i++) {
                        if (i <= totalPages) {
                            buf.append(" <a href=\"/netdb?pg=").append(i).append("&amp;ps=").append(pageSize).append(ubuf).append("\"")
                               .append(i == current ? " id=currentPage" : "").append(">")
                               .append("<span class=pageLink>").append(i).append("</span></a> ");
                        }
                    }
                    if (current < totalPages) {
                        buf.append("<a href=\"/netdb?pg=").append(page + 2).append("&amp;ps=").append(pageSize).append(ubuf)
                           .append("\" title=\"").append(_t("Next Page")).append("\">").append("<span id=nextPage class=pageLink>›</span></a>\n");
                    } else {
                        buf.append("<span id=nextPage class=\"pageLink disabled\">›</span>\n");
                    }
                }
                buf.append("</span></div>\n");
            }
        }
    }

    /**
     * <p>Checks whether the router is marked unreachable.
     *
     * @param ri the router info to check
     * @return true if unreachable
     */
    private boolean isUnreachable(RouterInfo ri) {
        String caps = ri.getCapabilities();
        return caps != null && (caps.contains("U"));
    }

    /**
     * <p>Job used to wait for a router lookup.
     * @since 0.9.48
     */
    private class LookupWaiter extends JobImpl {
        /** <p>Job that waits for a router lookup to finish. */
        public LookupWaiter() {super(_context);}
        public void runJob() {synchronized(this) {notifyAll();}}
        public String getName() {return "Console NetDb Lookup";}
    }

    /**
     * <p>Looks up a RouterInfo by its hash with a timeout.
     * Tries local lookup first, then remote, then local again.
     *
     * @param networkDatabase the network database facade
     * @param hash the router hash
     * @param timeout max time to wait in milliseconds
     * @return the RouterInfo or null if not found
     * @since 0.9.68+
     */
    private RouterInfo lookupRouterInfoWithWait(NetworkDatabaseFacade networkDatabase, Hash hash, long timeout) {
        RouterInfo routerInfo = (RouterInfo) networkDatabase.lookupLocallyWithoutValidation(hash);
        if (routerInfo == null) {
            LookupWaiter lookupWaiter = new LookupWaiter();
            synchronized (lookupWaiter) {
                networkDatabase.lookupRouterInfo(hash, lookupWaiter, lookupWaiter, timeout);
                try {
                    lookupWaiter.wait(timeout);
                } catch (InterruptedException ignored) { /* ignored */ Thread.currentThread().interrupt(); }
            }
            routerInfo = (RouterInfo) networkDatabase.lookupLocallyWithoutValidation(hash);
        }
        return routerInfo;
    }

    /**
     * <p>Interval between background reverse DNS lookups.
     * 100ms = 10 lookups/second. Gentle on the system, no burst.
     */
    private static final long LOOKUP_INTERVAL_MS = 100;

    /**
     * <p>Pause after this many lookups to let the system breathe.
     * 500 lookups at 10/sec = 50 seconds, then 1 second pause.
     */
    private static final int LOOKUPS_BEFORE_PAUSE = 500;

    /** <p>Pause between lookup batches, in ms. */
    private static final long PAUSE_AFTER_BATCH_MS = 1000;

    /** <p>Pending IPs for background reverse DNS resolution. */
    private static final Queue<String> _rdnsQueue = new ConcurrentLinkedQueue<>();

    /** <p>Dedup set — prevents the same IP from being queued multiple times. */
    private static final Set<String> _rdnsQueued = ConcurrentHashMap.newKeySet();

    /** <p>Guards against multiple concurrent background workers. */
    private static final AtomicBoolean _rdnsWorkerRunning = new AtomicBoolean(false);

    /**
     * <p>Pre-resolves reverse DNS for the given routers, returning the cached
     * results and queuing the rest for background staggered lookups.
     *
     * @param routers routers whose primary IPs to resolve
     * @return map of IP to hostname for already-cached lookups
     */
    public Map<String, String> precacheReverseDNSLookups(Collection<RouterInfo> routers) {
        if (_context.router().isHidden()) {
            return Collections.emptyMap();
        }

        Set<String> ipSet = new LinkedHashSet<>();
        for (RouterInfo ri : routers) {
            String ip = Addresses.toString(CommSystemFacadeImpl.getValidIP(ri));
            if (ip != null && !ip.isEmpty()) {
                ipSet.add(ip);
            }
        }

        if (ipSet.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, String> rdnsLookups = new HashMap<>();
        List<String> uncachedIps = new ArrayList<>();

        for (String ip : ipSet) {
            String cached = getCachedReverseDNS(ip);
            if (cached != null) {
                rdnsLookups.put(ip, cached);
            } else {
                uncachedIps.add(ip);
            }
        }

        if (!uncachedIps.isEmpty()) {
            enqueueRdnsLookups(uncachedIps);
        }

        return rdnsLookups;
    }

    /**
     * <p>Queue uncached IPs for background staggered reverse DNS lookup.
     * The background worker processes one lookup every {@link #LOOKUP_INTERVAL_MS},
     * with a pause after every {@link #LOOKUPS_BEFORE_PAUSE} lookups.
     * Results accumulate in rdnsCache for future page loads.
     *
     * @param ips numeric addresses to resolve, as formatted for display;
     *            addresses already queued are ignored
     */
    private void enqueueRdnsLookups(List<String> ips) {
        for (String ip : ips) {
            if (_rdnsQueued.add(ip)) {
                _rdnsQueue.add(ip);
            }
        }
        startRdnsWorker();
    }

/**
 * <p>Start the background staggered rdns worker if not already running.
 * Uses the async getCanonicalHostName() to avoid blocking on DNS/WHOIS.
 */
    private void startRdnsWorker() {
        if (!_rdnsWorkerRunning.compareAndSet(false, true)) {
            return; // already running
        }
        Thread worker = new Thread(this::runRdnsWorker, "RdnsStagger");
        worker.setDaemon(true);
        worker.start();
    }

/**
 * <p>Staggered reverse-DNS worker: drains the RDNS queue one lookup per
 * {@link #LOOKUP_INTERVAL_MS}, pausing after every
 * {@link #LOOKUPS_BEFORE_PAUSE}. Runs on a daemon thread.
 * @since 0.9.70+
 */
    private void runRdnsWorker() {
        int count = 0;
        try {
            while (true) {
                String ip = _rdnsQueue.poll();
                if (ip == null) break;
                try {
                    String result = _context.commSystem().getCanonicalHostName(ip);
                    if (!result.equals(ip)) {
                        putCachedReverseDNS(ip, result);
                    }
                } catch (Exception e) { /* ignore individual lookup failures */ }
                _rdnsQueued.remove(ip);
                count++;
                if (count % LOOKUPS_BEFORE_PAUSE == 0) {
                    Thread.sleep(PAUSE_AFTER_BATCH_MS);
                } else {
                    Thread.sleep(LOOKUP_INTERVAL_MS);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            _rdnsWorkerRunning.set(false);
        }
    }

    /**
     * <p>Renders all leasesets.
     *
     * @param out Writer to output HTML
     * @param debug if true, sort by distance and show debug info
     * @param client if non-null, render only leasesets for that client
     * @throws java.io.IOException if an I/O error occurs
     * @since 0.7.14
     */
    public void renderLeaseSetHTML(Writer out, boolean debug, Hash client) throws IOException {
        StringBuilder buf = new StringBuilder(4*1024);
        if (!_context.netDb().isInitialized()) {
            buf.append("<div id=notinitialized>").append(_t("Not initialized")).append("</div>");
            out.append(buf);
            return;
        }
        Hash ourRKey;
        DecimalFormat fmt;
        NetworkDatabaseFacade netdb;
        Set<LeaseSet> leases;
        boolean notLocal = (client == null || debug);
        localLSCount = 0;
        if (client == null) {netdb = _context.netDb();}
        else {netdb = _context.clientNetDb(client);}
        if (notLocal) {
            ourRKey = _context.routerHash();
            leases = new TreeSet<>(new NetDbComparators.LeaseSetRoutingKeyComparator(ourRKey));
            fmt = TWO_DECIMALS;
        } else {
            ourRKey = null;
            leases = new TreeSet<>(new NetDbComparators.LeaseSetComparator(_context));
            fmt = null;
        }
        if (notLocal) {leases.addAll(netdb.getLeases());}
        else {
            if (!netdb.getPublishedLeases().isEmpty()) {leases.addAll(netdb.getPublishedLeases());}
            if (!netdb.getUnpublishedLeases().isEmpty()) {leases.addAll(netdb.getUnpublishedLeases());}
            localLSCount = netdb.getPublishedLeases().size() + netdb.getUnpublishedLeases().size();
        }
        boolean ffEnabled = netdb.floodfillEnabled();
        if (debug) {buf.append("<table id=leasesetdebug>\n");}
        else if (client == null) {buf.append("<table id=leasesetsummary>\n");}
        if (notLocal) {
            buf.append("<tr><th colspan=2>").append(_t("Total Remote Leasesets")).append(": ").append(leases.size()).append("</th>");
            if (debug) {
                buf.append("<th colspan=2 class=right><a href=\"/netdb?l=1\">").append(_t("Compact mode"))
                    .append("</a> | <a href=\"/netdb?l=3\">").append(_t("Local Leasesets")).append("</a>");
            } else {
                buf.append("<th colspan=2 class=right><a href=\"/netdb?l=2\">").append(_t("Debug Mode"))
                   .append("</a> | <a href=\"/netdb?l=3\">").append(_t("Local Leasesets")).append("</a>");
            }
            buf.append("</th></tr>\n");
        } else {renderLocalSummary(out);}
        if (debug) {
            RouterKeyGenerator gen = _context.routerKeyGenerator();
            if (!leases.isEmpty()) {
                buf.append("<tr id=rapLS><td><b>").append(_t("Published (RAP) Leasesets")).append("</b></td><td colspan=4>").append(leases.size())
                   .append(" (").append(_t("Sorted by hash distance, closest first.")).append(")</td></tr>\n");
            }
            buf.append("<tr><td><b>").append(_t("Mod Data")).append("</b></td><td>").append(DataHelper.getUTF8(gen.getModData())).append("</td>")
               .append("<td><b>").append(_t("Last Changed")).append("</b></td><td>").append(DataHelper.formatTime(gen.getLastChanged())).append("</td></tr>\n")
               .append("<tr><td><b>").append(_t("Next Mod Data")).append("</b></td><td>").append(DataHelper.getUTF8(gen.getNextModData())).append("</td>")
               .append("<td><b>").append(_t("Change in")).append("</b></td><td>").append(DataHelper.formatDuration(gen.getTimeTillMidnight())).append("</td></tr>\n");
        }
        if (client == null) {
            buf.append("<tr>");
            if (debug) {
                buf.append("<td><b>").append(_t("Floodfill mode enabled")).append("</b></td><td>")
                   .append(ffEnabled ? "<span class=yes>yes</span>" : "<span class=no>no</span>");
            } else {buf.append("<td colspan=2>");}
        }
        if (debug) {buf.append("</td><td><b>").append(_t("Routing Key")).append("</b></td><td>").append(ourRKey.toBase64());}
        else if (client == null) {buf.append("</td><td colspan=2>");}
        if (notLocal) {buf.append("</td></tr>\n</table>\n");}
        if (client == null && !leases.isEmpty()) {buf.append("<div id=lsWrapper>\n");}
        if (!leases.isEmpty()) {
            boolean linkSusi = _context.portMapper().isRegistered("susidns");
            now = _context.clock().now();
            int medianCount = 0;
            int rapCount = 0;
            BigInteger median = null;
            int c = 0;
            for (LeaseSet ls : leases) {
                if (!_renderedLeaseSetKeys.add(ls.getHash())) {continue;}
                String distance;
                if (debug) {
                    medianCount = rapCount / 2;
                    BigInteger dist = HashDistance.getDistance(ourRKey, ls.getRoutingKey());
                    if (ls.getReceivedAsPublished()) {
                        rapCount++;
                        if (c++ == medianCount) {median = dist;}
                    }
                    distance = fmt.format(biLog2(dist));
                } else {distance = null;}
                renderLeaseSet(buf, ls, debug, now, linkSusi, distance);
                out.append(buf);
                buf.setLength(0);
            }
            if (client == null) {buf.append("</div>\n");}
            if (debug && isFloodfill()) {
                int ffCount = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL).size();
                int ffEstimated = Math.max(ffCount*4, 6000);
                if (median != null) {
                    double log2 = biLog2(median);
                    int total = (int) Math.round(Math.pow(2, 2 + 256 - 1 - log2));
                    buf.append("<table id=leasesetKeyspace>\n")
                       .append("<tbody><tr id=medianDistance><td><b>").append(_t("Median distance (bits)")).append(":</b></td><td colspan=3>")
                       .append(fmt.format(log2)).append("</td></tr>\n")
                       .append("<tr id=estimatedFF><td><b>").append(_t("Estimated total floodfills")).append("</b></td><td colspan=3>")
                       .append(ffEstimated).append("</td></tr>\n")
                       .append("<tr id=estimatedLS><td><b>").append(_t("Estimated total leasesets")).append("</b></td><td colspan=3>")
                       .append(total * rapCount / 4).append("</td></tr></tbody>\n</table>\n");
                }
            }
        }
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Renders the leaseset listing and keyspace estimate for the contentonly
     * fragment mode of the netdb page, reusing the full lease list render.
     *
     * @param out the writer that receives the leaseset listing HTML
     * @param debug if true, show debug info
     * @throws java.io.IOException if an I/O error occurs
     * @since 0.9.70+
     */
    public void renderLeaseSetListFragment(Writer out, boolean debug) throws IOException {
        renderLeaseSetHTML(out, debug, null);
    }

    /**
     * <p>Renders the local (per-client) leaseset listing, wrapping the lease
     * tables in the #lsWrapper div so the netdb page refreshes them with the
     * same contentonly fragment path as the remote listing. The summary table
     * is emitted before the div, mirroring the remote layout. Used by both the
     * full local netdb page and the fragment mode.
     *
     * @param out the writer that receives the local leaseset listing HTML
     * @throws java.io.IOException if an I/O error occurs
     * @since 0.9.70+
     */
    public void renderLocalLeaseSetList(Writer out) throws IOException {
        renderLocalSummary(out);
        out.append("<div id=lsWrapper>\n");
        for (Hash client : _context.clientManager().getPrimaryHashes()) {
            renderLeaseSetHTML(out, false, client);
        }
        out.append("</div>\n");
    }

    /** <p>True once the summary was rendered. */
    private boolean isRendered = false;

    /**
     * <p>Renders the local leaseset summary header (hidden until JS shows it).
     *
     * @param out where the HTML is written
     * @throws IOException if the writer fails
     */
    public void renderLocalSummary(Writer out) throws IOException {
        StringBuilder buf = new StringBuilder(1024);
        if (isRendered) {return;}
        buf.append("<table id=leasesetsummary class=local hidden>\n<tr><th colspan=2>")
           .append(_t("Total Local Leasesets"))
           .append(": <span id=lsLocalCount></span></th><th colspan=2 class=right>");
        if (isFloodfill()) {
            buf.append("<a href=\"/netdb?l=1\">").append(_t("Remote Leasesets")).append("</a>");
        }
        buf.append("</th></tr></table>\n");
        out.append(buf);
        out.flush();
        isRendered = true;
    }

    /**
     * <p>Renders a single leaseset by hostname or b32.
     *
     * @param out Writer to output HTML
     * @param hostname the destination b32, full hash, or hostname
     * @param debug if true, show debug info
     * @throws java.io.IOException if an I/O error occurs
     * @since 0.9.57
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized void renderLeaseSet(Writer out, String hostname, boolean debug) throws IOException {
        StringBuilder buf = new StringBuilder(3*1024);
        if (!_context.netDb().isInitialized()) {
            buf.append("<div id=notinitialized>").append(_t("Not initialized")).append("</div>");
            out.append(buf);
            return;
        }
        Hash hash = ConvertToHash.getHash(hostname);
        if (hash == null) {
            buf.append("<div class=netdbnotfound>").append(_t("Hostname {0} not found in network database", hostname)).append("</div>");
        } else {
            NetworkDatabaseFacade netdb;
            netdb = _context.netDb();
            LeaseSet ls = netdb.lookupLeaseSetLocally(hash);
            if (ls == null) {
                LookupWaiter lw = new LookupWaiter();
                synchronized(lw) {
                    _context.netDb().lookupLeaseSetRemotely(hash, lw, lw, LS_LOOKUP_WAIT, null);
                    try {lw.wait((long) LS_LOOKUP_WAIT + 1000);}
                    catch (InterruptedException ie) { /* ignored */ Thread.currentThread().interrupt(); }
                }
                ls = _context.netDb().lookupLeaseSetLocally(hash);
            }
            if (ls != null) {
                BigInteger dist = HashDistance.getDistance(_context.routerHash(), ls.getRoutingKey());
                String distance = fmt(biLog2(dist));
                now = _context.clock().now();
                buf.append("<span id=singleLS></span>");
                renderLeaseSet(buf, ls, true, now, false, distance);
            } else {
                buf.append("<div class=netdbnotfound>").append(_t("LeaseSet for {0} not found in network database", hostname)).append("</div>");
            }
        }
        out.append(buf);
        out.flush();
    }

    /**
     * <p>Renders a single LeaseSet as HTML.
     *
     * @param buf buffer the LeaseSet HTML is appended to
     * @param ls the LeaseSet to render
     * @param debug if true, include debug info like distance
     * @param now current time for expiry calculation
     * @param linkSusi if true, link to susidns (unused)
     * @param distance hash distance from local router (for debug)
     * @since 0.9.57
     */
    private void renderLeaseSet(StringBuilder buf, LeaseSet ls, boolean debug, long now, boolean linkSusi, String distance) {
        if (!_context.netDb().isInitialized()) {
            buf.append("<div id=notinitialized>").append(_t("Not initialized")).append("</div>");
            return;
        }
        Destination dest = ls.getDestination();
        Hash key = ls.getHash();
        int type = ls.getType();
        long exp;
        if (type == DatabaseEntry.KEY_TYPE_LEASESET) {
            exp = ls.getLatestLeaseDate() - now;
        } else {
            exp = ((LeaseSet2)ls).getExpires() - now;
        }
        boolean isExpired = exp <= 0;
        if (isExpired) {return;}
        if (key != null) {
            buf.append("<table class=leaseset id=\"ls_").append(key.toBase32().substring(0,4)).append("\">");
        } else {buf.append("<table class=leaseset>");}
        buf.append("<tr><th><b class=lskey>");
        if (type == DatabaseEntry.KEY_TYPE_META_LS2) {buf.append(_t("Meta"));}
        String keyB64 = key != null ? key.toBase64() : null;
        buf.append(_t("LeaseSet")).append(":</b> <code title =\"")
           .append(_t("LeaseSet Key")).append("\">").append(keyB64 != null ? keyB64 : "null").append("</code>");
        if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 || _context.keyRing().get(key) != null) {
            buf.append(" <b class=encls>[").append(_t("Encrypted")).append("]</b>");
        }
        buf.append("</th>");
        if (_context.clientManager().isLocal(key)) {
            buf.append("<th>");
            boolean published = _context.clientManager().shouldPublishLeaseSet(key);
            buf.append("<a href=\"tunnels#").append(keyB64.substring(0,4)).append("\"><span class=\"lsdest");
            if (published) {buf.append(" published");}
            buf.append("\" title=\"").append(_t("View local tunnels for destination"));
            if (published) {buf.append(" (").append(_t("published")).append(")");}
            buf.append("\">");
            buf.append(getLocalClientNickname(key));
            buf.append("</span></a></th></tr>\n");
        } else {
            buf.append("<th>");
            String host = (dest != null) ? _context.namingService().reverseLookup(dest) : null;
            if (host != null) {
                buf.append(destLink(host)).append("</th>");
            } else {
                if (dest != null) {
                    String b32 = key.toBase32();
                    String truncb32 = b32.substring(0, 5) + "…¦" + b32.substring(b32.length() - 13, b32.length() - 10) + ".b32.i2p";
                    buf.append("<a target=_blank rel=noreferrer href=\"http://").append(b32).append("\">").append(truncb32).append("</a>");
                } else {buf.append("n/a");}
                buf.append("</th></tr>\n");
            }
        }
        String bullet = "<span class=bullet>&nbsp; &bullet; &nbsp;</span>";
        buf.append("<tr><td>");
        buf.append("<span class=\"expiry nowrap").append(isExpired ? " expired" : "").append("\" title=\"")
           .append(_t("Expiry")).append("\">").append(bullet).append("<b>");
        if (!isExpired) {buf.append(_t("Expires{0}", ":</b> ")).append(DataHelper.formatDuration2(exp).replace(" in", ""));}
        else {String expiredAgo = ":</b> " + DataHelper.formatDuration2(0-exp); buf.append(_t("Expired{0} ago", expiredAgo));}
        buf.append("</span></td><td>");
        if (debug) {
            buf.append(' ').append(bullet).append("<b class=distance title=\"").append(_t("Distance")).append("\">")
               .append(_t("Distance")).append(":</b> ").append(distance)
               .append(" <span class=\"nowrap rkey\" title=\"").append(_t("Routing Key")).append("\">")
               .append(bullet).append("<b>").append(_t("Routing Key"))
               .append(":</b> ").append(ls.getRoutingKey().toBase64().substring(0,16))
               .append("&hellip;</span>");
            if (type != DatabaseEntry.KEY_TYPE_LEASESET) {
                LeaseSet2 ls2 = (LeaseSet2) ls;
                if (ls2.isOffline()) {
                    buf.append(" <span class=nowrap>").append(bullet).append("<b>").append(_t("Offline signed")).append(":</b> ");
                    exp = ls2.getTransientExpiration() - now;
                    if (!isExpired) {
                        buf.append(' ').append(bullet).append("<b>").append(_t("Expires{0}", ":</b> ")).append(DataHelper.formatDuration2(exp));
                    } else {
                        String expiredAgo = ":</b> " + DataHelper.formatDuration2(0 - exp);
                        buf.append(' ').append(bullet).append("<b>").append(_t("Expired{0} ago", expiredAgo));
                    }
                    buf.append("</span> <span class=nowrap>").append(bullet).append("<b>").append(_t("Type")).append(":</b> ")
                       .append(ls2.getTransientSigningKey().getType()).append("</span>");
                }
            }
        }
        String sigtype = "";
        boolean isLS2 = dest != null && type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2;
        String stype = isLS2 ? dest.getSigningPublicKey().getType().toString().trim() :
                               ls.getSigningKey().getType().toString().trim();
        if (stype.equals("EdDSA_SHA512_Ed25519")) {sigtype = "Ed25519";}
        else if (stype.equals("DSA_SHA1")) {sigtype = "SHA1";}
        else if (stype.equals("RedDSA_SHA512_Ed25519")) {sigtype = "Red25519";}
        else if (stype.equals("ECDSA_SHA256_P256")) {sigtype = "ECDSA/P256";}
        else if (stype.equals("ECDSA_SHA384_P384")) {sigtype = "ECDSA/P384";}
        else if (stype.equals("ECDSA_SHA512_P521")) {sigtype = "ECDSA/P521";}
        else if (stype.equals("RSA_SHA256_2048")) {sigtype = "RSA/2048";}
        else if (stype.equals("RSA_SHA384_3072")) {sigtype = "RSA/3072";}
        else if (stype.equals("RSA_SHA512_4096")) {sigtype = "RSA/4096";}
        buf.append("<span class=ls_crypto><span class=\"nowrap stype\" title=\"")
           .append(_t("Signature type"))
           .append(": ")
           .append(stype)
           .append("\">")
           .append(bullet)
           .append("<b>")
           .append(_t("Signature type"))
           .append(":</b> <span>")
           .append(sigtype)
           .append("</span></span></span>");
        if (type == DatabaseEntry.KEY_TYPE_LEASESET) {
            buf.append("<span class=\"nowrap ekey\" title=\"")
               .append(_t("Encryption Key"))
               .append("\">")
               .append(bullet)
               .append("<b>")
               .append(_t("Encryption Key"))
               .append(":</b> <span title=ELGAMAL_2048>ElGamal")
               .append(debug ? " <span class=pubKey title=\"" + _t("Public Key") + "\">[" +
                       ls.getEncryptionKey().toBase64().substring(0,8) + "&hellip;]</span>" : "")
               .append("</span>");
        } else if (type == DatabaseEntry.KEY_TYPE_LS2) {
            LeaseSet2 ls2 = (LeaseSet2) ls;
            for (PublicKey pk : ls2.getEncryptionKeys()) {
                EncType etype = pk.getType();
                buf.append(" <span class=\"nowrap ekey\" title=\"")
                   .append(_t("Encryption Key"))
                   .append("\">")
                   .append(bullet)
                   .append("<b>")
                   .append(_t("Encryption Key"))
                   .append(":</b> ");
                if (etype != null) {
                    String enctype = "";
                    if (etype.toString().trim().equals("ECIES_X25519")) {enctype = "ECIES";}
                    else if (etype.toString().trim().equals("ELGAMAL_2048")) {enctype = "ElGamal";}
                    else if (etype.toString().trim().equals("MLKEM512_X25519")) {enctype = "MLKEM512";}
                    else if (etype.toString().trim().equals("MLKEM768_X25519")) {enctype = "MLKEM768";}
                    else if (etype.toString().trim().equals("MLKEM1024_X25519")) {enctype = "MLKEM1024";}
                    buf.append("<span title=\"")
                       .append(etype)
                       .append("\">")
                       .append(enctype)
                       .append(debug ? " <span class=pubKey title=\"" + _t("Public Key") + "\">[" +
                               pk.toBase64().substring(0,8) + "&hellip;]</span>" : "")
                       .append("</span>");
                }
                else {buf.append(_t("Unsupported type")).append(" ").append(pk.getUnknownTypeCode());}
                buf.append("</span>");
            }
        }
        buf.append("</td></tr>\n");
        if (ls.getLeaseCount() > 0) {
            buf.append("<tr").append(debug ? " class=debugMode" : "").append(">")
               .append("<td colspan=2>\n<ul class=netdb_leases>\n");
            for (int i = 0; i < ls.getLeaseCount(); i++) {
                Lease lease = ls.getLease(i);
                long exl = lease.getEndTime() - now;
                boolean expired = exl <= 0;
                String expiry = !expired ? _t("Expires in {0}", DataHelper.formatDuration2(exl))
                                         : _t("Expired {0} ago", DataHelper.formatDuration2(0-exl));
                buf.append("<li><b").append(" class=\"leaseNumber")
                   .append(expired ? " expired" : "").append("\" title=\"").append(expiry).append("\">")
                   .append(i + 1).append("</b> <div class=tunnel_peer title=Gateway>")
                   .append(_context.commSystem().renderPeerHTML(lease.getGateway(), false))
                   .append("</div></li>\n");
            }
            buf.append("</ul>\n</td></tr>\n");
        }
        buf.append("</table>\n");
    }

    /**
     * <p>Local client nickname for a destination hash.
     *
     * @param key the destination hash
     * @return the nickname or a truncated base64 hash
     * @since 0.9.67+
     */
    private String getLocalClientNickname(Hash key) {
        if (key == null) {return _t("Unknown");}
        TunnelPoolSettings in = _context.tunnelManager().getInboundSettings(key);
        TunnelPoolSettings out = _context.tunnelManager().getOutboundSettings(key);
        return localClientLabel(key,
                                in != null ? in.getDestinationNickname() : null,
                                out != null ? out.getDestinationNickname() : null);
    }

    /**
     * <p>The label for a local destination: the nickname of whichever pool holds it,
     * inbound first, escaped for the table, or the short base64 hash when no pool
     * names it. The nickname is what the operator typed on the tunnel edit page into
     * a {@code nofilter_name} field, which the XSS request wrapper does not touch, so
     * it is the one part of this line that can carry markup - the tunnel page
     * escapes the same field, this page did not.
     * <p>
     * Package-visible for testing.
     *
     * @param key the destination hash, non-null
     * @param inNickname the inbound pool's nickname, or null if it has none
     * @param outNickname the outbound pool's nickname, or null if it has none
     * @return the escaped nickname, or the short base64 of the key
     * @since 0.9.72+
     */
    static String localClientLabel(Hash key, String inNickname, String outNickname) {
        if (inNickname != null) {return DataHelper.escapeHTML(inNickname);}
        if (outNickname != null) {return DataHelper.escapeHTML(outNickname);}
        return key.toShortBase64();
    }

    /**
     * <p>The link to a destination by its registered name. The name comes from the
     * naming service, and for a local destination that is the name recorded in the
     * addressbook, so it is escaped - once, because the same value is written twice,
     * into the address and as the text.
     * <p>
     * Package-visible for testing.
     *
     * @param host the registered host name, non-null
     * @return the anchor, with the name escaped in both places it appears
     * @since 0.9.72+
     */
    static String destLink(String host) {
        String safe = DataHelper.escapeHTML(host);
        return "<a class=destlink target=_blank rel=noreferrer href=\"http://" + safe + "/\">" + safe + "</a>";
    }

    /**
     * <p>Renders the network database status page.
     *
     * @param out Writer to output HTML
     * @param pageSize number of routers per page
     * @param page zero-based page index
     * @param mode selects which view to render:
     *             0 = summary charts,
     *             1 = full router infos,
     *             2 = compact router infos,
     *             3 = summary charts sorted by country count
     * @throws java.io.IOException if an I/O error occurs
     */
    public void renderStatusHTML(Writer out, int pageSize, int page, int mode) throws IOException {
        if (!_context.netDb().isInitialized()) {
            out.write("<div id=notinitialized>" + _t("Not initialized") + "</div>\n");
            out.flush();
            return;
        }
        boolean full = (mode == 1);
        boolean shortStats = (mode == 2);
        boolean showStats = full || shortStats;
        boolean isLocal = false;
        Hash us = _context.routerHash();
        List<RouterInfo> routers = _routerCache.getSortedRouters();
        int offset = pageSize * page;
        boolean hasNextPage = routers.size() > offset + pageSize;
        StringBuilder buf = new StringBuilder(8192);
        if (showStats && page == 0) {
            isLocal = _context.router().getRouterInfo().getIdentity().getHash().equals(us);
            renderRouterInfo(buf, _context.router().getRouterInfo(), isLocal);
            out.append(buf);
            buf.setLength(0);
        }
        ObjectCounterUnsafe<String> versions = new ObjectCounterUnsafe<>();
        ObjectCounterUnsafe<String> countries = new ObjectCounterUnsafe<>();
        int[] transportCount = new int[TNAMES.length];
        Map<String, int[]> countryTiers = new HashMap<>();
        List<RouterInfo> pagedRouters = new ArrayList<>();
        int skipped = 0;
        if (mode == 1 || mode == 2) {
            for (RouterInfo ri : routers) {
                Hash key = ri.getIdentity().getHash();
                isLocal = key != null && key.equals(us);
                if (key != null && !key.equals(us)) {
                    if (skipped < offset) {
                        skipped++;
                    } else if (pagedRouters.size() < pageSize) {
                        pagedRouters.add(ri);
                    } else {
                        break;
                    }
                }
                String routerVersion = ri.getOption("router.version");
                if (routerVersion != null) versions.increment(routerVersion);
                String country = _context.commSystem().getCountry(key);
                if (country != null) countries.increment(country);
                transportCount[classifyTransports(ri)]++;
            }
        } else if (!showStats) {
            RouterTallies tallies = cachedTallies(routers);
            versions = tallies.versions;
            countries = tallies.countries;
            transportCount = tallies.transportCount;
            countryTiers = tallies.countryTiers;
        }
        if (showStats) {
            renderRoutersToWriter(routers, out, isLocal, page, pageSize);
            paginate(buf, new StringBuilder("&amp;f=").append(mode), page, pageSize, hasNextPage, routers.size() - 1);
            out.append(buf);
            buf.setLength(0);
        } else {
            renderSummaryTables(buf, versions, countries, transportCount, countryTiers);
            out.append(buf);
            buf.setLength(0);
        }
        out.flush();
    }

    /**
     * <p>Renders a list of RouterInfo objects to the given Writer.
     * Uses parallel rendering for sets up to 100 routers, streams for larger sets.
     *
     * @param routers the routers to render
     * @param out where the HTML is written
     * @param isLocal true to mark the routers as local
     * @param page zero-based page index
     * @param pageSize number of routers per page
     * @throws IOException if the writer fails
     */
    public void renderRoutersToWriter(Collection<RouterInfo> routers, Writer out, boolean isLocal, int page, int pageSize) throws IOException {
        renderRoutersToWriter(routers, out, isLocal, page, pageSize, true);
    }

    /**
     * <p>Renders a list of RouterInfo objects to the given Writer.
     * Uses parallel rendering for sets up to 100 routers, streams for larger sets.
     *
     * @param routers the routers to render
     * @param out where the HTML is written
     * @param isLocal true to mark the routers as local
     * @param page zero-based page index
     * @param pageSize number of routers per page
     * @param applyPagination whether to apply pagination internally (false if list is already paginated)
     * @throws IOException if the writer fails
     */
    public void renderRoutersToWriter(Collection<RouterInfo> routers, Writer out, boolean isLocal, int page, int pageSize, boolean applyPagination) throws IOException {
        if (routers == null || routers.isEmpty()) return;

        List<RouterInfo> list = routers instanceof List ? (List<RouterInfo>) routers : new ArrayList<>(routers);
        List<RouterInfo> pageList;
        if (applyPagination) {
            int total = list.size();
            int fromIndex = page * pageSize;
            if (fromIndex >= total) {
                // Requested page is beyond available results, just return early
                return;
            }
            int toIndex = Math.min(fromIndex + pageSize, total);
            pageList = list.subList(fromIndex, toIndex);
        } else {
            pageList = list;
        }

        int maxBeforeStreaming = 100;

        if (pageList.size() <= maxBeforeStreaming) {
            out.write(renderRouterInfosInParallel(pageList, isLocal));
        } else {
            Map<String, String> rdnsLookups = precacheReverseDNSLookups(pageList);

            for (RouterInfo ri : pageList) {
                StringBuilder sb = new StringBuilder();
                renderRouterInfoSafe(sb, ri, isLocal, rdnsLookups.isEmpty() ? null : rdnsLookups);
                out.append(sb);
                out.flush();
            }
        }
    }

    /**
     * <p>Renders the summary tables (versions, bandwidth, transports, countries).
     *
     * @param buf buffer the table HTML is appended to
     * @param versions router counts keyed by the router.version option string
     * @param countries router counts keyed by two-letter country code
     * @param transportCount router counts indexed by the classifyTransports value
     * @param countryTiers per-country [X-tier, floodfill] counts
     */
    private void renderSummaryTables(StringBuilder buf, ObjectCounterUnsafe<String> versions,
                                     ObjectCounterUnsafe<String> countries, int[] transportCount,
                                     Map<String, int[]> countryTiers) {
        buf.append("<table id=netdboverview width=100%>\n<tr><th colspan=3>")
           .append(_t("Network Database Router Statistics"))
           .append("</th></tr>\n<tr><td style=vertical-align:top>");
        renderVersionsTable(buf, versions);
        buf.append("</td><td style=vertical-align:top>\n");
        renderBandwidthTiers(buf);
        renderCongestionCaps(buf);
        renderTransportsTable(buf, transportCount);
        buf.append("</td><td style=vertical-align:top>\n");
        renderCountryTable(buf, countries, countryTiers);
        buf.append("</td>\n</tr>\n</table>\n");
    }

    /**
     * <p>Renders the router versions table, highest version first, with one row per
     * version present in the router list.
     *
     * @param buf buffer the table HTML is appended to
     * @param versions router counts keyed by the router.version option string
     */
    private void renderVersionsTable(StringBuilder buf, ObjectCounterUnsafe<String> versions) {
        List<String> versionList = new ArrayList<>(versions.objects());
        if (versionList.isEmpty()) return;
        Collections.sort(versionList, Collections.reverseOrder(new VersionComparator()));
        buf.append("<table id=netdbversions>\n<thead><tr><th data-sort-default data-sort-direction=descending>").append(_t("Version"))
           .append("</th><th>")
           .append(_t("Count")).append("</th></tr></thead>\n<tbody>");
        for (String v : versionList) {
            int count = versions.count(v);
            String sanitized = DataHelper.stripHTML(v);
            buf.append("<tr><td><span class=version><a href=\"/netdb?v=").append(sanitized).append("\">")
               .append(sanitized).append("</a></span></td><td>").append(count).append("</td></tr>\n");
        }
        buf.append("</tbody>\n</table>\n");
    }

    /** <p>Symbols marking the bandwidth tiers. */
    private static final char[] BW_CAPS = {
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW12,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW32,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW64,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW128,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW256,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW512,
        FloodfillNetworkDatabaseFacade.CAPABILITY_BW_UNLIMITED
    };
    /** <p>Labels for the bandwidth tiers. */
    private static final String[] BW_LABELS = {
        "K", "L", "M", "N", "O", "P", "X"
    };
    /**
     * <p>Descriptions of the bandwidth tiers, in the same 1024-byte blocks per second
     * the bandwidth configuration and the {@code Router.MIN_BW_*} class thresholds are
     * written in. The bounds are inclusive, as the thresholds are: a router at exactly
     * 64 is in the N tier, not the one above it.
     */
    private static final String[] BW_DESCRIPTIONS = {
        _x("Under 12 KB/s"), "12 - 48 KB/s", "49 - 64 KB/s",
        "65 - 128 KB/s", "129 - 256 KB/s", "257 - 2000 KB/s", _x("Over 2000 KB/s")
    };

    /**
     * <p>Renders the bandwidth tiers table, one row per tier that has peers.
     *
     * @param buf buffer the table HTML is appended to
     */
    private void renderBandwidthTiers(StringBuilder buf) {
        String showAll = _t("Show all routers with this capability in the NetDb");
        buf.append("<table id=netdbtiers>\n<thead><tr><th data-sort-default data-sort-direction=ascending>")
           .append(_t("Bandwidth Tier")).append("</th><th>")
           .append(_t("Count")).append("</th></tr></thead>\n<tbody>");
        Map<Character, Set<Hash>> capsPeers = new HashMap<>();
        for (char cap : BW_CAPS) {
            Set<Hash> peers = _context.peerManager().getPeersByCapability(cap);
            capsPeers.put(cap, peers != null ? peers : Collections.emptySet());
        }
        for (int i = 0; i < BW_CAPS.length; i++) {
            char cap = BW_CAPS[i];
            Set<Hash> peers = capsPeers.get(cap);
            if (!peers.isEmpty()) {
                buf.append("<tr><td><a href=\"/netdb?caps=").append(BW_LABELS[i])
                   .append("\" title=\"").append(showAll).append("\"><b>")
                   .append(BW_LABELS[i]).append("</b></a>")
                   .append(_t(BW_DESCRIPTIONS[i])).append("</td><td>")
                   .append(peers.size()).append("</td></tr>\n");
            }
        }
        buf.append("</tbody>\n</table>\n");
    }

    /**
     * <p>Renders the congestion capabilities table, or nothing at all when no router
     * in the NetDb advertises one of the three congestion capabilities.
     *
     * @param buf buffer the table HTML is appended to
     */
    private void renderCongestionCaps(StringBuilder buf) {
        String showAll = _t("Show all routers with this capability in the NetDb");
        Set<Hash> moderate = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_CONGESTION_MODERATE);
        Set<Hash> severe = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_CONGESTION_SEVERE);
        Set<Hash> noTunnels = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_NO_TUNNELS);
        if ((moderate == null || moderate.isEmpty()) &&
            (severe == null || severe.isEmpty()) &&
            (noTunnels == null || noTunnels.isEmpty()))
            return;
        buf.append("<table id=netdbcongestion>\n<thead><tr><th data-sort-default data-sort-direction=ascending>")
           .append(_t("Congestion Cap")).append("</th><th>")
           .append(_t("Count")).append("</th></tr></thead>\n<tbody>");
        if (moderate != null && !moderate.isEmpty()) {
            buf.append("<tr><td><a class=isD href=\"/netdb?caps=D\" title=\"").append(showAll).append("\"><b>D</b></a>")
               .append(_t("Medium congestion / low performance")).append("</td><td>")
               .append(moderate.size()).append("</td></tr>\n");
        }
        if (severe != null && !severe.isEmpty()) {
            buf.append("<tr><td><a class=isE href=\"/netdb?caps=E\" title=\"").append(showAll).append("\"><b>E</b></a>")
               .append(_t("High congestion")).append("</td><td>")
               .append(severe.size()).append("</td></tr>\n");
        }
        if (noTunnels != null && !noTunnels.isEmpty()) {
            buf.append("<tr><td><a class=isG href=\"/netdb?caps=G\" title=\"").append(showAll).append("\"><b>G</b></a>")
               .append(_t("Rejecting all tunnel requests")).append("</td><td>")
               .append(noTunnels.size()).append("</td></tr>\n");
        }
        buf.append("</tbody>\n</table>\n");
    }

    /**
     * <p>Renders the transports table, one row per transport combination that at
     * least one router uses.
     *
     * @param buf buffer the table HTML is appended to
     * @param transportCount router counts indexed by the classifyTransports value,
     *                       so the array is as long as the transport name table
     */
    private void renderTransportsTable(StringBuilder buf, int[] transportCount) {
        buf.append("<table id=netdbtransports>\n<thead><tr><th data-sort-default data-sort-direction=ascending>")
           .append(_t("Transports")).append("</th><th>")
           .append(_t("Count")).append("</th></tr></thead>\n<tbody>");
        for (int i = 0; i < TNAMES.length; i++) {
            int count = transportCount[i];
            if (count > 0) {
                buf.append("<tr><td>").append(_t(TNAMES[i])).append("</td><td>").append(count).append("</td></tr>\n");
            }
        }
        buf.append("</tbody>\n</table>\n");
    }

    /**
     * <p>Renders the country list table with the X-tier, floodfill and total counts
     * for each country; countries whose total drops to zero are left out.
     *
     * @param buf buffer the table HTML is appended to
     * @param countries router counts keyed by two-letter country code, the local
     *                  router included; the row total subtracts that one
     * @param countryTiers per-country [X-tier, floodfill] counts; a country absent
     *                     from the map counts as zero for both columns
     */
    private void renderCountryTable(StringBuilder buf, ObjectCounterUnsafe<String> countries,
                                    Map<String, int[]> countryTiers) {
        List<String> countryList = new ArrayList<>(countries.objects());
        buf.append("<table id=netdbcountrylist>\n<thead><tr>")
           .append("<th data-sort-direction=ascending>").append(_t("Country")).append("</th>")
           .append("<th class=countX>").append(_t("X Tier")).append("</th>")
           .append("<th class=countFF>").append(_t("Floodfills")).append("</th>")
           .append("<th class=countCC data-sort-default>").append(_t("Total")).append("</th>")
           .append("</tr></thead>\n");
        if (!countryList.isEmpty()) {
            Collections.sort(countryList, new NetDbComparators.CountryComparator(_context));
            buf.append("<tbody id=cclist>\n");
            for (String country : countryList) {
                try {
                    int totalCount = Math.max(countries.count(country) - 1, 0);
                    int[] tier = countryTiers.get(country);
                    int xtier = tier != null ? tier[0] : 0;
                    int flood = tier != null ? tier[1] : 0;
                    if (totalCount <= 0) {continue;}
                    buf.append("<tr><td><a href=\"/netdb?c=").append(country).append("\">")
                       .append("<img width=20 height=15 alt=\"").append(country.toUpperCase(Locale.US)).append("\"")
                       .append(" src=\"/flags.jsp?c=").append(country).append("\" loading=lazy>")
                       .append(getTranslatedCountry(country).replace("xx", _t("Unknown"))).append("</a></td>")
                       .append("<td class=countX><a href=\"/netdb?caps=X&amp;cc=").append(country).append("\">")
                       .append(xtier).append("</a></td>")
                       .append("<td class=countFF><a href=\"/netdb?caps=f&amp;cc=").append(country).append("\">")
                       .append(flood).append("</a></td>")
                       .append("<td class=countCC>").append(totalCount).append("</td></tr>\n");
                } catch (RuntimeException e) {
                    // one untranslatable country code must not kill the summary
                    if (_log.shouldWarn())
                        _log.warn("Rendering a country row failed -> Skipping the country" +
                                  "\n* Country: " + country + Log.errorWords(e));
                }
            }
            buf.append("</tbody>\n</table>\n");
        } else {
            buf.append("<tbody><tr><td colspan=2>").append(_t("Initializing")).append("&hellip;</td></tr></tbody></table>\n");
        }
    }

    /**
     * <p>Summary tallies for the /netdb overview, all read-only once built.
     * @since 0.9.72+
     */
    private static class RouterTallies {
        /** <p>Router.version option value to count. */
        final ObjectCounterUnsafe<String> versions;
        /** <p>Country code to count. */
        final ObjectCounterUnsafe<String> countries;
        /** <p>Transport class index to count, sized for TNAMES. */
        final int[] transportCount;
        /** <p>Country code to [X-tier count, floodfill count]. */
        final Map<String, int[]> countryTiers;

        /** <p>Builds the tally of routers by category. */
        RouterTallies() {
            versions = new ObjectCounterUnsafe<>();
            countries = new ObjectCounterUnsafe<>();
            transportCount = new int[TNAMES.length];
            countryTiers = new HashMap<>();
        }
    }

/**
 * <p>How long cached overview tallies stay valid. Well under the ten second
 * /netdb auto-refresh, so it only bounds how long a hash whose country
 * resolves late stays uncounted.
 */
    private static final long TALLIES_CACHE_MS = 3 * 1000L;
    /** <p>Tally source list the cached tallies were computed from. */
    private static volatile List<RouterInfo> _cachedTalliesSource;
    /** <p>Cached tallies, valid only for {@link #_cachedTalliesSource}. */
    private static volatile RouterTallies _cachedTallies;
    /** <p>Expiry for {@link #_cachedTallies}. */
    private static volatile long _cachedTalliesUntil;

/**
 * <p>Overview tallies for the sorted router list, memoized for a few seconds.
 * <p>Counting costs a country lookup, an option read and a transport
 * classification per known router, and the sorted list is only replaced on
 * its own expiry. So the list's identity is the stamp the tallies belong
 * to, and the TTL bounds a country that resolves later.
 *
 * @param routers the sorted list from {@link NetDbRouterCache}
 * @return tallies for that list, never null
 * @since 0.9.72+
 */
    private RouterTallies cachedTallies(List<RouterInfo> routers) {
        RouterTallies cached = _cachedTallies;
        if (cached != null && routers == _cachedTalliesSource &&
            _context.clock().now() < _cachedTalliesUntil) {
            return cached;
        }
        cached = new RouterTallies();
        countFullRouterStats(routers, cached.versions, cached.countries, cached.transportCount, cached.countryTiers);
        _cachedTallies = cached;
        _cachedTalliesSource = routers;
        _cachedTalliesUntil = _context.clock().now() + TALLIES_CACHE_MS;
        return cached;
    }

    /**
     * <p>Counts the summary statistics for the /netdb overview in a single
     * pass: versions, countries, transports, and per-country X-tier /
     * floodfill totals.
     *
     * @param routers routers to tally, the local router included
     * @param versions version string to count, filled in here
     * @param countries country code to count, the local router included
     * @param transportCount transport class index to count, sized for TNAMES
     * @param countryTiers country code to [X-tier count, floodfill count]
     */
    private void countFullRouterStats(List<RouterInfo> routers, ObjectCounterUnsafe<String> versions,
                                     ObjectCounterUnsafe<String> countries, int[] transportCount,
                                     Map<String, int[]> countryTiers) {
        for (RouterInfo ri : routers) {
            Hash key = ri.getIdentity().getHash();
            String routerVersion = ri.getOption("router.version");
            if (routerVersion != null) versions.increment(routerVersion);
            String country = _context.commSystem().getCountry(key);
            if (country != null) {
                countries.increment(country);
                int[] tier = countryTiers.get(country);
                if (tier == null) {
                    tier = new int[2];
                    countryTiers.put(country, tier);
                }
                String caps = ri.getCapabilities();
                if (caps.indexOf("X") >= 0) {tier[0]++;}
                if (caps.indexOf("f") >= 0) {tier[1]++;}
            }
            transportCount[classifyTransports(ri)]++;
        }
    }

    /**
     * <p>Translated country name for the given country code.
     *
     * @param code the two-letter country code to resolve
     * @return the country name translated into the console language, or the
     *         untranslated geoIP name, which is the code itself when unknown
     * @since 0.9.9
     */
    private String getTranslatedCountry(String code) {
        String name = _context.commSystem().getCountryName(code);
        return Translate.getString(name, _context, Messages.COUNTRY_BUNDLE_NAME);
    }

    /**
     * <p>Internal class to hold reverse DNS cache entries with expiration time.
     */
    private static class CacheEntry {
        /** <p>The cached value of a display cache entry. */
        String value;
        /** <p>When the cache entry expires. */
        long expiresAt;
        /**
         * <p>Builds one display cache entry.
         *
         * @param value the value to cache
         * @param ttlMillis how long the entry stays valid
         */
        CacheEntry(String value, long ttlMillis) {
            this.value = value;
            this.expiresAt = System.currentTimeMillis() + ttlMillis;
        }
        /**
         * <p>Checks whether the entry is past its expiry.
         *
         * @return true if expired
         */
        boolean isExpired() {
            return System.currentTimeMillis() > expiresAt;
        }
    }

    /**
     * <p>Reverse DNS cache with TTL (24 hours).
     * Small cache since we rely on file-backed rdnsCache in {@link CommSystemFacadeImpl}.
     */
    private final LHMCache<String, CacheEntry> reverseLookupCache = new LHMCache<>(50);
    /** <p>Cache lifetime of 24 hours, in ms. */
    private static final long TTL_24_HOURS = 24 * 60 * (long) 60 * 1000; // 24 hours

    /**
     * <p>Cached reverse DNS hostname for the IP, or null if absent or expired.
     *
     * @param ip the address whose cached hostname is wanted
     * @return the hostname cached for the IP, or null if it was never cached or
     *         the 24-hour entry has expired
     */
    private String getCachedReverseDNS(String ip) {
        CacheEntry entry = reverseLookupCache.get(ip);
        if (entry != null && !entry.isExpired()) {
            return entry.value;
        } else {
            reverseLookupCache.remove(ip); // Clean up
            return null;
        }
    }

    /**
     * <p>Caches a reverse DNS result for 24 hours. A result that repeats the IP or
     * is the literal "unknown" is not worth caching and is dropped.
     *
     * @param ip the address the hostname was resolved for
     * @param hostname the hostname to store, ignored when null, equal to ip, or
     *                 "unknown"
     */
    private void putCachedReverseDNS(String ip, String hostname) {
        if (hostname != null && !hostname.equals(ip) && !hostname.equals("unknown")) {
            reverseLookupCache.put(ip, new CacheEntry(hostname, TTL_24_HOURS));
        }
    }

    /**
     * <p>Renders a single RouterInfo as HTML.
     *
     * @param buf buffer the router HTML is appended to
     * @param routerInfo the router to render
     * @param isLocalRouter true if this is the local router
     */
    private void renderRouterInfo(StringBuilder buf, RouterInfo routerInfo, boolean isLocalRouter) {
        renderRouterInfo(buf, routerInfo, isLocalRouter, null);
    }

    /**
     * <p>Renders a single RouterInfo as HTML with optional pre-resolved reverse DNS lookups.
     *
     * @param buf buffer the router HTML is appended to
     * @param routerInfo the router to render
     * @param isLocalRouter true if this is the local router
     * @param rdnsLookups map of IP to hostname for reverse DNS, may be null
     */
    private void renderRouterInfo(StringBuilder buf, RouterInfo routerInfo, boolean isLocalRouter, Map<String, String> rdnsLookups) {
        RouterIdentity identity = routerInfo.getIdentity();
        Hash routerHash = routerInfo.getHash();
        String routerHashBase64 = routerHash.toBase64();
        String family = routerInfo.getOption("family");
        // one tier walk per row, not one per attribute — each walk takes the
        // ProfileOrganizer read lock three times
        int tierIndex = profileTierIndex(routerHash, _context.routerHash(), _organizer);
        String profileTier = peerProfileTier(tierIndex, true);
        String profileTierClass = peerProfileTier(tierIndex, false);
        String caps = DataHelper.stripHTML(routerInfo.getCapabilities());
        boolean hasD = false;
        boolean hasE = false;
        boolean hasG = false;
        boolean isReachable = false;
        boolean isUnreachable = false;
        boolean isFF = false;
        for (int i = 0; i < caps.length(); i++) {
            char c = caps.charAt(i);
            if (c == 'f') isFF = true;
            if (c == 'D') hasD = true;
            else if (c == 'E') hasE = true;
            else if (c == 'G') hasG = true;
            else if (c == 'R') isReachable = true;
            else if (c == 'U') isUnreachable = true;
        }
        buf.append("<table class=netdbentry>\n<thead><tr>");
        if (isLocalRouter) {
            buf.append("<th id=us><b id=our-info>").append(_t("Our info")).append(":</b><th><code>").append(routerHashBase64)
               .append("</code></th><th id=netdb_ourinfo>");
        } else {
            buf.append("<th class=\"router").append(isFF ? " isFF" : "").append(' ').append(profileTierClass).append("\" title=\"")
               .append(isFF ? _t("Floodfill") : _t("Router")).append(" - ").append(profileTier).append("\"><b>")
               .append(_t("Router")).append(":</b><th><code>").append(routerHashBase64).append("</code></th><th>");
        }
        if (_context.banlist().isBanlisted(routerHash)) {
            buf.append("<a class=banlisted href=\"/profiles?show=banned\" title=\"").append(_t("Router is banlisted")).append("\">Banned</a> ");
        }
        boolean isJavaI2PVariant = false;
        boolean isI2PdVariant = false;
        // one capability read per row, not one per address — getCapabilities()
        // rebuilds the capability string from the RouterInfo properties each call
        boolean reachable = !isUnreachable(routerInfo);
        for (RouterAddress address : routerInfo.getAddresses()) {
            String transportStyle = address.getTransportStyle();
            int cost = address.getCost();
            if ((transportStyle.startsWith("SSU") && cost == 5) || (transportStyle.startsWith("NTCP") && cost == 14) && reachable) {
                isJavaI2PVariant = true;
                break;
            } else if ((transportStyle.startsWith("SSU") && cost == 3) || (transportStyle.startsWith("NTCP") && cost == 8) && reachable) {
                isI2PdVariant = true;
            }
        }
        if (isJavaI2PVariant) {
            buf.append("<span class=javai2p title=\"").append(_t("Java I2P variant")).append("\"></span> ");
        } else if (isI2PdVariant) {
            buf.append("<span class=i2pd title=\"").append(_t("I2Pd variant")).append("\"></span> ");
        }
        if (identity.isCompressible()) {
            buf.append("<span class=compressible title=\"").append(_t("RouterInfo is compressible")).append("\"></span> ");
        }
        String processedCapsStr = CapabilitiesRenderer.linkify(caps, CapabilitiesRenderer.CAP_REPLACEMENTS);
        char tier = hasD ? 'D' : hasE ? 'E' : hasG ? 'G' : '\0';
        if (tier != 0) {
            processedCapsStr = CapabilitiesRenderer.applyTierState(processedCapsStr, tier,
                    isReachable ? 'R' : isUnreachable ? 'U' : '\0', false);
            processedCapsStr = processedCapsStr.replace("class=\"tier\"", "class=\"tier is" + tier + "\"");
        }
        processedCapsStr = processedCapsStr.replace("\"><span", capTooltip());
        buf.append(processedCapsStr);

        String version = DataHelper.stripHTML(routerInfo.getVersion());
        // resolved once per row and reused below — the accessor takes a router-wide lock
        FamilyKeyCrypto familyKeyCrypto = family != null ? _context.router().getFamilyKeyCrypto() : null;

        buf.append("&nbsp;<a href=\"/netdb?v=").append(version).append("\">")
           .append("<span class=version title=\"").append(_t("Show all routers with this version in the NetDb"))
           .append("\">").append(version).append("</span></a>");
        if (!isLocalRouter) {
            buf.append("<span class=netdb_header>");
            if (family != null) {
                buf.append("<a class=\"familysearch");
                if (familyKeyCrypto != null) {
                    buf.append(" verified");
                }
                buf.append("\" href=\"/netdb?fam=").append(DataHelper.stripHTML(family))
                   .append("\" title=\"").append(_t("Show all members of the {0} family in NetDb", DataHelper.stripHTML(family)))
                   .append("\">").append(_t("Family")).append("</a>");
            }
            PeerProfile profile = _context.profileOrganizer().getProfileNonblocking(routerHash);
            if (profile != null) {
                buf.append("<a class=viewprofile href=\"/viewprofile?peer=").append(routerHashBase64).append("\" title=\"")
                   .append(_t("View profile")).append("\">").append(_t("Profile")).append("</a>");
            }
            buf.append("<a class=configpeer href=\"/configpeer?peer=").append(routerHashBase64)
               .append("\" title=\"").append(_t("Configure peer"))
               .append("\">").append(_t("Edit")).append("</a>")
               .append(_context.commSystem().renderPeerFlag(routerHash)).append("</span>");
        } else {
            long memoryUsedMegabytes = memoryUsedMB();
            buf.append("&nbsp;<span id=netdb_ram><b>").append(_t("Memory usage")).append(":</b> ").append(memoryUsedMegabytes).append("M</span>");
        }
        buf.append("</th></tr></thead>\n<tbody>\n<tr>");

        now = _context.clock().now();
        long published = routerInfo.getPublished();
        long age = now - published;

        if (isLocalRouter && _context.router().isHidden()) {
            buf.append("<td><b>").append(_t("Hidden")).append(", ").append(_t("Updated")).append(":</b></td>")
               .append("<td><span class=netdb_info>")
               .append(agoMemo(DataHelper.formatDuration2(age)))
               .append("</span>&nbsp;&nbsp;");
        } else if (age > 0) {
            buf.append("<td><b>").append(_t("Published")).append(":</b></td><td><span class=netdb_info>")
               .append(agoMemo(DataHelper.formatDuration2(age)))
               .append("</span>&nbsp;&nbsp;");

            String primaryAddress = Addresses.toString(CommSystemFacadeImpl.getValidIP(routerInfo));
            String capsStr = processedCapsStr;
            boolean isUnreachableFlag = capsStr.contains("U") || capsStr.contains("H");

            if (_context.router().getUptime() > 30 * 1000 && !isUnreachableFlag && primaryAddress != null) {
                String canonicalHostname = null;
                if (rdnsLookups != null) {
                    canonicalHostname = rdnsLookups.get(primaryAddress);
                }
                if (canonicalHostname == null) {
                    canonicalHostname = getCachedReverseDNS(primaryAddress);
                }
                if (canonicalHostname == null) {
                    canonicalHostname = _context.commSystem().getLocalHostName(primaryAddress);
                    if (canonicalHostname != null && !canonicalHostname.equals(primaryAddress) && !canonicalHostname.equals("unknown")) {
                        putCachedReverseDNS(primaryAddress, canonicalHostname);
                    }
                }
                if (canonicalHostname != null && !canonicalHostname.equals(primaryAddress) && !canonicalHostname.equals("unknown")) {
                    buf.append("<span class=netdb_info><b>").append(_t("Host"));
                    buf.append(":</b> <span class=rdns>").append(DataHelper.escapeHTML(canonicalHostname)).append("</span></span>&nbsp;&nbsp;");
                }
            } else if (_context.router().getUptime() > 30 * 1000 && (isUnreachableFlag || primaryAddress == null)) {
                byte[] ipAddress = TransportImpl.getIP(routerHash);
                if (ipAddress != null) {
                    _context.commSystem().queueLookup(ipAddress);
                    String directAddressString = Addresses.toString(ipAddress);
                    buf.append("<span class=netdb_info><b>").append(_t("IP Address")).append(" (")
                       .append(_t("direct")).append("):</b> <span class=rdns>").append(DataHelper.escapeHTML(directAddressString))
                       .append("</span></span>&nbsp;&nbsp;");
                    String canonicalHostname = _context.commSystem().getLocalHostName(directAddressString);
                    if (canonicalHostname != null && !canonicalHostname.equals(directAddressString) && !_t("unknown").equals(canonicalHostname)) {
                        putCachedReverseDNS(directAddressString, canonicalHostname);
                        buf.append("<span class=netdb_info><b>").append(_t("Host"));
                        buf.append(":</b> <span class=rdns>").append(DataHelper.escapeHTML(canonicalHostname)).append("</span></span>&nbsp;&nbsp;");
                    }
                }
            }
        } else {
            buf.append("<td><b>").append(_t("Published")).append("</td><td>:</b> in ")
               .append(DataHelper.formatDuration2(0 - age)).append("<span class=netdb_info>???</span>&nbsp;&nbsp;");
        }
        if (family != null) {
            buf.append("<span class=\"netdb_family\"><b>").append(_t("Family"))
               .append(":</b> <span class=familyname>").append(DataHelper.stripHTML(family));
            if (familyKeyCrypto != null) {
                buf.append(" <span class=verified title=\"")
                   .append(_t("Verified family (signing certificate is installed and valid)"))
                   .append("\">[").append(_t("Verified")).append("]</span>");
            }
            buf.append("</span></span>");
        }
        buf.append("</td><td class=keys>");
        // unknown key types report as null from getType(); RIs with exotic crypto must render, not throw
        net.i2p.crypto.SigType sigType = identity.getSigningPublicKey().getType();
        String sigTypeName = sigType != null ? sigType.toString() : _t("Unknown");
        net.i2p.crypto.EncType encType = identity.getPublicKey().getType();
        String encTypeName = encType != null ? encType.toString() : _t("Unknown");

        buf.append("<span class=signingkey title=\"")
           .append(_t("Show all routers with this signature type in the NetDb"))
           .append("\"><a class=keysearch href=\"/netdb?type=")
           .append(sigTypeName)
           .append("\">").append(sigTypeName)
           .append("</a></span>&nbsp;<span class=\"signingkey encryption\" title=\"")
           .append(_t("Show all routers with this encryption type in the NetDb"))
           .append("\"><a class=keysearch href=\"/netdb?etype=")
           .append(encTypeName)
           .append("\">").append(encTypeName)
           .append("</a></span></td></tr>\n");
        if (!isUnreachable) {
            Collection<RouterAddress> addresses = routerInfo.getAddresses();
            if (addresses != null && !addresses.isEmpty()) {
                byte[] ipAddress = TransportImpl.getIP(routerHash);
                if (ipAddress != null) {
                    _context.commSystem().queueLookup(ipAddress);
                }

                List<RouterAddress> listAddresses = new ArrayList<>(addresses);
                if (listAddresses.size() > 1) {
                    listAddresses.sort(new NetDbComparators.RAComparator());
                }

                int introducerTagCount = 0;

                // Flag to determine if any address has displayable content
                boolean hasDisplayableAddress = false;
                StringBuilder addressList = new StringBuilder();

                for (RouterAddress address : listAddresses) {
                    String transportStyle = address.getTransportStyle();
                    Map<Object, Object> optionsMap = address.getOptionsMap();
                    StringBuilder details = new StringBuilder();
                    String host = null;
                    String port = null;
                    String mtu = null;

                    for (Map.Entry<Object, Object> entry : optionsMap.entrySet()) {
                        String key = (String) entry.getKey();
                        String value = (String) entry.getValue();
                        if (key.equalsIgnoreCase("host")) { host = value; }
                        else if (key.equalsIgnoreCase("port")) { port = value; }
                        else if (key.equalsIgnoreCase("mtu")) { mtu = value; }
                    }

                    if (host != null || port != null) {
                        hasDisplayableAddress = true;

                        if (host != null) {
                            details.append("<span class=\"netdb_info host\">")
                                   .append("<a title=\"")
                                   .append(_t("Show all routers with this address in the NetDb"))
                                   .append("\" ");
                            if (host.contains(":")) {
                                details.append("href=\"/netdb?ipv6=")
                                       .append(host.length() > 8 ? host.substring(0, 4) : host);
                            } else {
                                details.append("href=\"/netdb?ip=").append(host);
                            }
                            details.append("\">").append(host).append("</a></span><span class=colon>:</span>");
                        }

                        if (port != null) {
                            details.append("<span class=\"netdb_info port\">")
                                   .append("<a title=\"")
                                   .append(_t("Show all routers with this port in the NetDb"))
                                   .append("\" href=\"/netdb?port=").append(port)
                                   .append("\">").append(port).append("</a></span>");
                        }

                        if (mtu != null) {
                            details.append("&nbsp;<span class=\"netdb_info mtu\" hidden><span title=\"")
                                   .append(_t("Maximum Transmission Unit"))
                                   .append("\">MTU</span>")
                                   .append("<a title=\"")
                                   .append(_t("Show all routers with this MTU in the NetDb"))
                                   .append("\" href=\"/netdb?mtu=").append(mtu)
                                   .append("\">").append(mtu).append("</a></span>");
                        }

                        if (details.length() > 0) {
                            addressList.append("<li><b class=netdb_transport>")
                                       .append(transportStyle.replace("2", ""))
                                       .append("</b> ")
                                       .append(details)
                                       .append("</li>");
                        }
                    }
                }

                // Only append the row if at least one address has displayable info
                if (hasDisplayableAddress) {
                    buf.append("<tr><td><b>")
                       .append(_t("Addresses"))
                       .append(":</b></td><td colspan=2 class=netdb_addresses><ul>")
                       .append(addressList)
                       .append("</ul></td></tr>");
                }
            }
        } else {
            buf.append("<tr><td><b>").append(_t("Introducers")).append(":</b></td><td colspan=2 class=netdb_introducers><ul>");

            Collection<RouterAddress> addresses = routerInfo.getAddresses();
            List<RouterAddress> listAddresses = new ArrayList<>(addresses);
            for (RouterAddress address : listAddresses) {
                if (address == null) continue;
                Map<Object, Object> optionsMap = address.getOptionsMap();
                for (Map.Entry<Object, Object> entry : optionsMap.entrySet()) {
                    String key = (String) entry.getKey();
                    String value = (String) entry.getValue();
                    if (key != null && key.startsWith("ih")) {
                        // option value is attacker-controlled base64; getHash
                        // returns null for malformed values
                        Hash ihost = ConvertToHash.getHash(value);
                        if (ihost != null) {
                            buf.append(_context.commSystem().renderPeerHTML(ihost, true));
                        }
                    }
                }
            }
            buf.append("</ul></td></tr>\n");
        }
        List<String> statsLines = new ArrayList<>();
        Map<Object, Object> optionsMap = routerInfo.getOptionsMap();
        String networkId = "2";
        if (isLocalRouter) {
            for (Map.Entry<Object, Object> entry : optionsMap.entrySet()) {
                String key = (String) entry.getKey();
                if ("netId".equals(key)) {
                    networkId = DataHelper.stripHTML((String) entry.getValue());
                } else if ("knownLeaseSets".equals(key)) {
                    continue;
                }
            }
        }
        Set<String> skipKeys = new HashSet<>(Arrays.asList("netId", "knownLeaseSets", "knownRouters", "family", "version"));
        List<String> ignoredStats = Arrays.asList(
            "family.key", "family.sig",
            "tunnel.buildExploratoryExpire.60m", "tunnel.buildExploratoryReject.60m", "tunnel.buildExploratorySuccess.60m",
            "tunnel.buildClientExpire.60m", "tunnel.buildClientReject.60m", "tunnel.buildClientSuccess.60m",
            "tunnel.participatingTunnels.60m", "tunnel.participatingTunnels.60s",
            "stat_bandwidthSendBps.60m", "stat_bandwidthReceiveBps.60m"
        );
        for (Map.Entry<Object, Object> entry : optionsMap.entrySet()) {
            String key = (String) entry.getKey();
            String lowerKey = key.toLowerCase(Locale.US);
            if (skipKeys.contains(key) ||
                lowerKey.contains("caps") ||
                lowerKey.contains("version") ||
                lowerKey.startsWith("family") ||
                lowerKey.startsWith("tunnel.") ||
                lowerKey.startsWith("stat_") ||
                ignoredStats.contains(key)) {
                continue;
            }
            String value = (String) entry.getValue();
            String label = _t(DataHelper.stripHTML(key).replace("netdb.", "").replace("known", ""));
            String formattedValue = DataHelper.stripHTML(value).replace(";", " <span class=\"bullet\">&bull;</span> ");
            statsLines.add("<li><b>" + label + ":</b> " + formattedValue + "</li>");
        }
        if (isLocalRouter) {
            statsLines.add("<li><b>" + _t("Network Id") + ":</b> " + networkId + "</li>");
        } else {
            PeerProfile profile = _context.profileOrganizer().getProfileNonblocking(routerHash);
            if (profile != null) {
                long firstHeard = profile.getFirstHeardAbout();
                long lastHeard = profile.getLastHeardAbout();
                long lastFrom = profile.getLastHeardFrom();
                if (firstHeard > 0) {
                    statsLines.add("<li><b>" + _t("First heard about") + ":</b> " +
                        _t("{0} ago", DataHelper.formatDuration2(now - firstHeard)) + "</li>");
                }
                if (lastHeard > 0) {
                    statsLines.add("<li><b>" + _t("Last heard about") + ":</b> " +
                        _t("{0} ago", DataHelper.formatDuration2(now - lastHeard)) + "</li>");
                }
                if (lastFrom > 0) {
                    statsLines.add("<li><b>" + _t("Last heard from") + ":</b> " +
                        _t("{0} ago", DataHelper.formatDuration2(now - lastFrom)) + "</li>");
                }
            }
        }
        if (!statsLines.isEmpty()) {
            buf.append("<tr><td><b>").append(isLocalRouter ? _t("Info") : _t("Stats"))
               .append(":</b></td><td colspan=2>\n<ul class=netdbStats>\n");
            for (String line : statsLines) {buf.append(line).append('\n');}
            buf.append("</ul></td></tr>\n");
        }
        buf.append("</tbody>\n</table>\n");
    }

    /**
     * <p>Renders a single RouterInfo, isolating any failure to this one entry.
     * <p>The netdb listing streams progressively, so an exception escaping a
     * single render would truncate the rest of the page with no way to re-render.
     *
     * @param sb buffer the router HTML is appended to
     * @param ri the router to render
     * @param isLocalRouter true if this is the local router
     * @param rdnsLookups map of IP to hostname for reverse DNS, may be null
     */
    private void renderRouterInfoSafe(StringBuilder sb, RouterInfo ri, boolean isLocalRouter,
                                      Map<String, String> rdnsLookups) {
        try {
            if (rdnsLookups != null) {
                renderRouterInfo(sb, ri, isLocalRouter, rdnsLookups);
            } else {
                renderRouterInfo(sb, ri, isLocalRouter);
            }
        } catch (Throwable t) {
            if (_log.shouldWarn())
                _log.warn("Rendering a RouterInfo failed -> Leaving a placeholder in the page" +
                          "\n* Router: [" + ri.getHash().toShortBase64() + ']' + Log.errorWords(t));
            sb.append("<!-- error rendering ").append(ri.getHash().toBase64()).append(" -->\n");
        }
    }

    /**
     * <p>Renders multiple RouterInfo objects in parallel, in ordered chunks
     * of BATCH_SIZE. Falls back to synchronous rendering when the set is
     * larger than one batch, to bound peak memory.
     *
     * @param routerInfos collection of routers to render
     * @param isLocalRouter true if rendering the local router
     * @return the rendered HTML for every router, in input order
     */
    public String renderRouterInfosInParallel(Collection<RouterInfo> routerInfos, boolean isLocalRouter) {
        if (routerInfos.size() > BATCH_SIZE) {
            // Fallback: render synchronously in small chunks to avoid OOM
            StringBuilder sb = new StringBuilder();
            List<RouterInfo> list = new ArrayList<>(routerInfos);
            for (int i = 0; i < list.size(); i += BATCH_SIZE) {
                int end = Math.min(i + BATCH_SIZE, list.size());
                for (int j = i; j < end; j++) {
                    renderRouterInfoSafe(sb, list.get(j), isLocalRouter, null);
                }
            }
            return sb.toString();
        }

        ExecutorService executor = RENDER_POOL;
        int chunkSize = BATCH_SIZE;
        List<RouterInfo> list = new ArrayList<>(routerInfos);
        StringBuilder fullHtml = new StringBuilder();
        for (int start = 0; start < list.size(); start += chunkSize) {
            int end = Math.min(start + chunkSize, list.size());
            List<RouterInfo> chunk = list.subList(start, end);
            List<CompletableFuture<StringBuilder>> futures = new ArrayList<>();
            for (RouterInfo routerInfo : chunk) {
                futures.add(
                    CompletableFuture.supplyAsync(() -> {
                        StringBuilder buffer = new StringBuilder();
                        renderRouterInfoSafe(buffer, routerInfo, isLocalRouter, null);
                        return buffer;
                    }, executor)
                );
            }
            for (CompletableFuture<StringBuilder> future : futures) {
                try {
                    fullHtml.append(future.get(RENDER_TASK_TIMEOUT, TimeUnit.MILLISECONDS));
                } catch (TimeoutException te) {
                    future.cancel(true);
                    if (_log.shouldWarn()) {
                        _log.warn("Timed out waiting for netdb render task after " +
                                  RENDER_TASK_TIMEOUT + "ms");
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    if (_log.shouldWarn())
                        _log.warn("Waiting for a netdb render task failed -> Skipping its part of the page" +
                                  Log.errorWords(e));
                }
            }
        }
        return fullHtml.toString();
    }

    /** <p>Filter bit for SSU routers. */
    private static final int SSU = 1;
    /** <p>Filter bit for SSU introducers. */
    private static final int SSUI = 2;
    /** <p>Filter bit for NTCP routers. */
    private static final int NTCP = 4;
    /** <p>Filter bit for IPv6 routers. */
    private static final int IPV6 = 8;
    /** <p>Display names of the transport filter bits. */
    private static final String[] TNAMES = { _x("Hidden or starting up"), _x("SSU"), _x("SSU with Introducers"), "",
                                             _x("NTCP"), _x("NTCP &amp; SSU"), _x("NTCP &amp; SSU with Introducers"), "",
                                             "", _x("SSU [IPv6]"), _x("SSU [IPv6 Only] with Introducers"), _x("SSU [IPv6] with Introducers"),
                                             _x("NTCP [IPv6]"), _x("NTCP [IPv6] &amp; SSU"), _x("NTCP &amp; SSU with Introducers [IPv6 Only]"),
                                             _x("NTCP [IPv6] &amp; SSU with Introducers")
                                           };

    /**
     * <p>Classifies router transports into bit flags.
     *
     * @param info the router whose transport addresses and their options are read
     * @return an index into the transport name table for the router's addresses,
     *         or 0 when no transport was recognised
     */
    private static int classifyTransports(RouterInfo info) {
        int rv = 0;
        for (RouterAddress addr : info.getAddresses()) {
            String style = addr.getTransportStyle();
            if (style.equals("NTCP2") || style.equals("NTCP")) {rv |= NTCP;}
            else if (style.equals("SSU") || style.equals("SSU2")) {
                if (addr.getOption("itag0") != null) {rv |= SSUI;}
                else {rv |= SSU;}
            }
            String host = addr.getHost();
            if (host != null && host.contains(":")) {rv |= IPV6;}
            else {
                String caps = addr.getOption("caps");
                if (caps != null && caps.contains("6")) {rv |= IPV6;}
            }
        }
        if (rv == 3) {rv = 2;}
        else if (rv == 7) {rv = 6;}
        else if (rv == 8) {rv = 0;}
        return rv;
    }

    /** <p>Tier index for the local router, the first tier checked. @since 0.9.72+ */
    static final int TIER_LOCAL = 0;

    /** <p>Tier index for a peer in the fast tier. @since 0.9.72+ */
    static final int TIER_FAST = 1;

    /** <p>Tier index for a peer in the high capacity tier. @since 0.9.72+ */
    static final int TIER_HIGH_CAP = 2;

    /** <p>Tier index for a peer in the well integrated tier. @since 0.9.72+ */
    static final int TIER_INTEGRATED = 3;

    /** <p>Tier index for a peer in no tier at all, the fallback. @since 0.9.72+ */
    static final int TIER_STANDARD = 4;

    /**
     * <p>Peer profile tier index, in the order the tiers are checked. Resolving it
     * once per rendered row, instead of once per attribute of the row, is what
     * keeps a netdb page from taking the ProfileOrganizer read lock three times
     * per router.
     *
     * @param peer the router hash whose tier is sought, null yields the local tier
     * @param localHash our own router hash, compared against peer
     * @param organizer the profile organizer holding the tier membership sets
     * @return one of the {@code TIER_*} constants above
     * @since 0.9.72+
     */
    static int profileTierIndex(Hash peer, Hash localHash, ProfileOrganizer organizer) {
        if (peer == null || peer.equals(localHash)) {return TIER_LOCAL;}
        if (organizer.isFast(peer)) {return TIER_FAST;}
        if (organizer.isHighCapacity(peer)) {return TIER_HIGH_CAP;}
        if (organizer.isWellIntegrated(peer)) {return TIER_INTEGRATED;}
        return TIER_STANDARD;
    }

    /**
     * <p>Peer profile tier name or CSS class for a tier index.
     *
     * @param tierIndex the tier from {@link #profileTierIndex}
     * @param fullname if true, return full name; else CSS class
     * @return the tier name or class
     * @since 0.9.72+
     */
    private String peerProfileTier(int tierIndex, boolean fullname) {
        switch (tierIndex) {
            case TIER_LOCAL:      return fullname ? _t("Local") : "isLocal";
            case TIER_FAST:       return fullname ? _t("Fast Tier") : "isFast";
            case TIER_HIGH_CAP:   return fullname ? _t("High Capacity Tier") : "isHighCap";
            case TIER_INTEGRATED: return fullname ? _t("Integrated Tier") : "isIntegrated";
            default:              return fullname ? _t("Standard Tier") : "isStandard";
        }
    }

    /**
     * <p>Translate a string via the router console messages bundle.
     *
     * @param s the string to look up in the bundle
     * @return the translated string, or s itself when no translation exists
     */
    private String _t(String s) {return Messages.getString(s, _context);}
    /**
     * <p>Mark a string for translation extraction, a no-op at runtime.
     *
     * @param s the string to mark for extraction
     * @return the same string, unchanged, ready for the extractor to find it
     */
    private static final String _x(String s) {return s;}

    /**
     * <p>Translate a string with a parameter via the router console messages bundle.
     *
     * @param s string to be translated containing {0}
     * @param o parameter, not translated
     * @return translated string
     */
    private String _t(String s, Object o) {return Messages.getString(s, o, _context);}

    /**
     * <p>Translate and memoize "{0} ago" for one rendered row.
     *
     * @param duration the age, already run through {@link DataHelper#formatDuration2}
     * @return the localized "&lt;duration&gt; ago"
     * @see AgoMemo
     */
    private String agoMemo(String duration) {
        return _agoMemo.ago(duration, Translate.getLanguage(_context), _agoFormat);
    }

  /**
   * <p>Resident memory in whole megabytes, for the local row's "Memory usage" cell.
   * <p>Memoized because {@code renderRoutersToWriter} hands every row in a list
   * the same isLocal flag, so this would otherwise run once per row rather than
   * once per page. The rate itself averages over a minute, longer than any
   * render.
   *
   * @return megabytes of memory in use, 0 if the stat is not registered yet
   */
    private long memoryUsedMB() {
        RateStat stat = _context.statManager().getRate("router.memoryUsed");
        Rate rate = (stat != null) ? stat.getRate(RateConstants.ONE_MINUTE) : null;
        if (rate == null) {return 0;}
        long cached = _memoryUsedMB;
        if (cached >= 0 && _memoryUsedValid) {return cached;}
        long bytes = (long) rate.getAvgOrLifetimeAvg();
        cached = bytes / (1024 * 1024);
        _memoryUsedMB = cached;
        _memoryUsedValid = true;
        return cached;
    }

  /**
   * <p>The capability link tooltip, resolved once per render pass. The value
   * depends only on the UI language and a renderer is created per request, so
   * the memo cannot go stale within a pass.
   *
   * @return the tooltip suffix inserted before each capability link's span
   */
    private String capTooltip() {
        String cached = _capTooltip;
        if (cached == null) {
            cached = CapabilitiesRenderer.capTooltip(_context);
            _capTooltip = cached;
        }
        return cached;
    }
}
