package org.klomp.snark.dht;

/*
 *  From zzzot, modded and relicensed to GPLv2 or later
 */

import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.crypto.SHA1Hash;
import net.i2p.util.Clock;

/**
 * <p>Node Identifier (NID) for Kademlia DHT operations.
 *
 * <p>A NID is a 20-byte SHA1 hash that uniquely identifies a node in the DHT keyspace. It serves as
 * the primary key for routing table entries and is used extensively throughout the DHT system for
 * node identification, distance calculations, and bucket placement.
 *
 * <p>Beyond the basic SHA1 hash functionality, this class tracks node health metrics including last
 * seen time and failure count. This information is crucial for maintaining a healthy routing table
 * by identifying and removing unreliable or unreachable nodes.
 *
 * <p>Key features:<br>
 * - Extends SHA1Hash for efficient storage and comparison<br>
 * - Tracks last seen time for node freshness assessment<br>
 * - Maintains failure count to detect unreachable nodes<br>
 * - Provides timeout detection after multiple consecutive failures<br>
 * - Used extensively as map keys throughout the DHT system
 *
 * <p>Failure handling allows up to 5 consecutive timeouts before marking a node as problematic,
 * providing resilience against temporary network issues while eventually removing persistently
 * unreachable nodes.
 *
 * @since 0.9.2
 */
public class NID extends SHA1Hash {

    /**
     * <p>Timestamp when this node was last successfully contacted.
     * Volatile - updated from listener, lookup and cleaner threads.
     */
    private volatile long lastSeen;

    /**
     * <p>Number of consecutive timeouts or failures, counted atomically because
     * {@link #timeout()} decides the eviction bar from the value it increments
     * to. Written from the walk threads (a query that went unanswered) and from
     * the receiver thread (an error reply), and reset from the receiver and the
     * routing-table loader, so a plain {@code volatile int} with {@code ++}
     * loses updates here: two threads read the same count, both write back
     * {@code + 1}, and a node that has failed six times is still in the table.
     */
    private final AtomicInteger fails = new AtomicInteger();

    /**
     * <p>Consecutive unanswered queries before a node is taken out of the routing table.
     * Package-visible so a test can pin that the eviction bar stays well above the one
     * blacklist mark: a node is marked deaf for the walks on its first unanswered query,
     * and only a run of this many more removes the routing table entry.
     */
    static final int MAX_FAILS = 5;

    /**
     * <p>Creates a new empty NID.
     *
     * <p>Creates an NID with null data, typically used as a placeholder or for initialization
     * purposes where the actual NID value will be set later.
     */
    public NID() {
        super(null);
    }

    /**
     * <p>Creates a new NID with the specified data.
     *
     * @param data the 20-byte SHA1 hash data for this node identifier, or null for an empty NID
     */
    public NID(byte[] data) {
        super(data);
    }

    /**
     * <p>Returns the timestamp when this node was last successfully seen.
     *
     * @return the timestamp in milliseconds since epoch, or 0 if never seen
     */
    public long lastSeen() {
        return lastSeen;
    }

    /**
     * <p>Updates the last seen timestamp and resets failure count.
     *
     * <p>This method should be called whenever successful communication with the node occurs. It
     * updates the freshness metric and resets the failure counter, indicating the node is currently
     * reachable.
     */
    public void setLastSeen() {
        lastSeen = Clock.getInstance().now();
        fails.set(0);
    }

    /**
     * <p>Returns the number of consecutive timeouts or failures recorded.
     *
     * @return the current failure count
     */
    public int getFailCount() {
        return fails.get();
    }

    /**
     * <p>Records one unanswered query and says whether the run is now long enough to take the
     * node out of the routing table.
     *
     * <p>The count is consecutive - {@link #setLastSeen()} zeroes it, so one answer starts a
     * fresh run. Nothing else may call {@code setLastSeen()} merely to stamp bookkeeping
     * information: the blacklist used to do exactly that, and the run restarted at zero the
     * moment the node reached the bar, so it had to fail six more times before it was
     * marked again.
     *
     * <p>The increment and the comparison are one step, so two threads
     * recording a failure at the same moment cannot both be told they crossed
     * the bar, and the node leaves the routing table on its sixth failure
     * rather than on whichever count happens to survive the race.
     *
     * @return true if the run of unanswered queries now exceeds {@link #MAX_FAILS}
     */
    public boolean timeout() {
        return fails.incrementAndGet() > MAX_FAILS;
    }
}
