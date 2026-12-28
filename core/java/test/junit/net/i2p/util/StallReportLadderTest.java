package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The per-path ladder that decides when a repeated stall gets another row.
 *
 * <p>A path that keeps stalling is one problem, not one per stream. Measured on a live
 * router over 11h28m, 36,911 stall rows named 36,911 different streams and only about
 * 90 destinations - each of those destinations stalled a stream roughly every hundred
 * seconds, for hours on end, and every one of those stalls wrote its own three-line
 * row. That is 37% of everything the router warned, and it told a reader nothing they
 * had not seen on the previous row.
 *
 * <p>These pin the two properties the fix rests on: the first stall to a path is
 * always reported, so nothing is hidden when a path goes bad, and everything after it
 * is reported on a doubling gap with the count of what was skipped riding on the row
 * that is taken - so the rows fall to a handful an hour while the size of the problem
 * stays visible.
 *
 * @since 0.9.72+
 */
public class StallReportLadderTest {

    /** <p>Gap used by the cases that do not care about the defaults. */
    private static final long GAP = 1000L;

    /** <p>Cap used by the cases that do not care about the defaults. */
    private static final long GAP_MAX = 8000L;

    /** <p>A cooldown to ask the registry with. A path it never marked answers with the
     *  cooldown itself, which is what {@link #COOLDOWN_UNCHANGED} is compared to.</p> */
    private static final long COOLDOWN = 60_000L;

    /** <p>What the registry reports for a path that was never marked.</p> */
    private static final long COOLDOWN_UNCHANGED = COOLDOWN;

    private Hash _local;
    private Hash _remote;
    private Hash _otherLocal;

    /** <p>Runs the cases; the registry is static and holds no per-test state.</p> */
    public StallReportLadderTest() {}

    /**
     * <p>Deterministic distinct destination, so two paths cannot share a ladder
     * because their keys happen to collide.
     *
     * @param seed written big-endian into the first four bytes of the hash, so every
     *             distinct seed yields a different destination
     * @return a destination of Hash.HASH_LENGTH bytes, the last 28 of them zero
     */
    private static Hash hashOf(int seed) {
        byte[] b = new byte[Hash.HASH_LENGTH];
        b[0] = (byte) (seed >>> 24);
        b[1] = (byte) (seed >>> 16);
        b[2] = (byte) (seed >>> 8);
        b[3] = (byte) seed;
        return new Hash(b);
    }

    /**
     * <p>Empties the registry and builds three distinct destinations, so no case can
     * pass on a ladder a previous one left behind.
     */
    @Before
    public void setUp() {
        StallRegistry.clear();
        _local = hashOf(1);
        _remote = hashOf(2);
        _otherLocal = hashOf(3);
    }

    /** <p>Leaves the registry empty for anything that runs next.</p> */
    @After
    public void tearDown() {
        StallRegistry.clear();
    }

    /**
     * <p>The first stall to a path is reported at once, with nothing behind it. A
     * path going bad is the one event a reader must never wait on.
     */
    @Test
    public void theFirstStallToAPathIsAlwaysReported() {
        assertEquals(0, StallRegistry.takeReport(_local, _remote, 10_000L, GAP, GAP_MAX));
    }

    /**
     * <p>A second stall inside the gap is not reported, however many of them there
     * are - the destination is already on the record.
     */
    @Test
    public void aStallInsideTheGapIsNotReported() {
        StallRegistry.takeReport(_local, _remote, 10_000L, GAP, GAP_MAX);
        assertEquals(-1, StallRegistry.takeReport(_local, _remote, 10_500L, GAP, GAP_MAX));
        assertEquals(-1, StallRegistry.takeReport(_local, _remote, 10_999L, GAP, GAP_MAX));
    }

    /**
     * <p>The report taken after the gap carries the count of everything it replaced,
     * so collapsing the rows does not collapse the measurement, and the count starts
     * again from zero behind the next one.
     */
    @Test
    public void theReportTakenCarriesWhatItReplaced() {
        StallRegistry.takeReport(_local, _remote, 10_000L, GAP, GAP_MAX);
        for (int i = 1; i <= 4; i++) {
            assertEquals(-1, StallRegistry.takeReport(_local, _remote, 10_000L + i * 200L,
                                                      GAP, GAP_MAX));
        }
        assertEquals(4, StallRegistry.takeReport(_local, _remote, 11_000L, GAP, GAP_MAX));
        // The next gap starts clean - the 4 are already on the record.
        assertEquals(-1, StallRegistry.takeReport(_local, _remote, 11_500L, GAP, GAP_MAX));
    }

