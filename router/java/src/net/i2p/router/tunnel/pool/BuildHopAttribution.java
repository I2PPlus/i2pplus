package net.i2p.router.tunnel.pool;

import java.util.Locale;

/**
 * <p>Attributes an expired build to the hop position that failed to answer.
 * <p>Why this exists: every expired build was logged with per-hop state, but
 * only once per minute under a global throttle, so roughly 1 in 19,000 expiries
 * was visible. Sample counts that thin cannot answer "which hop position fails?"
 * — 18 samples named 47 distinct peers. This class turns the same per-hop state
 * into rate stats on every expiry, which is the only way to see the distribution
 * rather than an anecdote.
 * <p>The first observation on this router was that Hop1 accounted for the most
 * silent hops — but Hop1 is only the contacted hop for an <em>outbound</em> build.
 * An inbound build is dispatched to Hop0, its remote gateway, and the old position
 * filter skipped Hop0 outright, so the majority of this router's builds went
 * unattributed — 3382 inbound selection passes against 1465 outbound in one
 * 49-minute window — and the middle hops of both directions were counted instead.
 * <p>Pure and static so the stat-name derivation is unit-testable without a
 * router; the caller supplies the already-computed classification from
 * {@link BuildExecutor#classifyExpiredHop}.
 *
 * @since 0.9.71+
 */
public class BuildHopAttribution {

    /** <p>Utility class, not intended for instantiation. */
    private BuildHopAttribution() {}

    /**
     * <p>Build the stat name for one hop position and classification.
     * <p>Shape: {@code tunnel.buildExpired.Hop1.establishedSilent}. Lower-cased
     * and stripped of non-alphanumerics so a classification containing a space or
     * comma still yields one legal stat name. Those come from
     * {@link BuildExecutor#HOP_ESTABLISHED_SILENT} and friends, and a stat name
     * containing a space would not register.
     *
     * @param hopIndex zero-based position in the build path; 0 is us
     * @param classification token from {@link BuildExecutor#classifyExpiredHop}
     * @return a stat name safe to pass to {@code addRateData}
     * @since 0.9.71+
     */
    public static String statName(int hopIndex, String classification) {
        StringBuilder buf = new StringBuilder(40);
        buf.append("tunnel.buildExpired.Hop").append(hopIndex).append('.');
        if (classification != null) {
            for (int i = 0; i < classification.length(); i++) {
                char c = classification.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    buf.append(Character.toLowerCase(c));
                }
            }
        }
        return buf.toString();
    }

    /**
     * <p>Whether this hop position is worth counting as a peer failure.
     * <p>The position itself is not the filter: an inbound build is dispatched to
     * its remote gateway at Hop0, so excluding Hop0 threw away the one hop that
     * was actually asked — the majority of this router's builds. What is excluded
     * is what the classification says: this router in either slot, a hop that was
     * never assigned, and a hop the request was never sent to, whose transport
     * state tells us nothing about this build.
     *
     * @param hopIndex zero-based position in the build path, kept for the call
     *                 site's readability; it is not used as a filter
     * @param classification token from {@link BuildExecutor#classifyExpiredHop}
     * @return true if this hop should be attributed as a failure
     * @since 0.9.71+
     */
    public static boolean isPeerFailure(int hopIndex, String classification) {
        if (classification == null) {return false;}
        return !BuildExecutor.HOP_SELF_EXPECTED.equals(classification)
               && !BuildExecutor.HOP_SELF_UNEXPECTED.equals(classification)
               && !BuildExecutor.HOP_NEVER_ASSIGNED.equals(classification)
               && !BuildExecutor.HOP_NOT_CONTACTED.equals(classification);
    }

    /**
     * <p>Whether a classification means the peer never answered at all.
     * <p>This is the distinction that matters for the build path: an established
     * peer that stays silent is a different problem from a peer that was never
     * reachable, and they warrant opposite responses. Confirmed 18/18 and then
     * 3/3 silent on two deployments, so the split is worth measuring rather than
     * assuming.
     *
     * @param classification token from {@link BuildExecutor#classifyExpiredHop}
     * @return true if the hop was established but produced no reply
     * @since 0.9.71+
     */
    public static boolean isEstablishedSilent(String classification) {
        return BuildExecutor.HOP_ESTABLISHED_SILENT.equals(classification);
    }

    /**
     * <p>The peer-failure classifications worth registering a stat for.
     * <p>A fixed set, not the full hop-index x classification cross-product:
     * {@link net.i2p.stat.StatManager#addRateData} silently drops names that were
     * never registered, so an open-ended name generator records nothing at all.
     * This set covers every classification {@link BuildExecutor#classifyExpiredHop}
     * can return for a remote hop.
     *
     * @return stat-name suffixes, in registration order
     * @since 0.9.71+
     */
    public static String[] registeredClassifications() {
        return new String[] {
            BuildExecutor.HOP_ESTABLISHED_SILENT,
            BuildExecutor.HOP_REACHABLE,
            BuildExecutor.HOP_UNREACHABLE,
            BuildExecutor.HOP_HANDSHAKE_UNFINISHED
        };
    }

    /**
     * <p>The hop positions worth registering a stat for.
     * <p>Both positions a build is ever dispatched to: Hop0 for an inbound tunnel
     * (the remote gateway) and Hop1 for an outbound one (our next hop). Hop0 is not
     * this router for an inbound build — we sit at the far end of one — so skipping
     * it left the contacted hop of every inbound build unattributed.
     *
     * @return zero-based hop indexes, in registration order
     * @since 0.9.71+
     */
    public static int[] registeredHopIndexes() {
        return new int[] {0, 1, 2, 3};
    }

    /**
     * <p>Lower-case a classification for display or comparison.
     *
     * @param classification token from {@link BuildExecutor#classifyExpiredHop}
     * @return the token lower-cased, or the empty string when null
     * @since 0.9.71+
     */
    public static String normalise(String classification) {
        return classification == null ? "" : classification.toLowerCase(Locale.ROOT);
    }
}
