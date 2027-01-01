package net.i2p.router.peermanager;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Tracks peer capabilities and manages the periodic profile reorganization cycle.
 * <p>
 * Responsibilities:
 * - Maintains `_peersByCapability` index (character → Set of Hash) for quick capability lookups
 * - Runs Reorg on SimpleTimer2 which calls
 * {@link net.i2p.router.peermanager.ProfileOrganizer#reorganize} at adaptive intervals
 * (30s early uptime → 90s medium → 250s steady state)
 * - Periodically stores profiles to disk via {@link ProfilePersistenceHelper} (every 15 min)
 * - Loads stored profiles from disk on startup in a background thread
 * - Selects peers for PeerTestJob via selectPeers(criteria) — PURPOSE_TEST only
 * <p>
 * Profile persistence:
 * - Only Tier 1 (Active) and Tier 2 (Passive) profiles are written to disk
 * - Gossip-only (Tier 3) profiles are kept in memory but never persisted
 * - Profiles older than EXPIRE_AGE (7 days) are deleted after store.
 */
class PeerManager {
    /** <p>Logger for the peer manager. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The organizer holding the peer profiles. */
    private final ProfileOrganizer _organizer;
    /** <p>Helper reading and writing the profiles. */
    private final ProfilePersistenceHelper _persistenceHelper;
    /** <p>Peer hashes, by capability flag. */
    private final Map<Character, Set<Hash>> _peersByCapability;
    /** <p>Value strings are lower case. */
    private final Map<Hash, String> _capabilitiesByPeer;
    /** <p>True while the profiles are being stored. */
    private final AtomicBoolean _storeLock = new AtomicBoolean();
    /** <p>When the profiles were last stored. */
    private volatile long _lastStore;
    /** <p>Alternates the half of the peers evicted. */
    private boolean _evictToggle;

    /** <p>Interval between profile reorganizations. */
    private static final long REORGANIZE_TIME = 30*1000L;
    /** <p>Reorganization interval on slow routers. */
    private static final long REORGANIZE_TIME_MEDIUM = 90*1000L;
    /**
     * <p>We don't want this much longer than the average connect time,
     * as the CapacityCalculator now includes connection as a factor.
     * This must also be less than 10 minutes, which is the shortest
     * Rate contained in the profile, as the Rates must be coalesced.
     */
    static final long REORGANIZE_TIME_LONG = 250*1000L;
    /** <p>After first two hours of uptime ~= 246. */
    static final int REORGANIZES_PER_DAY = 256;
    /** <p>Interval between profile stores. */
    private static final long STORE_TIME = 15*60*1000L; // how frequently we write profiles to disk
    /** <p>Age after which a profile is dropped. */
    private static final long EXPIRE_AGE = 7*24*60*60*1000L;
    /**
     * <p>Timeout for a RouterInfo lookup issued on behalf of a stored profile whose peer
     * the netdb cannot resolve, in ms.
     *
     * @since 0.9.72+
     */
    private static final long ADDRESS_REFRESH_TIMEOUT_MS = 30 * 1000L;

    /**
     * <p>Capability letters the manager indexes its per-capability peer sets by.
     */
    public static final String TRACKED_CAPS = "" +
        FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL +
        RouterInfo.CAPABILITY_HIDDEN +
        Router.CAPABILITY_BW12 +
        Router.CAPABILITY_BW32 +
        Router.CAPABILITY_BW64 +
        Router.CAPABILITY_BW128 +
        Router.CAPABILITY_BW256 +
        Router.CAPABILITY_BW512 +
        Router.CAPABILITY_BW_UNLIMITED +
        Router.CAPABILITY_REACHABLE +
        Router.CAPABILITY_UNREACHABLE +
        Router.CAPABILITY_CONGESTION_MODERATE +
        Router.CAPABILITY_CONGESTION_SEVERE +
        Router.CAPABILITY_NO_TUNNELS;

    /**
     * <p>Profiles are now loaded in a separate thread,
     * so this should return quickly.
     *
     * @param context the router context, whose profile organizer and log manager
     *                seed the peer indexes
     */
    public PeerManager(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(PeerManager.class);
        _persistenceHelper = new ProfilePersistenceHelper(context);
        _organizer = context.profileOrganizer();
        _organizer.setUs(context.routerHash());
        _capabilitiesByPeer = new ConcurrentHashMap<>(256);
        _peersByCapability = new HashMap<>(TRACKED_CAPS.length());
        for (int i = 0; i < TRACKED_CAPS.length(); i++) {
            _peersByCapability.put(Character.valueOf(Character.toLowerCase(TRACKED_CAPS.charAt(i))), new ConcurrentHashSet<>());
        }
        loadProfilesInBackground();
    }

    /** <p>Timer reorganizing the peer profiles. */
    private class Reorg extends SimpleTimer2.TimedEvent {
        /**
         * <p>Create the timer event for periodic profile reorganization.
         */
        public Reorg() {super(_context.simpleTimer2(), REORGANIZE_TIME);}
        /**
         * <p>Start a reorg thread when the timer fires.
         * <p>
         * A fresh thread per fire: a Thread cannot be restarted once it has
         * terminated, so reusing one and guarding on isAlive() throws
         * IllegalThreadStateException from the second fire onward and stops
         * profile reorganization for the life of the router. One thread object
         * every 30-250s is not worth that.
         */
        public void timeReached() {(new ReorgThread(this)).start();}
    }

    /**
     * <p>Reorganize the profiles. Also periodically store them,
     * and delete very old ones.
     * <p>
     * This takes too long to run on the SimpleTimer2 queue.
     *
     * @since 0.9.10
     */
    private class ReorgThread extends I2PThread {
        /** <p>The reorganization timer instance. */
        private final SimpleTimer2.TimedEvent _event;

        /**
         * <p>Create the thread that performs the reorganization.
         *
         * @param event the timer event used to schedule the next reorganization
         */
        public ReorgThread(SimpleTimer2.TimedEvent event) {
            super("PeerMgrReorg");
            setDaemon(true);
            _event = event;
        }

        /**
         * <p>Reorganize the profiles, periodically storing them and evicting stale ones.
         */
        public void run() {
            long start = System.currentTimeMillis();
            long uptime = _context.router().getUptime();
            try {_organizer.reorganize(true);}
            catch (Exception t) {_log.log(Log.CRIT, "Error evaluating profiles", t);}
            // Evict profiles for peers no longer in netdb
            // Run after every other reorganize when uptime > 2h
            if (uptime > 2*60*60*1000L && _evictToggle) {
                try {_organizer.evictProfilesNotInNetdb();}
                catch (Exception t) {_log.log(Log.CRIT, "Error evicting stale profiles", t);}
            }
            _evictToggle = !_evictToggle;
            long orgtime = System.currentTimeMillis() - start;
            if (_lastStore == 0) {_lastStore = start;}
            else if (start - _lastStore > STORE_TIME) {
                _lastStore = start;
                try {
                    if (_log.shouldInfo())
                        _log.info("Started writing peer profiles to disk");
                    storeProfiles();
                    if (uptime > 4*60*60*1000L) {
                        int count = _persistenceHelper.deleteOldProfiles(EXPIRE_AGE);
                        if (count > 0 && _log.shouldInfo()) {_log.info("Deleted " + count + " old profiles");}
                    }
                    // The store pass creates files this class has never counted, so
                    // the on-disk number is refreshed here, on the same cadence as
                    // the write itself. Without it the console page and the
                    // peer.storedProfileCount gauge carried the count from the last
                    // load - measured live as 8,000 against 11,188 files.
                    int stored = _persistenceHelper.recountStoredProfiles();
                    long finished = System.currentTimeMillis();
                    if (_log.shouldInfo())
                        _log.info("Finished writing peer profiles to disk -> Stored: " + stored +
                                  " files * Took: " + (finished - start) + "ms");
                } catch (Exception t) {_log.log(Log.CRIT, "Error storing profiles", t);}
            }
            long delay;
            if (orgtime > 1000 || uptime > 2*60*60*1000L) {delay = REORGANIZE_TIME_LONG;}
            else if (uptime > 10*60*1000L) {delay = REORGANIZE_TIME_MEDIUM;}
            else {delay = REORGANIZE_TIME;}
            _event.schedule(delay);
        }
    }

    /**
     * <p>Write active profiles to disk.
     */
    void storeProfiles() {
        // Don't overwrite disk profiles when testing
        if (_context.commSystem().isDummy()) {return;}
        long now = _context.clock().now();
        long cutoff = now - EXPIRE_AGE;
        // lock in case shutdown bumps into periodic store
        if (!_storeLock.compareAndSet(false, true)) {
            _log.error("Cannot write profiles to disk, storelock is enabled");
            return;
        }
        int i = 0;
        int total;
        try {
            Set<Hash> peers = selectPeers();
            total = peers.size();
            for (Hash peer : peers) {
                if (storeProfile(peer, cutoff)) {i++;}
            }
        } finally {_storeLock.set(false);}
        if (_log.shouldInfo()) {_log.info("Stored " + i + " out of " + total + " profiles");}
    }

    /**
     * <p>Drops every tracked peer profile and the capability index built from them,
     * for a router that is not going to reuse this state.
     *
     * @since 0.8.8
     */
    void clearProfiles() {
        _organizer.clearProfiles();
        _capabilitiesByPeer.clear();
        for (Set<Hash> p : _peersByCapability.values()) {p.clear();}
    }

    /**
     * <p>All tracked peers from the organizer.
     *
     * @return the peer hashes, never null, empty if none are tracked
     */
    Set<Hash> selectPeers() {return _organizer.selectAllPeers();}

    /**
     * <p>Save a peer's profile to disk if it is still usable.
     *
     * @param peer the peer whose profile may be written to disk
     * @param cutoff only store if most recent activity is newer than this (absolute time)
     * @return true if the profile was written to disk, false if it was skipped
     */
    private boolean storeProfile(Hash peer, long cutoff) {
        PeerProfile prof = _organizer.getProfile(peer);
        if (prof == null) return false;
        // Recalculate low-latency flag from accumulated peer test data before persisting,
        // so the flag reflects current conditions on the next startup.
        prof.recalculateLowLatency();
        // Persist profiles that have tunnel history or non-trivial DB history.
        // Floodfills we've queried have DB history (lookup/store success/failure)
        // but may never have accepted or rejected one of our tunnel builds.
        // Without persisting them, firstHeardAbout resets to "now" on every
        // restart and classifyFloodfillPeer() marks them BAD for 45 minutes.
        if (!prof.hasTunnelHistory() && !prof.hasDBActivity()) {return false;}
        // Only persist Tier 1 (Active) and Tier 2 (Passive) profiles.
        // Gossip-only profiles (Tier 3) are kept in memory briefly but never written to disk.
        if (prof.getLastSendSuccessful() > 0 || prof.getLastHeardFrom() > 0) {
            long latestActivity = Math.max(prof.getLastSendSuccessful(), prof.getLastHeardFrom());
            if (latestActivity > cutoff && !isLowBandwidthPeer(peer) &&
                _persistenceHelper.writeProfile(prof)) {return true;}
        }
        return false;
    }

    /**
     * <p>Is this peer in a bandwidth tier too low to be worth remembering across a
     * restart?
     * <p>K, L, M and Unknown are the tiers a peer advertises when it cannot or will
     * not commit bandwidth. Their profiles are still tracked in memory, where they
     * matter to selection and to the fast/high-cap tiers; what is not worth the
     * disk is the persisted history of a peer whose RouterInfo already tells us it
     * will not host a tunnel usefully.
     * <p>A missing or unreadable RouterInfo is <em>not</em> treated as low
     * bandwidth: absence of evidence is not evidence, and refusing to persist a peer
     * we simply have not looked up yet would discard the very profiles a floodfill
     * lookup would then have to rebuild.
     *
     * @param peer hash of the peer to classify
     * @return true if the peer advertises K, L, M or Unknown bandwidth
     * @since 0.9.71+
     */
    private boolean isLowBandwidthPeer(Hash peer) {
        RouterInfo info = (RouterInfo) _context.netDb().lookupLocallyWithoutValidation(peer);
        if (info == null) {return false;}
        String tier = info.getBandwidthTier();
        return "K".equals(tier) || "L".equals(tier) || "M".equals(tier) || "Unknown".equals(tier);
    }

    /**
     * <p>Load the profiles in a separate thread, so we don't spend
     * forever in the constructor (slowing down the Router constructor
     * via {@link net.i2p.router.RouterContext#initAll}).
     * This also instantiates Reorg, so only call this once.
     *
     * @since 0.8.8
     */
    private void loadProfilesInBackground() {(new I2PThread(new ProfileLoader(), "PeerProfLoad")).start();}

    /**
     * <p>
     * Load the profiles and instantiate Reorg, waiting for 60s uptime to allow the routerinfos to load first.
     *
     * @since 0.8.8
     */

    private class ProfileLoader implements Runnable {
        /** <p>Reads the stored peer profiles at startup. */
        private ProfileLoader() {}
        /** <p>The router, used for its uptime. */
        Router r = _context.router();
        /** <p>How long the router has been up, in milliseconds. */
        long uptime = (r != null) ? r.getUptime() : 0L;

        /**
         * <p>Load the stored profiles and start the reorg timer once the router is up.
         */
        @Override
        public void run() {
            if (uptime < 60 * 1000L) {
                try {Thread.sleep(60 * 1000L - uptime);}
                catch (InterruptedException e) {Thread.currentThread().interrupt();}
            }
            loadProfiles();
            new Reorg();
        }
    }

    /**
     * <p>This may take a long time - 30 seconds or more.
     */
    void loadProfiles() {
        // Peers whose profile survived but whose RouterInfo the netdb cannot supply.
        // Collected during the read so the drain below knows what to go and fetch.
        Set<Hash> missingRouterInfo = new HashSet<>(256);
        _persistenceHelper.setMissingRouterInfoSink(missingRouterInfo);
        List<PeerProfile> profiles;
        try {
            profiles = _persistenceHelper.readProfiles();
        } finally {
            _persistenceHelper.setMissingRouterInfoSink(null);
        }
        for (PeerProfile prof : profiles) {_organizer.addProfile(prof);}

        int noted = 0;
        for (Hash peer : missingRouterInfo) {
            if (_organizer.noteMissingRouterInfo(peer)) {noted++;}
        }
        if (noted > 0 && _log.shouldInfo()) {
            _log.info("Loaded " + noted + " profiles whose RouterInfo is missing -> " +
                      "Requesting them in batches of " +
                      RouterInfoRefresher.MISSING_ROUTERINFO_BATCH);
        }
        if (noted > 0) {new MissingRouterInfoDrain().schedule(0);}
    }

    /**
     * <p>Requests RouterInfos for stored profiles whose peer the netdb cannot resolve.
     * <p>Scheduled once loading finishes, then every
     * {@link RouterInfoRefresher#MISSING_ROUTERINFO_MIN_INTERVAL_MS}. The lookups are
     * fire-and-forget, so the timer thread only issues them and returns; the netdb
     * negatively caches keys it has already failed to resolve, so a peer that never
     * comes back is cheap to keep skipping.
     *
     * @since 0.9.72+
     */
    private class MissingRouterInfoDrain extends SimpleTimer2.TimedEvent {

        /** <p>Builds the timer draining the missing router info set. */
        MissingRouterInfoDrain() {super(_context.simpleTimer2(), 0);}

        @Override
        public void timeReached() {
            long now = _context.clock().now();
            try {
                if (_organizer.mayDrainMissingRouterInfo(now)) {
                    List<Hash> batch = _organizer.takeMissingRouterInfoBatch(now);
                    for (Hash peer : batch) {
                        // null, null: fire and forget. A reply arrives through the netdb
                        // rather than a callback, and a failed lookup is negatively cached.
                        _context.netDb().lookupRouterInfo(peer, null, null,
                                                          ADDRESS_REFRESH_TIMEOUT_MS);
                    }
                    if (!batch.isEmpty()) {
                        _context.statManager().addRateData("peermanager.routerInfoRequested", batch.size());
                    }
                }
                int pending = _organizer.getMissingRouterInfoPending();
                if (pending > 0) {reschedule(RouterInfoRefresher.MISSING_ROUTERINFO_MIN_INTERVAL_MS);}
                else if (_log.shouldInfo()) {
                    _log.info("Finished requesting RouterInfos for stored profiles");
                }
            } catch (RuntimeException re) {
                _log.log(Log.WARN, "Missing-RouterInfo drain failed", re);
                reschedule(RouterInfoRefresher.MISSING_ROUTERINFO_MIN_INTERVAL_MS);
            }
        }
    }

    /**
     * <p>Find some peers that meet the criteria and we have the netDb info for locally.
     * Returned list will not include ourselves.
     * <p>
     * Only supports PURPOSE_TEST — used exclusively by {@link PeerTestJob}.
     * Other purpose constants were removed; add new purposes as needed.
     *
     * @param criteria supplies the selection purpose and the minimum number of
     *                 peers to gather before falling back
     * @return up to the requested number of peer hashes, excluding ourselves;
     *         the list may be shorter or empty if too few peers are known
     */
    List<Hash> selectPeers(PeerSelectionCriteria criteria) {
        Set<Hash> peers = new HashSet<>(criteria.getMinimumRequired());
        // not a singleton, SANFP adds to it
        Set<Hash> exclude = new HashSet<>(1);
        exclude.add(_context.routerHash());
        switch (criteria.getPurpose()) {
            case PeerSelectionCriteria.PURPOSE_TEST:
                int needed = criteria.getMinimumRequired();
                _organizer.selectFastPeers(needed, exclude, peers);
                needed = Math.max(0, criteria.getMinimumRequired() - peers.size());

                if (needed > 0) {
                    _organizer.selectHighCapacityPeers(needed, exclude, peers);
                    needed = Math.max(0, needed - peers.size());
                }

                if (needed > 0) {
                    _organizer.selectActiveNotFailingPeers(needed, exclude, peers);
                }

                break;

            default:
                throw new UnsupportedOperationException();
        }
        if (peers.isEmpty()) {
            if (_log.shouldWarn())
                _log.warn("We ran out of peers when looking for reachable ones"
                          + " -> Falling back to non-failing peers"
                          + "\n* High capacity peers: " + _organizer.countHighCapacityPeers()
                          + " * Fast peers: " + _organizer.countFastPeers());
            _organizer.selectActiveNotFailingPeers(criteria.getMinimumRequired(), exclude, peers);
        }
        return new ArrayList<>(peers);
    }

    /**
     * <p>Non-blocking test peer selection.  Returns null if the read lock
     * cannot be acquired (reorganize in progress).  Used exclusively by
     * {@link PeerTestJob} to avoid blocking the job queue thread.
     *
     * @param needed how many peers to gather at most
     * @return selected peers, or null if lock not acquired
     * @since 0.9.71+
     */
    List<Hash> selectTestPeersNonBlocking(int needed) {
        Set<Hash> peers = new HashSet<>(needed);
        Set<Hash> exclude = new HashSet<>(1);
        exclude.add(_context.routerHash());
        if (!_organizer.selectTestPeersNonBlocking(needed, exclude, peers)) {
            return null;
        }
        return new ArrayList<>(peers);
    }

    /**
     * <p>Records the capability string a peer advertised and reindexes it in the
     * per-capability lookup, dropping any capability it no longer holds.
     *
     * @param peer the router whose capabilities are being recorded
     * @param caps non-null, case is ignored
     */
    public void setCapabilities(Hash peer, String caps) {
        if (_log.shouldDebug()) {
            _log.debug("Capabilities for [" + peer.toShortBase64() + "] set to " + caps.replace("XO", "X").replace("PO", "P"));
        }

        caps = caps.toLowerCase(Locale.US);
        String oldCaps = _capabilitiesByPeer.put(peer, caps);
        if (caps.equals(oldCaps)) {return;}
        if (oldCaps != null) {
            for (int i = 0; i < oldCaps.length(); i++) {
                char c = oldCaps.charAt(i);
                if (caps.indexOf(c) < 0) {
                    Set<Hash> peers = locked_getPeers(c);
                    if (peers != null) {peers.remove(peer);}
                }
            }
        }
        for (int i = 0; i < caps.length(); i++) {
            char c = caps.charAt(i);
            if ((oldCaps != null) && (oldCaps.indexOf(c) >= 0)) {continue;}
            Set<Hash> peers = locked_getPeers(c);
            if (peers != null) {peers.add(peer);}
        }
    }

    /**
     * <p>Locking no longer required.
     *
     * @param c the capability character, any case, lower-cased before the lookup
     * @return the peers with that capability, null if none are tracked for it
     */
    private Set<Hash> locked_getPeers(char c) {
        c = Character.toLowerCase(c);
        return _peersByCapability.get(Character.valueOf(c));
    }

    /**
     * <p>Remove all capabilities for the peer from the index.
     *
     * @param peer the router to drop from every capability bucket
     */
    public void removeCapabilities(Hash peer) {
        if (_log.shouldDebug()) {_log.debug("Removing capabilities from [" + peer.toShortBase64() + "]");}
        String oldCaps = _capabilitiesByPeer.remove(peer);
        if (oldCaps != null) {
            for (int i = 0; i < oldCaps.length(); i++) {
                char c = oldCaps.charAt(i);
                Set<Hash> peers = locked_getPeers(c);
                if (peers != null) {peers.remove(peer);}
            }
        }
    }

    /**
     * <p>Every tracked peer advertising a capability.
     *
     * @param capability the advertised capability letter, matched case-insensitively
     * @return an unmodifiable set, empty if no peer advertises it
     */
    public Set<Hash> getPeersByCapability(char capability) {
        Set<Hash> peers = locked_getPeers(capability);
        if (peers != null) {return Collections.unmodifiableSet(peers);}
        return Collections.emptySet();
    }

    /**
     * <p>How many tracked peers advertise a capability.
     *
     * @param capability the advertised capability letter, matched case-insensitively
     * @return the number of tracked peers advertising it, 0 if none
     * @since 0.9.45
     */
    public int countPeersByCapability(char capability) {
        Set<Hash> peers = locked_getPeers(capability);
        if (peers != null) {return peers.size();}
        return 0;
    }
}
