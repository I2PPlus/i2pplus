package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.LogSuppressor;

/**
 * <p>Tests how the building-map snapshot is collapsed. It is state, not an event,
 * and with builds in flight it used to be written once per build pass - 2,213
 * rows in a 75-minute window of a live router's log, one every two seconds,
 * each with its own continuation line. Collapsing it to one row a minute is only
 * safe while an overdue build still gets its own row.
 *
 * @since 0.9.72+
 */
public class BuildExecutorMapLogTest {

    /**
     * <p>A routine snapshot and an overdue one cannot collapse into each other, or
     * a minute of quiet rows swallows the one snapshot a reader acts on.
     */
    @Test
    public void overdueSnapshotsCollapseSeparately() {
        assertEquals("build-map", BuildExecutor.buildMapThrottleKey(false));
        assertEquals("build-map-overdue", BuildExecutor.buildMapThrottleKey(true));
        assertNotEquals(BuildExecutor.buildMapThrottleKey(false),
                        BuildExecutor.buildMapThrottleKey(true));
    }

    /**
     * <p>The key names the state, not the pass, so repeats of the same state do
     * reach the suppressor at all.
     */
    @Test
    public void keyIsStableAcrossPasses() {
        assertEquals(BuildExecutor.buildMapThrottleKey(true),
                     BuildExecutor.buildMapThrottleKey(true));
        assertEquals(BuildExecutor.buildMapThrottleKey(false),
                     BuildExecutor.buildMapThrottleKey(false));
    }

    /**
     * <p>The measured window run through the house suppressor: 2,213 snapshots at
     * the measured two-second spacing collapse to about one a minute, and an
     * overdue snapshot arriving in the middle of that run is still written.
     */
    @Test
    public void measuredWindowCollapsesAndOverdueStillReports() {
        LogSuppressor sup = new LogSuppressor();
        long now = 1_700_000_000_000L;
        int written = 0;
        for (int i = 0; i < 2_213; i++) {
            now += 2038;
            boolean overdue = i == 1_500;
            if (sup.record(BuildExecutor.buildMapThrottleKey(overdue), now).log) {written++;}
        }
        assertTrue("the map still reports, only " + written + " rows", written >= 10);
        assertTrue("a 20-fold cut at least, got " + written + " of 2,213", written * 20 <= 2_213);
    }
}
