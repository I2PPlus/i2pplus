package net.i2p.router.networkdb.kademlia;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.TreeSet;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.kademlia.XORComparator;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Manages state for network database search operations.
 * <p>
 * Tracks peer interaction status, timing information, and search progress
 * for iterative Kademlia searches. Maintains separate sets for pending,
 * attempted, failed, successful, and replied peers to coordinate
 * concurrent search operations and prevent duplicate queries.
 * <p>
 * Thread safety: the collections are plain and guarded by synchronized blocks
 * on each collection, with volatile timing fields; a few read-only size checks
 * in {@link #toString()} run unlocked. Safe for concurrent access from multiple search jobs.
 *
 * @since 0.9.16
 */
class SearchState {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Peers asked, waiting for a reply. */
    private final Set<Hash> _pendingPeers;
    /** <p>When each pending peer was asked. */
    private final Map<Hash, Long> _pendingPeerTimes;
    /** <p>Peers asked at any point in the search. */
    private final Set<Hash> _attemptedPeers;
    /** <p>Peers that failed to reply. */
    private final Set<Hash> _failedPeers;
    /** <p>Peers that replied with results. */
    private final Set<Hash> _successfulPeers;
    /** <p>Peers that replied at all. */
    private final Set<Hash> _repliedPeers;
    /** <p>The hash being searched for. */
    private final Hash _searchKey;
    /** <p>When the search completed, 0 until then. */
    private volatile long _completed;
    /** <p>When the search started. */
    private volatile long _started;
    /** <p>True if the search was aborted. */
    private volatile boolean _aborted;
    /** <p>Logger for the lookup search. */
    private final Log _log;
    /** <p>Lease sets found, by hash. */
    private final Map<Hash, LeaseSet> _leaseSetResponses;
    /** <p>When the first lease set arrived. */
    private long _firstLeaseSetTime;

    /** <p>Initial responses received so far. */
    private final AtomicInteger _initialResponseCount = new AtomicInteger();
    /** <p>When waiting for the initial responses began. */
    private volatile long _initialResponseStart;
    /** <p>Initial responses waited for. */
    private static final int INITIAL_RESPONSE_TARGET = 3;
    /** <p>Time waited for the initial responses. */
    private static final long INITIAL_RESPONSE_TIMEOUT = 3 * 1000L;
    /** <p>Publish date of the lease set stored. */
    private volatile long _storedLeaseDate;

    /**
     * <p>Opens the search's log, records the start time and initializes the
     * peer-tracking sets.
     *
     * @param context the context supplying the log and the clock this search
     *                is timed against
     * @param key the search target that peers are ranked against by XOR
     *            distance
     */
    public SearchState(RouterContext context, Hash key) {
        _log = context.logManager().getLog(SearchState.class);
        _context = context;
        _searchKey = key;
        _pendingPeers = new HashSet<>(16);
        _attemptedPeers = new HashSet<>(16);
        _failedPeers = new HashSet<>(16);
        _successfulPeers = new HashSet<>(16);
        _pendingPeerTimes = new HashMap<>(16);
        _repliedPeers = new HashSet<>(16);
        _leaseSetResponses = new HashMap<>(8);
        _firstLeaseSetTime = 0;
        _completed = -1;
        _started = _context.clock().now();
    }

    /**
     * <p>The search target.
     *
     * @return the hash being searched for
     */
    public Hash getTarget() {return _searchKey;}
    /**
     * <p>Number of pending peers.
     *
     * @return the pending size
     */
    public int getPendingSize() {
        synchronized (_pendingPeers) {
            return _pendingPeers.size();
        }
    }
    /**
     * <p>Copy of the pending peers.
     *
     * @return a snapshot safe to iterate without holding the lock
     */
    public Set<Hash> getPending() {
        synchronized (_pendingPeers) {
            return new HashSet<>(_pendingPeers);
        }
    }
    /**
     * <p>Copy of the attempted peers.
     *
     * @return a snapshot safe to iterate without holding the lock
     */
    public Set<Hash> getAttempted() {
        synchronized (_attemptedPeers) {
            return new HashSet<>(_attemptedPeers);
        }
    }
    /**
     * <p>Number of attempted peers.
     *
     * @return the attempted size
     */
    public int getAttemptedSize() {
        synchronized (_attemptedPeers) {
            return _attemptedPeers.size();
        }
    }
    /**
     * <p>Up to max attempted peers closest to the target.
     *
     * @param max the largest number of peers to return
     * @return the closest attempted
     */
    public Set<Hash> getClosestAttempted(int max) {
        synchronized (_attemptedPeers) {
            return locked_getClosest(_attemptedPeers, max, _searchKey);
        }
    }

    /**
     * <p>Picks the peers closest to the target.
     * <p>Package-visible for testing. The set is read, never modified, and the
     * caller holds whatever lock guards it.
     *
     * @param peers the peers to choose from
     * @param max the number of peers wanted
     * @param target the hash to measure distance to
     * @return the closest peers chosen
     */
    static Set<Hash> locked_getClosest(Set<Hash> peers, int max, Hash target) {
        if (peers.size() <= max) {return new HashSet<>(peers);}
        TreeSet<Hash> closest = new TreeSet<>(new XORComparator<>(target));
        closest.addAll(peers);
        Set<Hash> rv = new HashSet<>(max);
        int i = 0;
        for (Iterator<Hash> iter = closest.iterator(); iter.hasNext() && i < max; i++) {
            rv.add(iter.next());
        }
        return rv;
    }

    /**
     * <p>Whether the peer was attempted.
     *
     * @param peer the peer to look for in the attempted set
     * @return true if this peer has already been queried for this search
     */
    public boolean wasAttempted(Hash peer) {
        synchronized (_attemptedPeers) {
            return _attemptedPeers.contains(peer);
        }
    }
    /**
     * <p>Copy of the successful peers.
     *
     * @return a snapshot safe to iterate without holding the lock
     */
    public Set<Hash> getSuccessful() {
        synchronized (_successfulPeers) {
            return new HashSet<>(_successfulPeers);
        }
    }
    /**
     * <p>Copy of the failed peers.
     *
     * @return a snapshot safe to iterate without holding the lock
     */
    public Set<Hash> getFailed() {
        synchronized (_failedPeers) {
            return new HashSet<>(_failedPeers);
        }
    }
    /**
     * <p>Number of failed peers.
     *
     * @return the failed size
     */
    public int getFailedSize() {
        synchronized (_failedPeers) {
            return _failedPeers.size();
        }
    }
    /**
     * <p>Number of successful peers.
     *
     * @return the successful size
     */
    public int getSuccessfulSize() {
        synchronized (_successfulPeers) {
            return _successfulPeers.size();
        }
    }

    /**
     * <p>Whether the search has completed.
     *
     * @return true once a completion time has been recorded
     */
    public boolean completed() {return _completed != -1;}

    /**
     * <p>Mark the search as completed at the current time.
     */
    public void complete() {
        _completed = _context.clock().now();
        synchronized (_leaseSetResponses) {
            _leaseSetResponses.clear();
            _firstLeaseSetTime = 0;
        }
    }

    /**
     * <p>Checks if this search state has been aborted.
     *
     * @return true once {@link #abort} has been called
     * @since 0.9.16
     */
    public boolean isAborted() {return _aborted;}

    /**
     * <p>Aborts this search state.
     *
     * @since 0.9.16
     */
    public void abort() {_aborted = true;}

    /**
     * <p>Time the search started.
     *
     * @return the when started
     */
    public long getWhenStarted() {return _started;}
    /**
     * <p>Time the search completed, or -1 if not yet completed.
     *
     * @return the when completed
     */
    public long getWhenCompleted() {return _completed;}

    /**
     * <p>Add the peers to the pending and attempted sets.
     *
     * @param pending the peers to add
     */
    public void addPending(Collection<Hash> pending) {
        synchronized (_pendingPeers) {
            _pendingPeers.addAll(pending);
            for (Hash peer : pending) {
                _pendingPeerTimes.put(peer, Long.valueOf(_context.clock().now()));
            }
        }
        synchronized (_attemptedPeers) {_attemptedPeers.addAll(pending);}
    }
    /**
     * <p>Add the peer to the pending and attempted sets.
     *
     * @param peer the peer to add
     */
    public void addPending(Hash peer) {
        synchronized (_pendingPeers) {
            _pendingPeers.add(peer);
            _pendingPeerTimes.put(peer, Long.valueOf(_context.clock().now()));
        }
        synchronized (_attemptedPeers) {_attemptedPeers.add(peer);}
    }
    /**
     * <p>We didn't actually want to add this peer as part of the pending list...
     *
     * @param peer the peer to take back out of the pending and attempted sets
     */
    public void removePending(Hash peer) {
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
            _pendingPeerTimes.remove(peer);
        }
        synchronized (_attemptedPeers) {_attemptedPeers.remove(peer);}
    }

    /**
     * <p>How long it took to get the reply, or -1 if we don't know.
     *
     * @param peer the peer that answered with data for this search
     * @return the milliseconds between request and reply, or -1 if the
     *         request was never recorded
     */
    public long dataFound(Hash peer) {
        long rv = -1;
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
            Long when = _pendingPeerTimes.remove(peer);
            if (when != null) {rv = _context.clock().now() - when.longValue();}
        }
        synchronized (_successfulPeers) {_successfulPeers.add(peer);}
        return rv;
    }

    /**
     * <p>How long it took to get the reply, or -1 if we don't know.
     *
     * @param peer the peer that answered this search without data
     * @return the milliseconds between request and reply, or -1 if the
     *         request was never recorded
     */
    public long replyFound(Hash peer) {
        synchronized (_repliedPeers) {_repliedPeers.add(peer);}
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
            Long when = _pendingPeerTimes.remove(peer);
            if (when != null) {return _context.clock().now() - when.longValue();}
            else {return -1;}
        }
    }

    /**
     * <p>Copy of the peers that replied.
     *
     * @return the replied peers
     */
    public Set<Hash> getRepliedPeers() {
        synchronized (_repliedPeers) {return new HashSet<>(_repliedPeers);}
    }

    /**
     * <p>Move the peer from pending to failed on timeout.
     *
     * @param peer the peer that timed out
     */
    public void replyTimeout(Hash peer) {
        synchronized (_pendingPeers) {
            _pendingPeers.remove(peer);
            _pendingPeerTimes.remove(peer);
        }
        synchronized (_failedPeers) {_failedPeers.add(peer);}
    }

    /**
     * <p>Record the peer's LeaseSet response.
     *
     * @param peer the peer that responded
     * @param ls the received LeaseSet
     */
    public void addLeaseSetResponse(Hash peer, LeaseSet ls) {
        long leaseDate = ls.getLatestLeaseDate();
        synchronized (_leaseSetResponses) {
            if (_firstLeaseSetTime == 0) {
                _firstLeaseSetTime = leaseDate;
                if (_log.shouldInfo()) {
                    _log.info(firstLeaseSetRow(peer.toShortBase64(), leaseDate,
                                               _context.clock().now()));
                }
            }
            _leaseSetResponses.put(peer, ls);
        }
    }

    /**
     * <p>LeaseSet with the newest lease date among the responses.
     *
     * @return the newest lease set
     */
    public LeaseSet getNewestLeaseSet() {
        synchronized (_leaseSetResponses) {
            if (_leaseSetResponses.isEmpty()) {
                return null;
            }
            LeaseSet newest = null;
            long newestDate = 0;
            for (Map.Entry<Hash, LeaseSet> entry : _leaseSetResponses.entrySet()) {
                LeaseSet ls = entry.getValue();
                long date = ls.getLatestLeaseDate();
                if (date > newestDate) {
                    newestDate = date;
                    newest = ls;
                }
            }
            if (newest != null && newestDate > _firstLeaseSetTime && _log.shouldInfo()) {
                _log.info(newerLeaseSetRow(_firstLeaseSetTime, newestDate,
                                           _context.clock().now()));
            }
            return newest;
        }
    }

    /**
     * <p>Record the peer's LeaseSet response from the initial phase.
     *
     * @param peer the peer that responded
     * @param ls the received LeaseSet
     */
    public void addInitialLeaseSetResponse(Hash peer, LeaseSet ls) {
        long now = _context.clock().now();
        synchronized (_leaseSetResponses) {
            if (_initialResponseStart <= 0) {
                _initialResponseStart = now;
            }
            _initialResponseCount.incrementAndGet();
            if (_log.shouldInfo()) {
                _log.info(initialLeaseSetRow(_initialResponseCount.get(),
                                             peer.toShortBase64(),
                                             ls.getLatestLeaseDate(), now));
            }
            _leaseSetResponses.put(peer, ls);
            _firstLeaseSetTime = ls.getLatestLeaseDate();
        }
    }

    /**
     * <p>Whether enough initial responses have been received to store.
     *
     * @return whether store initial
     */
    public boolean shouldStoreInitial() {
        if (_initialResponseStart <= 0) {
            return false;
        }
        long now = _context.clock().now();
        return _initialResponseCount.get() >= INITIAL_RESPONSE_TARGET
               || (now - _initialResponseStart) >= INITIAL_RESPONSE_TIMEOUT;
    }

    /**
     * <p>LeaseSet with the newest lease date among the initial responses.
     *
     * @return the best initial lease set
     */
    public LeaseSet getBestInitialLeaseSet() {
        synchronized (_leaseSetResponses) {
            if (_leaseSetResponses.isEmpty()) {
                return null;
            }
            LeaseSet best = null;
            long bestDate = 0;
            for (Map.Entry<Hash, LeaseSet> entry : _leaseSetResponses.entrySet()) {
                LeaseSet ls = entry.getValue();
                long date = ls.getLatestLeaseDate();
                if (date > bestDate) {
                    bestDate = date;
                    best = ls;
                }
            }
            if (_log.shouldInfo() && best != null) {
                _log.info(bestInitialLeaseSetRow(bestDate, _context.clock().now()));
            }
            return best;
        }
    }

    /**
     * <p>Clear the initial response tracking state.
     */
    public void clearInitialTracking() {
        synchronized (_leaseSetResponses) {
            _initialResponseStart = -1;
            _initialResponseCount.set(-1);
        }
    }

    /**
     * <p>Stored lease date of the last accepted LeaseSet.
     *
     * @return the stored lease date
     */
    public long getStoredLeaseDate() {
        return _storedLeaseDate;
    }

    /**
     * <p>Record the stored lease date.
     *
     * @param date the new stored lease date
     */
    public void setStoredLeaseDate(long date) {
        _storedLeaseDate = date;
    }

    /**
     * <p>Whether the given LeaseSet is newer than the stored one.
     *
     * @param ls the LeaseSet to compare
     * @return whether update stored
     */
    public boolean shouldUpdateStored(LeaseSet ls) {
        return ls.getLatestLeaseDate() > _storedLeaseDate;
    }

    /**
     * <p>Debug string for this search state.
     */
    @Override
    public String toString() {
        boolean debug = _log.shouldDebug();
        StringBuilder buf = new StringBuilder(256);
        buf.append(" Search for [").append(_searchKey.toShortBase64()).append("]");
        if (_successfulPeers.size() <= 0) {buf.append(" in progress...");}
        else {buf.append(" completed");}
        if (_aborted) {buf.append(" aborted");}
        // this _should_ only show the following if debug logging is enabled, but currently it supresses it
        if (debug) {
            if (!_attemptedPeers.isEmpty()) {
                buf.append("\n* Queried: ");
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
            if (!_failedPeers.isEmpty()) {
                buf.append("\n* Failed: ");
                synchronized (_failedPeers) {
                    buf.append(_failedPeers.size()).append(' ');
                    for (Hash peer : _failedPeers) {
                        buf.append("[").append(peer.toShortBase64()).append("] ");
                    }
                }
            }
            if (!_successfulPeers.isEmpty()) {
                buf.append("\n* Successful: ");
                synchronized (_successfulPeers) {
                    buf.append(_successfulPeers.size()).append(' ');
                    for (Hash peer : _successfulPeers) {
                        buf.append("[").append(peer.toShortBase64()).append("] ");
                    }
                }
            }
        }
        return buf.toString();
    }

    /**
     * <p>The row for the first LeaseSet a search received.
     * <p>The lease date was printed as thirteen digits of epoch ms - {@code with latest lease
     * date: 1767225600000} - which no one reads as a date, and is not the quantity a reader is
     * after anyway: what matters is how stale the leases in the response are.
     *
     * @param peer the peer that responded, in its bracketed hash form
     * @param leaseDate newest lease date in the response, in ms since the epoch
     * @param now the current time
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String firstLeaseSetRow(String peer, long leaseDate, long now) {
        return "First LeaseSet response from [" + peer + "] -> Newest lease: " +
               leaseAge(leaseDate, now);
    }

    /**
     * <p>The row for a LeaseSet newer than the first one the search received, with how much
     * newer it is.
     * <p>The two epoch stamps this replaced could not be compared by eye, and their difference -
     * the only finding in the row - was never printed at all.
     *
     * @param firstDate newest lease date of the first response, in ms since the epoch
     * @param newestDate newest lease date of this response, in ms since the epoch
     * @param now the current time
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String newerLeaseSetRow(long firstDate, long newestDate, long now) {
        return "Found a newer LeaseSet -> Newest lease: " + leaseAge(newestDate, now) +
               " * Newer by: " + DataHelper.formatDuration(newestDate - firstDate);
    }

    /**
     * <p>The row for one of the initial LeaseSet responses a search collects before it stores.
     *
     * @param count how many initial responses have arrived, this one included
     * @param peer the peer that responded, in its bracketed hash form
     * @param leaseDate newest lease date in the response, in ms since the epoch
     * @param now the current time
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String initialLeaseSetRow(int count, String peer, long leaseDate, long now) {
        return "Initial LeaseSet response " + count + " from [" + peer +
               "] -> Newest lease: " + leaseAge(leaseDate, now);
    }

    /**
     * <p>The row for the newest of the initial LeaseSet responses, the one that gets stored.
     *
     * @param leaseDate newest lease date among the responses, in ms since the epoch
     * @param now the current time
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String bestInitialLeaseSetRow(long leaseDate, long now) {
        return "Best initial LeaseSet -> Newest lease: " + leaseAge(leaseDate, now);
    }

    /**
     * <p>How old the newest lease in a response is, in the words a row prints. A lease dated
     * ahead of this router's clock is said to be in the future - which is what it is, and what a
     * reader would otherwise have to infer from a negative age.
     *
     * @param leaseDate the lease date, in ms since the epoch
     * @param now the current time
     * @return the age in words, never null
     * @since 0.9.72+
     */
    static String leaseAge(long leaseDate, long now) {
        long age = now - leaseDate;
        return age >= 0 ? DataHelper.formatDuration(age) + " old"
                        : DataHelper.formatDuration(-age) + " in the future";
    }
}
