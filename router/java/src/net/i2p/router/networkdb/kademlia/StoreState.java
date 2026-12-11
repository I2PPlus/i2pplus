package net.i2p.router.networkdb.kademlia;

import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;


/**
 * <p>Manages state for network database store operations.
 * <p>
 * Tracks peer interaction status, timing information, and operation progress
 * for store operations. Maintains separate sets for pending, attempted,
 * and successful operations to coordinate concurrent store operations
 * and prevent duplicate queries.
 * <p>
 * Thread-safe implementation using synchronized collections and atomic
 * counters for safe concurrent access from multiple store jobs.
 * <p>
 * Provides comprehensive state management for reliable data persistence
 * with validation, timeout handling, and operation completion tracking.
 */
class StoreState {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The key being stored. */
    private final Hash _key;
    /** <p>The entry being stored. */
    private final DatabaseEntry _data;
    /** <p>The peers not yet replied. */
    private final HashSet<Hash> _pendingPeers;
    /** <p>When each pending peer was contacted. */
    private final Map<Hash, Long> _pendingPeerTimes;
    /** <p>The sent messages awaiting a reply. */
    private final Map<Hash, MessageWrapper.WrappedMessage> _pendingMessages;
    /** <p>The peers that stored the entry. */
    private final Set<Hash> _successfulPeers;
    /** <p>The peers contacted so far. */
    private final Set<Hash> _attemptedPeers;
    /** <p>Replies received so far. */
    private int _completeCount;
    /** <p>Peers contacted so far. */
    private int _attempted;
    /** <p>When the store finished, zero while running. */
    private volatile long _completed;
    /** <p>When the store started. */
    private volatile long _started;

    /**
     * <p>Starts a store tracking no skipped peers.
     *
     * @param ctx the router context supplying the clock used to time the store
     * @param key the DatabaseEntry hash being stored
     * @param data the entry that will be sent to each peer that stores it
     */
    public StoreState(RouterContext ctx, Hash key, DatabaseEntry data) {
        this(ctx, key, data, null);
    }

    /**
     * <p>New store state tracking pending, attempted, and successful peers.
     *
     * @param ctx the router context supplying the clock used to time the store
     * @param key the DatabaseEntry hash
     * @param data the entry that will be sent to each peer that stores it
     * @param toSkip may be null, if non-null, all attempted and skipped targets will be added as of 0.9.53
     */
    public StoreState(RouterContext ctx, Hash key, DatabaseEntry data, Set<Hash> toSkip) {
        _context = ctx;
        _key = key;
        _data = data;
        _pendingPeers = new HashSet<>(4);
        _pendingPeerTimes = new HashMap<>(4);
        _pendingMessages = new ConcurrentHashMap<>(4);
        if (toSkip != null) {
            _attemptedPeers = toSkip;
        } else {
            _attemptedPeers = new HashSet<>(8);
        }
        _successfulPeers = new HashSet<>(4);
        _completed = -1;
        _started = _context.clock().now();
    }

    /**
     * <p>The DatabaseEntry hash target.
     *
     * @return the DatabaseEntry hash being stored
     */
    public Hash getTarget() { return _key; }
    /**
     * <p>The data being stored.
     *
     * @return the DatabaseEntry to be sent to each peer that stores the target
     */
    public DatabaseEntry getData() { return _data; }

    /**
     * <p>Number of pending peers.
     *
     * @return the pending count
     */
    public int getPendingCount() {
        synchronized (_pendingPeers) {
            return _pendingPeers.size();
        }
    }

    /**
     * <p>The peers attempted OR skipped.
     * DOES include skipped peers.
     * Use getAttemptedCount for the number of attempts.
     * @return a copy of the peers attempted so far, including skipped peers
     */
    public Set<Hash> getAttempted() {
        synchronized (_attemptedPeers) {
            return new HashSet<>(_attemptedPeers);
        }
    }

    /**
     * <p>The number of peers attempted.
     * Does not include skipped peers.
     * Do not use {@link #getAttempted()}.size() as that does include skipped peers.
     *
     * @return the attempted count
     * @since 0.9.53
     */
    public int getAttemptedCount() {
        synchronized (_attemptedPeers) {
            return _attempted;
        }
    }

    /**
     * <p>Return a successful peer (a random one if more than one was successful)
     * or null.
     *
     * @return one of the peers that stored the entry, chosen at random when
     *         more than one did, or null if none has yet
     * @since 0.9.53 formerly returned a copy of the Set
     */
    public Hash getSuccessful() {
        synchronized (_successfulPeers) {
            if (_successfulPeers.isEmpty())
                return null;
            try {
                return _successfulPeers.iterator().next();
            } catch (NoSuchElementException nsee) {
                return null;
            }
        }
    }

