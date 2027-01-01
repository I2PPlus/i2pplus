package net.i2p.router.sybil;

import static net.i2p.app.ClientAppState.*;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.math.BigInteger;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.i2p.app.ClientAppManager;
import net.i2p.app.ClientAppState;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.router.Banlist;
import net.i2p.router.BanLogger;
import net.i2p.router.Blocklist;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.app.RouterApp;
import net.i2p.router.crypto.FamilyKeyCrypto;
import net.i2p.router.peermanager.DBHistory;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.util.HashDistance;
import net.i2p.stat.Rate;
import net.i2p.stat.RateAverages;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.Addresses;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounterUnsafe;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

/**
 * <p>Sybil attack analysis implementation.
 *
 * @since 0.9.38 split out from SybilRenderer
 */
public class Analysis extends JobImpl implements RouterApp, Runnable {

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the sybil analysis. */
    private final Log _log;
    /** <p>Records why routers were banned. */
    private BanLogger _banLogger;
    /** <p>Manager that starts and stops this analysis. */
    private final ClientAppManager _cmgr;
    /** <p>Saves the analysis results to disk. */
    private final PersistSybil _persister;
    /** <p>Current state of the analysis client app. */
    private volatile ClientAppState _state = UNINITIALIZED;
    /** <p>Formatter for the displayed scores. */
    private final DecimalFormat fmt = new DecimalFormat("#0.00");
    /** <p>Whether an analysis pass has completed. */
    private boolean _wasRun;
    /** <p>Family names exempt from the /24 points. */
    private final List<String> _familyExemptPoints24 = new ArrayList<>(2);

    /**
     * <p>The name we register with the ClientAppManager.
     */
    public static final String APP_NAME = "Sybil Scan";
    /** <p>Property to set the scan frequency. */
    public static final String PROP_FREQUENCY = "router.sybilFrequency";
    /** <p>Property to set the threshold. */
    public static final String PROP_THRESHOLD = "router.sybilThreshold";
    /** <p>Property to enable blocking. */
    public static final String PROP_BLOCK = "router.sybilEnableBlocking";
    /** <p>Property to analyze all peers. */
    public static final String PROP_NONFF = "router.sybilAnalyzeAll";
    /** <p>Property to set the block period. */
    public static final String PROP_BLOCKTIME = "router.sybilBlockPeriod";
    /** <p>Property to set the delete old period. */
    public static final String PROP_REMOVETIME = "router.sybilDeleteOld";
    /** <p>Shortest interval between analysis runs, one hour. */
    private static final long MIN_FREQUENCY = 60*60*1000L;
    /** <p>Router uptime needed before the first run is 75 minutes. */
    private static final long MIN_UPTIME = 75*60*1000L;
    /** <p>Default scan frequency. */
    public static final long DEFAULT_FREQUENCY = 4*60*60*1000L;

    /** <p>Maximum pairs to analyze. */
    public static final int PAIRMAX = 20;
    /** <p>Maximum entries to process. */
    public static final int MAX = 10;
    /** <p>Points for a /32 pair, scaled by group size. */
    private static final double POINTS32 = 5.0;
    /** <p>Points for a /24 pair, scaled by group size. */
    private static final double POINTS24 = 4.0;
    /** <p>Points for a /16 pair, scaled by group size. */
    private static final double POINTS16 = 0.25;
    /** <p>Points for a US /32 pair. */
    private static final double POINTS_US32 = 25.0;
    /** <p>Points for a US /24 pair. */
    private static final double POINTS_US24 = 20.0;
    /** <p>Points for a US /16 pair. */
    private static final double POINTS_US16 = 10.0;

    /** <p>Points for a US IPv6 /64 pair. */
    private static final double POINTS_V6_US64 = 12.5;
    /** <p>Points for a US IPv6 /48 pair. */
    private static final double POINTS_V6_US48 = 5.0;
    /** <p>Points for an IPv6 /64 pair. */
    private static final double POINTS64 = 2.0;
    /** <p>Points for an IPv6 /48 pair. */
    private static final double POINTS48 = 0.5;

    /** <p>Points removed for routers in the same family. */
    private static final double POINTS_FAMILY = -20.0;
    /** <p>Points removed for a verified family match. */
    private static final double POINTS_FAMILY_VERIFIED = POINTS_FAMILY * 10;
    /** <p>Points removed when neither router is a floodfill. */
    private static final double POINTS_NONFF = -5.0;
    /** <p>Points added for a family mismatch. */
    private static final double POINTS_BAD_FAMILY = 75.0;
    /** <p>Points added when our family does not match. */
    private static final double POINTS_BAD_OUR_FAMILY = 100.0;
    /** <p>Points removed when our family matches. */
    private static final double POINTS_OUR_FAMILY = -100.0;
    /** <p>Points added for a different router version. */
    private static final double POINTS_BAD_VERSION = 30.0;
    /** <p>Points added for an unreachable router. */
    private static final double POINTS_UNREACHABLE = 10.0;
    /** <p>Points added for a recently seen router. */
    private static final double POINTS_NEW = 4.0;
    /** <p>Points added for a banlisted router, below the permanent ban threshold. */
    private static final double POINTS_BANLIST = 5.0;

    /** <p>Minimum close value for family detection. */
    public static final double MIN_CLOSE = 242.0;
    /** <p>Multiplier for the pair distance points. */
    private static final double PAIR_DISTANCE_FACTOR = 2.0;
    /** <p>Multiplier for points against our own key. */
    private static final double OUR_KEY_FACTOR = 4.0;
    /** <p>Multiplier for the version difference points. */
    private static final double VERSION_FACTOR = 2.0;

    /** <p>Default is blocking enabled. */
    public static final boolean DEFAULT_BLOCK = true;
    /** <p>Default block threshold. */
    public static final double DEFAULT_BLOCK_THRESHOLD = 35.0;
    /** <p>Default block time. */
    public static final long DEFAULT_BLOCK_TIME = 24*60*60*1000L;
    /** <p>Default remove time. */
    public static final long DEFAULT_REMOVE_TIME = 24*60*60*1000L;
    /** <p>Short remove time. */
    public static final long SHORT_REMOVE_TIME = 12*60*60*1000L;
    /** <p>Minimum points to block. */
    public static final float MIN_BLOCK_POINTS = 12.01f;
    /**
     * <p>The label a Sybil ban carries. The console's ban table matches a cause
     * against it before looking for an address in the parentheses that follow,
     * so the label and that match have to stay in step.
     */
    private static final String CAUSE_LABEL = "Sybil Analysis";
    /** <p>IPv6 loopback address, never scored. */
    private static final byte[] IPV6_LOCALHOST = new byte[16];
    static { IPV6_LOCALHOST[15] = 1; }
    /** <p>NAT64 prefix seen from i2pd routers. */
    private static final byte[] IPV6_NAT64 = new byte[16];
    static { IPV6_NAT64[1] = 0x64; IPV6_NAT64[2] = (byte) 0xff; IPV6_NAT64[3] = (byte) 0x9b; }

