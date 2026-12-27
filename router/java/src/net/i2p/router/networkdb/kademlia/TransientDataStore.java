package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Router;
import net.i2p.router.BanLogger;
import net.i2p.router.Banlist;
import net.i2p.router.RouterContext;

import net.i2p.router.transport.CommSystemFacadeImpl;
import net.i2p.router.transport.TransportImpl;
import net.i2p.util.Log;

/**
 * <p>In-memory network database storage implementation.
 * <p>
 * Provides volatile storage for database entries with no persistence to disk.
 * Optimized for fast access and low memory footprint with concurrent operations
 * using {@link ConcurrentHashMap} for thread-safe access patterns.
 * <p>
 * Primarily used for client network databases and temporary storage
 * during router operations where persistence is not required.
 * <p>
 * Note: This should not be used for the main router database
 * where persistence is necessary. Use PersistentDataStore instead.
 *
 * @since 0.8.8
 */
class TransientDataStore implements DataStore {
    /**
     * <p>Logger for this data store.
     */
    protected final Log _log;
    /** <p>Entries held only for this router's uptime. */
    private final ConcurrentHashMap<Hash, DatabaseEntry> _data;
    /**
     * <p>Router context this store was constructed with.
     */
    protected final RouterContext _context;
    /** <p>Peers that have sent bad data. */
    private final BanLogger _banLogger;

    /**
     * <p>Build an empty volatile store, pre-sizing the entry map and the ban logger.
     *
     * @param ctx router context supplying the log manager and initializing the ban logger
     */
    public TransientDataStore(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _data = new ConcurrentHashMap<>(1024);
        _banLogger = BanLogger.get(ctx);
    }

    /**
     * <p>Whether the data store is initialized.
     *
     * @return always true, an in-memory store has nothing to initialize
     */
    @Override
    public boolean isInitialized() {return true;}
    /**
     * <p>Clear the in-memory store.
     */
    public void stop() {_data.clear();}
    /**
     * <p>No-op - the in-memory store has no external state to rescan.
     */
    public void rescan() { /* No-op - in-memory store has no external state to rescan */ }

    /**
     * <p>Entries currently stored.
     *
     * @return total size (RI and LS)
     * @since 0.8.8
     */
    @Override
    public int size() {return _data.size();}

    /**
     * <p>Keys of all stored entries.
     *
     * @return Unmodifiable view, not a copy
     */
    @Override
    public Set<Hash> getKeys() {
        return Collections.unmodifiableSet(_data.keySet());
    }

    /**
     * <p>All stored entries.
     *
     * @return Unmodifiable view, not a copy
     * @since 0.8.3
     */
    @Override
    public Collection<DatabaseEntry> getEntries() {
        return Collections.unmodifiableCollection(_data.values());
    }

    /**
     * <p>All stored entries as key-value pairs.
     *
     * @return Unmodifiable view, not a copy
     * @since 0.8.3
     */
    public Set<Map.Entry<Hash, DatabaseEntry>> getMapEntries() {
        return Collections.unmodifiableSet(_data.entrySet());
    }

    /**
     * <p>For PersistentDataStore only - don't use here.
     * @throws UnsupportedOperationException always, this store has no persistence layer
     */
    @Override
    public DatabaseEntry get(Hash key, boolean persist) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>The entry for the key, or null if not found.
     *
     * @param key the hash to look up
     * @return the entry or null
     */
    public DatabaseEntry get(Hash key) {
        if (key != null) {return _data.get(key);}
        else {return null;}
    }

    /**
     * <p>Whether the data store contains the key.
     *
     * @return true if an entry is held for {@code key}
     */
    @Override
    public boolean isKnown(Hash key) {
        return _data.containsKey(key);
    }

    /**
     * <p>Number of lease sets in the store.
     */
    public int countLeaseSets() {
        int count = 0;
        for (DatabaseEntry d : _data.values()) {
            if (d.isLeaseSet()) {count++;}
        }
        return count;
    }

