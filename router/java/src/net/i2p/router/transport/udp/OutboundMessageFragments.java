package net.i2p.router.transport.udp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.data.DataHelper;
import net.i2p.data.router.RouterInfo;
import net.i2p.stat.RateConstants;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.udp.PacketBuilder2.Fragment;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Coordinate the outbound fragments and select the next one to be built.
 * This pool contains messages we are actively trying to send, essentially
 * doing a round robin across each message to send one fragment, as implemented
 * in {@link #getNextVolley}.  This also honors per-peer throttling, taking
 * note of each peer's allocations.  If a message has each of its fragments
 * sent more than a certain number of times, it is failed out.  In addition,
 * this instance also receives notification of message ACKs from the
 * {@link InboundMessageFragments}, signaling that we can stop sending a
 * message.
 */
class OutboundMessageFragments {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The log for the fragments. */
    private final Log _log;
    /** <p>The transport owning this job. */
    private final UDPTransport _transport;

    /**
     * <p>The peers wanting to transmit, and the batch of drained peers
     * queued for removal. This replaces a pair of CopyOnWriteArrayLists,
     * which together scanned and re-copied their whole backing arrays
     * once per outbound message. See {@link PeerPool} for the contract.
     */
    private final PeerPool<PeerState> _pool = new PeerPool<>();
    /** <p>The index of the next peer to serve. */
    private int _peerIndex = 0;
    /** <p>The lock held while waiting for messages. */
    private final Object _waitLock = new Object();
    /** <p>True while the job runs. */
    private volatile boolean _alive;
    /** <p>The builder of the SSU packets. */
    private final PacketBuilder2 _builder2;
    /**
     * <p>Maximum number of times to send a packet before failing it.
     */
    static final int MAX_VOLLEYS = 10;
    /**
     * <p>Ceiling on any wait taken here, so one peer reporting a long delay cannot
     * stall the pool.
     * <p>Doubled on a host {@link SystemVersion#isSlow}, where the extra
     * millisecond buys nothing but headroom. Package-visible so tests assert
     * against the value in force rather than a literal: hardcoding it made
     * {@code OutboundMessageFragmentsDecisionTest} pass only on a host with
     * native BigInteger loaded, and fail everywhere else.
     */
    static final int MAX_WAIT_MS = SystemVersion.isSlow() ? 1000 : 500;
    /**
     * <p>Floor on any wait taken here.
     * <p>A round that allocated nothing has to cost a bounded wait. It used to cost none:
     * see {@link #foldSendDelay}.
     */
    static final int MIN_WAIT_MS = 10;
    /** <p>Counter for periodic aggregate stat emission. */
    private int _statEmitCounter;
    /** <p>How many add() calls between "{@code udp.memory.activePeers}" samples. @since 0.9.71+. */
    private static final int MEMORY_STAT_INTERVAL = 16;
    /** <p>Counter gating the memory stat. Single sender thread, no synchronization needed. */
    private int _memoryStatCounter;

    /**
     * <p>Reusable consumed-fragment marker for {@link #preparePackets}. Reused
     * across volleys (cleared per call) instead of allocating a fresh BitSet
     * every volley. {@link BitSet#set} grows it as needed, so growth is
     * amortized to the largest volley ever seen.
     * <p>
     * Only reachable from {@link #getNextVolley} on the single
     * PacketPusher thread, so no synchronization is needed.
     */
    private BitSet _consumed = new BitSet();

    /**
     * <p>Registers the transport's send-rate and memory statistics.
     *
     * @param ctx the router context, whose stat manager registers this transport's send rate stats
     * @param transport the UDP transport that owns the peer states and the packet pusher
     */
    public OutboundMessageFragments(RouterContext ctx, UDPTransport transport) {
        _context = ctx;
        _log = ctx.logManager().getLog(OutboundMessageFragments.class);
        _transport = transport;
        _builder2 = transport.getBuilder2();
        _alive = true;
        _context.statManager().createRateStat("udp.outboundActivePeers", "Number of peers we are actively sending to", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.memory.activePeers", "Memory usage tracking for active peers", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.packetsRetransmitted", "Lifetime (ms) of packets during retransmission", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.partialACKReceived", "Number of partially ACKed fragments", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.peerPacketsRetransmitted", "Resent packets during burst (period = pkts sent, lifetime)", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.sendAggressiveFailed", "Number of volleys a packet was sent before we gave up", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.sendConfirmFragments", "Fragments included in a fully ACKed message", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.sendConfirmTime", "Time (ms) to send a message and get the ACK", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.sendConfirmVolley", "Number of times fragments need to be sent before ACK", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.sendExpired", "Number of SSU messages expired before ACK", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.sendFailed", "Number of times a failed message was pushed", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRateStat("udp.sendFragmentsPerPacket", "Fragments sent in a data packet", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.sendRejected", "What volley we were on when peer was throttled", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRateStat("udp.sendVolleyTime", "Time (ms) to send a full volley", "Transport [UDP]", UDPTransport.RATES);
        // Registered here rather than beside udp.avgRTO in UDPTransport: this
        // class owns the periodic aggregate emission for the averages, and
        // addRateData() silently drops samples for stats nobody registered,
        // which is how udp.pathUnverified was written but never reported.
        // Required, not createRateStat(): StatManager.createRateStat() is a
        // no-op in the router unless stat.full is set, so the non-required
        // form would leave the stat unregistered (and dropped) by default.
        _context.statManager().createRequiredRateStat("udp.avgEffectiveRTO",
                "Average effective retransmission timeout across peers, clamped to [MIN_RTO,MAX_RTO] (ms)",
                "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        // The slow-peer tail beside the average. Both are required for the same
        // reason as udp.avgEffectiveRTO, and both were being written before they
        // were registered: addRateData() drops the sample for a name nobody
        // created, so the Tuner's udp.peer.maxRTO rule read a retransmit ceiling
        // with no slow-peer half, and the ceiling sat at its band floor of
        // 3,000ms while the same rule clamped a 57,000ms target down to its
        // 30,000ms band.
        _context.statManager().createRequiredRateStat(PeerState.STAT_WORST_RTO_ESTIMATE,
                "Highest retransmit estimate across peers, before the ceiling (ms)",
                "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat(PeerState.STAT_RTO_CLAMPED_PEERS,
                "Peers whose retransmit ceiling is below their own estimate",
                "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("udp.pathUnverified",
                "Send window (CWIN bytes) when an unverified-path send freeze began",
                "Transport [UDP]", UDPTransport.RATES);
        // Required, and registered here for the same reason as the two above:
        // the fragment-skip line it replaces ran at info once per fragment per
        // pass (28,731 records in an 18-minute ring) and is now debug detail, so
        // this stat is the only place the path stays visible at the default
        // level.
        _context.statManager().createRequiredRateStat(OutboundMessageState.STAT_FRAGMENT_SKIPPED,
                "Fragments held back because they did not fit the send window left for the pass",
                "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Start the message pool.
     */
    public synchronized void startup() { _alive = true; }

    /**
     * <p>Shut down the message pool.
     */
    public synchronized void shutdown() {
        _alive = false;
        _pool.clear();
        nudge();
    }

    /**
     * <p>Remove a peer from the active outbound list and drop its pending messages.
     *
     * @param peer the peer state to forget, whose queued outbound messages are discarded
     */
    void dropPeer(PeerState peer) {
        if (_log.shouldDebug()) {_log.debug("Removing a peer from the outbound pool -> " + peer.toShortString());}
        peer.dropOutbound();
        _pool.remove(peer);
    }

    /**
     * <p>Add a new message to the active pool.
     *
     * @param msg the message to queue; it is ignored when its target has no RouterInfo
     */
    public void add(OutNetMessage msg) {
        RouterInfo target = msg.getTarget();
        if (target == null) {return;}

        PeerState peer = _transport.getPeerState(target.getIdentity().calculateHash());
        if (peer == null) {
            _transport.failed(msg, "Peer disconnected quickly");
            return;
        }
        try {
            OutboundMessageState state = new OutboundMessageState(_context, msg, peer);
            peer.add(state);
            add(peer, state.getMinSendSize());
        } catch (IllegalArgumentException iae) {
            // The peer is here, so this rejection is the message's own: either it
            // is larger than MAX_MSG_SIZE or it needs more fragments than the
            // header field holds. Both carry the size in the exception.
            if (_log.shouldWarn())
                _log.warn("Cannot fragment a message for sending -> " +
                          (iae.getMessage() != null ? iae.getMessage() : "No message to fragment") +
                          "\n* Type: " + msg.getMessageType() + " * Size: " + msg.getMessageSize() +
                          " bytes * To: [" + target.getIdentity().calculateHash().toShortBase64() + ']');
            _transport.failed(msg, "Message too large to fragment");
        }
    }

    /**
     * <p>Short circuit the OutNetMessage, letting us send the establish
     * complete message reliably.
     * If you have multiple messages, use the list variant,
     * so the messages may be bundled efficiently.
     *
     * @param state the message state to queue immediately
     * @param peer the peer to send it to; null is a programming error
     */
    public void add(OutboundMessageState state, PeerState peer) {
        if (peer == null) {throw new RuntimeException("NULL peer for " + state);}
        peer.add(state);
        add(peer, state.getMinSendSize());
    }

    /**
     * <p>Short circuit the OutNetMessage, letting us send multiple messages
     * reliably and efficiently.
     *
     * @param states the message states to queue, in the order they should be sent
     * @param peer the peer to send them to; null is a programming error
     * @since 0.9.24
     */
    public void add(List<OutboundMessageState> states, PeerState peer) {
        if (peer == null) {throw new RuntimeException("NULL peer");}
        int sz = states.size();
        int min = peer.fragmentSize();
        for (int i = 0; i < sz; i++) {
            OutboundMessageState state = states.get(i);
            peer.add(state);
            int fsz = state.getMinSendSize();
            if (fsz < min) {min = fsz;}
        }
        add(peer, min);
    }

    /**
     * <p>Add the peer to the list of peers wanting to transmit something.
     * This wakes up the packet pusher if it is sleeping.
     * <p>
     * Avoid synchronization where possible.
     * There are small chances of races.
     * There are larger chances of adding the PeerState "behind" where
     * the iterator is now... but these issues are the same as before concurrentification.
     *
     * @param peer the peer that now has something queued to transmit
     * @param size the minimum size we can send, or 0 to always notify
     * @since 0.8.9
     */
    public void add(PeerState peer, int size) {
        // Remove from pending-removal list first, in case a new message
        // arrives while finishMessages() queued this peer for removal.
        // Without this, removeAll() could remove a peer that just got a new
        // message. {@link PeerPool#add} does the un-queue and the membership
        // test in one step, copying the ordered array only for a genuinely
        // new peer. Nothing logged here: an outbound message is queued several
        // times a second per peer - 233,824 of these two lines in one 24-minute
        // DEBUG window - and the volley line in preparePackets() names the peer
        // when the bytes actually go out, while the pool-size stat below already
        // reports membership changes.
        boolean added = _pool.add(peer);
        // One size read for both stats; they always sample the same value.
        // The memory stat is a slow-moving gauge rather than an event counter, so
        // emit it on a lower cadence to halve the CHM lookups per outbound message.
        int activePeers = _pool.size();
        _context.statManager().addRateData("udp.outboundActivePeers", activePeers);
        if (shouldEmitMemoryStat()) {
            _context.statManager().addRateData("udp.memory.activePeers", activePeers);
        }

        // Avoid sync if possible ... no, this doesn't always work.
        // Also note that the iterator in getNextVolley may have alreay passed us, or not reflected the addition.
        if (added || size <= 0 || peer.getSendWindowBytesRemaining() >= size) {
            nudge();
        }
    }

/**
 * <p>Should the "{@code udp.memory.activePeers}" gauge be sampled on this add()?
 * True once every {@link #MEMORY_STAT_INTERVAL} messages.
 *
 * @return true if the gauge should be updated now
 * @since 0.9.71+
 */
    private boolean shouldEmitMemoryStat() {
        return (++_memoryStatCounter % MEMORY_STAT_INTERVAL) == 0;
    }

    /**
     * <p>Bookkeeping for which peers are in the outbound pool, in the order
     * the packet pusher serves them, and which drained peers are queued to
     * leave it. This replaces two CopyOnWriteArrayLists: between them, one
     * outbound message cost an {@code addIfAbsent()} membership scan and an
     * {@code remove()} un-queue, each scanning every peer with
     * {@code equals()} and then allocating and copying a fresh array of
     * every reference. Here the per-message path is two concurrent set
     * operations and no array copy; the ordered array is touched only when
     * a peer genuinely joins or leaves, where the copy preserves the
     * pusher's round-robin order of the survivors.
     * <p>
     * Concurrency contract. {@link #add} decides membership with a single
     * set operation, and only on the rare genuine join does it append -
     * under the pool monitor and with {@code addIfAbsent()}, so two racing
     * joins cannot double the ordered view. Every structural change
     * (join, batch removal, drop, clear) updates both views while holding
     * the monitor, so membership and the ordered view cannot diverge past
     * the window between a join's set operation and its append, and a
     * caller that is told "already present" is never handed a peer the
     * pusher cannot see. The monitor is held only across the collection
     * operations themselves: no method here calls into the pooled object,
     * and no method takes the wait lock, so no caller can deadlock a peer
     * send path against a notify.
     * <p>
     * Iteration contract. The ordered view is read through {@link #get}
     * and {@link #size} exactly as the old list was, on an immutable
     * snapshot, so a pusher round never meets a
     * {@code ConcurrentModificationException}, and {@link #get} keeps
     * throwing {@code IndexOutOfBoundsException} when a concurrent drop
     * shrinks the pool under the caller's index.
     *
     * @param <T> the pooled peers, used only for their identity
     * @since 0.9.72+
     */
    static final class PeerPool<T> {

        /**
         * <p>The ordered pool, the structure the pusher walks round-robin.
         * Array copies are confined to structural changes: a join, a
         * batched flush, a drop, a clear.
         */
        private final CopyOnWriteArrayList<T> _peers = new CopyOnWriteArrayList<>();

        /**
         * <p>The same peers as a concurrent set, so {@link #add} can answer
         * "already in the pool?" in constant time on the per-message path
         * without scanning or copying the ordered array. Kept in lockstep
         * with it under the monitor, so a false from {@code add()} means
         * the peer is already in the ordered view.
         */
        private final Set<T> _members = ConcurrentHashMap.newKeySet();

        /**
         * <p>The drained peers {@link #queueForRemoval} has marked for the
         * next {@link #flushRemovals()}, which drops them from both views.
         * Also a set, so {@link #add}'s un-queue of a reactivated peer is
         * O(1) too. Unlike the ordered view its iteration order is never
         * observed, and a peer is in it at most once.
         */
        private final Set<T> _toRemove = ConcurrentHashMap.newKeySet();

        /**
         * <p>The pool is a set of peers plus an ordered view of them, empty and
         * ready to serve as soon as it is built.
         */
        PeerPool() {
        }

        /**
         * <p>Add a peer to the pool, un-queuing any removal the pusher queued
         * for it first, in that order: a peer reactivated between the
         * pusher's round and the batched flush must not be flushed away.
         * The join itself is done under the monitor, together with the
         * membership test, so a flush running on another thread can never
         * drop the peer between the answer "already in the pool" and the
         * append it is relying on - and the append needs no scan of the
         * ordered view, because the monitor keeps that view and the set in
         * lockstep, so being in the set means being in the view.
         *
         * @param peer a peer that now has something to send
         * @return true if the peer was not in the pool and has just joined
         *         it; callers treat that as "wake the pusher
         *         unconditionally". A racing shutdown can make this return
         *         true and then re-add the peer behind the clear, exactly
         *         as {@code addIfAbsent()} did before.
         */
        boolean add(T peer) {
            synchronized (this) {
                // Inside the monitor, not before it: flushRemovals() reads
                // _toRemove twice, once to decide whether there is anything
                // to do and once to apply it, so an un-queue that lands
                // between the two is dropped along with the entry it was
                // meant to cancel and the peer stays out of the pool.
                _toRemove.remove(peer);
                if (!_members.add(peer)) {
                    return false;
                }
                _peers.add(peer);
                return true;
            }
        }

        /**
         * <p>The peer at a position in the ordered pool.
         *
         * @param index the position the pusher's round-robin reached
         * @return the peer there
         * @throws IndexOutOfBoundsException if a concurrent drop shrank the
         *                                   pool under the index, which the pusher catches and
         *                                   restarts its index at zero
         */
        T get(int index) {
            return _peers.get(index);
        }

        /**
         * <p>How many peers are in the pool, an array length read, not a scan.
         *
         * @return the number of peers in the ordered view
         */
        int size() {
            return _peers.size();
        }

        /**
         * <p>Whether the pool is empty, the predicate the pusher sleeps on.
         *
         * @return true if no peer has anything queued to send
         */
        boolean isEmpty() {
            return _peers.isEmpty();
        }

        /**
         * <p>The ordered pool for the read-only aggregate stats walk.
         *
         * @return the live ordered view, never null; peers may join or
         *         leave while it is iterated
         */
        CopyOnWriteArrayList<T> peers() {
            return _peers;
        }

        /**
         * <p>Mark a drained peer for the next batched removal. The ordered
         * pool is not touched yet, so the peer keeps its round-robin slot
         * until the flush, and a peer that gets new work un-queues itself
         * through {@link #add} before then.
         *
         * @param peer a peer the pusher found with nothing left to send
         */
        void queueForRemoval(T peer) {
            _toRemove.add(peer);
        }

        /**
         * <p>How many removals are waiting, which the pusher uses to batch
         * its flushes.
         *
         * @return the number of peers queued for removal
         */
        int pendingRemovals() {
            return _toRemove.size();
        }

        /**
         * <p>The queued removals, applied to both views by the next
         * {@link #flushRemovals()}.
         *
         * <p>Package-visible test seam, null in production: {@link
         * #flushRemovals()} calls it between the two steps that read the queued
         * set, which is the only window in which an un-queue can be applied
         * half-way through a flush. Without it that window is a few instructions
         * wide and no test can stop inside it.
         */
        static Runnable _betweenFlushStepsForTest;

        /**
         * <p>Apply every queued removal to both views and empty the queue; a
         * no-op when nothing is queued, so callers may call it on every
         * drain path without checking first. The ordered array is copied
         * once per batch, not once per message. A peer that joins while a
         * flush is in progress can still be dropped by it even though it
         * has fresh work - the same small race the array pair had - and
         * the next add() puts it back.
         */
        void flushRemovals() {
            if (_toRemove.isEmpty()) {
                return;
            }
            synchronized (this) {
                _peers.removeAll(_toRemove);
                Runnable between = _betweenFlushStepsForTest;
                if (between != null) {
                    between.run();
                }
                _members.removeAll(_toRemove);
                _toRemove.clear();
            }
        }

        /**
         * <p>Forget a dropped peer from both views at once, bypassing the
         * removal queue. A queued removal for the same peer is left in
         * place and is a no-op at the next flush, as before.
         *
         * @param peer the peer being dropped; it is not an error for it to
         *             be absent
         */
        void remove(T peer) {
            synchronized (this) {
                _peers.remove(peer);
                _members.remove(peer);
            }
        }

        /**
         * <p>Forget everything - the ordered pool, the membership set, and
         * the queued removals - so no peer reference survives the shutdown
         * path. A concurrent add() may append its peer to the ordered
         * view behind this clear; that view then holds at most one peer
         * the set no longer counts, the next add() of that peer rejoins
         * the views, and the next clear() here drops it again, so nothing
         * can leak past a startup.
         */
        void clear() {
            synchronized (this) {
                _peers.clear();
                _members.clear();
                _toRemove.clear();
            }
        }

        /**
         * <p>Is the peer in the pool? Test-visible membership, for the
         * leak and consistency checks in the tests. Reads the membership
         * set, which is only ever changed together with the ordered view
         * and only under the monitor, so a true answer here means the
         * pusher's walk can reach this peer unless a flush drops it in the
         * meantime - the same small race the array pair had.
         *
         * @param peer the peer to test
         * @return true if the peer is currently a member
         */
        boolean contains(T peer) {
            return _members.contains(peer);
        }

        /**
         * <p>Does the peer have a removal waiting for the next flush, for the
         * race and leak checks in the tests?
         *
         * @param peer the peer to test
         * @return true if a flush will remove this peer unless it re-adds
         *         itself first
         */
        boolean isQueuedForRemoval(T peer) {
            return _toRemove.contains(peer);
        }
    }

    /**
     * <p>Fetch all the packets for a message volley.
     * <p>Blocks while no peer can send, then gives up after at most {@link #MAX_WAIT_MS}
     * rather than waiting indefinitely, so this returns even when nothing became sendable.
     * <p>NOT thread-safe. Called by the PacketPusher thread only.
     * <p>If this is ever changed to retry internally instead of returning null, it must
     * also break on thread interruption. Shutdown interrupts the pusher, and once that
     * interrupt has been consumed every later wait returns immediately, which would turn
     * the retry into a spin - the bug {@link #foldSendDelay} documents.
     *
     * @return the packets to send, or null when there is nothing to send. Null does not
     *         mean shutdown: a round can allocate states whose fragments are all already
     *         acked, leaving {@link #preparePackets} with nothing to push, and that case
     *         is transient. Callers must treat null as "retry later" and must not spin.
     */
    public List<UDPPacket> getNextVolley() {
        PeerState peer = null;
        List<OutboundMessageState> states = null;
        long now = _context.clock().now();
        int peersProcessed = 0;
        int nextSendDelay = Integer.MAX_VALUE;

        while (_alive && (states == null)) {
            // Reset peer index if we've gone through all peers
            if (_peerIndex >= _pool.size()) {
                _peerIndex = 0;
                if (_pool.isEmpty()) {
                    // Wait for new messages
                    waitForMessages();
                    continue;
                }
            }

            // Get the next peer in the round-robin list
            PeerState p;
            try {
                p = _pool.get(_peerIndex++);
            } catch (IndexOutOfBoundsException e) {
                // Concurrent dropPeer() shrank the list
                _peerIndex = 0;
                continue;
            }
            peersProcessed++;

            // Clean up completed messages and allocate sends in one pass
            states = p.finishAndAllocate(now);
            if (!p.hasOutbound()) {
                // The queue dedupes, and add() un-queues a peer that got a
                // new message, so a reactivated peer is never removed.
                _pool.queueForRemoval(p);
                // Eager cleanup to prevent accumulation of dead PeerState references.
                // CopyOnWriteArrayList.removeAll() copies the backing array, so batch
                // at a reasonable threshold to balance copy cost vs memory pressure.
                if (_pool.pendingRemovals() >= 32)
                    _pool.flushRemovals();
                continue;
            }
            if (states != null) {
                peer = p;
                break;
            }

            // Track the soonest time this peer will be ready
            nextSendDelay = foldSendDelay(nextSendDelay, p.getNextDelay(now));

            // If we've gone through all peers, wait or retry
            if (peersProcessed >= _pool.size()) {
                // Batch remove peers to reduce CopyOnWriteArrayList copying
                _pool.flushRemovals();

                if (nextSendDelay > 0) {
                    int toWait = roundWaitMs(nextSendDelay);
                    waitForMessages(toWait);
                    peersProcessed = 0;
                    nextSendDelay = Integer.MAX_VALUE;
                } else {
                    // Defensive: foldSendDelay floors every reported delay at MIN_WAIT_MS,
                    // so a round that reached a peer cannot land here with zero. Reached
                    // only if the list changed under us mid-round. Still take the floor,
                    // because the alternative - reset the index and carry straight on -
                    // is a flat spin through peers that have nothing to give.
                    _peerIndex = 0;
                    peersProcessed = 0;
                    nextSendDelay = Integer.MAX_VALUE;
                    waitForMessages(MIN_WAIT_MS);
                }
                // Emit aggregate transport stats every full round-robin cycle
                if (++_statEmitCounter >= 10) {
                    _statEmitCounter = 0;
                    long[] agg = PeerState.getAggregateStats(_pool.peers());
                    if (agg != null) {
                        _context.statManager().addRateData("udp.avgSendWindow", agg[0]);
                        _context.statManager().addRateData("udp.avgRTO", agg[1]);
                        _context.statManager().addRateData("udp.avgConcurrentMsgs", agg[2]);
                        // Only the clamp matters when scheduling retransmits, so
                        // track it beside the raw estimate instead of only in it.
                        _context.statManager().addRateData("udp.avgEffectiveRTO", agg[3]);
                        // The ceiling is global and the peer latencies are not, so a
                        // ceiling tuned to the average parks below the slow peers and
                        // turns their healthy sends into apparent losses. Record where
                        // the slowest peer's own estimate sits and how many peers the
                        // ceiling is holding under it.
                        _context.statManager().addRateData(PeerState.STAT_WORST_RTO_ESTIMATE, agg[4]);
                        _context.statManager().addRateData(PeerState.STAT_RTO_CLAMPED_PEERS, agg[5]);
                        // Outbound pressure: what is waiting behind the windows
                        // across the whole peer set, the total the dispatch-age
                        // and pump rules cross-reference.
                        _context.statManager().addRateData(PeerState.STAT_OUTBOUND_QUEUE_DEPTH, agg[6]);
                        // The tail beside the mean: refusals arrive one peer at a time,
                        // and a mean of 330 is compatible with half the peer set pinned
                        // at the per-peer cap while the rest sit idle.
                        _context.statManager().addRateData(PeerState.STAT_WORST_CONCURRENT_MSGS, agg[7]);
                    }
                }
            }
        }

        if (peer == null || states == null) {
            // Flush queued removals before returning to prevent memory leak
            _pool.flushRemovals();
            return null;
        }

        if (_log.shouldDebug()) {
            // one line naming the peer, then one line per message: each
            // message's own form opens with its own continuation line. The full
            // peer dump is not repeated here - the volley happens several times
            // a second per peer, and the dump is what filled the log ring
            StringBuilder buf = new StringBuilder(512);
            buf.append("Sending next volley to ").append(peer.toShortString());
            for (OutboundMessageState state : states) {
                buf.append(state);
            }
            _log.debug(buf.toString());
        }

        return preparePackets(states, peer);
    }

    /**
     * <p>Wakes up the packet pusher thread.
     * @since 0.9.48
     */
    void nudge() {
        synchronized (_waitLock) {
            _waitLock.notifyAll();
        }
    }

/**
 * <p>Build the packets for one volley.
 *
 * @param states the states a peer offered, never null here
 * @param peer the peer they belong to
 * @return the packets to send, or null when there is nothing to send: null states
 *         or peer, or every offered state pushed no fragment because all of its
 *         fragments are already acked. The last case is transient, which is why
 *         {@link #getNextVolley} can return null without being shut down.
 */
    private List<UDPPacket> preparePackets(List<OutboundMessageState> states, PeerState peer) {
        if (states == null || peer == null) {
            return null;
        }

        // build the list of fragments to send
        // A state usually contributes 1-2 fragments on a retransmit volley;
        // size 8 covered one, but a chain wide in states serialized the growth.
        List<Fragment> toSend = new ArrayList<>(Math.max(8, states.size() * 2));
        for (int i = 0; i < states.size(); i++) {
            OutboundMessageState state = states.get(i);
            int queued = state.push(toSend);
            // per-state stats
            if (queued > 0 && state.getMaxSends() > 1) {
                int maxPktSz = state.fragmentSize(0);
                maxPktSz += SSU2Payload.BLOCK_HEADER_SIZE +
                            (peer.isIPv6() ? PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD
                                           : PacketBuilder2.MIN_DATA_PACKET_OVERHEAD);
                peer.messageRetransmitted(queued, maxPktSz);
                long lifetime = state.getLifetime();
                int transmitted = peer.getPacketsTransmitted();
                _context.statManager().addRateData("udp.peerPacketsRetransmitted", peer.getPacketsTransmitted(), transmitted);
                _context.statManager().addRateData("udp.packetsRetransmitted", lifetime, transmitted);
                _context.statManager().addRateData("udp.retransmitEvents", 1);
                if (_log.shouldDebug()) {
                    _log.debug("Retransmitting fragments -> MsgID: " + state.getMessageId() +
                               " * Peer: " + peer.toShortString());
                }
                _context.statManager().addRateData("udp.sendVolleyTime", lifetime, queued);
            }
        }

        if (toSend.isEmpty()) {
            return null;
        }

        List<UDPPacket> rv = new ArrayList<>(toSend.size());
        // what the volley actually put on the wire, so the one summary line
        // below can carry what the per-packet line used to
        int volleyDataSize = 0;

        // Greedy fragment grouping logic — index-based to avoid List copy + shift per removal
        _consumed.clear();
        int remaining = toSend.size();
        int maxPacketSize = volleyBudget(PacketBuilder2.getMaxDataSize(peer), peer);

        while (remaining > 0) {
            // Most data packets carry only a few fragments; pre-size to the
            // greedy picker's typical high-water mark rather than growing from 0.
            List<Fragment> sendNext = new ArrayList<>(Math.min(remaining, 4));
            int curTotalDataSize = 0;

            for (int i = 0; i < toSend.size(); i++) {
                if (_consumed.get(i)) continue;
                Fragment next = toSend.get(i);
                OutboundMessageState state = next.state;
                int nextDataSize = state.fragmentSize(next.num);
                if (next.num > 0) {
                    nextDataSize += SSU2Util.DATA_FOLLOWON_EXTRA_SIZE;
                }

                // If this is the first fragment in the packet, add the first fragment header
                nextDataSize += SSU2Payload.BLOCK_HEADER_SIZE;

                // Check if it fits
                if (curTotalDataSize + nextDataSize <= maxPacketSize || sendNext.isEmpty()) {
                    sendNext.add(next);
                    curTotalDataSize += nextDataSize;
                    _consumed.set(i);
                    remaining--;
                }
            }

            if (!sendNext.isEmpty()) {
                UDPPacket pkt = null;
                // Why the packet did not get built, if it did not - the two ways
                // it can fail are different facts, and the row below used to
                // report both of them as a build failure
                String why;
                if (peer instanceof PeerState2) {
                    try {
                        pkt = _builder2.buildPacket(sendNext, (PeerState2) peer);
                        why = null;
                    } catch (IOException ioe) {
                        why = DataHelper.messageOf(ioe);
                    }
                } else {
                    why = "the peer is not an SSU2 session";
                }

                if (pkt != null) {
                    volleyDataSize += curTotalDataSize;
                    _context.statManager().addRateData("udp.sendFragmentsPerPacket", sendNext.size());
                } else {
                    if (_log.shouldWarn()) {
                        // DataHelper.toString() of the fragment list renders one
                        // line per fragment and leaves a bracket open; the counts
                        // are the fact, and the volley is retried below.
                        _log.warn("Building a UDP packet to " + peer.toShortString() + " failed -> " + why +
                                  "\n* Dropping the volley" +
                                  " * Fragments: " + sendNext.size() +
                                  " * Size: " + curTotalDataSize + " bytes");
                    }
                    // Don't retry in this volley — peer session is dead/invalid.
                    // Fragments remain in OutboundMessageState and will be
                    // retried on the next getNextVolley() cycle.
                    _context.statManager().addRateData("udp.sendFailed", 1);
                    break;
                }

                // Set metadata for debugging and stats
                pkt.setFragmentCount(sendNext.size());
                if (!sendNext.isEmpty()) {
                    OutNetMessage msg = sendNext.get(0).state.getMessage();
                    int msgType = (msg != null) ? msg.getMessageTypeId() : -1;
                    pkt.setMessageType(msgType);
                }

                rv.add(pkt);
            }
        }

        int sent = rv.size();
        peer.packetsTransmitted(sent);
        if (_log.shouldDebug()) {
            _log.debug(volleySummary(toSend.size(), states.size(), sent, volleyDataSize,
                                     peer.toShortString()));
        }

        return rv;
    }

    /**
     * <p>How much of one volley packet to fill with fragments.
     * <p>The builder appends an ACK block only while {@code BLOCK_HEADER_SIZE + 5}
     * bytes are still free once the fragments are in, so a volley that budgets the
     * whole packet to payload sends no acknowledgements at all. These packets
     * carry most of what we send, so the peer keeps retransmitting messages we
     * already hold until some other packet finally carries the ACK. Take the eight
     * bytes back when the peer has anything to acknowledge, and leave them for
     * payload when it has nothing.
     * <p>Package-private and static so the budget can be checked against the
     * builder's own room test without a session in progress.
     *
     * @param maxDataSize payload of one data packet to this peer, from
     *                    {@link PacketBuilder2#getMaxDataSize}
     * @param peer the destination session, SSU v1 or SSU2
     * @return bytes of that packet to fill with fragments
     * @since 0.9.72+
     */
    static int volleyBudget(int maxDataSize, PeerState peer) {
        if (!(peer instanceof PeerState2))
            return maxDataSize;
        if (!((PeerState2) peer).hasAcksToSend())
            return maxDataSize;
        return maxDataSize - (SSU2Payload.BLOCK_HEADER_SIZE + 5);
    }

    /**
     * <p>What one send volley put on the wire, each count agreeing with the noun it
     * counts. The three counts move independently - one message in one packet,
     * three fragments of two messages in one packet, one fragment split across
     * two - so the agreement cannot be taken from any of the others. It used to
     * be taken from the byte count, which agreed with nothing.
     *
     * @param fragments fragments the volley carried
     * @param messages messages those fragments came from
     * @param packets packets built for them
     * @param bytes data bytes across those packets
     * @param peer the peer they went to, in the short house form
     * @return the line to log
     * @since 0.9.72+
     */
    static String volleySummary(int fragments, int messages, int packets, long bytes, String peer) {
        return "Sent " + fragments + (fragments != 1 ? " fragments" : " fragment") +
               " of " + messages + (messages != 1 ? " messages" : " message") +
               " in " + packets + (packets != 1 ? " packets" : " packet") +
               " (" + bytes + " bytes) to " + peer;
    }

/**
 * <p>Fold one peer's reported delay into the smallest delay seen so far this round.
 * <p>A peer reports {@code 0} to mean it wants a prompt retry: its retransmit timer has
 * elapsed, or it is holding a message past its lifetime and should be failed out. That is a
 * reason to retry soon, not a reason not to wait.
 * <p>Folding {@code 0} in literally is what made this loop burn a core. The round minimum
 * started at {@link Integer#MAX_VALUE} and was only ever lowered, so a single peer reporting
 * {@code 0} pinned it there for everyone. The end-of-round test is {@code nextSendDelay > 0},
 * which then failed and took the branch that re-scanned the same peers with no blocking at
 * all, once per iteration, for as long as that peer stayed in that state.
 *
 * @param runningMin smallest delay seen so far this round
 * @param reportedDelay what this peer reported
 * @return the updated minimum, never below {@link #MIN_WAIT_MS} and never zero
 * @since 0.9.71+
 */
    static int foldSendDelay(int runningMin, int reportedDelay) {
        if (reportedDelay <= 0) {return Math.min(runningMin, MIN_WAIT_MS);}
        return Math.min(runningMin, reportedDelay);
    }

    /**
     * <p>How long to block after a full round allocated nothing.
     * <p>Always at least {@link #MIN_WAIT_MS}, so a round that produced nothing cannot turn
     * into a spin, and never more than {@link #MAX_WAIT_MS}, so one peer reporting a long delay
     * cannot stall the pool.
     *
     * @param roundMin result of folding every peer's delay this round
     * @return milliseconds to block
     * @since 0.9.71+
     */
    static int roundWaitMs(int roundMin) {
        return Math.min(Math.max(roundMin, MIN_WAIT_MS), MAX_WAIT_MS);
    }

/** <p>Waits until there is a message to send. */
private void waitForMessages() {
    synchronized (_waitLock) {
        try {
            _waitLock.wait(MAX_WAIT_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (_log.shouldDebug()) {
                _log.debug("Interrupted while waiting for messages", ie);
            }
        }
    }
}

/**
 * <p>Waits until there is a message to send.
 *
 * @param timeout the most time to wait, in milliseconds
 */
private void waitForMessages(int timeout) {
    synchronized (_waitLock) {
        try {
            _waitLock.wait(timeout);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (_log.shouldDebug()) {
                _log.debug("Interrupted while waiting for messages", ie);
            }
        }
    }
}


}
