package org.klomp.snark.dht;

/*
 *  From zzzot, relicensed to GPLv2 or later
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import org.klomp.snark.SnarkLogFormatter;

/**
 * <p>The tracker stores peers, i.e. Dest hashes (not nodes).
 *
 * @since 0.9.2
 */
class DHTTracker {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The torrents whose peers are tracked. */
    private final Torrents _torrents;

    /** <p>How long built bloom filters are reused before being rebuilt. */
    private static final long FILTER_CACHE_TIME = 60 * 1000;

    /** <p>Cached BEP 33 bloom filters per torrent, keyed by info hash. */
    private final Map<InfoHash, FilterCache> _filterCache = new HashMap<>(16);

    /** <p>How long built bloom filters are reused before being rebuilt. */
    private final long _filterCacheTime;
    /** <p>Age after which a tracked entry expires. */
    private long _expireTime;
    /** <p>Logger for the DHT tracker. */
    private final Log _log;
    /** <p>True while the tracker runs. */
    private volatile boolean _isRunning;

    /** <p>Not current; updated by the cleaner. */
    private int _peerCount;

    /** <p>Not current; updated by the cleaner. */
    private int _torrentCount;

    /** <p>Stagger with other cleaners. */
    private static final long CLEAN_TIME = (long) 199 * 1000;

    /** <p>No guidance in BEP 5; Vuze is 8h. Under sustained pressure the cleaner descends here. */
    private static final long MIN_EXPIRE_TIME = 15 * (long) 60 * 1000;
    /** <p>Step adjusting the expire time by entry count. */
    private static final long DELTA_EXPIRE_TIME = 3 * (long) 60 * 1000;

    /**
     * <p>Base allowance for the global peer store. The effective ceiling is
     * this floor scaled up by {@link #MAX_PEERS_PER_TORRENT} per torrent
     * being tracked, see {@link #getMaxPeers(int)}. Because each torrent is
     * already LRU trimmed to MAX_PEERS_PER_TORRENT every sweep and admission
     * is capped at ABSOLUTE_MAX_PER_TORRENT, this global bound is a backstop,
     * not the primary limiter.
     */
    static final int MAX_PEERS = 400;

    /** <p>How many recent peers to retain per torrent; admission allows up to twice this between sweeps. */
    static final int MAX_PEERS_PER_TORRENT = 250;
    /** <p>Most peers stored for one torrent. */
    private static final int ABSOLUTE_MAX_PER_TORRENT = MAX_PEERS_PER_TORRENT * 2;
    /** <p>Most torrents tracked at once. */
    private static final int MAX_TORRENTS = 2000;

    /** <p>Upper bound on cached filter entries; the swarm map holds up to {@link #MAX_TORRENTS}. */
    private static final int MAX_FILTER_CACHE = MAX_TORRENTS / 4;

    /**
     * <p>The maximum expiration period, scaled by how many peers are known:
     * the fewer peers we know, the longer we keep them around.
     * Tiers are aligned with the per-torrent retention cap {@link #MAX_PEERS_PER_TORRENT};
     * a single torrent approaching its cap keeps a 2-hour window, so a few
     * healthy swarms do not churn peers that are merely quiet.
     *
     * @param peerCount the number of peers currently known
     * @return the maximum expiration period in milliseconds
     */
    static long getMaxExpireTime(int peerCount) {
        if (peerCount <= MAX_PEERS_PER_TORRENT) {
            return 4 * 60 * 60 * 1000L;             // 4 hours; fewer than one torrent's worth
        } else if (peerCount < 2 * MAX_PEERS_PER_TORRENT) {
            return 2 * 60 * 60 * 1000L;             // 2 hours; up to two torrents' worth
        } else if (peerCount < 4 * MAX_PEERS_PER_TORRENT) {
            return 60 * 60 * 1000L;                 // 1 hour; a few torrents' worth
        } else {
            return 30 * 60 * 1000L;                 // 30 minutes; many torrents, keep them fresh
        }
    }

