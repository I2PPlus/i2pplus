package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import net.i2p.stat.RateConstants;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterAddress;
import net.i2p.router.transport.TransportImpl;
import net.i2p.kademlia.KBucketSet;
import net.i2p.kademlia.SelectionCollector;
import net.i2p.kademlia.XORComparator;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.router.Router;
import net.i2p.router.peermanager.DBHistory;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.router.util.RandomIterator;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;

/**
 * <p>This is where we implement semi-Kademlia with the floodfills, by selecting
 * floodfills closest to a given key for searches and stores.
 * <p>
 * Warning - most methods taking a key as an argument require the routing key,
 * not the original key.
 */
public class FloodfillPeerSelector extends PeerSelector {

    /** <p>Records why floodfills were banned. */
    private BanLogger _banLogger;

    /**
     * <p>Peer hashes named in one debug list before the "more" tail, two lines of
     * eight. The candidate set is bounded only by the netdb, so an uncapped
     * list would emit a line of unbounded length.
     */
    private static final int MAX_LOGGED_PEERS = 16;

    /** <p>Rate periods for the two rotation counters. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Counts the floodfills one selection rotated away from because it had
     * asked them a moment ago. Package-visible so the test can name exactly what
     * the selection writes.
     */
    static final String STAT_ROTATED_OUT = "netDb.floodfillRotatedOut";

    /**
     * <p>Counts the rotated floodfills the same selection had to ask anyway,
     * because nothing fresher filled its slots.
     */
    static final String STAT_REASKED = "netDb.floodfillReasked";

    /** <p>The floodfill's own database facade. */
    private final KademliaNetworkDatabaseFacade _facade;

    /** <p>Context the cached config values were read from. */
    private static volatile RouterContext _cfgCtx;
    /** <p>When the config values were last refreshed. */
    private static volatile long _cfgRefreshed;
    /** <p>Cached ban setting for unresponsive floodfills. */
    private static volatile boolean _cachedEnableUnresponsiveFloodfillBan;
    /** <p>Interval between config refreshes. */
    private static final long CONFIG_REFRESH_MS = 30 * 1000L;
    /** <p>Rate stat slots for the failed lookups. */
    private final RateStat[] _failedLookupRateStatSlot = new RateStat[1];
    /** <p>Rate stat slots for the test success times. */
    private final RateStat[] _testSuccessTimeStatSlot = new RateStat[1];
    /** <p>When the last "nobody to ask" WARN was logged. */
    private volatile long _lastEmptySelectionWarn;