    /**
     * <p>Use {@link #getInstance(RouterContext)} instead.
     *
     * @param ctx the router context
     * @param mgr the client app manager the app is registered with
     * @param args not used, may be null
     */
    private Analysis(RouterContext ctx, ClientAppManager mgr, String[] args) {
        super(ctx);
        _context = ctx;
        _log = ctx.logManager().getLog(Analysis.class);
        _banLogger = BanLogger.get(ctx);
        _cmgr = mgr;
        _persister = new PersistSybil(ctx);
        _familyExemptPoints24.add("SUNYSB");
        _familyExemptPoints24.add("stormycloud");
    }

    /**
     * <p>Singleton Analysis instance, creating it if necessary.
     *
     * @param ctx the router context
     * @return the analysis, or null if the context has no client app manager to
     *         register it with - which is every context that is not a running
     *         router, so callers outside the router must check
     */
    public static synchronized Analysis getInstance(RouterContext ctx) {
        ClientAppManager cmgr = ctx.clientAppManager();
        if (cmgr == null)
            return null;
        Analysis rv = (Analysis) cmgr.getRegisteredApp(APP_NAME);
        if (rv == null) {
            rv = new Analysis(ctx, cmgr, null);
            rv.startup();
        }
        return rv;
    }

    /**
     * <p>Persistence handler for storing and retrieving Sybil analysis data.
     *
     * @return the PersistSybil instance used by this analysis
     */
    public PersistSybil getPersister() { return _persister; }

    /**
     * <p>Load the persisted blocklist and tell the router.
     *
     * @since 0.9.50
     */
    private class InitJob extends JobImpl {
        /** <p>Schedules the first analysis pass. */
        public InitJob() { super(_context); }

        public String getName() { return "Load Sybil Blocklist"; }

        public void runJob() {
            Map<String, Long> map = _persister.readBlocklist();
            if (map == null || map.isEmpty()) return;
            Blocklist bl = _context.blocklist();
            Banlist ban = _context.banlist();
            File file = _persister.getBlocklistFile();
            String source = file.toString();
            String when = DataHelper.formatTime(file.lastModified());
            for (Map.Entry<String, Long> e : map.entrySet()) {
                String s = e.getKey();
                if (s.contains(".") || s.contains(":")) {
                    bl.add(s, source);
                } else {
                    byte[] b = Base64.decode(s);
                    if (b != null && b.length == Hash.HASH_LENGTH) {
                        Hash h = Hash.create(b);
                        long until = e.getValue().longValue();
                        String ipPort = "UNKNOWN";
                        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(h);
                        if (ri != null) {
                            ipPort = TransportImpl.getRouterIPPort(ri);
                            if (ipPort == null || ipPort.isEmpty()) ipPort = "UNKNOWN";
                        }
                        String reason = CAUSE_LABEL;
                        ban.banlistRouter(h, reason, when, null, until);
                        _banLogger.logBan(h, ipPort, reason, until, ri);
                    }
                }
            }
        }
    }

    /////// begin Job methods

    public void runJob() {
        Thread t = new I2PAppThread(this, getDisplayName());
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
        schedule();
    }

    /**
     * <p>Executes the background Sybil analysis, stores results, and removes old data.
     *
     * @since 0.9.58
     */
    public void run() {
        long now = _context.clock().now();
        if (_log.shouldInfo())
            _log.info("Running Sybil analysis");
        Map<Hash, Points> points = backgroundAnalysis(_context.getBooleanProperty(PROP_NONFF));
        if (!points.isEmpty()) {
            try {
                if (_log.shouldInfo())
                    _log.info("Storing Sybil analysis");
                _persister.store(now, points);
                _persister.removeOld();
                if (_log.shouldInfo())
                    _log.info("Store complete");
            } catch (IOException ioe) {
                _log.error("Failed to store Sybil analysis", ioe);
            }
        }
    }


    /**
     * <p>Initializes and starts the Sybil analysis service.
     * Registers with the ClientAppManager, loads persisted blocklist data,
     * and schedules the first analysis run.
     */
    public synchronized void startup() {
        changeState(STARTING);
        changeState(RUNNING);
        _cmgr.register(this);
        _persister.removeOld();
        // The blocklist file is only worth reading when blocking is on: the job below
        // re-applies every entry it finds as a ban, and with blocking off nothing else
        // in this class consults the list, so a router that has sybil blocking turned
        // off would read the file and re-ban peers it has decided not to block.
        if (_context.getProperty(PROP_BLOCK, DEFAULT_BLOCK)) {
            InitJob init = new InitJob();
            long start = _context.clock().now() + 5*1000;
            init.getTiming().setStartAfter(start);
            _context.jobQueue().addJob(init);
        }
        schedule();
    }

    /**
     * <p>Stops the Sybil analysis service and changes state to STOPPED.
     *
     * @param args not used, present only to satisfy the Service interface
     */
    public synchronized void shutdown(String[] args) {
        if (_state == STOPPED)
            return;
        changeState(STOPPING);
        if (_banLogger != null) {
            _banLogger.close();
            _banLogger = null;
        }
        changeState(STOPPED);
    }

    /**
     * <p>Current state of this application.
     *
     * @return the current ClientAppState
     */
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>Application name.
     *
     * @return the constant APP_NAME
     */
    public String getName() {
        return APP_NAME;
    }

    /**
     * <p>Display name for this application.
     *
     * @return the display name {@code "Sybil Analyzer"}
     */
    public String getDisplayName() {
        return "Sybil Analyzer";
    }

    /////// end ClientApp methods

    /**
     * <p>Records the new app state and notifies the console manager.
     *
     * @param state the new state of the client app
     */
    private synchronized void changeState(ClientAppState state) {
        _state = state;
        if (_cmgr != null)
            _cmgr.notify(this, state, null, null);
    }

    /**
     * <p>Schedules the next Sybil analysis run based on configured frequency,
     * router uptime, and previous run time.
     */
    public synchronized void schedule() {
        long freq = _context.getProperty(PROP_FREQUENCY, DEFAULT_FREQUENCY);
        if (freq > 0) {
            List<Long> previous = _persister.load();
            long now = _context.clock().now() + 15*1000;
            if (freq < MIN_FREQUENCY)
                freq = MIN_FREQUENCY;
            long when;
            if (_wasRun) {
                when = now + freq;
            } else if (!previous.isEmpty()) {
                when = Math.max(previous.get(0).longValue() + freq, now);
            } else {
                when = now;
            }
            long up = _context.router().getUptime();
            when = Math.max(when, now + MIN_UPTIME - up);
            getTiming().setStartAfter(when);
            _context.jobQueue().addJob(this);
        } else {
            _context.jobQueue().removeJob(this);
        }
    }

