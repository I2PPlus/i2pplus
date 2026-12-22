package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Unit tests for {@link TunnelPool#lostSessionDropLine(int, int, long, long, boolean, int)},
 * the row a pool writes when it removes tunnels whose local-hop session is gone.
 * <p>A pool holds an advertised tunnel for
 * {@link TunnelPool#ADVERTISED_LOST_SESSION_DROP_HYSTERESIS_MS} and a spare for
 * {@link TunnelPool#LOST_SESSION_DROP_HYSTERESIS_MS}, but the row carried one
 * "Gone for" age for the whole batch - the oldest tunnel in it. Measured over 113
 * rows on a live router on 2026-12-22 that printed "min 45s p50 120s max 142s", a
 * range belonging to neither bar, so the row could not say whether advertised leases
 * or spares were being held too long. Each bar now reports its own count and age.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLostSessionRowTest {

    /**
     * <p>Tests how the row separates the two drop bars.
     */
    public TunnelPoolLostSessionRowTest() {}

    /** <p>Both bars dropped tunnels: each gets its own count and its own age. */
    @Test
    public void bothBarsReportTheirOwnCountAndAge() {
        String row = TunnelPool.lostSessionDropLine(3, 1, 45_000, 120_000, false, 4);
        assertTrue(row, row.contains("Tunnels: 3"));
        assertTrue(row, row.contains("Advertised tunnels: 1"));
        assertTrue(row, row.contains("Spare tunnels: 2"));
        assertTrue(row, row.contains("Advertised gone for: 45s"));
        assertTrue(row, row.contains("Spare gone for: 120s"));
        // the advertised age is the advertised bar's, not the batch's oldest
        assertFalse(row, row.contains("Gone for: 120s * Advertised"));
    }

    /** <p>Only advertised tunnels dropped: nothing is claimed about spares. */
    @Test
    public void advertisedOnlyDropNamesNoSpares() {
        String row = TunnelPool.lostSessionDropLine(1, 1, 45_000, -1, false, 4);
        assertTrue(row, row.contains("Advertised gone for: 45s"));
        assertFalse(row, row.contains("Spare"));
    }

    /** <p>Only spares dropped: the advertised bar stays out of the row. */
    @Test
    public void spareOnlyDropNamesNoAdvertised() {
        String row = TunnelPool.lostSessionDropLine(2, 0, -1, 120_000, false, 4);
        assertTrue(row, row.contains("Spare tunnels: 2"));
        assertTrue(row, row.contains("Spare gone for: 120s"));
        assertFalse(row, row.contains("Advertised"));
    }

    /**
     * <p>An undeliverable LeaseSet is the finding that matters most, so it is still
     * reported, and it names the leases the published set held.
     */
    @Test
    public void undeliverableLeaseSetReportsWhatItNamed() {
        String row = TunnelPool.lostSessionDropLine(4, 4, 45_000, -1, true, 4);
        assertTrue(row, row.contains("Live leases: 0 of 4"));
    }

    /** <p>Every emitted line stays inside the house limit. */
    @Test
    public void everyEmittedLineFitsTheLimit() {
        String[] rows = {
            TunnelPool.lostSessionDropLine(3, 1, 45_000, 120_000, false, 4),
            TunnelPool.lostSessionDropLine(9, 4, 45_000, 120_000, true, 9),
            TunnelPool.lostSessionDropLine(1, 0, -1, 120_000, false, 1),
        };
        for (String row : rows) {
            for (String emitted : row.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }

    /**
     * <p>The ages carry units from the formatter, and a sub-second hold is not
     * printed as a bare zero.
     */
    @Test
    public void agesCarryTheirUnits() {
        String row = TunnelPool.lostSessionDropLine(2, 1, 900, 45_000, false, 2);
        assertTrue(row, row.contains("Advertised gone for: 900ms"));
        assertTrue(row, row.contains("Spare gone for: 45s"));
    }
}