    /**
     * <p>Refresh the cached configuration from properties at most once per
     * CONFIG_REFRESH_MS, or immediately when the context changes.
     * Benign race: duplicate refreshes are idempotent writes.
     *
     * @param ctx the router context supplying the clock and properties
     */
    private static void refreshConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (_cfgCtx == ctx && now - _cfgRefreshed < CONFIG_REFRESH_MS)
            return;
        _cachedEnableUnresponsiveFloodfillBan = ctx.getProperty("router.banlist.enableUnresponsiveFloodfillBan", false);
        _cfgCtx = ctx;
        _cfgRefreshed = now;
    }

    /**
     * <p>Reads the unresponsive floodfill ban setting.
     *
     * @param ctx the context to read the config from
     * @return true to ban unresponsive floodfills
     */
    private static boolean getEnableUnresponsiveFloodfillBan(RouterContext ctx) {
        refreshConfig(ctx);
        return _cachedEnableUnresponsiveFloodfillBan;
    }

    /**
     * <p>Get the RateStat handle, caching it in the slot for subsequent calls.
     * Null is not cached, the stat may register later.
     *
     * @param slot one-element array holding the cached stat between calls
     * @param name full stat name, e.g. "peer.failedLookupRate"
     * @return the registered stat, or null while it does not exist yet
     */
    private RateStat getRateStat(RateStat[] slot, String name) {
        RateStat rs = slot[0];
        if (rs == null) {
            rs = _context.statManager().getRate(name);
            if (rs != null) slot[0] = rs;
        }
        return rs;
    }

    /**
     * <p>Binds the facade and prepares the ban logger.
     * @param ctx the router context
     * @param facade the network database to select peers from
     */
    public FloodfillPeerSelector(RouterContext ctx, KademliaNetworkDatabaseFacade facade) {
        super(ctx);
        _facade = facade;
        _banLogger = BanLogger.get(ctx);
        createRotationStats(ctx.statManager(), RATES);
    }

    /**
     * <p>Register the two counters the rotation tier reports, so the names the
     * selection writes exist to be written to.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when the stat was never created, so a counter added
     * without its registration counts nothing while looking like a working one.
     * Both rotation counters did exactly that from the commit that added them
     * until this registration: neither name reached the stats page, and the
     * starvation question the tier was sized against - how many floodfills a
     * selection held back, and how many it gave back - stayed unmeasured.
     * Registering here, beside the code that writes them, keeps a name and its
     * counter from drifting apart again.
     *
     * @param stats the manager to register against
     * @param periods the rate periods to keep, the short-term set in production
     * @since 0.9.72+
     */
    static void createRotationStats(StatManager stats, long[] periods) {
        stats.createRateStat(STAT_ROTATED_OUT,
                             "Floodfills a selection rotated away from as recently asked",
                             "NetworkDatabase", periods);
        stats.createRateStat(STAT_REASKED,
                             "Rotated floodfills a selection had to ask anyway to fill its slots",
                             "NetworkDatabase", periods);
    }

    /**
     * <p>Pick out peers with the floodfill capacity set, returning them first, but then
     * after they're complete, sort via kademlia.
     * <p>
     * Walks the kbuckets with a FloodfillSelectionCollector, which gathers floodfill
     * peers in groups (good floodfills first, then bad, then non-floodfills sorted by
     * Kademlia distance to the key).
     * <p>
     * Does not prefer the floodfill peers that are directly connected.
     * List will not include our own hash. Returns new list, may be modified.
     *
     * @param key the ROUTING key (NOT the original key)
     * @param peersToIgnore can be null
     * @return List of Hash for the peers selected
     */
    @Override
    List<Hash> selectNearestExplicit(Hash key, int maxNumRouters, Set<Hash> peersToIgnore, KBucketSet<Hash> kbuckets) {
        if (peersToIgnore == null) {peersToIgnore = Collections.singleton(_context.routerHash());}
        else {peersToIgnore.add(_context.routerHash());}
        // TODO this is very slow
        FloodfillSelectionCollector matches = new FloodfillSelectionCollector(key, peersToIgnore, maxNumRouters);
        if (kbuckets == null) {return new ArrayList<>();}
        kbuckets.getAll(matches);
        List<Hash> rv = matches.get(maxNumRouters);
        if (_log.shouldDebug()) {
            _log.debug(nearestSearchRow(key, maxNumRouters, matches.size()) +
                       PeerLogFormatter.peerList(peersToIgnore, "Ignoring", peersToIgnore.size(), MAX_LOGGED_PEERS) +
                       PeerLogFormatter.peerList(rv, "Matched", rv.size(), MAX_LOGGED_PEERS));
        }
        return rv;
    }

    /**
     * <p>The head of the debug row for one closest-peer search - what was asked for and
     * how much of the routing table was looked at. The two counts are segments rather
     * than clauses of the sentence so the key's hash tag, the one value the console log
     * viewer resolves, stays on the finding's own line at any key.
     * <p>The peer sub-lists are not part of this - {@link PeerLogFormatter#peerList} lays
     * out its own label lines, and this row is the head they hang off.
     *
     * @param key the routing key the search is centred on
     * @param requested how many peers the caller asked for
     * @param examined how many hashes in the routing table the collector looked at
     * @return the head of the row, on one line, never null
     * @since 0.9.72+
     */
    static String nearestSearchRow(Hash key, int requested, int examined) {
        return Log.packRow("Searching for peers close to [" + key.toShortBase64() + ']',
                           "Requested: " + requested, "Examined: " + examined + " hashes");
    }

    /**
     * <p>List will not include our own hash.
     * List is not sorted and not shuffled.
     * Returns new list, may be modified.
     *
     * @param kbuckets unused, retained for signature compatibility; null is accepted
     * @return all floodfills not banlisted forever.
     */
    List<Hash> selectFloodfillParticipants(KBucketSet<Hash> kbuckets) {
        Set<Hash> ignore = Collections.singleton(_context.routerHash());
        return selectFloodfillParticipants(ignore, kbuckets);
    }

    /**
     * <p>List MAY INCLUDE our own hash.
     * List is not sorted and not shuffled.
     * Returns new list, may be modified.
     *
     * @param toIgnore can be null
     * @param _kbuckets unused, retained for signature compatibility; null is accepted
     * @return all floodfills not banlisted forever and not flagged unreachable.
     */
    List<Hash> selectFloodfillParticipants(Set<Hash> toIgnore, KBucketSet<Hash> _kbuckets) {
        List<Hash> rv = buildFloodfillCandidates(toIgnore);
        for (Iterator<Hash> iter = rv.iterator(); iter.hasNext(); ) {
            if (_context.profileOrganizer().peerSendsBadReplies(iter.next())) {iter.remove();}
        }
        return rv;
    }

    /**
     * <p>Build the floodfill candidate list with only the cheap per-peer checks:
     * the exclusion set, the two banlist tiers, and the unreachable capability
     * flag. No profile is touched.
     * <p>{@link net.i2p.router.peermanager.ProfileOrganizer#peerSendsBadReplies(Hash)} is deliberately not applied here —
     * it takes ProfileOrganizer's read lock and then four synchronized Rate reads
     * per peer, which on a healthy router is ~1000 lock acquisitions and ~4000
     * Rate reads for a single exploratory lookup, nearly all of them thrown away
     * because {@link #selectFloodfillParticipantsIncludingUs} only ever walks a
     * bounded prefix of the XOR order. That path applies the predicate lazily
     * instead, which yields the identical selection.
     *
     * @param toIgnore can be null
     * @return the candidates, neither sorted nor shuffled; may be modified
     * @since 0.9.71+
     */
    private List<Hash> buildFloodfillCandidates(Set<Hash> toIgnore) {
        Set<Hash> set = _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL);
        List<Hash> rv = new ArrayList<>(set.size());
        for (Hash h : set) {
            if ((toIgnore != null && toIgnore.contains(h)) ||
                _context.banlist().isBanlisted(h) ||
                _context.banlist().isBanlistedForever(h)) {
                continue;
            }
            RouterInfo ri = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(h);
            if (ri != null && ri.getCapabilities().indexOf(Router.CAPABILITY_UNREACHABLE) >= 0) {
                continue;
            }
            rv.add(h);
        }
        return rv;
    }

    /**
     * <p>Sort the floodfills. The challenge here is to keep the good ones at the front
     * and the bad ones at the back. If they are all good or bad, searches and stores won't work well.
     * <p>
     * List will not include our own hash. Returns new list, may be modified.
     * Sorted by closest to the key if &gt; maxNumRouters, otherwise not.
     * The list is in 3 groups - sorted by routing key within each group.
     * Group 1: No store or lookup failure in a long time, and
     * lookup fail rate no more than 1.5 * average
     * Group 2: No store or lookup failure in a little while or
     * success newer than failure
     * Group 3: All others.
     *
     * @param key the ROUTING key (NOT the original key)
     * @param maxNumRouters max to return
     * @param kbuckets unused, retained for signature compatibility; null is accepted
     * @return floodfills closest to the key that are not banlisted forever
     */
    List<Hash> selectFloodfillParticipants(Hash key, int maxNumRouters, KBucketSet<Hash> kbuckets) {
        Set<Hash> ignore = Collections.singleton(_context.routerHash());
        return selectFloodfillParticipants(key, maxNumRouters, ignore, kbuckets);
    }

    /** <p>Age a no-fail floodfill counts as OK. */
    private static final int NO_FAIL_STORE_OK = 5*60*1000;
    /** <p>Age a no-fail floodfill counts as good. */
    private static final int NO_FAIL_STORE_GOOD = NO_FAIL_STORE_OK * 2;
    /** <p>This must be longer than the max streaming timeout (60s). */
    private static final int NO_FAIL_LOOKUP_OK = 70*1000;
    /** <p>Age a lookup counts as good with no failures. */
    private static final int NO_FAIL_LOOKUP_GOOD = NO_FAIL_LOOKUP_OK * 3;
    /** <p>Response time still counted as good, in ms. */
    private static final int MAX_GOOD_RESP_TIME = 2000;
    /** <p>Age after which a floodfill counts as recently heard about. */
    private static final long HEARD_AGE = 45*60*1000L;
    /**
     * <p>Grace period after router startup before enforcing HEARD_AGE.
     * After a restart, profiles may not be fully loaded yet and floodfills
     * we re-discover get temporary firstHeardAbout=now() — locking them
     * out for 45 minutes would hurt the most vulnerable moment.
     */
    private static final long STARTUP_GRACE_PERIOD = HEARD_AGE;
    /** <p>Floodfills with {@link RouterInfo} published longer ago than this are skipped. */
    private static final long MAX_RI_AGE = 3*60*60*1000L;

    /**
     * <p>See above for description
     * List will not include our own hash
     * Returns new list, may be modified.
     *
     * @param key the ROUTING key (NOT the original key)
     * @param howMany the maximum number of peers to return
     * @param toIgnore can be null
     * @param kbuckets unused, retained for signature compatibility; null is accepted
     * @return the selected peers, ordered best first, never null
     */
    List<Hash> selectFloodfillParticipants(Hash key, int howMany, Set<Hash> toIgnore, KBucketSet<Hash> kbuckets) {
        if (toIgnore == null) {toIgnore = Collections.singleton(_context.routerHash());}
        else if (!toIgnore.contains(_context.routerHash())) {
            // copy the Set so we don't confuse StoreJob
            // Synchronize on toIgnore because caller may use Collections.synchronizedSet()
            // which only synchronizes individual operations, not iteration
            Set<Hash> newIgnore;
            synchronized (toIgnore) {
                newIgnore = new HashSet<>(toIgnore.size() + 1);
                newIgnore.addAll(toIgnore);
            }
            newIgnore.add(_context.routerHash());
            toIgnore = newIgnore;
        }
        return selectFloodfillParticipantsIncludingUs(key, howMany, toIgnore, kbuckets);
    }

    /**
     * <p>Sort the floodfills by distance from the key and hand back the best of
     * the nearest ones: the GOOD tier first, then the nearest OK peers, then the
     * nearest BAD ones, then the peers the query cooldown held back. Distance
     * decides who gets asked, not quality alone, because a LeaseSet is held
     * only by the floodfills nearest the destination's own hash.
     * <p>
     * List MAY CONTAIN our own hash unless included in toIgnore
     * Returns new list, may be modified.
     *
     * @param key the ROUTING key (NOT the original key)
     * @param howMany maximum number of floodfill peers to return
     * @param toIgnore can be null
     * @param kbuckets unused, retained for signature compatibility; null is accepted
     * @return up to howMany floodfill hashes, nearest to the key first within
     *         each of the GOOD, OK and BAD tiers; shorter if too few qualify
     */
    private List<Hash> selectFloodfillParticipantsIncludingUs(Hash key, int howMany, Set<Hash> toIgnore, KBucketSet<Hash> kbuckets) {
        List<Hash> sorted = buildFloodfillCandidates(toIgnore);
        // A full sort rather than a bounded nearest prefix: the walk below
        // examines a data-dependent number of entries, so any fixed-size top-K
        // would either change which peers are selected or degenerate into this
        // sort.
        Collections.sort(sorted, new XORComparator<>(key));
        // Walk only the nearest candidates, two slots per peer the search may
        // ask. A LeaseSet is held only by the floodfills nearest the
        // destination's own hash, so a walk that runs to the end of the list
        // spends its slots on peers that cannot hold the answer: one live
        // router walked 1,673 candidates per selection, found 2 of them GOOD,
        // and filled the other 14 slots from a random sample of the 963 OK
        // ones, which is why its LeaseSet lookups reported live destinations
        // as missing.
        int limit = walkLimit(howMany, sorted.size());
        // The walk may go past the limit, but only while its slots are still open - see
        // walkSpan. Reaching the limit with nothing found is not a reason to ask nobody.
        int span = walkSpan(howMany, sorted.size());

        int found = 0;
        int unqueryable = 0;
        // Candidates nearer to the key than the one being tested that could
        // answer a lookup at all - the head the rotation may not thin out.
        int askable = 0;
        long now = _context.clock().now();
        long uptime = _context.router().getUptime();
        boolean enforceHeard = uptime > STARTUP_GRACE_PERIOD;
        double maxFailRate = computeMaxFailRate(uptime);

        // Accumulate compact same-subnet fingerprints, not per-candidate
        // MaskedIPSet string sets: peers sharing a /16, port, or family sort
        // to the same "bad" tier as before, but no heap String/Set is built
        // per candidate on the floodfill hot path.
        final int cap = limit * 3;
        Set<Long> maskedIPs = new HashSet<>(cap);
        Set<Integer> ports = new HashSet<>(cap);
        Set<String> families = new HashSet<>(Math.max(4, cap / 8));
        // Split the nearest candidates into tiers, each kept in the XOR order
        // the walk visits them in: good, ok, bad, and the peers held back by
        // the query cooldown.
        List<Hash> rv = new ArrayList<>(howMany);
        List<Hash> okff = new ArrayList<>(howMany);
        List<Hash> badff = new ArrayList<>(howMany);
        Map<Hash, Long> recentff = new HashMap<>(howMany);
        // Why the candidates went away, counted rather than logged one row
        // each: a selection walks up to two candidates per slot and the router
        // makes one of these per flood and per lookup.
        Map<FloodfillRejection, Integer> rejects = new HashMap<FloodfillRejection, Integer>(8);
        // How many candidates the walk actually looked at. The row that reports an empty
        // selection quotes the candidate list, and a reader who is told 2,000 candidates
        // were refused and then sees five reasons cannot tell that the walk stopped at
        // the nearest handful.
        int examined = 0;
        for (int i = 0; found < howMany && i < span; i++) {
            Hash entry = sorted.get(i);
            if (entry == null) {continue;} // shouldn't happen
            if (uptime < 45*1000L) {break;}
            examined++;
            long cooldownEnd = _facade.getQueryCooldownEnd(entry);
            // Skip recently-queried floodfills to spread load across concurrent
            // searches - but keep them, in case the search needs them after all.
            // The rotation never reaches the nearest peers: a LeaseSet lives
            // only on the floodfills nearest its own hash, so holding those
            // back fails a lookup for a live destination while the answer sits
            // on a peer this router refuses to ask. One live router held back
            // 211 floodfills a selection and gave back 13, and two searches for
            // the same key 8s apart queried 24 and 8 peers with zero overlap.
            if (rotateOut(cooldownEnd, askable, howMany)) {
                recentff.put(entry, cooldownEnd);
                continue;
            }
            // Deferred from the candidate build: this predicate costs a profile
            // read lock plus four synchronized Rate reads, and the loop below
            // examines only a bounded prefix of the XOR order. Applying it here
            // instead of before the ordering selects exactly the same peers —
            // the bad-reply set is disjoint from everything else the loop tests,
            // so dropping entries from a walk yields the same subsequence — while
            // costing one call per examined candidate rather than one per peer.
            if (_context.profileOrganizer().peerSendsBadReplies(entry)) {
                countReject(rejects, FloodfillRejection.BAD_REPLY_HISTORY);
                continue;
            }
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(entry);
            // A floodfill on an old version, or with a key type this router
            // cannot encrypt to, cannot hold the entry or answer a lookup for it.
            // The lookup path rejects it in sendQuery() - after the search has
            // already spent one of its candidate slots on it - so reject it here,
            // where the next-closest peer takes the slot instead of the search
            // dying one candidate short.
            if (!canAnswerLookup(info)) {
                unqueryable++;
                continue;
            }
            askable++;
            // put anybody in the same /16, port, or family at the end
            boolean sameIP = info != null && !addSameIPFingerprint(maskedIPs, ports, families, _context, entry, info, SAME_IP_MASK);
            PeerClass cls = classifyFloodfillPeer(entry, info, sameIP, now, enforceHeard, maxFailRate, rejects);
            switch (cls) {
                case GOOD:  rv.add(entry); found++; break;
                case OK:    okff.add(entry); break;
                case BAD:   badff.add(entry); break;
            }
        }
        logSelectionResults(rv, okff, badff, recentff.size(), unqueryable, rejects);
        // Each tier keeps the XOR order the walk built it in, so the slots left
        // once the GOOD peers are spent go to the nearest OK peers, and then to
        // the nearest BAD ones. Shuffling within a tier spread load across
        // floodfills and cost lookups their answers: with 2 GOOD peers out of
        // 1,673 candidates, the 14 slots left were a random draw from 963 OK
        // floodfills, and the floodfills holding a destination's LeaseSet were
        // rarely among them. The query-cooldown skip above is what spreads load.
        rv = fillTiers(rv, okff, badff, howMany);
        found = rv.size();
        // Last of all: the floodfills this router rotated away from because it
        // asked them a moment ago. Reaching them is the difference between a
        // LeaseSet lookup that succeeds and one that reports a destination
        // missing, because only the floodfills nearest the destination's own
        // hash hold it. They go back in the order they went quiet - the peer
        // asked longest ago first - so that reopening them does not turn into
        // hammering one floodfill, which a floodfill answers by blocking us.
        int reasked = 0;
        if (found < howMany) {
            for (Hash h : rotatedFallback(recentff, howMany - found)) {
                RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(h);
                if (canAnswerLookup(info)) {
                    rv.add(h);
                    found++;
                    reasked++;
                }
            }
        }
        // The facade logs the entry it could not flood to; this says where the
        // floodfills went, which is the half the facade cannot see. Rate-limited
        // because a NetDb short of usable floodfills hits it on every flood.
        if (!sorted.isEmpty() && rv.isEmpty() && _log.shouldWarn() &&
            now - _lastEmptySelectionWarn > EMPTY_WARN_INTERVAL_MS) {
            _lastEmptySelectionWarn = now;
            _log.warn(emptySelectionRow(examined, sorted.size(), span - examined,
                                        recentff.size(), unqueryable, rejects));
        }
        // The two numbers that say whether the rotation is starving lookups: how
        // many floodfills it held back from this selection, and how many it then
        // had to give back because nothing fresher could fill the slots. Held
        // back with none given back is the healthy shape; a selection that gives
        // back as many as it held back is one that has run out of floodfills it
        // has not already beaten on, which is what a flat one-minute cooldown
        // did at several LeaseSet searches a second.
        if (!recentff.isEmpty()) {
            _context.statManager().addRateData(STAT_ROTATED_OUT, recentff.size());
        }
        if (reasked > 0) {
            _context.statManager().addRateData(STAT_REASKED, reasked);
        }
        // During the startup grace period, reserve more slots for BAD floodfills
        // to spread lookups wide and rebuild profile stats. After grace, revert
        // to the normal 2-slot profiling budget.
        int profileSlots = enforceHeard ? 2 : Math.min(6, badff.size());
        int profiled = 0;
        for (Hash bad : badff) {
            if (profiled >= profileSlots || rv.size() >= howMany) break;
            if (!rv.contains(bad)) {
                rv.add(bad);
                profiled++;
            }
        }

        return rv;
    }

    /**
     * <p>Pure decision: how far into the XOR-ordered candidate list a selection
     * walks - two candidates per slot the search has to fill, and no further
     * than the candidates there are.
     * <p>Walking the whole list costs one classification per floodfill this
     * router knows and buys the search nothing: a LeaseSet lives only on the
     * floodfills nearest the destination's own hash, so the peers past the
     * second screen cannot hold the answer. One live router walked 1,673
     * candidates a selection and asked 16 of them, at six selections a second.
     *
     * @param howMany peers the search needs slots for
     * @param candidates floodfills this router could consider at all
     * @return how many of the nearest candidates the walk examines, at least 5
     *         and never more than {@code candidates}
     * @since 0.9.72+
     */
    static int walkLimit(int howMany, int candidates) {
        return Math.min(Math.max(5, howMany * 2), candidates);
    }

    /**
     * <p>How far the walk may go when its nearest candidates all refuse - the hard ceiling
     * on {@link #walkLimit(int, int)}.
     * <p>The limit is a budget for the ordinary case, not a reason to give up: a walk that
     * reaches it having filled none of its slots currently hands back nobody and the lookup
     * fails, even though the rest of the list is still there and a floodfill further from
     * the key is worth far more than no floodfill at all. One live router reported 176
     * selections that knew about 2,000 floodfills and asked none of them, examining
     * between 5 and 7 candidates each. Extending the walk only when the slots are still
     * open keeps the ordinary selection at the limit's cost - the loop stops as soon as
     * the slots fill - and spends the extra profile reads only on a selection that would
     * otherwise return nothing.
     * <p>The ceiling is ten candidates per slot, so a 26-slot search walks at most 260 of
     * its candidates: enough to clear a run of refused or unmeasured floodfills at the head
     * of the XOR order without turning the selection back into a full list walk.
     *
     * @param howMany peers the search needs slots for
     * @param candidates floodfills this router could consider at all
     * @return how many candidates the walk may examine at most, never below
     *         {@link #walkLimit(int, int)} and never above {@code candidates}
     * @since 0.9.72+
     */
    static int walkSpan(int howMany, int candidates) {
        return Math.min(Math.max(50, howMany * 10), candidates);
    }

    /**
     * <p>The row for a floodfill selection that walked its candidates and asked none of
     * them.
     * <p>Every candidate the walk touched is accounted for by one of the segments, and the
     * candidates it never reached are named too. The row used to quote the whole candidate
     * list - {@code * Candidates: 2000 * Recently queried: 0 * Cannot answer: 3 * Rejected:
     * Bad reply history: 2} - and on a live router all 176 of these rows in 9h52m read that
     * way: five reasons offered for two thousand refusals, with 1,961 candidates
     * unaccounted for. The walk stops at {@link #walkLimit(int, int)} candidates, because a
     * LeaseSet lives only on the floodfills nearest the destination's own hash, so the row
     * names how many the walk looked at, how many it did not reach, and the reasons beside
     * them. That is what makes the starvation readable: 2,000 floodfills known, 7 examined,
     * 7 refused, and 1,993 never tried is a selection that gave up, not a network with
     * nobody to ask.
     *
     * <p>The startup case is separate. The walk gives up on its first candidate while the
     * router has been up under 45s, so an empty selection then examined nothing at all and
     * "refused all 0" would be a refusal that never happened.
     *
     * @param examined candidates the walk examined, 0 when it stopped before any of them
     * @param candidates floodfills the selection was drawn from, including those the
     *                   walk never reached
     * @param unreached candidates the walk stopped short of, 0 when it ran to the end
     * @param rotated candidates the query cooldown held back and the fallback could not
     *                give back
     * @param unqueryable candidates that cannot answer a lookup at all
     * @param rejects counts per refusal reason, each one a segment of the row; null or
     *                empty when nothing was refused for a classifiable reason
     * @return the row on two lines at most - the refusal and its count, then the counts
     *         that account for it
     * @since 0.9.72+
     */
    static String emptySelectionRow(int examined, int candidates, int unreached,
                                    int rotated, int unqueryable,
                                    Map<FloodfillRejection, Integer> rejects) {
        String why = examined <= 0 ?
                     "Examined no candidates yet" :
                     "Refused all " + examined +
                     (examined == 1 ? " candidate it examined" : " candidates it examined");
        List<String> segs = new ArrayList<String>(8);
        segs.add("Recently queried: " + rotated);
        segs.add("Cannot answer: " + unqueryable);
        int refused = rejectedTotal(rejects);
        if (refused > 0) {
            // A flat total segment, then the reasons beside it at the same level - never
            // the reasons nested under the label that names the total.
            segs.add("Refused: " + refused);
            segs.addAll(rejectionSegments(rejects));
        }
        segs.add("Never reached: " + unreached);
        segs.add("Floodfills known: " + candidates);
        return Log.packRow("Floodfill selection found nobody to ask -> " + why,
                             segs.toArray(new String[segs.size()]));
    }

    /**
     * <p>Pure decision: fill the slots a search still needs once its GOOD
     * floodfills are spent, taking the nearest OK peers first and then the
     * nearest BAD ones.
     * <p>Every tier arrives in the XOR order the walk built it in and is
     * consumed from the front, so the peers closest to the key are the ones
     * asked: shuffling a tier before filling made the leftover slots a random
     * draw from hundreds of floodfills, and a destination's LeaseSet sits only
     * on the few nearest its own hash.
     *
     * @param good the GOOD-tier peers, nearest first, not modified
     * @param ok the OK-tier peers, nearest first, not modified
     * @param bad the BAD-tier peers, nearest first, not modified
     * @param howMany peers the search needs slots for
     * @return up to howMany peers, GOOD then OK then BAD, each tier nearest
     *         first; shorter when the tiers together hold fewer
     * @since 0.9.72+
     */
    static List<Hash> fillTiers(List<Hash> good, List<Hash> ok, List<Hash> bad, int howMany) {
        List<Hash> rv = new ArrayList<>(howMany);
        rv.addAll(good);
        for (int i = 0; rv.size() < howMany && i < ok.size(); i++) {
            rv.add(ok.get(i));
        }
        for (int i = 0; rv.size() < howMany && i < bad.size(); i++) {
            rv.add(bad.get(i));
        }
        return rv;
    }

    /**
     * <p>Pure decision: the floodfills a search rotated away from, in the order it
     * stopped asking them, capped at the slots still open.
     * <p>Each value is when that peer's query cooldown ends, in ms since the
     * epoch, so the entry with the smallest value is the peer this router asked
     * longest ago and can safest ask again. The rotation exists because a
     * floodfill queried over and over by the same router in a short window
     * answers by blocking the asker; ordering by remaining cooldown keeps this
     * last-resort tier from undoing that.
     *
     * @param cooldownEnds peer hash to cooldown end time in ms since the epoch,
     *                     every value in the future; empty when nothing rotated
     * @param slots how many more peers the search may ask
     * @return up to slots peers, the one asked longest ago first, never null
     * @since 0.9.72+
     */
    static List<Hash> rotatedFallback(Map<Hash, Long> cooldownEnds, int slots) {
        if (cooldownEnds.isEmpty() || slots <= 0)
            return Collections.emptyList();
        List<Map.Entry<Hash, Long>> byQuiet = new ArrayList<>(cooldownEnds.size());
        byQuiet.addAll(cooldownEnds.entrySet());
        byQuiet.sort(Comparator.comparingLong(Map.Entry::getValue));
        int n = Math.min(slots, byQuiet.size());
        List<Hash> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rv.add(byQuiet.get(i).getKey());
        }
        return rv;
    }

    /**
     * <p>Pure decision: is this floodfill held back from the selection because
     * this router asked it a moment ago, or is it too near the key to spare?
     * <p>A LeaseSet is held only by the floodfills nearest the destination's
     * own hash, so the rotation may thin out the tail of the XOR order and no
     * further: once {@code nearerAskable} peers nearer the key could answer a
     * lookup, the slot has somewhere else to go and skipping a cooled peer is
     * worth the load it spreads. Below that, skipping it is the difference
     * between a lookup that answers and one that reports a live destination
     * missing.
     *
     * @param cooldownEnd when the peer's query cooldown ends, in ms since the
     *                    epoch; 0 when the peer is not cooling down
     * @param nearerAskable floodfills nearer to the key that passed the
     *                      queryability gates, counted in XOR order
     * @param howMany peers the search needs slots for
     * @return true to hold the peer back for the last-resort tier
     * @since 0.9.72+
     */
    static boolean rotateOut(long cooldownEnd, int nearerAskable, int howMany) {
        return cooldownEnd > 0 && nearerAskable >= howMany;
    }

    /**
     * <p>Pure decision: is this floodfill one this router can put a question to at
     * all, as opposed to one that is merely healthy and nearby?
     * <p>The same predicate the lookup path applies in
     * {@code IterativeSearchJob.sendQuery} - a peer below the minimum store
     * version, a DSA-signed identity, or an encryption key this router cannot
     * wrap a reply to can neither hold the entry nor answer for it. Ranking
     * those peers and handing them out is what starved a live router's LeaseSet
     * searches: 3,362 of them in four log files ended having asked nobody,
     * because the closest floodfills were all stale and each one consumed a slot
     * of the search's candidate allowance.
     *
     * @param info the candidate's RouterInfo, null when none is known locally;
     *             an unknown RouterInfo is kept, exactly as the lookup path keeps it
     * @return false only when the RouterInfo is known and shows a peer this
     *         router cannot ask
     * @since 0.9.72+
     */
    static boolean canAnswerLookup(RouterInfo info) {
        return info == null || StoreJob.shouldStoreTo(info);
    }

    /**
     * <p>Classification result for floodfill peer selection.
     *
     * @since 0.9.71+
     */
    public enum PeerClass {
        /** <p>Fresh database response time and no recent failures. */
        GOOD,
        /** <p>No recent failures, but outside the {@link #GOOD} thresholds. */
        OK,
        /** <p>Fails an eligibility gate, or has recent failures. */
        BAD,
        /** <p>No database history yet, so the peer cannot be judged. */
        UNKNOWN
    }

    /**
     * <p>Byte count matched when fingerprinting a peer for same-subnet
     * exclusion: /16 for IPv4, /32 for IPv6, mirroring the historic
     * {@code MaskedIPSet(_context, entry, info, 2)} call.
     */
    private static final int SAME_IP_MASK = 2;

    /**
     * <p>Compact long fingerprint of a masked IP, replacing the per-candidate
     * String construction (one StringBuilder plus up to 2*mask heap chars)
     * that the historic {@code MaskedIPSet.maskedIP()} did per address on the
     * selection hot path. Semantics match MaskedIPSet: the first
     * {@code mask} bytes are matched, and an IPv6 address doubles the match
     * width (8 bytes for mask=2, i.e. /64).
     * <p>
     * Bit layout: bit 63 is an IPv6 marker (the analog of MaskedIPSet's ':'
     * vs '.' delimiter, so the two families can never collide); the masked
     * bytes' nibbles then occupy bits 59 downward. The largest supported
     * packed key is 15 nibbles (60 bits) below the marker, i.e. IPv4 mask 4
     * or IPv6 mask 3.
     *
     * @param ip an IPv4 (4-byte) or IPv6 (16-byte) address
     * @param mask 1-4, the number of leading bytes to match
     * @return the packed fingerprint; equal keys mean "same masked subnet"
     * @throws IllegalArgumentException if the packed key would exceed 60 bits
     *                                  (IPv6 with mask 4), which no caller uses
     * @since 0.9.71+
     */
    static long maskedIPKey(byte[] ip, int mask) {
        final int totalNibbles = ip.length == 16 ? mask * 4 : mask * 2;
        if (totalNibbles > 15)
            throw new IllegalArgumentException("mask too long for compact key: " + mask);
        long rv = ip.length == 16 ? (1L << 63) : 0L;
        int shift = 59;
        for (int i = 0; i < mask; i++) {
            int b = ip[i] & 0xff;
            rv |= ((long) (b >> 4)) << shift;
            shift -= 4;
            rv |= ((long) (b & 0x0f)) << shift;
            shift -= 4;
        }
        return rv;
    }

    /**
     * <p>Fingerprint a candidate peer into the exclusion accumulators, adding
     * compact masked-IP keys, ports, and the claimed family option. One call
     * replaces the per-candidate {@code MaskedIPSet} construction (and its
     * per-address toString churn) of the historic selection loop.
     * <p>
     * Returns whether any added key collided with a previously seen peer;
     * this is the definition of "same IP" used to push a peer to the BAD
     * tier. The three spaces (masked IP, port, family) are kept separate so,
     * just like MaskedIPSet's '.' / 'p' / 'x' prefixes, a cross-space
     * collision can never occur.
     *
     * @param maskedIPs accumulator of packed masked-IP keys, mutated on add
     * @param ports accumulator of router ports, mutated on add
     * @param families accumulator of family option values, mutated on add
     * @param ctx used to resolve the peer's communicate-address
     * @param peer the candidate's hash
     * @param pinfo the candidate RouterInfo (validated, never null here)
     * @param mask byte count for {@link #maskedIPKey}
     * @return true if at least one key was already present
     * @since 0.9.71+
     */
    static boolean addSameIPFingerprint(Set<Long> maskedIPs, Set<Integer> ports, Set<String> families,
                                        RouterContext ctx, Hash peer, RouterInfo pinfo, int mask) {
        if (pinfo == null)
            return false;
        boolean sameIP = false;
        byte[] commIP = ctx.commSystem().getIP(peer);
        if (commIP != null)
            sameIP |= !maskedIPs.add(maskedIPKey(commIP, mask));
        for (RouterAddress pa : pinfo.getAddresses()) {
            byte[] ip = pa.getIP();
            if (ip == null) continue;
            sameIP |= !maskedIPs.add(maskedIPKey(ip, mask));
            // Routers with a common port may be run
            // by a single entity with a common configuration
            int port = pa.getPort();
            if (port > 0)
                sameIP |= !ports.add(port);
        }
        String family = pinfo.getOption("family");
        if (family != null)
            sameIP |= !families.add(family);
        return sameIP;
    }

    /**
     * <p>Compute the maximum acceptable failure rate for a floodfill peer,
     * based on the network average over the last 10 minutes.
     * Returns a value between 0.20 and 0.95.
     *
     * @param uptime router uptime in ms; under 2 hours the network average is
     *               not consulted
     * @return the failure rate ceiling, 0.95 while uptime or stats are too
     *         fresh, otherwise 1.25 times the network average clamped to
     *         0.20 - 0.95
     */
    private double computeMaxFailRate(long uptime) {
        double maxFailRate = 0.95;
        if (uptime > 2*60*60*1000L) {
            RateStat rs = getRateStat(_failedLookupRateStatSlot, "peer.failedLookupRate");
            if (rs != null) {
                Rate r = rs.getRate(RateConstants.TEN_MINUTES);
                if (r != null) {
                    double currentFailRate = r.getAverageValue();
                    maxFailRate = Math.min(0.95d, Math.max(0.20d, 1.25d * currentFailRate));
                }
            }
        }
        return maxFailRate;
    }

    /**
     * <p>Why a floodfill candidate was refused, carrying the words the selection
     * tally prints for it. One entry per reason a candidate is refused, by the
     * classifier or by the gates that run ahead of it.
     * <p>
     * The reasons are counted, not logged one row each: one selection walks up
     * to two candidates per slot (68 for a 34-slot search) and one router made
     * 13,462 selections in 52 minutes, so a row per candidate is still
     * hundreds of rows a second - enough to rotate the 30MB log ring every
     * minute and bury everything else in the log.
     *
     * @since 0.9.72+
     */
    enum FloodfillRejection {
                    /** <p>No RouterInfo in the local NetDb for the candidate. */
        NO_ROUTER_INFO("No RouterInfo"),
                    /** <p>The RouterInfo does not advertise the reachable capability. */
        UNREACHABLE("Unreachable"),
                    /** <p>Shares a /16, port or family flag with an accepted candidate. */
        SAME_SUBNET("Same subnet, family or port"),
                    /** <p>RouterInfo older than the maximum accepted age. */
        STALE_ROUTER_INFO("Stale RouterInfo"),
                    /** <p>The router sits in a country with strict filtering. */
        STRICT_COUNTRY("Strict country"),
                    /** <p>Bandwidth tier L or M. */
        SLOW_TIER("Slow bandwidth tier"),
                    /** <p>No PeerProfile could be read without blocking. */
        NO_PROFILE("No profile"),
                    /** <p>Profile heard about less than the minimum age ago. */
        HEARD_RECENTLY("Heard about too recently"),
                    /** <p>Profile carries no database history at all. */
        NO_HISTORY("Profile has no history"),
                    /** <p>Over 95% of this peer's queries failed and none succeeded recently. */
        UNRESPONSIVE("Unresponsive floodfill"),
                    /** <p>Profile history is too poor to store through. */
        POOR_HISTORY("Poor profile history"),
                     /** <p>The peer sends too many invalid or failed netDb replies. */
        BAD_REPLY_HISTORY("Bad reply history");

        /** <p>The words the selection tally prints for this reason. */
        private final String _label;

        /**
         * <p>Binds this reason to the words the tally prints for it.
         *
         * @param label the prose label to print
         */
        FloodfillRejection(String label) {
            _label = label;
        }

        /**
         * <p>The words to print for this reason in the selection tally.
         *
         * @return the prose label for the selection tally, never null
         */
        String label() {
            return _label;
        }
    }

            /** <p>Rejection reasons named in one tally line; the rest are totalled. */
    static final int MAX_TALLY_REASONS = 4;

            /** <p>Column at which a rejection tally wraps to a continuation line. */
    static final int TALLY_LINE_CHARS = 76;

            /** <p>Minimum spacing between "nobody to ask" WARN lines (ms). */
    static final long EMPTY_WARN_INTERVAL_MS = 3 * 60 * 1000L;

    /**
     * <p>Add one refused candidate to the selection's rejection tally, when a
     * tally is being kept.
     *
     * @param rejects the tally, or null to count nothing
     * @param why the reason the candidate was refused
     */
    private static void countReject(Map<FloodfillRejection, Integer> rejects, FloodfillRejection why) {
        if (rejects != null) {
            rejects.merge(why, 1, Integer::sum);
        }
    }

    /**
     * <p>Candidates refused, summed over every reason. The row leads with this
     * total so the reasons from {@link #rejectionTally} sit beside it as peers of
     * one flat list, rather than nested under the label that names the total.
     *
     * @param rejects counts per rejection reason, may be null or empty
     * @return how many candidates were refused, 0 when nothing was refused
     * @since 0.9.72+
     */
    static int rejectedTotal(Map<FloodfillRejection, Integer> rejects) {
        if (rejects == null || rejects.isEmpty()) {return 0;}
        int total = 0;
        for (Integer count : rejects.values()) {
            if (count != null) {total += count.intValue();}
        }
        return total;
    }

    /**
     * <p>The same refusal counts as one flat segment per reason, largest first, capped at
     * {@link #MAX_TALLY_REASONS} with the remainder totalled, for a caller that packs its
     * own row with {@link Log#packRow}.
     * <p>{@link #rejectionTally(Map)} wraps its own output at {@link #TALLY_LINE_CHARS}, and
     * a segment carrying a newline cannot be packed - the packer measures the first line and
     * writes the rest wherever it lands. Handing the reasons over as separate segments lets
     * one packer lay out the whole row.
     *
     * @param rejects counts per rejection reason, may be null or empty
     * @return one reason-and-count segment per reason, never null
     * @since 0.9.72+
     */
    static List<String> rejectionSegments(Map<FloodfillRejection, Integer> rejects) {
        if (rejects == null || rejects.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map.Entry<FloodfillRejection, Integer>> ranked = rankRejections(rejects);
        List<String> segs = new ArrayList<String>(MAX_TALLY_REASONS + 1);
        int other = 0;
        for (int i = 0; i < ranked.size(); i++) {
            if (i >= MAX_TALLY_REASONS) {
                other += ranked.get(i).getValue().intValue();
                continue;
            }
            segs.add(ranked.get(i).getKey().label() + ": " + ranked.get(i).getValue().intValue());
        }
        if (other > 0) {
            segs.add("Other reasons: " + other);
        }
        return segs;
    }

    /**
     * <p>Refusal counts ordered by how often the reason was hit, most-refused first, ties
     * broken by the reason's own name so one tally is reproducible.
     *
     * @param rejects counts per rejection reason, not empty
     * @return the entries, largest count first, never null
     */
    private static List<Map.Entry<FloodfillRejection, Integer>> rankRejections(
            Map<FloodfillRejection, Integer> rejects) {
        List<Map.Entry<FloodfillRejection, Integer>> ranked =
                new ArrayList<Map.Entry<FloodfillRejection, Integer>>(rejects.entrySet());
        Collections.sort(ranked, new Comparator<Map.Entry<FloodfillRejection, Integer>>() {
            @Override
            public int compare(Map.Entry<FloodfillRejection, Integer> a,
                               Map.Entry<FloodfillRejection, Integer> b) {
                int byCount = Integer.compare(b.getValue(), a.getValue());
                return byCount != 0 ? byCount : a.getKey().compareTo(b.getKey());
            }
        });
        return ranked;
    }

    /**
     * <p>Format a rejection tally as prose key: value segments, most-rejected
     * first, so one line says why a whole selection of candidates went away.
     * Only the {@link #MAX_TALLY_REASONS} largest reasons are named; anything
     * smaller is totalled as "Other reasons", which keeps the line inside the
     * house limit however many distinct reasons a selection reaches.
     *
     * @param rejects the tally, may be null or empty
     * @return the segments, wrapped onto continuation lines, never null
     * @since 0.9.72+
     */
    static String rejectionTally(Map<FloodfillRejection, Integer> rejects) {
        if (rejects == null || rejects.isEmpty()) {
            return "";
        }
        List<Map.Entry<FloodfillRejection, Integer>> ranked = rankRejections(rejects);
        StringBuilder buf = new StringBuilder(96);
        int line = 0;
        int other = 0;
        for (int i = 0; i < ranked.size(); i++) {
            if (i >= MAX_TALLY_REASONS) {
                other += ranked.get(i).getValue();
                continue;
            }
            String seg = ranked.get(i).getKey().label() + ": " + ranked.get(i).getValue();
            if (buf.length() > 0) {
                if (line + seg.length() + 3 > TALLY_LINE_CHARS) {
                    buf.append("\n* ");
                    line = 0;
                } else {
                    buf.append(" * ");
                    line += 3;
                }
            }
            buf.append(seg);
            line += seg.length();
        }
        if (other > 0) {
            buf.append(buf.length() > 0 ? " * " : "").append("Other reasons: ").append(other);
        }
        return buf.toString();
    }

    /**
     * <p>Classify a single floodfill peer as GOOD, OK, or BAD for selection.
     * GOOD: no recent failures, fast response, good profile.
     * OK: some recent failures but still usable.
     * BAD: unreachable, stale, slow, same IP, strict country, or poor profile.
     *
     * @param entry hash of the floodfill peer being classified
     * @param info the peer's RouterInfo from the local netdb, or null when absent
     * @param sameIP true if the peer shares a /16, port, or family with an
     *               already-accepted candidate
     * @param now the current time in ms for age comparisons
     * @param enforceHeard true after the startup grace period, to reject peers
     *                     heard about less than 45 minutes ago
     * @param maxFailRate failure rate ceiling from {@link #computeMaxFailRate(long)}
     * @param rejects tally of why candidates were refused, or null to skip it
     * @return the peer's class: GOOD, OK, or BAD
     */
    private PeerClass classifyFloodfillPeer(Hash entry, RouterInfo info, boolean sameIP,
                                             long now, boolean enforceHeard, double maxFailRate,
                                             Map<FloodfillRejection, Integer> rejects) {
        if (info == null) {
            countReject(rejects, FloodfillRejection.NO_ROUTER_INFO);
            return PeerClass.BAD;
        }
        String caps = DataHelper.stripHTML(info.getCapabilities());
        boolean isUnreachable = caps != null && !caps.contains("R");
        if (isUnreachable) {
            countReject(rejects, FloodfillRejection.UNREACHABLE);
            return PeerClass.BAD;
        }
        if (sameIP) {
            countReject(rejects, FloodfillRejection.SAME_SUBNET);
            return PeerClass.BAD;
        }
        if (now - info.getPublished() > MAX_RI_AGE) {
            countReject(rejects, FloodfillRejection.STALE_ROUTER_INFO);
            return PeerClass.BAD;
        }
        if (_context.commSystem().isInStrictCountry(info)) {
            countReject(rejects, FloodfillRejection.STRICT_COUNTRY);
            return PeerClass.BAD;
        }
        if (info.getBandwidthTier().equals("L") || info.getBandwidthTier().equals("M")) {
            countReject(rejects, FloodfillRejection.SLOW_TIER);
            if (info.getBandwidthTier().equals("L")) {
                if (_context.banlist().isLuBanEnabled()) {
                    String verCaps = "(" + info.getVersion() + " / " + caps + ")";
                    banAndDisconnect(entry, info, "L tier Floodfill " + verCaps, "L tier Floodfill " + verCaps,
                                     "L tier Floodfill", 4*60*60*1000L, 4*60*60*1000L, now);
                    if (_log.shouldWarn()) {
                        _log.warn("Banning an L tier floodfill (" + info.getVersion() + ") for " +
                                  DataHelper.formatDuration(4*60*60*1000L) + " and disconnecting -> Router: ["
                                  + entry.toShortBase64() + "]");
                    }
                }
            }
            return PeerClass.BAD;
        }
        PeerProfile prof = _context.profileOrganizer().getOrCreateProfileNonblocking(entry);
        double maxGoodRespTime = MAX_GOOD_RESP_TIME;
        RateStat ttst = getRateStat(_testSuccessTimeStatSlot, "tunnel.testSuccessTime");
        if (ttst != null) {
            Rate tunnelTestTime = ttst.getRate(RateConstants.TEN_MINUTES);
            if (tunnelTestTime != null && tunnelTestTime.getAverageValue() > 500)
                maxGoodRespTime = 2 * tunnelTestTime.getAverageValue();
        }
        if (prof == null) {
            countReject(rejects, FloodfillRejection.NO_PROFILE);
            return PeerClass.BAD;
        }
        if (enforceHeard && prof.getFirstHeardAbout() > now - HEARD_AGE) {
            countReject(rejects, FloodfillRejection.HEARD_RECENTLY);
            return PeerClass.BAD;
        }
        if (prof.getDBHistory() == null) {
            countReject(rejects, FloodfillRejection.NO_HISTORY);
            return PeerClass.BAD;
        }
        Rate dbRespRate = prof.getDbResponseTime().getRate(RateConstants.ONE_HOUR);
        Rate goodFailRate = prof.getDBHistory().getFailedLookupRate().getRate(RateConstants.ONE_HOUR);
        if (dbRespRate != null && goodFailRate != null &&
            dbRespRate.getAvgOrLifetimeAvg() < maxGoodRespTime
            && prof.getDBHistory().getLastStoreFailed() < now - NO_FAIL_STORE_GOOD
            && prof.getDBHistory().getLastLookupFailed() < now - NO_FAIL_LOOKUP_GOOD
            && goodFailRate.getAverageValue() < maxFailRate) {
            return PeerClass.GOOD;
        }
        if (prof.getDBHistory().getLastStoreFailed() <= prof.getDBHistory().getLastStoreSuccessful() ||
            prof.getDBHistory().getLastLookupFailed() <= prof.getDBHistory().getLastLookupSuccessful() ||
            (prof.getDBHistory().getLastStoreFailed() < now - NO_FAIL_STORE_OK &&
            prof.getDBHistory().getLastLookupFailed() < now - NO_FAIL_LOOKUP_OK)) {
            return PeerClass.OK;
        }
        // Ban floodfills with >95% failure rate on >=30 failed queries and no recent success
        Rate failRate = prof.getDBHistory().getFailedLookupRate().getRate(RateConstants.ONE_HOUR);
        if (failRate != null &&
            failRate.getLifetimeEventCount() >= 30 &&
            failRate.getAverageValue() > 0.95d &&
            now - Math.max(prof.getDBHistory().getLastLookupSuccessful(), prof.getDBHistory().getLastStoreSuccessful()) > 15*60*1000L &&
            Math.max(prof.getDBHistory().getLastLookupFailed(), prof.getDBHistory().getLastStoreFailed()) > now - 15*60*1000L) {
            if (getEnableUnresponsiveFloodfillBan(_context)) {
                String ipPort = TransportImpl.getRouterIPPort(info);
                String verCaps = "(" + info.getVersion() + " / " + caps + ")";
                banAndDisconnect(entry, info, "Unresponsive Floodfill", "Unresponsive Floodfill " + verCaps,
                                 "Unresponsive Floodfill", 60*60*1000L, 30*60*1000L, now);
                if (_log.shouldWarn()) {
                    _log.warn("Banning an unresponsive " + (!caps.isEmpty() ? caps + ' ' : "") +
                              "floodfill (" + info.getVersion() + ") for " +
                              DataHelper.formatDuration(30*60*1000L) + " and disconnecting -> [" +
                              entry.toShortBase64() + "]\n* Fail rate: " +
                              String.format(Locale.ROOT, "%.2f", failRate.getAverageValue()) +
                              " * Failures: " + failRate.getLifetimeEventCount() +
                              ("UNKNOWN".equals(ipPort) ? "" : " * IP: " + ipPort));
                }
            }
            countReject(rejects, FloodfillRejection.UNRESPONSIVE);
            return PeerClass.BAD;
        }
        countReject(rejects, FloodfillRejection.POOR_HISTORY);
        return PeerClass.BAD;
    }

    /**
     * <p>Classify a floodfill peer for display purposes. Uses the same logic
     * as the internal selection classifier but without same-IP tracking.
     *
     * @param entry the peer hash
     * @param info the peer's RouterInfo, may be null
     * @param now current time in milliseconds
     * @return GOOD, OK, or BAD
     * @since 0.9.71+
     */
    public PeerClass classifyFloodfillPeerForDisplay(Hash entry, RouterInfo info, long now) {
        if (info == null) {return PeerClass.BAD;}
        String caps = DataHelper.stripHTML(info.getCapabilities());
        if (caps != null && !caps.contains("R")) {return PeerClass.BAD;}
        if (now - info.getPublished() > MAX_RI_AGE) {return PeerClass.BAD;}
        if (_context.commSystem().isInStrictCountry(info)) {return PeerClass.BAD;}
        if (info.getBandwidthTier().equals("L") || info.getBandwidthTier().equals("M")) {return PeerClass.BAD;}
        PeerProfile prof = _context.profileOrganizer().getOrCreateProfileNonblocking(entry);
        if (prof == null) {return PeerClass.BAD;}
        long uptime = _context.router().getUptime();
        boolean enforceHeard = uptime > STARTUP_GRACE_PERIOD;
        if (enforceHeard && prof.getFirstHeardAbout() > now - HEARD_AGE) {return PeerClass.BAD;}
        DBHistory dbh = prof.getDBHistory();
        if (dbh == null) {return PeerClass.UNKNOWN;}
        long total = dbh.getSuccessfulLookups() + dbh.getFailedLookups();
        if (total == 0) {return PeerClass.UNKNOWN;}
        double maxFailRate = computeMaxFailRate(uptime);
        RateStat ttst = getRateStat(_testSuccessTimeStatSlot, "tunnel.testSuccessTime");
        double maxGoodRespTime = MAX_GOOD_RESP_TIME;
        if (ttst != null) {
            Rate tunnelTestTime = ttst.getRate(RateConstants.TEN_MINUTES);
            if (tunnelTestTime != null && tunnelTestTime.getAverageValue() > 500)
                maxGoodRespTime = 2 * tunnelTestTime.getAverageValue();
        }
        Rate dbRespRate = prof.getDbResponseTime().getRate(RateConstants.ONE_HOUR);
        Rate goodFailRate = dbh.getFailedLookupRate().getRate(RateConstants.ONE_HOUR);
        if (dbRespRate != null && goodFailRate != null &&
            dbRespRate.getAvgOrLifetimeAvg() < maxGoodRespTime
            && dbh.getLastStoreFailed() < now - NO_FAIL_STORE_GOOD
            && dbh.getLastLookupFailed() < now - NO_FAIL_LOOKUP_GOOD
            && goodFailRate.getAverageValue() < maxFailRate) {
            return PeerClass.GOOD;
        }
        if (dbh.getLastStoreFailed() <= dbh.getLastStoreSuccessful() ||
            dbh.getLastLookupFailed() <= dbh.getLastLookupSuccessful() ||
            (dbh.getLastStoreFailed() < now - NO_FAIL_STORE_OK &&
            dbh.getLastLookupFailed() < now - NO_FAIL_LOOKUP_OK)) {
            return PeerClass.OK;
        }
        return PeerClass.BAD;
    }

    /**
     * <p>Ban, log, and disconnect from a floodfill peer, with separate texts for
     * the banlist, the ban log, and the disconnect reason.
     *
     * @param entry the peer hash
     * @param info the peer's RouterInfo
     * @param banReason the reason recorded in the banlist
     * @param logReason the reason recorded in the ban log
     * @param disconnectReason the reason passed to forceDisconnect
     * @param banDuration the ban length in ms
     * @param logDuration the ban log length in ms
     * @param now the current time in ms
     */
    private void banAndDisconnect(Hash entry, RouterInfo info, String banReason, String logReason,
                                  String disconnectReason, long banDuration, long logDuration, long now) {
        String ipPort = TransportImpl.getRouterIPPort(info);
        _context.banlist().banlistRouter(entry, banReason, null, null, now + banDuration);
        _banLogger.logBan(entry, ipPort, logReason, logDuration, info);
        _context.commSystem().forceDisconnect(entry, disconnectReason);
    }

    /**
     * <p>Log the classification results at debug level.
     *
     * @param good hashes classified GOOD, listed first
     * @param ok hashes classified OK
     * @param bad hashes classified BAD, listed last
     * @param rotated candidates left out of the list because this router queried
     *                them recently enough to rotate them out of the selection
     * @param unqueryable candidates dropped for being peers this router cannot
     *                    ask at all - an old version or a key type it cannot
     *                    wrap a reply to
     * @param rejects why the candidates were classified BAD, counted per reason
     */
    private void logSelectionResults(List<Hash> good, List<Hash> ok, List<Hash> bad,
                                     int rotated, int unqueryable,
                                     Map<FloodfillRejection, Integer> rejects) {
        if (!_log.shouldDebug()) {return;}
        // Why the tiers are the size they are, in one line instead of one
        // row per refused candidate.
        String tally = rejectionTally(rejects);
        if (!selectionHasFindings(good.size(), ok.size(), bad.size(), rotated, unqueryable, tally)) {
            // Nothing examined, nothing refused: the row would be a label with
            // no measurement after it. One restart wrote 1,617 of those bare
            // rows in five minutes.
            return;
        }
        StringBuilder buf = new StringBuilder("Floodfill sort results:");
        if (!good.isEmpty()) {buf.append(PeerLogFormatter.peerList(good, "Good", good.size(), MAX_LOGGED_PEERS));}
        if (!ok.isEmpty()) {buf.append(PeerLogFormatter.peerList(ok, "OK", ok.size(), MAX_LOGGED_PEERS));}
        if (!bad.isEmpty()) {buf.append(PeerLogFormatter.peerList(bad, "Bad", bad.size(), MAX_LOGGED_PEERS));}
        if (rotated > 0) {
            buf.append("\n* Rotated out as recently queried: ").append(rotated);
        }
        if (unqueryable > 0) {
            buf.append("\n* Peers that cannot answer: ").append(unqueryable);
        }
        if (!tally.isEmpty()) {
            // Flat, not nested: a total segment, then the reasons beside it.
            // "Rejected: Bad reply history: 4" puts a count inside another
            // label, so the reader cannot tell a total from a reason.
            buf.append("\n* Rejected: ").append(rejectedTotal(rejects)).append(" * ").append(tally);
        }
        if (_log.shouldDebug())
            _log.debug(buf.toString());
    }

    /**
     * <p>Pure decision: does a floodfill selection have anything to report?
     * <p>Every segment of the row counts something the selection handed over,
     * held back or refused. With all of them zero the row is a label with no
     * measurement after it, and a reader skimming the log learns nothing.
     *
     * @param good GOOD-tier peers the selection handed over
     * @param ok OK-tier peers the selection handed over
     * @param bad BAD-tier peers the selection handed over
     * @param rotated candidates the query cooldown held back for a later tier
     * @param unqueryable candidates that could not answer a lookup at all
     * @param tally the formatted rejection tally, empty when nothing was refused
     * @return true when at least one segment of the row would carry a number
     * @since 0.9.72+
     */
    static boolean selectionHasFindings(int good, int ok, int bad, int rotated, int unqueryable,
                                        String tally) {
        return good > 0 || ok > 0 || bad > 0 || rotated > 0 || unqueryable > 0 ||
               !tally.isEmpty();
    }

    /** <p>Collector picking the closest floodfills. */
    private class FloodfillSelectionCollector implements SelectionCollector<Hash> {
        /** <p>Candidate hashes, sorted by distance. */
        private final TreeSet<Hash> _sorted;
        /** <p>Floodfill hashes matching the search. */
        private final List<Hash>  _floodfillMatches;
        /** <p>The hash being searched for. */
        private final Hash _key;
        /** <p>Hashes to skip in the search. */
        private final Set<Hash> _toIgnore;
        /** <p>Matches counted so far. */
        private int _matches;
        /** <p>Matches wanted from the search. */
        private final int _wanted;
        /** <p>Router infos cached during the search. */
        private final Map<Hash, RouterInfo> _infoCache = new HashMap<>(64);

        /**
         * <p>Warning - may return our router hash - add to toIgnore if necessary.
         * @param key the ROUTING key (NOT the original key)
         * @param toIgnore can be null
         * @param wanted target match count; non-floodfill candidates stop being
         *               collected once matches reach wanted plus {@link #EXTRA_MATCHES}
         */
        public FloodfillSelectionCollector(Hash key, Set<Hash> toIgnore, int wanted) {
            _key = key;
            _sorted = new TreeSet<>(new XORComparator<>(key));
            _floodfillMatches = new ArrayList<>(8);
            _toIgnore = toIgnore;
            _wanted = wanted;
        }
        /** <p>Extra matches the collector keeps beyond the wanted count. */
        private static final int EXTRA_MATCHES = 200;
        /**
         * <p>Add an entry to the selection, skipping ignored, banlisted,
         * or non-floodfill entries once enough matches have been collected.
         *
         * @param entry the candidate router hash
         */
        public void add(Hash entry) {
            if ((_toIgnore != null) && (_toIgnore.contains(entry))) {return;}
            if (_context.banlist().isBanlisted(entry)) {return;}
            RouterInfo info = cachedInfo(entry);
            if (info != null && FloodfillNetworkDatabaseFacade.isFloodfill(info)) {_floodfillMatches.add(entry);}
            else {
                // This didn't really work because we stopped filling up when _wanted == _matches,
                // thus we don't add and sort the whole db to find the closest.
                // So we keep going for a while. This, together with periodically shuffling the
                // KBucket (see KBucketImpl.add()) makes exploration work well.
                if ((!SearchJob.onlyQueryFloodfillPeers(_context)) && (_wanted + EXTRA_MATCHES > _matches) && (_key != null)) {
                    _sorted.add(entry);
                } else {return;}
            }
            _matches++;
        }

        /**
         * <p>The first howMany matching entries, floodfills with the 'f' mark in their
         * NetDb except for banlisted ones; non-floodfills only if there aren't enough floodfills.
         * <p>
         * The list is in 3 groups - unsorted (shuffled) within each group.
         * Group 1: NetDb published less than 3h ago, no bad send in last 30m.
         * Group 2: All others
         * Group 3: Non-floodfills, sorted by closest-to-the-key.
         *
         * @param howMany the maximum number of entries to return
         * @return the list of matching peer hashes
         */
        public List<Hash> get(int howMany) {
            List<Hash> rv = new ArrayList<>(howMany);
            List<Hash> badff = new ArrayList<>(howMany);
            int found = 0;
            long now = _context.clock().now();
            // Only add in "good" floodfills here...
            // Let's say published in last 3h and no failed sends in last 30m
            // (Forever banlisted ones are excluded in add() above)
            for (Iterator<Hash> iter = new RandomIterator<>(_floodfillMatches); (found < howMany) && iter.hasNext(); ) {
                Hash entry = iter.next();
                RouterInfo info = cachedInfo(entry);
                if (info != null && now - info.getPublished() > MAX_RI_AGE) {
                    badff.add(entry);
                    if (_log.shouldDebug())
                        _log.debug("Floodfill sort: Skipping [" + entry.toShortBase64() + "] -> RouterInfo published over 3h ago");
                } else {
                    PeerProfile prof = _context.profileOrganizer().getProfile(entry);
                    if (prof != null && now - prof.getLastSendFailed() < 5*60*1000L) {
                        badff.add(entry);
                        if (_log.shouldDebug())
                            _log.debug("Floodfill sort: Skipping [" + entry.toShortBase64() + "] -> Poor send success rate for the last 5m");
                    } else {
                        rv.add(entry);
                        found++;
                    }
                }
            }
            // Put the "bad" floodfills at the end of the floodfills but before the kademlias
            for (int i = 0; found < howMany && i < badff.size(); i++) {
                rv.add(badff.get(i));
                found++;
            }
            // are we corrupting _sorted here?
            for (int i = rv.size(); i < howMany; i++) {
                if (_sorted.isEmpty())
                    break;
                Hash entry = _sorted.first();
                rv.add(entry);
                _sorted.remove(entry);
            }
            return rv;
        }

        /**
         * <p>Look up the RouterInfo for an entry, caching the result.
         * Null results are cached too, so unknown peers are not re-looked-up.
         *
         * @param entry the router hash
         * @return the RouterInfo, or null if not found
         */
        private RouterInfo cachedInfo(Hash entry) {
            if (_infoCache.containsKey(entry)) {return _infoCache.get(entry);}
            RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(entry);
            _infoCache.put(entry, info);
            return info;
        }
        /**
         * <p>Number of entries collected so far.
         *
         * @return the match count
         */
        public int size() { return _matches; }
    }

    /**
     * <p>Floodfill peers only. Used only by HandleDatabaseLookupMessageJob to populate the DSRM.
     * UNLESS peersToIgnore contains Hash.FAKE_HASH (all zeros), in which case this is an exploratory
     * lookup, and the response should not include floodfills.
     * List MAY INCLUDE our own router - add to peersToIgnore if you don't want.
     *
     * @param key the original key (NOT the routing key)
     * @param peersToIgnore can be null
     * @return List of Hash for the peers selected, ordered
     */
    @Override
    List<Hash> selectNearest(Hash key, int maxNumRouters, Set<Hash> peersToIgnore, KBucketSet<Hash> kbuckets) {
        Hash rkey = _context.routingKeyGenerator().getRoutingKey(key);
        if (peersToIgnore != null && peersToIgnore.contains(Hash.FAKE_HASH)) {
            Set<Hash> ignore = new HashSet<>(peersToIgnore);
            ignore.addAll(selectFloodfillParticipants(ignore, kbuckets));
            // TODO this is very slow
            FloodfillSelectionCollector matches = new FloodfillSelectionCollector(rkey, ignore, maxNumRouters);
            kbuckets.getAll(matches);
            return matches.get(maxNumRouters);
        } else {
            return selectFloodfillParticipantsIncludingUs(rkey, maxNumRouters, peersToIgnore, kbuckets);
        }
    }

}