    /** <p>Orders router infos by distance from us in the keyspace. */
    private static class RouterInfoRoutingKeyComparator implements Comparator<RouterInfo>, Serializable {
         /** <p>Our hash, the distance reference. */
         private final transient Hash _us;
         /**
          * <p>Comparator using the routing key.
          *
          * @param us ROUTING KEY
          */
         public RouterInfoRoutingKeyComparator(Hash us) {
             _us = us;
         }
         public int compare(RouterInfo l, RouterInfo r) {
             return HashDistance.getDistance(_us, l.getHash()).compareTo(HashDistance.getDistance(_us, r.getHash()));
        }
    }

    /**
     * <p>Adds scored points for one router.
     *
     * @param points the score map
     * @param h the router hash
     * @param d the points to add
     * @param reason the scoring rule that applied
     */
    private void addPoints(Map<Hash, Points> points, Hash h, double d, String reason) {
        Points dd = points.get(h);
        if (dd != null) {
            dd.addPoints(d, reason);
        } else {
            points.put(h, new Points(d, reason));
        }
    }

    /**
     * <p>Returns all floodfill routers, excluding our own router.
     *
     * @param us our router hash to exclude from the results
     * @return list of floodfill RouterInfo objects
     * @since 0.9.38 split out from renderRouterInfoHTML
     */
    public List<RouterInfo> getFloodfills(Hash us) {
        Set<Hash> ffs = _context.peerManager().getPeersByCapability('f');
        List<RouterInfo> ris = new ArrayList<>(ffs.size());
        for (Hash ff : ffs) {
             if (ff.equals(us))
                 continue;
             RouterInfo ri = _context.netDb().lookupRouterInfoLocally(ff);
             if (ri != null)
                 ris.add(ri);
        }
        return ris;
    }

    /**
     * <p>Returns all routers in the network DB, excluding our own router.
     *
     * @param us our router hash to exclude from the results
     * @return list of all RouterInfo objects
     * @since 0.9.41
     */
    public List<RouterInfo> getAllRouters(Hash us) {
        Set<RouterInfo> set = _context.netDb().getRouters();
        List<RouterInfo> ris = new ArrayList<>(set.size());
        for (RouterInfo ri : set) {
            if (!ri.getIdentity().getHash().equals(us)) {
                ris.add(ri);
            }
        }
        return ris;
    }

    /**
     * <p>Calculates the average minimum distance from 200 random routing keys
     * to the closest router in the provided list.
     *
     * @param ris the list of router infos to analyze
     * @return the average minimum distance in logarithmic scale (base 2)
     */
    public double getAvgMinDist(List<RouterInfo> ris) {
        double tot = 0;
        int count = 200;
        byte[] b = new byte[32];
        for (int i = 0; i < count; i++) {
            _context.random().nextBytes(b);
            Hash h = new Hash(b);
            double d = closestDistance(h, ris);
            tot += d;
        }
        return tot / count;
    }

    /**
     * <p>Analyze threats. No output. Return separate maps for each cause instead?
     *
     * @param includeAll false for floodfills only
     * @return map of router hash to Points containing sybil analysis results
     * @since 0.9.38
     */
    public synchronized Map<Hash, Points> backgroundAnalysis(boolean includeAll) {
        _wasRun = true;
        Map<Hash, Points> points = new HashMap<>(64);
        Hash us = _context.routerHash();
        if (us == null)
            return points;
        List<RouterInfo> ris;
        if (includeAll) {ris = getAllRouters(us);}
        else {ris = getFloodfills(us);}
        if (ris.isEmpty()) {return points;}
        if (_log.shouldWarn()) {
            _log.warn("Analyzing " + ris.size() + " routers " +
                      (includeAll ? "(including non-floodfills)" : "(floodfills only)"));
        }

        // IP analysis
        calculateIPGroupsFamily(ris, points);
        // unused here, just for the console, so use the same for all of them
        List<RouterInfo> dummy = new DummyList();
        calculateIPGroupsUs(ris, points, dummy, dummy, dummy, dummy, dummy);
        long sz = ris.size();
        if (sz * sz < SystemVersion.getMaxMemory() / 10) {
            List<Pair> pairs = new ArrayList<>(PAIRMAX);
            calculatePairDistance(ris, points, pairs);
        }

        // Distance to our router analysis
        // closest to our routing key today
        Hash ourRKey = _context.router().getRouterInfo().getRoutingKey();
        calculateRouterInfo(ourRKey, "our rkey", ris, points);
        // closest to our routing key tomorrow
        RouterKeyGenerator rkgen = _context.routerKeyGenerator();
        Hash nkey = rkgen.getNextRoutingKey(us);
        calculateRouterInfo(nkey, "our rkey (tomorrow)", ris, points);
        // closest to us
        calculateRouterInfo(us, "our router", ris, points);

        // Distance to our published destinations analysis
        Map<Hash, TunnelPool> clientInboundPools = _context.tunnelManager().getInboundClientPools();
        List<Hash> destinations = new ArrayList<>(clientInboundPools.keySet());
        for (Hash client : destinations) {
            boolean isLocal = _context.clientManager().isLocal(client);
            if (!isLocal) {continue;}
            if (! _context.clientManager().shouldPublishLeaseSet(client)) {continue;}
            LeaseSet ls = _context.netDb().lookupLeaseSetLocally(client);
            if (ls == null) {continue;}
            Hash rkey = ls.getRoutingKey();
            TunnelPool in = clientInboundPools.get(client);
            String name = (in != null) ? DataHelper.escapeHTML(in.getSettings().getDestinationNickname()) : client.toBase64().substring(0,4);
            // closest to routing key today
            calculateRouterInfo(rkey, name, ris, points);
            // closest to routing key tomorrow
            nkey = rkgen.getNextRoutingKey(ls.getHash());
            calculateRouterInfo(nkey, name + " (tomorrow)", ris, points);
        }

        // Profile analysis
        addProfilePoints(ris, points);
        addVersionPoints(ris, points);
        if (_context.getProperty(PROP_BLOCK, DEFAULT_BLOCK)) {doBlocking(points);}
        return points;
    }

    /**
     * <p>A dummy list that always returns true on add.
     *
     * @since 0.9.57
     */
    private static class DummyList extends ArrayList<RouterInfo> {
        /** <p>Creates an empty placeholder list. */
        public DummyList() { super(0); }
        @Override
        public boolean add(RouterInfo ri) { return true; }
    }

