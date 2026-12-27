package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Checks the one row a slow-tunnel pass writes for itself.
 *
 * <p>The pass used to write a row per pool, each naming the pool and nothing else
 * that differed: 81 rows in 11 minutes on a live router, all of them the same
 * sentence about scheduling early expiry. One row per pass carries the total, the
 * number of pools it happened in, and how many candidates an earlier pass had
 * already put on their way out - the tally that tells one slow pool from a router
 * whose whole tunnel set is slow.
 *
 * @since 0.9.72+
 */
public class TunnelPoolManagerSlowRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Builds nothing - the row builder is a static of {@link TunnelPoolManager}
     * and every value it prints is passed in as an argument.
     */
    public TunnelPoolManagerSlowRowTest() {
    }

    /**
     * <p>The count says how many tunnels, in the plural the number calls for. The
     * per-pool row it replaces printed "1 tunnels" on the most common pass.
     */
    @Test
    public void theCountAgreesWithItsNumber() {
        assertTrue(TunnelPoolManager.slowTunnelsReplacedRow(1, 1, 0).contains("1 tunnel\n"));
        assertTrue(TunnelPoolManager.slowTunnelsReplacedRow(3, 2, 0).contains("3 tunnels\n"));
        assertFalse(TunnelPoolManager.slowTunnelsReplacedRow(1, 1, 0).contains("1 tunnels"));
    }

    /**
     * <p>Every value names what it measures: tunnels in the sentence, pools and the
     * tunnels an earlier pass already scheduled as labelled segments.
     */
    @Test
    public void everyValueNamesItsObject() {
        String row = TunnelPoolManager.slowTunnelsReplacedRow(2, 4, 7);
        assertTrue(row, row.contains("Scheduled early expiry of 2 tunnels"));
        assertTrue(row, row.contains("* Pools: 4"));
        assertTrue(row, row.contains("* Already Expiring: 7"));
    }

    /**
     * <p>The event and its outcome lead, the tally rides on one continuation line,
     * and neither line runs past the log page even with four-digit counts.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = TunnelPoolManager.slowTunnelsReplacedRow(9999, 9999, 9999);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue("event then outcome: " + lines[0],
                   lines[0].startsWith("Replacing slow tunnels -> "));
        assertTrue("continuation line: " + lines[1], lines[1].startsWith("* "));
        for (String line : lines) {
            assertFalse("trailing space in: " + line, line.endsWith(" "));
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
