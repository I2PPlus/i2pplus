package net.i2p.router.transport.udp;


import net.i2p.router.RouterContext;
import net.i2p.router.util.DecayingBloomFilter;
import net.i2p.router.util.DecayingHashSet;

/**
 * <p>Keeps a minimal list of the most recently completed messages, so SSU2 can
 * ignore a duplicate that is still in flight even though higher up in the
 * router we have full blown replay detection.
 * <p>There is no reassembly queue here: SSU2 reassembles and delivers inside
 * {@link PeerState2}, so nothing is handed on from this class.
 *
 */
class InboundMessageFragments {
    /** <p>The router receiving the datagrams. */
    private final RouterContext _context;
    /** <p>List of message IDs recently received, so we can ignore in flight dups. */
    private volatile DecayingBloomFilter _recentlyCompletedMessages;
    /** <p>False once the job has been cancelled. */
    private volatile boolean _alive;

    /** <p>Decay the recently completed every 10 seconds. */
    private static final int DECAY_PERIOD = 10*1000;

    /**
     * <p>Registers the duplicate-detection stat.
     *
     * @param ctx our router context
     */
    public InboundMessageFragments(RouterContext ctx) {
        _context = ctx;
        _context.statManager().createRateStat("udp.ignoreRecentDuplicate", "Take note that we received a packet for a recently completed message", "Transport [UDP]", UDPTransport.RATES);
    }

    /**
     * <p>Start the duplicate filter.
     */
    public synchronized void startup() {
        _alive = true;
        // may want to extend the DecayingBloomFilter so we can use a smaller array size
        // (currently its tuned for 10 minute rates for the messageValidator)
        _recentlyCompletedMessages = new DecayingHashSet(_context, DECAY_PERIOD, 4, "UDPIMF");
    }

    /**
     * <p>Shut down the duplicate filter.
     */
    public synchronized void shutdown() {
        _alive = false;
        if (_recentlyCompletedMessages != null) {_recentlyCompletedMessages.stopDecaying();}
        _recentlyCompletedMessages = null;
    }

    /**
     * <p>Whether the filter is alive.
     * @return true until {@link #shutdown()} has been called
     */
    public boolean isAlive() {return _alive;}

    /**
     * <p>This message was received - SSU 2 only.
     * No stats updated here, caller should handle stats.
     *
     * @param messageID message identifier added to the recently-completed
     *                  bloom filter
     * @return true if this message was a duplicate
     * @since 0.9.54
     */

    public boolean messageReceived(long messageID) {
        DecayingBloomFilter filter = _recentlyCompletedMessages;
        if (filter == null) return false;
        return filter.add(messageID);
    }

    /**
     * <p>Was this message recently received? SSU 2 only.
     * No stats updated here, caller should handle stats.
     *
     * @param messageID message identifier tested against the
     *                  recently-completed bloom filter
     * @return true if this message was recently received.
     * @since 0.9.54
     */

    public boolean wasRecentlyReceived(long messageID) {
        DecayingBloomFilter filter = _recentlyCompletedMessages;
        if (filter == null) return false;
        return filter.isKnown(messageID);
    }
}