    /**
     * <p>For PersistentDataStore only - don't use here.
     * @throws UnsupportedOperationException always, this store has no persistence layer
     */
    public boolean put(Hash key, DatabaseEntry data, boolean persist) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Store an entry, replacing any previous one for the key.
     *
     * @param data must be validated before here
     * @return true only if the entry was stored; false for null data, a
     * banned RouterInfo, or an entry older than the one held
     */
    public boolean put(Hash key, DatabaseEntry data) {
        if (data == null) return false;
        int type = data.getType();
        boolean isRI = type == DatabaseEntry.KEY_TYPE_ROUTERINFO;
        if (_log.shouldDebug()) {
            _log.debug((isRI ? "Sending RouterInfo" : "Saving LeaseSet") + " [" +
                       (isRI ? key.toShortBase64() : key.toShortBase32()) + "] to persistent datastore" +
                       (isRI ? " for processing" : ""));
        }
        DatabaseEntry old = _data.putIfAbsent(key, data);
        boolean rv = false;
        if (isRI) {
            RouterInfo ri = (RouterInfo)data;
            String v = ri.getVersion();
            String caps = ri.getCapabilities();
            String routerId = key.toShortBase64();
            boolean isFF = caps != null && caps.contains("f");
            boolean isUs = _context.routerHash().equals(ri.getIdentity().getHash());
            boolean isLU = !isUs && Banlist.isLowTierUnreachable(caps);
            boolean isXTier = containsCapability(ri, Router.CAPABILITY_BW_UNLIMITED);
            boolean isG = containsCapability(ri, Router.CAPABILITY_NO_TUNNELS);
            boolean isXG = !isUs && isXTier && isG;

            if (isLU) {
                if (_context.banlist().isLuBanEnabled() && !_context.banlist().isBanlisted(key)) {
                    if (_log.shouldWarn()) {
                        _log.warn("Banning " + (caps.isEmpty() ? "" : caps + ' ') + (isFF ? "Floodfill" : "Router") +
                                  " [" + routerId + "] -> Low bandwidth tier and unreachable" +
                                  " * Ban: " + DataHelper.formatDuration(Banlist.BANLIST_DURATION_LU));
                    }
                    _context.banlist().banlistRouter(key, "LU Router", null, null,
                                                     _context.clock().now() + Banlist.BANLIST_DURATION_LU);
                    String ipPort = TransportImpl.getRouterIPPort(ri);
                    _banLogger.logBan(key, ipPort, "LU Router", Banlist.BANLIST_DURATION_LU, ri);
                }
                rv = false;
            }

            if (isXG) {
                if (_context.banlist().isXgBanEnabled() && !_context.banlist().isBanlisted(key)) {
                    if (_log.shouldWarn()) {
                        _log.warn("Banning " + (caps.isEmpty() ? "" : caps + ' ') + (isFF ? "Floodfill" : "Router") +
                                  " [" + routerId + "] for 1h -> Unlimited bandwidth and no transit tunnels");
                    }
                    _context.banlist().banlistRouter(key, "XG Router", null, null,
                                                     _context.clock().now() + 60 * 60 * 1000);
                    String ipPort = TransportImpl.getRouterIPPort(ri);
                    _banLogger.logBan(key, ipPort, "XG Router", 60 * 60 * 1000L, ri);
                }
                rv = false;
            }

            if (old != null) {
                RouterInfo ori = (RouterInfo) old;
                if (ri.getPublished() > ori.getPublished()) {
                    if (_log.shouldInfo())
                        _log.infoThrottled("tds-updated-routerinfo",
                                           "Received an updated RouterInfo [" + key.toShortBase32() + "] -> " + v + " / " + caps +
                                           "\n* Published " +
                                           DataHelper.formatDuration(_context.clock().now() - ri.getPublished()) +
                                           " ago, replacing one published " +
                                           DataHelper.formatDuration(_context.clock().now() - ori.getPublished()) + " ago");
                    _data.put(key, data);
                    rv = true;
                }
            } else {
                if (_log.shouldInfo())
                    _log.info("Received new RouterInfo [" + key.toShortBase64() + "] -> " + v + " / " + caps +
                              " * Published: " + DataHelper.formatTime(ri.getPublished()));
                rv = true;
                long uptime = _context.router().getUptime();
                if (_context.commSystem().enableReverseLookups() && uptime > 30*1000) {
                    String ip = net.i2p.util.Addresses.toString(CommSystemFacadeImpl.getValidIP(ri));
                    if (ip != null) {_context.commSystem().getCanonicalHostName(ip);}
                }
            }
        } else if (DatabaseEntry.isLeaseSet(type)) {
            LeaseSet ls = (LeaseSet)data;
            String receivedAs;
            if (ls.getReceivedAsPublished()) {
                receivedAs = " -> Published via peer";
            } else if (ls.getReceivedAsReply()) {
                receivedAs = " -> In response to query";
            } else {
                receivedAs = "";
            }

            if (old != null) {
                LeaseSet ols = (LeaseSet) old;
                long oldDate;
                long newDate;
                if (type != DatabaseEntry.KEY_TYPE_LEASESET &&
                ols.getType() != DatabaseEntry.KEY_TYPE_LEASESET) {
                    if (ls instanceof LeaseSet2 && ols instanceof LeaseSet2) {
                        LeaseSet2 ls2 = (LeaseSet2) ls;
                        LeaseSet2 ols2 = (LeaseSet2) ols;
                        oldDate = ols2.getPublished();
                        newDate = ls2.getPublished();
                    } else {throw new IllegalArgumentException("Expected LeaseSet2 but got a different type");}
                } else {
                    oldDate = ols.getEarliestLeaseDate();
                    newDate = ls.getEarliestLeaseDate();
                }

                if (KademliaNetworkDatabaseFacade.shouldAcceptLeaseSet(ols, ls, _context.clock().now())) {
                    if (_log.shouldInfo()) {
                        _log.infoThrottled("tds-updated-leaseset",
                                           "Received an updated LeaseSet [" + key.toShortBase32() + "]" + receivedAs +
                                           "\n* Published " +
                                           DataHelper.formatDuration(_context.clock().now() - newDate) +
                                           " ago, replacing one published " +
                                           DataHelper.formatDuration(_context.clock().now() - oldDate) + " ago");
                    }
                    _data.put(key, data);
                    rv = true;
                } else if (newDate < oldDate) {
                    if (_log.shouldDebug()) {
                        _log.debug("Almost clobbered a LeaseSet! [" + key.toShortBase32() +
                                   "] -> Keeping the newer one" +
                                   "\n* Stored expiry: " + DataHelper.formatTime(oldDate) +
                                   " * Offered expiry: " + DataHelper.formatTime(newDate));
                    }
                } else {
                    if (_log.shouldDebug()) {
                        _log.debug("Received duplicate LeaseSet [" + key.toShortBase32() + "] -> LeaseSet not updated");
                    }
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("Received new LeaseSet [" + key.toShortBase32() + "]" + receivedAs +
                              "\n* Expires: " + DataHelper.formatTime(ls.getEarliestLeaseDate()));
                }
                rv = true;
            }
        }
        return rv;
    }