    /**
     * <p>Whether the store has completed.
     *
     * @return true once complete(true) has recorded a completion time
     */
    public boolean completed() { return _completed != -1; }
    /**
     * <p>Mark the store as completed at the current time, if not already.
     *
     * @param completed whether to mark the store as completed
     */
    public void complete(boolean completed) {
        if (completed && _completed <= 0)
            _completed = _context.clock().now();
    }
    /**
     * <p>Number of peers that confirmed the store.
     *
     * @return the complete count
     */
    public int getCompleteCount() { return _completeCount; }

    /**
     * <p>Time the store started.
     *
     * @return the when started
     */
    public long getWhenStarted() { return _started; }
    /**
     * <p>Time the store completed, or -1 if not yet completed.
     *
     * @return the when completed
     */
    public long getWhenCompleted() { return _completed; }

    /**
     * <p>Adds a pending message for tracking.
     *
     * @param peer the peer the message is queued to, which is also counted as
     *             attempted
     * @param msg the wrapped message to hand back from {@link #getPendingMessage}
     * @since 0.7.10
     */
    public void addPending(Hash peer, MessageWrapper.WrappedMessage msg) {
        addPending(peer);
        _pendingMessages.put(peer, msg);
    }

    /**
     * <p>Returns the pending message for the specified peer.
     *
     * @param peer the peer whose pending message should be taken
     * @return the message or null; will only return the message once, so
     *         tags are only acked or failed once.
     * @since 0.7.10
     */
    public MessageWrapper.WrappedMessage getPendingMessage(Hash peer) {
        return _pendingMessages.remove(peer);
    }

    /**
     * <p>Increments attempted count.
     *
     * @param peer the peer now pending a store reply, and counted as attempted
     */
    public void addPending(Hash peer) {
        Long now = Long.valueOf(_context.clock().now());
        synchronized (_pendingPeers) {
            _pendingPeers.add(peer);
            _pendingPeerTimes.put(peer, now);
        }
        synchronized (_attemptedPeers) {
            if (_attemptedPeers.add(peer))
                _attempted++;
        }
    }

    /**
     * <p>We aren't even going to try to contact this peer.
     *
     * @param peer the peer to count as attempted without being contacted
     */
    public void addSkipped(Hash peer) {
        synchronized (_attemptedPeers) {
            _attemptedPeers.add(peer);
        }
    }

    /**
     * <p>Mark the peer as confirmed and return the response time.
     *
     * @param peer the peer that confirmed
     * @return the response time in ms, or -1 if unknown
     */
    public long confirmed(Hash peer) {
        long rv = -1;
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
            Long when = _pendingPeerTimes.remove(peer);
            if (when != null)
                rv = _context.clock().now() - when.longValue();
        }
        synchronized (_successfulPeers) {
            _successfulPeers.add(peer);
        }
        synchronized (this) {
            _completeCount++;
        }
        return rv;
    }

    /**
     * <p>Remove the peer from pending on timeout.
     *
     * @param peer the peer that timed out
     */
    public void replyTimeout(Hash peer) {
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
        }
    }

    /**
     * <p>Debug string for this store state.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append("\n* Storing ").append(_key);
        buf.append(' ');
        if (_successfulPeers.size() <= 0)
            buf.append(" - Completed? false ");
        else
            buf.append("\n* Completed: ").append(new Date(_completed));
        if (!_attemptedPeers.isEmpty()) {
            buf.append("\n* Queried: ").append(_attempted);
            buf.append("\n* Queried and skipped: ");
            synchronized (_attemptedPeers) {
                buf.append(_attemptedPeers.size()).append(' ');
                for (Hash peer : _attemptedPeers) {
                    buf.append("[").append(peer.toShortBase64()).append("] ");
                }
            }
        }
        if (!_pendingPeers.isEmpty()) {
            buf.append("\n* Pending: ");
            synchronized (_pendingPeers) {
                buf.append(_pendingPeers.size()).append(' ');
                for (Hash peer : _pendingPeers) {
                    buf.append("[").append(peer.toShortBase64()).append("] ");
                }
            }
        }
        if (!_successfulPeers.isEmpty()) {
            buf.append("\n* Successful: ");
            synchronized (_successfulPeers) {
                buf.append(_successfulPeers.size()).append(' ');
                for (Hash peer : _successfulPeers) {
                    buf.append(peer.toBase64()).append(" ");
                }
            }
        }
        return buf.toString();
    }
}