    /**
     * <p>The gap doubles with each report up to the cap, so a path that has been bad
     * all day is reported often enough to keep seeing it and not once per stall.
     */
    @Test
    public void theGapDoublesUntilItReachesTheCap() {
        long now = 10_000L;
        assertEquals(0, StallRegistry.takeReport(_local, _remote, now, GAP, GAP_MAX));
        long[] gaps = {GAP, 2 * GAP, 4 * GAP, GAP_MAX, GAP_MAX};
        for (long gap : gaps) {
            assertEquals("not due one ms early", -1,
                         StallRegistry.takeReport(_local, _remote, now + gap - 1, GAP, GAP_MAX));
            now += gap;
            // The one call that was not due is the count this one carries.
            assertEquals("due at the gap", 1,
                         StallRegistry.takeReport(_local, _remote, now, GAP, GAP_MAX));
        }
    }

    /**
     * <p>Taking a report slot is not marking a path: a caller that reports without
     * marking must not hand the tunnel selector a stall that never happened.
     */
    @Test
    public void reportingNeverWritesAStallMark() {
        assertEquals(0, StallRegistry.takeReport(_local, _remote, 10_000L, GAP, GAP_MAX));
        assertEquals("no mark", 0, StallRegistry.size());
        assertEquals("a ladder", 1, StallRegistry.reportSize());
        assertEquals("the path is not stalled", COOLDOWN_UNCHANGED,
                     StallRegistry.stallAge(_local, _remote, 10_000L, COOLDOWN));
    }

    /**
     * <p>One path's silence does not cover another's: the ladder is keyed by the same
     * (local, remote) pair as the marks, so a second local destination sending to the
     * same peer reports its own first stall, and so does the same local destination
     * sending to a different peer.
     */
    @Test
    public void eachPathGetsItsOwnLadder() {
        assertEquals(0, StallRegistry.takeReport(_local, _remote, 10_000L, GAP, GAP_MAX));
        assertEquals(-1, StallRegistry.takeReport(_local, _remote, 10_500L, GAP, GAP_MAX));
        assertEquals("another local half is another path", 0,
                     StallRegistry.takeReport(_otherLocal, _remote, 10_500L, GAP, GAP_MAX));
        assertEquals("another peer is another path", 0,
                     StallRegistry.takeReport(_local, hashOf(4), 10_500L, GAP, GAP_MAX));
    }

    /**
     * <p>A clock that steps backwards starts a fresh ladder rather than waiting out a
     * gap measured against a time that has not happened yet.
     */
    @Test
    public void aClockThatStepsBackwardsReportsAgain() {
        assertEquals(0, StallRegistry.takeReport(_local, _remote, 20_000L, GAP, GAP_MAX));
        assertEquals(0, StallRegistry.takeReport(_local, _remote, 15_000L, GAP, GAP_MAX));
    }

    /**
     * <p>A caller that asks for no gap is never silenced, and the doubling cannot turn
     * a zero gap into a permanent one.
     */
    @Test
    public void noGapReportsEveryStall() {
        for (int i = 0; i < 5; i++) {
            assertTrue(StallRegistry.takeReport(_local, _remote, 10_000L + i, 0, GAP_MAX) >= 0);
        }
    }

    /**
     * <p>No peer to key a ladder by means no ladder to wait on - the caller reports,
     * and nothing is recorded for a path that does not exist.
     */
    @Test
    public void aCallWithNoPeerAlwaysReports() {
        assertEquals(0, StallRegistry.takeReport(_local, null, 10_000L, GAP, GAP_MAX));
        assertEquals(0, StallRegistry.takeReport(_local, null, 10_001L, GAP, GAP_MAX));
        assertEquals(0, StallRegistry.reportSize());
    }

    /**
     * <p>The defaults are the numbers the fix ships with: five minutes to the second
     * report and a half hour at the top of the ladder, so a destination that stalls a
     * stream every hundred seconds costs a handful of rows an hour instead of 35.
     */
    @Test
    public void theDefaultLadderSpreadsAStallingPathOverAnHour() {
        long now = 0L;
        assertEquals(0, StallRegistry.takeReport(_local, _remote, now));
        long[] gaps = {StallRegistry.DEFAULT_REPORT_GAP_MS, 2 * StallRegistry.DEFAULT_REPORT_GAP_MS,
                       4 * StallRegistry.DEFAULT_REPORT_GAP_MS};
        int stalls = 1;
        int rows = 1;
        for (long gap : gaps) {
            // A stream stalls every hundred seconds, the measured rate for the worst
            // destinations on a live router.
            int skipped = 0;
            for (int i = 1; i * 100_000L < gap; i++) {
                assertEquals(-1, StallRegistry.takeReport(_local, _remote, now + i * 100_000L));
                skipped++;
                stalls++;
            }
            now += gap;
            assertEquals("the row carries every stall it replaced", skipped,
                         StallRegistry.takeReport(_local, _remote, now));
            stalls++;
            rows++;
        }
        // At the measured rate - one stalled stream every hundred seconds to one
        // destination - 35 stalls an hour used to cost 35 rows. Over the 35 minutes
        // this walks, they cost this many.
        assertTrue(rows + " rows for " + stalls + " stalls in " + now / 60_000L + " minutes",
                   rows == 4 && stalls >= 22);
    }
}