    /**
     * <p>Unconditionally store, bypass all newer/older checks.
     *
     * @param key non-null
     * @param data non-null
     * @return always true, the entry replaces any existing one
     * @since 0.9.64
     */
    @Override
    public boolean forcePut(Hash key, DatabaseEntry data) {
        _data.put(key, data);
        return true;
    }

    /**
     * <p>Debug string listing all stored entries.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("Transient DataStore: ").append(_data.size()).append("\n* Keys: ");
        for (Map.Entry<Hash, DatabaseEntry> e : _data.entrySet()) {
            Hash key = e.getKey();
            DatabaseEntry dp = e.getValue();
            buf.append("\n* Key: ").append(key.toString()).append("\n* Content: ").append(dp.toString());
        }
        buf.append("\n");
        return buf.toString();
    }

    /**
     * <p>For PersistentDataStore only - don't use here.
     * @throws UnsupportedOperationException always, this store has no persistence layer
     */
    public DatabaseEntry remove(Hash key, boolean persist) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Remove and return the entry for the key.
     *
     * @param key the hash to remove
     * @return the removed entry, or null if not found
     */
    public DatabaseEntry remove(Hash key) {
        return _data.remove(key);
    }

    /**
     * <p>True if the router offers the capability.
     *
     * @param ri the router to check
     * @param capability the capability letter to look for
     * @return true if it offers it
     */
    private boolean containsCapability(RouterInfo ri, char capability) {
        if (ri == null) return false;
        String caps = ri.getCapabilities();
        return caps != null && caps.indexOf(capability) >= 0;
    }
}