    /**
     * <p>The dynamic ceiling for the global peer store: a fixed base allowance
     * plus a per-torrent budget, so torrents loaded at runtime get their share
     * rather than contending for one fixed cap. The per-torrent LRU trim and
     * the ABSOLUTE_MAX_PER_TORRENT admission cap are the real limiters; this
     * is a backstop for many simultaneously large swarms.
     *
     * @param torrentCount how many torrents have stored peers
     * @return the peer-count threshold above which expiration is tightened
     * @since 0.9.71
     */
    static int getMaxPeers(int torrentCount) {
        return MAX_PEERS + torrentCount * MAX_PEERS_PER_TORRENT;
    }

    /**
     * <p>Create a tracker for the given context.
     *
     * @param ctx the app context
     */
    DHTTracker(I2PAppContext ctx) {
        this(ctx, FILTER_CACHE_TIME);
    }

    /**
     * <p>Construct a tracker that caches each built bloom filter for the default
     * reuse interval.
     *
     * @param ctx the app context
     * @param filterCacheTime how long built bloom filters are reused, milliseconds; for tests
     */
    DHTTracker(I2PAppContext ctx, long filterCacheTime) {
        _context = ctx;
        _torrents = new Torrents();
        _filterCacheTime = filterCacheTime;
        _expireTime = getMaxExpireTime(0);
        _log = _context.logManager().getLog(DHTTracker.class);
    }

    /** <p>Mark the tracker live and start the timer that expires stale torrents and peers. */
    public void start() {
        _isRunning = true;
        new Cleaner();
    }

    /** <p>Stop the tracker. */
    void stop() {
        _torrents.clear();
        _isRunning = false;
    }

    /**
     * <p>Announce a peer for a torrent.
     *
     * @param ih the info hash of the torrent
     * @param hash the peer's destination hash
     * @param isSeed true if the peer is a seed
     */
    void announce(InfoHash ih, Hash hash, boolean isSeed) {
        Peers peers = _torrents.get(ih);
        if (peers == null) {
            if (_torrents.size() >= MAX_TORRENTS) return;
            peers = new Peers();
            Peers peers2 = _torrents.putIfAbsent(ih, peers);
            if (peers2 != null) peers = peers2;
        }

        if (peers.size() < ABSOLUTE_MAX_PER_TORRENT) {
            Peer peer = new Peer(hash.getData());
            Peer peer2 = peers.putIfAbsent(peer, peer);
            boolean joined = peer2 == null;
            if (peer2 != null) peer = peer2;
            peer.setLastSeen(_context.clock().now());
            // don't let false trump true, as not all sources know the seed status
            boolean becameSeed = isSeed && !peer.isSeed();
            if (isSeed) peer.setSeed(true);
            // The checker re-announces us on every pass, so the same peer with the
            // same seed flag is not news - 13,154 lines in a four hour window, all
            // but a handful of them the same peer re-announcing itself. Say it when
            // the peer joins the torrent's list or starts seeding it.
            if (_log.shouldDebug() && (joined || becameSeed)) {
                _log.debug("Announcing " + SnarkLogFormatter.dest(hash) + " to the DHT -> "
                           + (joined ? "Joined the torrent's peer list" : "Now seeding")
                           + " * Infohash: " + SnarkLogFormatter.infoHash(ih.getData()));
            }
        } else {
            // We don't update setLastSeen here so that the peer
            // will expire, allowing new peers to come in.
        }
    }

    /**
     * <p>Remove a peer from a torrent's peer list.
     *
     * @param ih the info hash of the torrent
     * @param hash the peer's destination hash
     */
    void unannounce(InfoHash ih, Hash hash) {
        Peers peers = _torrents.get(ih);
        if (peers == null) return;
        peers.remove(hash);
    }