    /**
     * <p>Blocklist and Banlist if configured.
     *
     * @param points the per-router scores, those at or over the threshold are banned
     * @since 0.9.41
     */
    private void doBlocking(Map<Hash, Points> points) {
        double threshold = DEFAULT_BLOCK_THRESHOLD;
        long now = _context.clock().now();
        long blockUntil = _context.getProperty(Analysis.PROP_BLOCKTIME, DEFAULT_BLOCK_TIME) + now;
        try {
            threshold = Double.parseDouble(_context.getProperty(PROP_THRESHOLD, Double.toString(DEFAULT_BLOCK_THRESHOLD)));
            if (threshold < MIN_BLOCK_POINTS) {threshold = MIN_BLOCK_POINTS;}
        } catch (NumberFormatException nfe) { /* ignored */         }
        Set<String> blocks = new HashSet<>();
        for (Map.Entry<Hash, Points> e : points.entrySet()) {
            double p = e.getValue().getPoints();
            if (p >= threshold) {
                Hash h = e.getKey();
                blocks.add(h.toBase64());
                RouterInfo ri = _context.netDb().lookupRouterInfoLocally(h);
                String ipPort = "UNKNOWN";
                if (ri != null) {
                    ipPort = TransportImpl.getRouterIPPort(ri);
                    if (ipPort == null || ipPort.isEmpty()) ipPort = "UNKNOWN";
                    for (RouterAddress ra : ri.getAddresses()) {
                        byte[] ip = ra.getIP();
                        if (ip != null) {_context.blocklist().add(ip, "Sybil " + h.toBase64());}
                        String host = ra.getHost();
                        if (host != null) {blocks.add(host);}
                    }
                }
                // Our own text: the cause is rendered in the console's ban
                // table, so it carries no RouterInfo field
                String reason = banCause(p);
                _context.banlist().banlistRouter(h, reason, null, null, blockUntil);
                _banLogger.logBan(h, ipPort, reason, blockUntil, ri);

                if (_log.shouldWarn()) {
                    _log.warn("Banning [" + h.toShortBase64() + "] -> Sybil Scan (" + fmt.format(p).replace(".00", "") + " points)");
                }
            }
        }
        if (!blocks.isEmpty())
            _persister.storeBlocklist(blocks, blockUntil);
    }

    /**
     * <p>The cause recorded for a router the analysis blocks: the analysis' name
     * and the score that reached the threshold, and nothing the peer chose to
     * call itself. The cause is shown in the console's ban table and searched
     * there for an address, and it used to carry the RouterInfo's version
     * string as well - up to 255 bytes of whatever the peer wrote, markup
     * included, rendered into the table on the console's own origin.
     *
     * @param points the score that reached the blocking threshold
     * @return the cause to record for the ban
     * @since 0.9.72+
     */
    static String banCause(double points) {
        // A formatter of its own: DecimalFormat is not thread-safe, and this
        // is reached from the analysis job and from the startup restore.
        String pts = new DecimalFormat("#0.00").format(points).replace(".00", "");
        return CAUSE_LABEL + " (" + pts + " points)";
    }

    /**
     * <p>Calculate average pairwise distance between floodfills and identifies routers that are
     * unusually close to each other.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @param pairs out parameter, sorted list of close router pairs
     * @return the mean pairwise XOR distance across the routers analyzed
     * @since 0.9.38 split out from renderPairDistance()
     */
    public double calculatePairDistance(List<RouterInfo> ris, Map<Hash, Points> points, List<Pair> pairs) {
        int sz = ris.size();
        double total = 0;
        for (int i = 0; i < sz; i++) {
            RouterInfo info1 = ris.get(i);
            // don't do distance calculation for non-floodfills
            if (!info1.getCapabilities().contains("f")) {continue;}
            for (int j = i + 1; j < sz; j++) {
                RouterInfo info2 = ris.get(j);
                // don't do distance calculation for non-floodfills
                if (!info2.getCapabilities().contains("f")) {continue;}
                BigInteger dist = HashDistance.getDistance(info1.getHash(), info2.getHash());
                if (pairs.isEmpty()) {
                    pairs.add(new Pair(info1, info2, dist));
                } else if (pairs.size() < PAIRMAX) {
                    pairs.add(new Pair(info1, info2, dist));
                    Collections.sort(pairs);
                } else if (dist.compareTo(pairs.get(PAIRMAX - 1).dist) < 0) {
                    pairs.set(PAIRMAX - 1, new Pair(info1, info2, dist));
                    Collections.sort(pairs);
                }
                total += biLog2(dist);
            }
        }

        double avg = total / (sz * sz / 2d);
        String other = _context.getBooleanProperty(PROP_NONFF) ? "router" : "floodfill";
        for (Pair p : pairs) {
            double distance = biLog2(p.dist);
            double point = MIN_CLOSE - distance;
            if (point < 0) {break;}  // sorted;
            point *= PAIR_DISTANCE_FACTOR;
            String b2 = p.r2.getHash().toBase64();
            addPoints(points, p.r1.getHash(), point, "Very close (" + fmt.format(distance) +
                          ") to other " + other + " <a href=\"netdb?r=" + b2 + "\">" + b2.substring(0,6) + "</a>");
            String b1 = p.r1.getHash().toBase64();
            addPoints(points, p.r2.getHash(), point, "Very close (" + fmt.format(distance) +
                          ") to other " + other + " <a href=\"netdb?r=" + b1 + "\">" + b1.substring(0,6) + "</a>");
        }
        return avg;
    }

    /** <p>One past the largest routing key, for wrap-around math. */
    private static final BigInteger BI_MAX = (new BigInteger("2")).pow(256);

    /**
     * <p>Finds the keyspace distance to the nearest listed router.
     *
     * @param h the router hash
     * @param ris routers ordered by distance
     * @return the smallest distance
     */
    private static double closestDistance(Hash h, List<RouterInfo> ris) {
        BigInteger min = BI_MAX;
        for (RouterInfo info : ris) {
            BigInteger dist = HashDistance.getDistance(h, info.getHash());
            if (dist.compareTo(min) < 0) {min = dist;}
        }
        return biLog2(min);
    }

    /**
     * <p>IPv4 only.
     *
     * @param ri the router whose addresses are scanned
     * @return the first 4-byte address, or null if the router has none
     */
    private static byte[] getIP(RouterInfo ri) {
        for (RouterAddress ra : ri.getAddresses()) {
            byte[] rv = ra.getIP();
            if (rv != null && rv.length == 4) {return rv;}
        }
        return null;
    }

