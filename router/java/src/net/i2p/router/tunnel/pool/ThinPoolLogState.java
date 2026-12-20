package net.i2p.router.tunnel.pool;

/**
 * <p>Decides when a thin-pool warning is worth repeating.
 * <p>Pure so the repetition policy is unit-testable without a router, and so the
 * policy is stated once rather than implied by wherever a log call happens to sit.
 * <p>The executor calls into this path on every tick, several times a second,
 * while a pool's healthy count changes on the order of minutes. Warning per call
 * reprinted one unchanged value hundreds of times a minute, which both buries the
 * surrounding build failures and carries no information a single line did not
 * already carry. Logging on change makes the sequence itself the signal:
 * {@code 3/8 -> 2/8 -> 1/3 -> recovered}.
 *
 * @since 0.9.71+
 */
public class ThinPoolLogState {

    /** <p>Sentinel for "no thin-pool warning emitted yet". */
    public static final int NEVER_WARNED = -1;

    /** <p>Per-pool state for rate-limiting the thin-pool warnings. */
    private ThinPoolLogState() {}

    /**
     * <p>Whether a thin-pool warning should be emitted for the observed healthy count.
     * <p>Logs the first observation, then only when the count differs from the last
     * one logged. Returning true for a repeated value would reintroduce the flood;
     * suppressing a genuine return to a previously seen value would hide a
     * regression-then-recovery cycle, so any difference counts as news.
     *
     * @param lastWarned value passed to the previous call, or {@link #NEVER_WARNED}
     *                   if none has been logged yet
     * @param healthy current healthy tunnel count, which may be 0
     * @return true if this state has not been logged before
     * @since 0.9.71+
     */
    public static boolean shouldLog(int lastWarned, int healthy) {
        return lastWarned != healthy;
    }

    /**
     * <p>Format the thin-pool warning body.
     * <p>Pure, so the wording is unit-testable and cannot drift from the counts the
     * policy decides on. The counts lead, because the pool's own report is a
     * multi-line dump and nothing is appended after it.
     *
     * @param poolName pool name as produced by {@code TunnelPool.toString()}
     * @param healthy current healthy tunnel count
     * @param target desired healthy tunnel count
     * @return the message, the pool named first, on one line
     * @since 0.9.71+
     */
    public static String formatThinPool(String poolName, int healthy, int target) {
        return poolName + " is thin -> Building on the fast path * Tunnels: " +
               healthy + '/' + target + " healthy";
    }

    /**
     * <p>Name which of a destination's two pools a thin-pool row is about.
     * <p>A client tunnel is two pools, inbound and outbound, that share one name, so
     * a row naming only the tunnel cannot say which side went thin, and the two sides
     * go thin for unrelated reasons - a LeaseSet that will not publish empties the
     * inbound pool while the outbound one stays full. Measured live over 56 min, one
     * destination printed a thin-pool count 28 times with nothing in any of those
     * rows saying which of its pools the count belonged to. An exploratory pool's
     * name already carries its direction, so those rows pass through unchanged
     * rather than saying it twice.
     *
     * @param poolName pool name as produced by {@code TunnelPool.toString()}
     * @param nameDirection true for a pool whose name does not carry its direction,
     *                      false for an exploratory pool, whose name already does
     * @param inbound true if the pool holds inbound tunnels
     * @return the name with {@code " inbound"} or {@code " outbound"} appended, or
     *         the name unchanged when the direction is already in it
     * @since 0.9.72+
     */
    public static String withDirection(String poolName, boolean nameDirection,
                                       boolean inbound) {
        if (!nameDirection) {return poolName;}
        return poolName + (inbound ? " inbound" : " outbound");
    }
}