    /**
     * <p>Fetch peers for a torrent.
     * Caller's responsibility to remove himself from the list.
     *
     * @param ih the info hash of the torrent
     * @param max maximum number of peers to return
     * @param noSeeds true if we do not want seeds in the result
     * @return mutable list or empty list (never null) - callers remove() from it
     * @since 0.9.72+ the returned list is mutable, callers may remove()
     */
    List<Hash> getPeers(InfoHash ih, int max, boolean noSeeds) {
        Peers peers = _torrents.get(ih);
        // Mutable so callers can remove() themselves; an immutable
        // emptyList() here threw UOE on every inbound get_peers for a
        // torrent with no stored peers
        if (peers == null || max <= 0) return new ArrayList<>(0);

        int totalPeers = peers.size();
        if (totalPeers == 0) return new ArrayList<>(0);

        // Pre-size result list to avoid resizing
        List<Hash> result = new ArrayList<>(Math.min(max, totalPeers));

        if (noSeeds) {
            // Filter out seeds while collecting up to max peers
            int collected = 0;
            for (Peer peer : peers.values()) {
                if (!peer.isSeed()) {
                    result.add(peer);
                    if (++collected >= max) break;
                }
            }
        } else {
            // Collect up to max peers, then shuffle if needed
            int collected = 0;
            for (Peer peer : peers.values()) {
                result.add(peer);
                if (++collected >= max) break;
            }

            // Shuffle only if we have more peers than requested and collected all available
            if (totalPeers > max && collected == max) {
                Collections.shuffle(result, _context.random());
            }
        }

        return result;
    }