    /**
     * <p>IPv6 only.
     *
     * @param ri the router whose addresses are scanned
     * @return the IPv6, skipping the localhost and NAT64 forms i2pd gets wrong, or null when
     *         there is none
     * @since 0.9.57
     */
    private static byte[] getIPv6(RouterInfo ri) {
        for (RouterAddress ra : ri.getAddresses()) {
            byte[] rv = ra.getIP();
                if (rv != null && rv.length == 16 &&
                    // i2pd bugs
                    !DataHelper.eq(rv, IPV6_LOCALHOST) && !DataHelper.eq(rv, 0, IPV6_NAT64, 0, 12)) {
                    return rv;
                }
        }
        return null;
    }

    /**
     * <p>Categorize routers by their proximity to our IP address, grouping them by /32, /24, /16
     * for IPv4 and /64, /48 for IPv6.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @param ri32 out parameter for routers with same IP as us
     * @param ri24 out parameter for routers in same /24 as us
     * @param ri16 out parameter for routers in same /16 as us
     * @param ri64 out parameter for routers in same IPv6 /64 as us
     * @param ri48 out parameter for routers in same IPv6 /48 as us
     * @since 0.9.38 split out from renderIPGroupsUs()
     */
    public void calculateIPGroupsUs(List<RouterInfo> ris, Map<Hash, Points> points,
                                    List<RouterInfo> ri32, List<RouterInfo> ri24, List<RouterInfo> ri16,
                                    List<RouterInfo> ri64, List<RouterInfo> ri48) {
        RouterInfo us = _context.router().getRouterInfo();
        byte[] ourIP = getIP(us);
        if (ourIP == null) {
            String last = _context.getProperty("i2np.lastIP");
            if (last != null)
                ourIP = Addresses.getIPOnly(last);
        }
        byte[] ourIPv6 = getIPv6(us);
        if (ourIPv6 == null) {
            String last = _context.getProperty("i2np.lastIPv6");
            if (last != null)
                ourIPv6 = Addresses.getIPOnly(last);
        }
        if (ourIP == null && ourIPv6 == null)
            return;

        String reason32;
        String reason24;
        String reason16;
        String reason64;
        String reason48;

        if (ourIP != null) {
            reason32 = "Same IP as <a href=\"/netdb?ip=" +
                       Addresses.toString(ourIP) +
                       "&amp;sybil\">us</a>";
            reason24 = "Same IPv4 /24 as <a href=\"/netdb?ip=" +
                       (ourIP[0] & 0xff) + '.' +
                       (ourIP[1] & 0xff) + '.' +
                       (ourIP[2] & 0xff) +
                       ".0/24&amp;sybil\">us</a>";
            reason16 = "Same IPv4 /16 as <a href=\"/netdb?ip=" +
                       (ourIP[0] & 0xff) + '.' +
                       (ourIP[1] & 0xff) +
                       ".0.0/16&amp;sybil\">us</a>";
        } else {
            reason32 = null;
            reason24 = null;
            reason16 = null;
        }
        if (ourIPv6 != null) {
            reason64 = "Same IPv6 /64 as <a href=\"/netdb?ip=" +
                        Integer.toString(((ourIPv6[0] << 8) & 0xff00) | (ourIPv6[1] & 0xff), 16) + ':' +
                        Integer.toString(((ourIPv6[2] << 8) & 0xff00) | (ourIPv6[3] & 0xff), 16) + ':' +
                        Integer.toString(((ourIPv6[4] << 8) & 0xff00) | (ourIPv6[5] & 0xff), 16) + ':' +
                        Integer.toString(((ourIPv6[6] << 8) & 0xff00) | (ourIPv6[7] & 0xff), 16) +
                        "::&amp;sybil\">us</a>";
            reason48 = "Same IPv6 /48 as <a href=\"/netdb?ip=" +
                        Integer.toString(((ourIPv6[0] << 8) & 0xff00) | (ourIPv6[1] & 0xff), 16) + ':' +
                        Integer.toString(((ourIPv6[2] << 8) & 0xff00) | (ourIPv6[3] & 0xff), 16) + ':' +
                        Integer.toString(((ourIPv6[4] << 8) & 0xff00) | (ourIPv6[5] & 0xff), 16) +
                        "::&amp;sybil\">us</a>";
        } else {
            reason64 = null;
            reason48 = null;
        }
        for (RouterInfo info : ris) {
            if (ourIP != null) {
                byte[] ip = getIP(info);
                if (ip == null)
                    continue;
                if (ip[0] == ourIP[0] && ip[1] == ourIP[1]) {
                    if (ip[2] == ourIP[2]) {
                        if (ip[3] == ourIP[3]) {
                            addPoints(points, info.getHash(), POINTS_US32, reason32);
                            ri32.add(info);
                        } else {
                            addPoints(points, info.getHash(), POINTS_US24, reason24);
                            ri24.add(info);
                        }
                    } else {
                        addPoints(points, info.getHash(), POINTS_US16, reason16);
                        ri16.add(info);
                    }
                }
            }
            if (ourIPv6 != null) {
                byte[] ip = getIPv6(info);
                if (ip == null)
                    continue;
                if (DataHelper.eq(ip, 0, ourIPv6, 0, 6)) {
                    if (ip[6] == ourIPv6[6] && ip[7] == ourIPv6[7]) {
                        addPoints(points, info.getHash(), POINTS_V6_US64, reason64);
                        ri64.add(info);
                    } else {
                        addPoints(points, info.getHash(), POINTS_V6_US48, reason48);
                        ri48.add(info);
                    }
                }
            }
        }
    }

