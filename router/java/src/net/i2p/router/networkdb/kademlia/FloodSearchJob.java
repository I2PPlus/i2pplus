package net.i2p.router.networkdb.kademlia;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Hash;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Base class for flood-based search operations with fallback to Kademlia.
 * <p>
 * Implements flood-based search strategy sending queries to floodfill peers.
 * If no successful match is received within the allowed timeout,
 * falls back to standard Kademlia iterative search through normal channels.
 * This reduces spurious lookups caused by response delays from floodfill peers.
 * <p>
 * Note: Unused directly - see {@link FloodOnlySearchJob} extension which overrides
 * almost everything. This does NOT extend SearchJob.
 */
abstract class FloodSearchJob extends JobImpl {
    /** <p>Class logger. */
    protected final Log _log;
    /** <p>Floodfill network database facade. */
    protected final FloodfillNetworkDatabaseFacade _facade;
    /** <p>Target database entry hash being searched. */
    protected final Hash _key;
    /** <p>Callbacks for successful search completion. */
    protected final List<Job> _onFind;
    /** <p>Callbacks for search failure. */
    protected final List<Job> _onFailed;
    /** <p>Deadline after which the search expires. */
    protected long _expiration;
    /** <p>Timeout for the search in milliseconds. */
    protected int _timeoutMs;
    /** <p>Whether the target is a LeaseSet lookup. */
    protected final boolean _isLease;
    /** <p>Remaining flood lookups before fallback to iterative search. */
    protected final AtomicInteger _lookupsRemaining = new AtomicInteger();
    /** <p>Whether this search has been marked as completed. */
    protected volatile boolean _dead;
    /** <p>System time when this search was created. */
    protected final long _created;
    /** <p>Whether the search completed successfully. */
    protected boolean _success;

    /**
     * <p>Prepares a flood search for one key: records the target, the callbacks and the lease-set
     * flag, then derives the deadline from the requested timeout, applied in full.
     * (IterativeSearchJob extends this class, so any shortening here would halve
     * every iterative search's deadline as well.).
     * @param ctx router context supplying the clock and log manager
     * @param facade floodfill database the key is looked up in
     * @param key the hash being searched for
     * @param onFind may be null
     * @param onFailed may be null
     * @param timeoutMs search timeout in ms, applied in full to the flood deadline
     * @param isLease true to search for a lease set rather than a router info
     */
    public FloodSearchJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash key, Job onFind, Job onFailed, int timeoutMs, boolean isLease) {
        super(ctx);
        _log = ctx.logManager().getLog(getClass());
        _facade = facade;
        _key = key;
        _onFind = new CopyOnWriteArrayList<>();
        if (onFind != null) {_onFind.add(onFind);}
        _onFailed = new CopyOnWriteArrayList<>();
        if (onFailed != null) {_onFailed.add(onFailed);}
        _timeoutMs = timeoutMs;
        _expiration = timeoutMs + ctx.clock().now();
        _isLease = isLease;
        _created = System.currentTimeMillis();
    }

    /**
     * <p>System time, NOT context time.
     *
     * @return wall-clock creation time in milliseconds, used for statistics only
     */
    public long getCreated() { return _created; }

    /**
     * <p>Add jobs to an existing search.
     * @param onFind may be null
     * @param onFailed may be null
     * @param timeoutMs search timeout in ms
     * @param isLease whether searching for lease set
     */
    void addDeferred(Job onFind, Job onFailed, long timeoutMs, boolean isLease) {
        boolean success;
        synchronized (this) {
            if (!_dead) {
                if (onFind != null)
                    _onFind.add(onFind);
                if (onFailed != null)
                    _onFailed.add(onFailed);
                return;
            }
            success = _success;
        }
        // outside synch to avoid deadlock with job queue
        if (success && onFind != null)
            getContext().jobQueue().addJob(onFind);
        else if (!success && onFailed != null)
            getContext().jobQueue().addJob(onFailed);
    }

    /**
     * <p>Expiration time from the context clock.
     *
     * @return context-clock time in ms at which this search times out
     */
    public long getExpiration() { return _expiration; }
    /** <p>Max simultaneous flood lookups before fallback. */
    protected static final int CONCURRENT_SEARCHES = SystemVersion.isSlow() ? 3 : 5;
    /**
     * <p>Deprecated, unused, see FOSJ override.
     */
    public void runJob() {
        throw new UnsupportedOperationException("use override");
    }

    /**
     * <p>Deprecated, unused, see FOSJ override.
     * @return the fixed descriptive name {@code "NetDb Search (phase 1)"} of this job
     */
    public String getName() { return "NetDb Search (phase 1)"; }

    /**
     * <p>The database entry hash being searched.
     *
     * @return the database entry hash being searched
     */
    public Hash getKey() { return _key; }

    /**
     * <p>The key this search is for, in the form the console log viewer links.
     * A LeaseSet key and a RouterInfo key are different objects, and the viewer
     * picks which one to link from the form it sees - eight characters of Base 32
     * is read as a lease set, six of Base 64 as a router - so printing a RouterInfo
     * key in the lease-set form links the record to the wrong entry.
     *
     * @return the bracketed key tag, never null
     * @since 0.9.72+
     */
    String keyTag() {
        return keyTag(_key, _isLease);
    }

    /**
     * <p>{@link #keyTag()} for a caller that does not hold this search, so the lease
     * flag has to be passed in. A null key is a search that was dropped before it
     * had one, and is shown as such.
     *
     * @param key the database entry key, or null
     * @param isLease true for a LeaseSet key, false for a RouterInfo key
     * @return the bracketed key tag, never null
     * @since 0.9.72+
     */
    static String keyTag(Hash key, boolean isLease) {
        if (key == null) {return "[unknown]";}
        return isLease ? '[' + key.toShortBase32() + ']' : '[' + key.toShortBase64() + ']';
    }

    /**
     * <p>Number of lookups remaining after decrementing.
     *
     * @return number remaining after decrementing
     */
    protected int decrementRemaining() {
        // safe decrement
        for (;;) {
            int n = _lookupsRemaining.get();
            if (n <= 0)
                return 0;
            if (_lookupsRemaining.compareAndSet(n, n - 1))
                return n - 1;
        }
    }

    /**
     * <p>Number of flood lookups still pending.
     *
     * @return number of flood lookups still pending
     */
    protected int getLookupsRemaining() { return _lookupsRemaining.get(); }

    /**
     * <p>Deprecated, unused, see FOSJ override.
     */
    void failed() {
        throw new UnsupportedOperationException("use override");
    }

    /**
     * <p>Deprecated, unused, see FOSJ override.
     */
    void success() {
        synchronized(this) {
            _success = true;
        }
    }

}
