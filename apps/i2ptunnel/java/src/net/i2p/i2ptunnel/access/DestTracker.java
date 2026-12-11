package net.i2p.i2ptunnel.access;

import net.i2p.data.Hash;

/**
 * <p>Tracks connection attempts for a specific remote destination.
 *
 * @since 0.9.40
 */
class DestTracker {

    /** <p>The destination this rule tracks. */
    private final Hash hash;
    /** <p>The limit applied to that destination. */
    private final Threshold threshold;
    /** <p>Counts the connections in the window. */
    private final AccessCounter counter;

    /**
     * <p>Create a tracker for one remote destination with an empty access history.
     *
     * @param hash hash of the remote destination
     * @param threshold threshold defined in the access rule
     * @param recorderConnections the largest count any recorder of the
     *                            definition tests against this
     *                            destination's attempts, 0 if it has
     *                            none; the history is sized for that rule
     *                            too, since a recorder wanting more
     *                            attempts than are retained never breaches
     */
    DestTracker(Hash hash, Threshold threshold, int recorderConnections) {
        this.hash = hash;
        this.threshold = threshold;
        this.counter = new AccessCounter(threshold, recorderConnections);
    }

    /**
     * <p>The destination this tracker counts attempts for.
     *
     * @return the destination hash
     */
    Hash getHash() {
        return hash;
    }

    /**
     * <p>The rule threshold this tracker was built with, so a reload can tell
     * whether the rule for a listed destination changed and rebuild it.
     *
     * @return the threshold, never null
     * @since 0.9.72+
     */
    Threshold getThreshold() {
        return threshold;
    }

    /**
     * <p>The recorded access history, for callers that need to inspect it.
     *
     * @return the access counter
     */
    AccessCounter getCounter() {
        return counter;
    }

    /**
     * <p>Test the recorded attempts against a threshold, ageing out any that
     * fall outside the rule's window.
     *
     * @param threshold the rule threshold tested against the recorded attempts
     * @param now current time, used to age out attempts outside the window
     * @return true if the counter has breached the given threshold
     * @since 0.9.70+
     */
    synchronized boolean isBreached(Threshold threshold, long now) {
        return counter.isBreached(threshold, now);
    }

    /**
     * <p>Record a connection attempt at this destination and test the result.
     *
     * @param now the time of the connection attempt being recorded
     * @return true if this access causes threshold breach
     */
    synchronized boolean recordAccess(long now) {
        counter.recordAccess(now);
        return counter.isBreached(threshold,now);
    }

    /**
     * <p>Drop access records that have aged out of the rule's window.
     *
     * @param olderThan purge entries older than this timestamp
     * @return true if nothing is left in the access history
     */
    synchronized boolean purge(long olderThan) {
        return counter.purge(olderThan);
    }
}