    /**
     * <p>Categorize routers by their IP address to identify routers sharing the same IP.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of IP address (as Integer) to list of routers with that IP
     * @since 0.9.38 split out from renderIPGroups32()
     */
    public Map<Integer, List<RouterInfo>> calculateIPGroups32(List<RouterInfo> ris, Map<Hash, Points> points) {
        ObjectCounterUnsafe<Integer> oc = new ObjectCounterUnsafe<>();
        for (RouterInfo info : ris) {
            byte[] ip = getIP(info);
            if (ip == null)
                continue;
            Integer x = Integer.valueOf((int) DataHelper.fromLong(ip, 0, 4));
            oc.increment(x);
        }
        Map<Integer, List<RouterInfo>> rv = new HashMap<>();
        for (Integer ii : oc.objects()) {
            int count = oc.count(ii);
            if (count >= 2)
                rv.put(ii, new ArrayList<>(count));
        }
        for (Map.Entry<Integer, List<RouterInfo>> e : rv.entrySet()) {
            Integer ii = e.getKey();
            int count = oc.count(ii);
            double point = POINTS32 * (count - 1);
            int i = ii.intValue();
            int i0 = (i >> 24) & 0xff;
            int i1 = (i >> 16) & 0xff;
            int i2 = (i >> 8) & 0xff;
            int i3 = i & 0xff;
            String reason = "Same IP with <a href=\"/netdb?ip=" +
                            i0 + '.' + i1 + '.' + i2 + '.' + i3 + "&amp;sybil\">" +
                            (count - 1) + " other" + (( count > 2) ? "s" : "") + "</a>";
            for (RouterInfo info : ris) {
                byte[] ip = getIP(info);
                if (ip == null)
                    continue;
                if ((ip[0] & 0xff) != i0)
                    continue;
                if ((ip[1] & 0xff) != i1)
                    continue;
                if ((ip[2] & 0xff) != i2)
                    continue;
                if ((ip[3] & 0xff) != i3)
                    continue;
                e.getValue().add(info);
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /**
     * <p>Categorize routers by their /24 subnet to identify routers in the same /24 network.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of /24 network (as Integer) to list of routers in that network
     * @since 0.9.38 split out from renderIPGroups24()
     */
    public Map<Integer, List<RouterInfo>> calculateIPGroups24(List<RouterInfo> ris, Map<Hash, Points> points) {
        ObjectCounterUnsafe<Integer> oc = new ObjectCounterUnsafe<>();
        for (RouterInfo info : ris) {
            byte[] ip = getIP(info);
            if (ip == null)
                continue;
            Integer x = Integer.valueOf((int) DataHelper.fromLong(ip, 0, 3));
            oc.increment(x);
        }
        Map<Integer, List<RouterInfo>> rv = new HashMap<>();
        for (Integer ii : oc.objects()) {
            int count = oc.count(ii);
            if (count >= 2)
                rv.put(ii, new ArrayList<>(count));
        }
        FamilyKeyCrypto fkc = _context.router().getFamilyKeyCrypto();
        for (Map.Entry<Integer, List<RouterInfo>> e : rv.entrySet()) {
            Integer ii = e.getKey();
            int count = oc.count(ii);
            double point = POINTS24 * (count - 1);
            int i = ii.intValue();
            int i0 = i >> 16;
            int i1 = (i >> 8) & 0xff;
            int i2 = i & 0xff;
            String reason = "Same IPv4 /24 with <a href=\"/netdb?ip=" +
                            i0 + '.' + i1 + '.' + i2 + ".0/24&amp;sybil\">" +
                            (count - 1) + " other" + (( count > 2) ? "s" : "") + "</a>";
            for (RouterInfo info : ris) {
                byte[] ip = getIP(info);
                if (ip == null)
                    continue;
                if ((ip[0] & 0xff) != i0)
                    continue;
                if ((ip[1] & 0xff) != i1)
                    continue;
                if ((ip[2] & 0xff) != i2)
                    continue;
                if (fkc != null) {
                    String f = info.getOption("family");
                    if (f != null && _familyExemptPoints24.contains(f) &&
                        fkc.verify(info) == FamilyKeyCrypto.Result.STORED_KEY)
                        continue;
                }
                e.getValue().add(info);
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /**
     * <p>Categorize routers by their /16 subnet to identify routers in the same /16 network.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of /16 network (as Integer) to list of routers in that network
     * @since 0.9.38 split out from renderIPGroups16()
     */
    public Map<Integer, List<RouterInfo>> calculateIPGroups16(List<RouterInfo> ris, Map<Hash, Points> points) {
        ObjectCounterUnsafe<Integer> oc = new ObjectCounterUnsafe<>();
        for (RouterInfo info : ris) {
            byte[] ip = getIP(info);
            if (ip == null)
                continue;
            Integer x = Integer.valueOf((int) DataHelper.fromLong(ip, 0, 2));
            oc.increment(x);
        }
        Map<Integer, List<RouterInfo>> rv = new HashMap<>();
        for (Integer ii : oc.objects()) {
            int count = oc.count(ii);
            if (count >= 4)
                rv.put(ii, new ArrayList<>(count));
        }
        for (Map.Entry<Integer, List<RouterInfo>> e : rv.entrySet()) {
            Integer ii = e.getKey();
            int count = oc.count(ii);
            double point = POINTS16 * (count - 1);
            int i = ii.intValue();
            int i0 = i >> 8;
            int i1 = i & 0xff;
            String reason = "Same IPv4 /16 with <a href=\"/netdb?ip=" +
                            i0 + '.' + i1 + ".0.0/16&amp;sybil\">" +
                            (count - 1) + " other" + (( count > 2) ? "s" : "") + "</a>";
            for (RouterInfo info : ris) {
                byte[] ip = getIP(info);
                if (ip == null)
                    continue;
                if ((ip[0] & 0xff) != i0)
                    continue;
                if ((ip[1] & 0xff) != i1)
                    continue;
                e.getValue().add(info);
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /**
     * <p>Categorize routers by their IPv6 /64 subnet to identify routers in the same /64 network.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of IPv6 /64 network (as Long) to list of routers in that network
     * @since 0.9.57
     */
    public Map<Long, List<RouterInfo>> calculateIPGroups64(List<RouterInfo> ris, Map<Hash, Points> points) {
        ObjectCounterUnsafe<Long> oc = new ObjectCounterUnsafe<>();
        for (RouterInfo info : ris) {
            byte[] ip = getIPv6(info);
            if (ip == null)
                continue;
            Long x = Long.valueOf(DataHelper.fromLong8(ip, 0));
            oc.increment(x);
        }
        Map<Long, List<RouterInfo>> rv = new HashMap<>();
        for (Long ii : oc.objects()) {
            int count = oc.count(ii);
            if (count >= 2)
                rv.put(ii, new ArrayList<>(count));
        }
        for (Map.Entry<Long, List<RouterInfo>> e : rv.entrySet()) {
            Long ii = e.getKey();
            int count = oc.count(ii);
            double point = POINTS64 * (count - 1);
            long i = ii.longValue();
            int i0 = (int) ((i >> 56) & 0xff);
            int i1 = (int) ((i >> 48) & 0xff);
            int i2 = (int) ((i >> 40) & 0xff);
            int i3 = (int) ((i >> 32) & 0xff);
            int i4 = (int) ((i >> 24) & 0xff);
            int i5 = (int) ((i >> 16) & 0xff);
            int i6 = (int) ((i >> 8) & 0xff);
            int i7 = (int) (i & 0xff);
            String reason = "Same IPv6 /64 with <a href=\"/netdb?ip=" +
                            Integer.toString((i0 << 8) | i1, 16) + ':' +
                            Integer.toString((i2 << 8) | i3, 16) + ':' +
                            Integer.toString((i4 << 8) | i5, 16) + ':' +
                            Integer.toString((i6 << 8) | i7, 16) +
                            "::&amp;sybil\">" +
                            (count - 1) + " other" + (( count > 2) ? "s" : "") + "</a>";
            for (RouterInfo info : ris) {
                byte[] ip = getIPv6(info);
                if (ip == null)
                    continue;
                if ((ip[0] & 0xff) != i0)
                    continue;
                if ((ip[1] & 0xff) != i1)
                    continue;
                if ((ip[2] & 0xff) != i2)
                    continue;
                if ((ip[3] & 0xff) != i3)
                    continue;
                if ((ip[4] & 0xff) != i4)
                    continue;
                if ((ip[5] & 0xff) != i5)
                    continue;
                if ((ip[6] & 0xff) != i6)
                    continue;
                if ((ip[7] & 0xff) != i7)
                    continue;
                e.getValue().add(info);
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /**
     * <p>Categorize routers by their IPv6 /48 subnet to identify routers in the same /48 network.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of IPv6 /48 network (as Long) to list of routers in that network
     * @since 0.9.57
     */
    public Map<Long, List<RouterInfo>> calculateIPGroups48(List<RouterInfo> ris, Map<Hash, Points> points) {
        ObjectCounterUnsafe<Long> oc = new ObjectCounterUnsafe<>();
        for (RouterInfo info : ris) {
            byte[] ip = getIPv6(info);
            if (ip == null)
                continue;
            Long x = Long.valueOf(DataHelper.fromLong(ip, 0, 6));
            oc.increment(x);
        }
        Map<Long, List<RouterInfo>> rv = new HashMap<>();
        for (Long ii : oc.objects()) {
            int count = oc.count(ii);
            if (count >= 4)
                rv.put(ii, new ArrayList<>(count));
        }
        for (Map.Entry<Long, List<RouterInfo>> e : rv.entrySet()) {
            Long ii = e.getKey();
            int count = oc.count(ii);
            double point = POINTS48 * (count - 1);
            long i = ii.longValue();
            int i0 = (int) ((i >> 40) & 0xff);
            int i1 = (int) ((i >> 32) & 0xff);
            int i2 = (int) ((i >> 24) & 0xff);
            int i3 = (int) ((i >> 16) & 0xff);
            int i4 = (int) ((i >> 8) & 0xff);
            int i5 = (int) (i & 0xff);
            String reason = "Same IPv6 /48 with <a href=\"/netdb?ip=" +
                            Integer.toString((i0 << 8) | i1, 16) + ':' +
                            Integer.toString((i2 << 8) | i3, 16) + ':' +
                            Integer.toString((i4 << 8) | i5, 16) +
                            "::&amp;sybil\">" +
                            (count - 1) + " other" + (( count > 2) ? "s" : "") + "</a>";
            for (RouterInfo info : ris) {
                byte[] ip = getIPv6(info);
                if (ip == null)
                    continue;
                if ((ip[0] & 0xff) != i0)
                    continue;
                if ((ip[1] & 0xff) != i1)
                    continue;
                if ((ip[2] & 0xff) != i2)
                    continue;
                if ((ip[3] & 0xff) != i3)
                    continue;
                if ((ip[4] & 0xff) != i4)
                    continue;
                if ((ip[5] & 0xff) != i5)
                    continue;
                e.getValue().add(info);
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /**
     * <p>Categorize routers by their router family to identify routers in the same family.
     * Routers in verified families receive fewer points.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     * @return map of family name to list of routers in that family
     * @since 0.9.38 split out from renderIPGroupsFamily()
     */
    public Map<String, List<RouterInfo>> calculateIPGroupsFamily(List<RouterInfo> ris, Map<Hash, Points> points) {
        Map<String, List<RouterInfo>> rv = new HashMap<>();
        for (RouterInfo info : ris) {
            String fam = info.getOption("family");
            if (fam == null)
                continue;
            List<RouterInfo> fris = rv.get(fam);
            if (fris == null) {
                fris = new ArrayList<>(4);
                rv.put(fam, fris);
            }
            fris.add(info);
        }
        FamilyKeyCrypto fkc = _context.router().getFamilyKeyCrypto();
        String ourFamily = fkc != null ? fkc.getOurFamilyName() : null;
        for (Map.Entry<String, List<RouterInfo>> e : rv.entrySet()) {
            String s = e.getKey();
            List<RouterInfo> list = e.getValue();
            int count = list.size();
            String ss = DataHelper.escapeHTML(s);
            for (RouterInfo info : list) {
                double point;
                String reason;
                if (fkc != null) {
                    if (s.equals(ourFamily)) {
                        if (fkc.verifyOurFamily(info)) {
                            point = POINTS_OUR_FAMILY;
                            reason = "Our family \"" + ss + "\" with <a href=\"/netdb?fam=" + ss + "&amp;sybil\">" + (count - 1) +
                                     " other" + (( count > 2) ? "s" : "") + "</a>";
                        } else {
                            point = POINTS_BAD_OUR_FAMILY;
                            reason = "Spoofed our family \"" + ss + "\" with <a href=\"/netdb?fam=" + ss + "&amp;sybil\">" + (count - 1) +
                                     " other" + (( count > 2) ? "s" : "") + "</a>";
                        }
                    } else {
                        FamilyKeyCrypto.Result r = fkc.verify(info);
                        switch (r) {
                            case BAD_KEY:
                            case BAD_SIG:
                            case INVALID_SIG:
                            case NO_SIG:
                                point = POINTS_BAD_FAMILY;
                                reason = "Bad family config \"" + ss + '"';
                                break;

                            case STORED_KEY:
                                point = POINTS_FAMILY_VERIFIED;
                                if (count > 1)
                                    reason = "In verified family \"" + ss + "\" with <a href=\"/netdb?fam=" + ss + "&amp;sybil\">" + (count - 1) +
                                             " other" + (( count > 2) ? "s" : "") + "</a>";
                                else
                                    reason = "In verified family \"" + ss + '"';
                                break;

                            case NO_KEY:
                            case RI_KEY:
                            case UNSUPPORTED_SIG:
                            case NAME_CHANGED:
                            case SIG_CHANGED:
                            case NO_FAMILY:  // won't happen
                            default:
                                point = POINTS_FAMILY;
                                if (count > 1)
                                    reason = "In unverified family \"" + ss + "\" with <a href=\"/netdb?fam=" + ss + "&amp;sybil\">" + (count - 1) +
                                             " other" + (( count > 2) ? "s" : "") + "</a>";
                                else
                                    reason = "In unverified family \"" + ss + '"';
                                break;
                        }
                    }
                } else if (count > 1) {
                    point = POINTS_FAMILY;
                    reason = "In unverified family \"" + ss + "\" with <a href=\"/netdb?fam=" + ss + "&amp;sybil\">" + (count - 1) +
                             " other" + (( count > 2) ? "s" : "") + "</a>";
                } else {
                    point = POINTS_FAMILY;
                    reason = "In unverified family \"" + ss + '"';
                }
                addPoints(points, info.getHash(), point, reason);
            }
        }
        return rv;
    }

    /** <p>One day in milliseconds. */
    private static final long DAY = 24*60*60*1000L;

    /**
     * <p>Analyzes router profiles and adds Sybil points for banlisted, newly observed,
     * or poorly performing routers.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     */
    public void addProfilePoints(List<RouterInfo> ris, Map<Hash, Points> points) {
        Map<Hash, Banlist.Entry> banEntries = _context.banlist().getEntries();
        long now = _context.clock().now();
        RateAverages ra = RateAverages.getTemp();
        for (RouterInfo info : ris) {
            Hash h = info.getHash();
            if (_context.banlist().isBanlisted(h)) {
                StringBuilder buf = new StringBuilder("Banlist");
                Banlist.Entry entry = banEntries.get(h);
                if (entry != null && entry.cause != null) {
                        if (entry.causeCode != null)
                            buf.append(_t(entry.cause, entry.causeCode));
                        else
                            buf.append(_t(entry.cause));
                }
                addPoints(points, h, POINTS_BANLIST, buf.toString());
            }
            // don't do profile calcluations for non-floodfills
            if (!info.getCapabilities().contains("f"))
                continue;
            PeerProfile prof = _context.profileOrganizer().getProfileNonblocking(h);
            if (prof != null) {
                long heard = prof.getFirstHeardAbout();
                if (heard > 0) {
                    long age = Math.max(now - heard, 1);
                    if (age < 2 * DAY) {
                        // (POINTS_NEW / 48) for every hour under 48, max POINTS_NEW
                        double point = Math.min(POINTS_NEW, (2 * DAY - age) / (2 * DAY / POINTS_NEW));
                        addPoints(points, h, point,
                                  "First heard about: " + _t("{0} ago", DataHelper.formatDuration2(age).replace("&nbsp;", " ")));
                    }
                }
                DBHistory dbh = prof.getDBHistory();
                if (dbh != null) {
                    RateStat rs = dbh.getFailedLookupRate();
                    if (rs != null) {
                        Rate r = rs.getRate(RateConstants.ONE_HOUR);
                        if (r != null) {
                            r.computeAverages(ra, false);
                            if (ra.getTotalEventCount() > 0) {
                                double avg = 100 * ra.getAverage();
                                if (avg > 40)
                                    addPoints(points, h, (avg - 40) / 6.0, "Lookup fail rate: " + ((int) avg) + '%');
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * <p>Analyzes router versions and adds Sybil points for old, unreachable,
     * or non-floodfill routers.
     *
     * @param ris the list of router infos to analyze
     * @param points map to accumulate sybil points
     */
    public void addVersionPoints(List<RouterInfo> ris, Map<Hash, Points> points) {
        RouterInfo us = _context.router().getRouterInfo();
        if (us == null) return;
        String ourVer = us.getVersion();
        // TODO do the math once we hit version 1.0.0
        if (!ourVer.startsWith("0.9.")) return;
        ourVer = ourVer.substring(4);
        int dot = ourVer.indexOf('.');
        if (dot > 0)
            ourVer = ourVer.substring(0, dot);
        int minor;
        try {
            minor = Integer.parseInt(ourVer);
        } catch (NumberFormatException nfe) { return; }
        for (RouterInfo info : ris) {
            Hash h = info.getHash();
            String caps = info.getCapabilities();
            if (!caps.contains("R"))
                addPoints(points, h, POINTS_UNREACHABLE, "Unreachable: " + DataHelper.escapeHTML(caps));
            if (!caps.contains("f"))
                addPoints(points, h, POINTS_NONFF, "Non-floodfill");
            String hisFullVer = info.getVersion();
            if (!hisFullVer.startsWith("0.9.")) {
                if (!hisFullVer.startsWith("1."))
                    addPoints(points, h, POINTS_BAD_VERSION, "Strange version " + DataHelper.escapeHTML(hisFullVer));
                // TODO do the math once we hit version 1.0.0
                continue;
            }
            String hisVer = hisFullVer.substring(4);
            dot = hisVer.indexOf('.');
            if (dot > 0)
                hisVer = hisVer.substring(0, dot);
            int hisMinor;
            try {
                hisMinor = Integer.parseInt(hisVer);
            } catch (NumberFormatException nfe) { continue; }
            int howOld = minor - hisMinor;
            if (howOld < 3)
                continue;
            addPoints(points, h, howOld * VERSION_FACTOR, howOld + " versions behind (" + DataHelper.escapeHTML(hisFullVer) + ")");
        }
    }

    /**
     * <p>Build the version comparison report.
     *
     * @param us the local router hash
     * @param usName the local router's display name, already HTML escaped
     * @param ris will be re-sorted in place
     * @param points map of points per hash
     * @since 0.9.38 split out from renderRouterInfoHTML()
     */
    public void calculateRouterInfo(Hash us, String usName,
                                     List<RouterInfo> ris, Map<Hash, Points> points) {
        Collections.sort(ris, new RouterInfoRoutingKeyComparator(us));
        int count = Math.min(MAX, ris.size());
        for (int i = 0; i < count; i++) {
            RouterInfo ri = ris.get(i);
            // don't do distance calculation for non-floodfills
            if (!ri.getCapabilities().contains("f"))
                continue;
            BigInteger bidist = HashDistance.getDistance(us, ri.getHash());
            double dist = biLog2(bidist);
            double point = MIN_CLOSE - dist;
            if (point <= 0)
                break;
            point *= OUR_KEY_FACTOR;
            addPoints(points, ri.getHash(), point, "Very close (" + fmt.format(dist) + ") to our key " + usName + ": " + us.toBase64());
        }
    }

    /**
     * <p>For debugging
     * http://forums.sun.com/thread.jspa?threadID=597652
     *
     * @param a the value to take the base 2 logarithm of
     * @return the base 2 logarithm of a, as a double
     * @since 0.7.14
     */
    private static double biLog2(BigInteger a) {
        return Util.biLog2(a);
    }

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Translates a console string.
     *
     * @param s the string to translate
     * @return the translated text
     */
    private String _t(String s) {
        return Translate.getString(s, _context, BUNDLE_NAME);
    }

    /**
     * <p>Translate a string with a parameter
     * This is a lot more expensive than _t(s), so use sparingly.
     *
     * @param s string to be translated containing {0}
     *          The {0} will be replaced by the parameter.
     *          Single quotes must be doubled, i.e. ' -&gt; '' in the string.
     * @param o parameter, not translated.
     *          To translate parameter also, use _t("foo {0} bar", _t("baz"))
     *          Do not double the single quotes in the parameter.
     *          Use autoboxing to call with ints, longs, floats, etc.
     * @return the translated string, with {0} replaced by the parameter
     */
    private String _t(String s, Object o) {
        return Translate.getString(s, o, _context, BUNDLE_NAME);
    }
}