    /**
     * <p>Build BEP 33 bloom filters for a torrent, one for the stored seeds
     * and one for the stored peers, by inserting the 32-byte destination
     * hash of each peer into the appropriate filter.
     *
     * @param ih the info hash of the torrent
     * @return two-element array with the seeds filter first, or null if
     *         there are no entries for the torrent
     * @since 0.9.71+
     */
    BloomFilter[] getBloomFilters(InfoHash ih) {
        synchronized (_filterCache) {
            // Swarm lookup first so an emptied torrent stops serving stale filters immediately
            Peers peers = _torrents.get(ih);
            if (peers == null || peers.isEmpty()) {
                _filterCache.remove(ih);
                return null;
            }
            long now = System.currentTimeMillis();
            FilterCache cached = _filterCache.get(ih);
            if (cached != null && now - cached.created < _filterCacheTime) {
                return cached.filters;
            }
            BloomFilter seeds = new BloomFilter();
            BloomFilter nons = new BloomFilter();
            for (Peer peer : peers.values()) {
                byte[] data = peer.getData();
                if (peer.isSeed()) {
                    seeds.insert(data);
                } else {
                    nons.insert(data);
                }
            }
            // Bound the cache: drop everything stale, then everything if still over
            if (_filterCache.size() >= MAX_FILTER_CACHE) {
                Iterator<Map.Entry<InfoHash, FilterCache>> it = _filterCache.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<InfoHash, FilterCache> e = it.next();
                    if (now - e.getValue().created >= _filterCacheTime) {
                        it.remove();
                    }
                }
                if (_filterCache.size() >= MAX_FILTER_CACHE) {
                    _filterCache.clear();
                }
            }
            BloomFilter[] rv = new BloomFilter[] {seeds, nons};
            _filterCache.put(ih, new FilterCache(rv, now));
            return rv;
        }
    }

    /**
     * <p>Bloom filters for a torrent, with the time they were built, so the per-query rebuild cost
     * is amortized and the filters are rebuilt once they age out.
     */
    private static class FilterCache {
        /** <p>The cached bloom filters, one per torrent. */
        final BloomFilter[] filters;
        /** <p>When the cached filters were built. */
        final long created;

        /**
         * <p>Caches the bloom filters of all torrents.
         *
         * @param filters the cached bloom filters
         * @param created when they were built
         */
        FilterCache(BloomFilter[] filters, long created) {
            this.filters = filters;
            this.created = created;
        }
    }

    /**
     * <p>Debug info, HTML formatted.
     *
     * @param buf the buffer to append HTML to
     */
    public void renderStatusHTML(StringBuilder buf) {
        String separator = " <span class=bullet>&nbsp;&bullet;&nbsp;</span> ";
        buf.append("<div class=debugStats>")
                .append("<span class=stat><b>DHT Torrents:</b> <span class=dbug>")
                .append(_torrentCount)
                .append("</span></span>")
                .append(separator)
                .append("<span class=stat><b>DHT Tracker Peers:</b> <span class=dbug>")
                .append(_peerCount)
                .append("</span></span>")
                .append(separator)
                .append("<span class=stat><b>Peer Expiration:</b> <span class=dbug>")
                .append(DataHelper.formatDuration(_expireTime))
                .append("</span></span>")
                .append(separator); // append blacklisted peers info here
    }

    /** <p>Timer event expiring the tracked entries. */
    private class Cleaner extends SimpleTimer2.TimedEvent {

        /** <p>Builds the cleaner timer event. */
        public Cleaner() {
            super(SimpleTimer2.getInstance(), 2 * CLEAN_TIME);
        }

        public void timeReached() {
            // reschedule in finally so one exception cannot end peer expiry
            try {
                if (!_isRunning) return;
                long now = _context.clock().now();
                int torrentCount = 0;
                int peerCount = 0;
                boolean tooMany = false;
                for (Iterator<Peers> iter = _torrents.values().iterator(); iter.hasNext(); ) {
                    Peers p = iter.next();
                    int recent = 0;
                    for (Iterator<Peer> iterp = p.values().iterator(); iterp.hasNext(); ) {
                        Peer peer = iterp.next();
                        if (peer.lastSeen() < now - _expireTime) iterp.remove();
                        else {
                            recent++;
                            peerCount++;
                        }
                    }
                    if (recent > MAX_PEERS_PER_TORRENT) {
                        // Too many, remove oldest peers (LRU eviction)
                        // TODO per-torrent adjustable expiration?
                        List<Peer> sortedPeers = new ArrayList<>(p.values());
                        Collections.sort(sortedPeers, new Comparator<Peer>() {
                            public int compare(Peer p1, Peer p2) {
                                return Long.compare(p1.lastSeen(), p2.lastSeen());
                            }
                        });

                        for (int i = 0; i < sortedPeers.size() && p.size() > MAX_PEERS_PER_TORRENT; i++) {
                            Peer oldest = sortedPeers.get(i);
                            p.remove(oldest);
                            peerCount--;
                        }
                        torrentCount++;
                    } else if (recent <= 0) {
                        iter.remove();
                    } else {
                        torrentCount++;
                    }
                }

                // Global pressure only: one torrent at its own cap is normal bookkeeping
                // (the LRU trim already bounded it), not a reason to tighten expiry
                // for every torrent and sweep 3x more often.
                if (peerCount > getMaxPeers(torrentCount)) tooMany = true;
                if (tooMany) _expireTime = Math.max(_expireTime - DELTA_EXPIRE_TIME, MIN_EXPIRE_TIME);
                else _expireTime = Math.min(_expireTime + DELTA_EXPIRE_TIME, getMaxExpireTime(peerCount));

                if (_log.shouldDebug())
                    _log.debug("DHT tracker cleaner pass done -> Torrents: " + torrentCount
                               + " * Peers: " + peerCount
                               + " * Expiring after: "
                               + DataHelper.formatDuration(_expireTime));
                _peerCount = peerCount;
                _torrentCount = torrentCount;
                schedule(tooMany ? CLEAN_TIME / 3 : CLEAN_TIME);
            } catch (Throwable t) {
                _log.error("DHT tracker cleaner cycle failed", t);
                schedule(CLEAN_TIME);
            }
        }
    }
}
