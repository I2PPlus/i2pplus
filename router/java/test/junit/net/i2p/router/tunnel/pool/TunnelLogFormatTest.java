package net.i2p.router.tunnel.pool;

import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.util.Clock;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Pins the tunnel-pool log entries to the house style the router log audit
 * found them breaking: key: value rather than key=value, a capital after
 * "-&gt; ", hashes truncated and bracketed, durations rather than raw epoch
 * milliseconds, and no emitted line over 100 characters.
 */
public class TunnelLogFormatTest {

    /**
     * <p>JUnit fixture object; every test here drives a static log-line builder,
     * so the instance carries no state.
     */
    public TunnelLogFormatTest() {
    }

    /**
     * <p>A failed test on a busy tunnel keeps it, and the entry has to say why
     * without running onto one 165-character line.
     */
    @Test
    public void keepDataCarryingLineIsHouseStyle() {
        String entry = TestJob.keepDataCarryingLine("Outbound Client tunnel [skank.i2p / qiii4iqr]",
                                                    12345L, 1, 3, 45000L, "");
        assertEquals("Tunnel test failed -> Keeping a verified-traffic tunnel" +
                     "\n* Outbound Client tunnel [skank.i2p / qiii4iqr]" +
                     " * Verified: 12345 bytes * Failures: 1 of 3" +
                     "\n* Last transfer: 45s ago", entry);
        assertFalse("no key=value pairs: " + entry, entry.matches("(?s).*\\w+=\\w.*"));
    }

    /** <p>A deferred retest names the pool size and the failures as values. */
    @Test
    public void thinPoolRetestLineIsHouseStyle() {
        assertEquals("Deferring the ASAP retest -> Pool is thin * Tunnels: 2 * Failures: 1",
                     TestJob.thinPoolRetestLine(2, 1));
    }

    /**
     * <p>The expiration is always in the future, so a duration says what the
     * reader wants; the raw epoch the old line printed said nothing.
     */
    @Test
    public void expirationLineUsesDurationsNotEpochMillis() {
        long now = 1759480000000L;
        String entry = ExpireJob.expirationLine(4989139629878557547L, now + 600000L, now + 1200000L, now);
        assertEquals("Scheduled expiration for TunnelID 4989139629878557547" +
                     " -> Expires in: 10m * Drop in: 20m", entry);
        assertFalse("must not print raw epochs: " + entry, entry.contains(Long.toString(now)));
    }

    /** <p>A missing client pool names the direction and truncates the destination. */
    @Test
    public void noPoolLineTruncatesTheDestination() {
        Hash dest = hash(1);
        String short8 = dest.toBase32().substring(0, 8);
        assertEquals("No inbound client pool for [" + short8 + "] -> No tunnel selected",
                     TunnelPoolManager.noPoolLine(true, dest));
        assertTrue("the direction must be spelled out: " + dest,
                   TunnelPoolManager.noPoolLine(false, dest).startsWith("No outbound client pool for ["));
    }

    /** <p>The failure line is prose about what happened, not the method that noticed. */
    @Test
    public void noPeersSelectedLineIsProse() {
        assertEquals("No peers selected for harry.i2p (inbound pool) -> Cannot build a new tunnel",
                     TunnelPool.noPeersSelectedLine("harry.i2p", true));
        String outbound = TunnelPool.noPeersSelectedLine("[abcdefgh]", false);
        assertTrue("an outbound pool must say so: " + outbound,
                   outbound.startsWith("No peers selected for [abcdefgh] (outbound pool)"));
    }

    /** <p>Every entry above is emitted as-is, so each of its lines has to fit. */
    @Test
    public void entriesStayWithinTheLineLimit() {
        long now = 1759480000000L;
        assertWithinLimit(TestJob.keepDataCarryingLine("Outbound Client tunnel [skank.i2p / qiii4iqr]",
                                                       1234567890L, 11, 33, 450000L, ""));
        assertWithinLimit(TestJob.dataTrustHeldLine(
            "Outbound Client tunnel [skank.i2p / qiii4iqr]", 5, 3, 5));
        assertWithinLimit(TestJob.thinPoolRetestLine(2, 1));
        assertWithinLimit(ExpireJob.expirationLine(4989139629878557547L, now + 600000L, now + 1200000L, now));
        assertWithinLimit(TunnelPoolManager.noPoolLine(true, hash(2)));
        assertWithinLimit(TunnelPool.noPeersSelectedLine("[abcdefgh]", false));
        assertWithinLimit(BuildExecutor.expiredBuildRow(false, null, 3, hash(7), null));
    }

    /**
     * <p>The expired-build row carries no gateway segment. Which end has to relay the
     * request follows from the direction on the head - this router is the gateway of its
     * own outbound tunnels, the peer of an inbound one - so the segment could only ever
     * print the word already in front of the arrow. The old row spent 18 columns on it
     * across 394 rows of one 7h window, and the hop index before it was derivable the same
     * way.
     */
    @Test
    public void expiredBuildRowSaysTheDirectionOnce() {
        String out = BuildExecutor.expiredBuildRow(false, "ZzzOT", 4, hash(3), null);
        String in = BuildExecutor.expiredBuildRow(true, "ZzzOT", 4, hash(3), null);
        assertFalse("no gateway segment: " + out, out.contains("Gateway"));
        assertFalse("no gateway segment: " + in, in.contains("Gateway"));
        assertTrue("the direction is the head: " + out,
                   out.startsWith("Outbound build expired unanswered -> "));
        assertTrue("the direction is the head: " + in,
                   in.startsWith("Inbound build expired unanswered -> "));
        // An unknown length is said once, by the length segment.
        String unknown = BuildExecutor.expiredBuildRow(false, "ZzzOT", 0, null, null);
        assertTrue("the length says it: " + unknown, unknown.contains("Tunnel length: unknown"));
        assertFalse("and nothing repeats it: " + unknown, unknown.contains("Unknown length"));
    }

    /**
     * <p>The pool is a labelled value rather than an arrow target - the old row read
     * "Inbound build expired unanswered -&gt; ZzzOT", which pointed the arrow at a name and
     * let the reader guess whether it was the pool or the peer that never answered - and an
     * exploratory build is named for what it is instead of left blank.
     */
    @Test
    public void expiredBuildNamesItsPoolAsAValue() {
        assertEquals("Pool: ZzzOT", BuildExecutor.poolSegment("ZzzOT"));
        assertEquals("Pool: Exploratory", BuildExecutor.poolSegment(null));
    }

    /**
     * <p>The hop count says what it counts. It is the configured tunnel length, and that
     * length includes this router: finalizeSelection inserts us into the list it selected,
     * and the shortfall guard measures the whole list against the requested length. A bare
     * " * 4 hops" read as four remote hops to cross.
     */
    @Test
    public void expiredBuildLabelsItsTunnelLength() {
        assertEquals("Tunnel length: 1 hop", BuildExecutor.hopSegment(1));
        assertEquals("Tunnel length: 4 hops", BuildExecutor.hopSegment(4));
        assertEquals("Tunnel length: unknown", BuildExecutor.hopSegment(0));
        assertEquals("Tunnel length: unknown", BuildExecutor.hopSegment(-1));
    }

    /**
     * <p>A cleanup sweep runs every few seconds, so its row stands for a window of
     * sweeps and has to say so: a bare count of one read as an event told the reader
     * nothing about a pool shedding dozens of zombies an hour.
     */
    @Test
    public void zombieCleanupRowCountsTheWindowItStandsFor() {
        String entry = TunnelPool.zombieCleanupLine("Inbound Client tunnel [ZzzOT]", 37,
                                                    10 * 60 * 1000L);
        assertEquals("Inbound Client tunnel [ZzzOT] -> Removed 37 expired zombie tunnels " +
                     "in 10m", entry);
        assertWithinLimit(entry);
        // one line: the row is a subject, an outcome and two values, and a
        // continuation line for a pair of numbers spends the layout on nothing
        assertEquals("one rendered line: " + entry, 1, entry.split("\n").length);
        // the count is the whole finding, so it reads as a count of tunnels, and the
        // window is the real gap since the last row, not the nominal one
        entry = TunnelPool.zombieCleanupLine("Client pool ZzzOT", 1, 12 * 60 * 1000L);
        assertEquals("Client pool ZzzOT -> Removed 1 expired zombie tunnel in 12m", entry);
    }

    /**
     * <p>The cleanup window has to be wide enough to hold more than the one removal a
     * normally-cycling pool makes, or the row it writes still reports a count of one.
     * Measured on a live router on 2026-12-30 over 159 minutes: 1,067 of these rows,
     * 9.5% of everything the router logged, 884 of them naming exactly one removal.
     */
    @Test
    public void zombieCleanupWindowIsWideEnoughToCountMoreThanOne() {
        assertTrue("window: " + TunnelPool.ZOMBIE_CLEANUP_LOG_INTERVAL_MS,
                   TunnelPool.ZOMBIE_CLEANUP_LOG_INTERVAL_MS >= 10 * 60 * 1000L);
        // the first row claims the window it was written on, so it never prints "in 0m"
        long interval = TunnelPool.ZOMBIE_CLEANUP_LOG_INTERVAL_MS;
        assertEquals(interval, TunnelPool.rowWindowMs(0, interval, interval));
        assertTrue(TunnelPool.zombieCleanupLine("Client pool ZzzOT", 1,
                                                TunnelPool.rowWindowMs(0, 1, interval))
                   .endsWith("in 10m"));
    }

    /**
     * <p>The past-cap row names how many acceptances it stands for beside the counts
     * that explain them, and every rendered line still fits the house limit with a
     * long pool label and four values.
     */
    @Test
    public void pastCapRowCountsTheAcceptancesItStandsFor() {
        String entry = TunnelPool.pastCapLine("Outbound Client tunnel [ZzzExploratory]", 12,
                                              TunnelPool.PAST_CAP_LOG_INTERVAL_MS, 3, 6, 6);
        assertEquals("Outbound Client tunnel [ZzzExploratory] ->" +
                     " Accepted a build past the cap for tunnels expiring soon" +
                     "\n* Accepted: 12 in 5m * Expiring: 3 * Usable: 6 * Maximum: 6", entry);
        assertWithinLimit(entry);
    }

    /**
     * <p>A pool that stays at its ceiling writes one row per window, and the window it
     * prints is the real gap between rows, which can run past the nominal interval when
     * acceptances are sparse. The count and its window render as a measurement either way.
     */
    @Test
    public void pastCapRowPrintsTheWindowTheCountAccumulatedIn() {
        String entry = TunnelPool.pastCapLine("Inbound Client tunnel [ZzzOT]", 7,
                                              12 * 60 * 1000L, 1, 5, 5);
        assertEquals("Inbound Client tunnel [ZzzOT] ->" +
                     " Accepted a build past the cap for tunnels expiring soon" +
                     "\n* Accepted: 7 in 12m * Expiring: 1 * Usable: 5 * Maximum: 5", entry);
        assertWithinLimit(entry);
    }

    /**
     * <p>The window has to be wider than the gap between the events it counts. Measured
     * after the first aggregation fix: 9.1 rows per 10 minutes, and every row carried
     * exactly one acceptance, so a 60s window wrote a count of one and a pool that grazes
     * its cap read the same as one pinned at it.
     */
    @Test
    public void pastCapWindowIsWideEnoughToCarryMoreThanOneBuild() {
        assertTrue(TunnelPool.PAST_CAP_LOG_INTERVAL_MS >= 5 * 60 * 1000L);
    }

    /**
     * <p>A hash with a known, distinct value, so the truncation the entries use
     * can be pinned exactly.
     *
     * @param b the byte value written to the first position of the hash, and one less than the
     *          value written to the last
     * @return a hash whose first byte is b and whose last byte is b + 1, so a different b gives
     *         a different hash
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        data[Hash.HASH_LENGTH - 1] = (byte) (b + 1);
        return Hash.create(data);
    }

    /**
     * <p>A row throttled to one per window is due on the first event, and then not until
     * the window has actually elapsed - one ms short of it is not a window.
     */
    @Test
    public void rowThrottleHoldsUntilTheIntervalElapses() {
        long interval = TunnelPool.PAST_CAP_LOG_INTERVAL_MS;
        long first = 1_700_000_000_000L;
        assertTrue(TunnelPool.rowDue(0, first, interval));
        assertFalse(TunnelPool.rowDue(first, first + interval - 1, interval));
        assertTrue(TunnelPool.rowDue(first, first + interval, interval));
    }

    /**
     * <p>The count a row carries is only readable against the window it accumulated in.
     * The first row has no predecessor, so it claims the interval; every later row claims
     * the real gap - which is what let one row print "in 6m" for 2m34s of real time.
     */
    @Test
    public void rowWindowIsTheRealGapNotTheNominalInterval() {
        long interval = TunnelPool.PAST_CAP_LOG_INTERVAL_MS;
        long first = 1_700_000_000_000L;
        assertEquals(interval, TunnelPool.rowWindowMs(0, first, interval));
        assertEquals(154_000L, TunnelPool.rowWindowMs(first, first + 154_000L, interval));
        // a clock that stepped back still cannot print a window of zero
        assertEquals(1L, TunnelPool.rowWindowMs(first + 60_000L, first, interval));
    }

    /**
     * <p>The cadence is the wall clock, not the router's estimated one. Measured live, the
     * estimate advanced 6m while the wall clock advanced 2m34s - peers logged 203s and 262s
     * of clock skew in the same window - and a pool with a five-minute row floor wrote four
     * rows 2m34s apart, every one claiming a five-minute window.
     */
    @Test
    public void theRowCadenceIgnoresTheEstimatedClock() {
        Clock clock = I2PAppContext.getGlobalContext().clock();
        clock.setOffset(210_000L);
        try {
            long wall = System.currentTimeMillis();
            long now = TunnelPool.logClockMs();
            assertTrue("the row clock tracks the estimate, not the wall: " + (now - wall) +
                       "ms off", Math.abs(now - wall) < 50);
            // and the guard built on it holds the row the estimate released early
            assertFalse(TunnelPool.rowDue(now - 154_000L, now,
                                          TunnelPool.PAST_CAP_LOG_INTERVAL_MS));
        } finally {
            clock.setOffset(0);
        }
    }

    /**
     * <p>Asserts every emitted line of a multi-line entry is at most 100
     * characters, the house maximum.
     *
     * @param entry the entry as emitted by one of the log-line builders, split on its newlines
     */
    /**
     * <p>The proactive-build row names the pool's whole tally. Hand-joined, the tally
     * was one run behind a continuation marker - it could not break - and measured
     * 106 columns on a live router, with the deficit and the builds already in flight,
     * the two numbers that say whether the pool is catching up, past the page.
     */
    @Test
    public void proactiveRowPacksThePoolTallyInsideThePage() {
        String entry = TunnelPool.proactiveRow("Client pool I2PSnark - Pool 5", 2, 3, 1,
                                               0, 4, 2, 3, 5);
        assertWithinLimit(entry);
        assertTrue(entry, entry.startsWith("Client pool I2PSnark - Pool 5 ->" +
                                          " Proactively building 2 replacements"));
        assertTrue(entry, entry.contains("Deficit: 3"));
        assertTrue(entry, entry.contains("In progress: 5"));
        assertTrue(entry, entry.contains("Boosted by: 3"));
    }

    /**
     * <p>A pool that has not been through consecutive emergencies carries no boost
     * segment, and a tally of small counts fits beside the finding on one line.
     */
    @Test
    public void proactiveRowLeavesTheBoostOffWhenThereIsNone() {
        String entry = TunnelPool.proactiveRow("Inbound exploratory pool", 1, 0, 3, 3, 0, 0, 1, 0);
        assertTrue(entry, !entry.contains("Boosted by:"));
        assertWithinLimit(entry);
    }


    /**
     * <p>A LeaseSet filled past its GOOD tunnels says which tier it reached into and
     * how short it still is. Hand-joined the row ran 108 columns on a live router, with
     * the shortfall past the page.
     */
    @Test
    public void topUpRowKeepsTheShortfallReadable() {
        String entry = TunnelPool.topUpRow("Client pool I2PSnark - Pool 5", "untested tunnels",
                                           3, 8, 2);
        assertWithinLimit(entry);
        assertTrue(entry, entry.startsWith("Client pool I2PSnark - Pool 5 ->" +
                                          " LeaseSet topped up with untested tunnels"));
        assertTrue(entry, entry.contains("Leases: 3 of 8"));
        assertTrue(entry, entry.contains("Added: 2"));
    }

    /**
     * <p>A pool that kept failing tunnels in service names the leniency and the two
     * measurements that justify it - the build-success ratio is what makes the row
     * actionable, and it sat past the page at 103 columns.
     */
    @Test
    public void stressSpareRowCarriesTheRatioThatJustifiesIt() {
        String entry = TunnelPool.stressSpareRow("Client pool I2PSnark - Pool 5", 1, 67);
        assertWithinLimit(entry);
        assertTrue(entry, entry.contains("Kept soft-failing tunnels in service"));
        assertTrue(entry, entry.contains("Tunnels: 1"));
        assertTrue(entry, entry.contains("Build success: 67%"));
    }

    /**
     * <p>The per-sweep zombie row under the throttled summary counts one sweep and the
     * total the summary still owes, and says so in words rather than a bare number.
     */
    @Test
    public void zombieDebugRowSeparatesOneSweepFromTheTotal() {
        String entry = TunnelPool.zombieDebugRow("Outbound exploratory pool", 1, 7);
        assertWithinLimit(entry);
        assertTrue(entry, entry.contains("Cleaned up 1 expired zombie tunnel"));
        assertTrue(entry, entry.contains("Total since the last row: 7"));
        entry = TunnelPool.zombieDebugRow("Outbound exploratory pool", 7, 7);
        assertTrue(entry, entry.contains("Cleaned up 7 expired zombie tunnels"));
    }

    /**
     * <p>A deficit build names the bucket the deficit came from and leaves the failed
     * count off when there is nothing failed - an empty segment reads as a defect.
     */
    @Test
    public void deficitBuildRowNamesTheBucketItCameFrom() {
        String entry = TunnelPool.deficitBuildRow("Client pool update.skank", 2, "failed tunnels",
                                                  1, 3, 4);
        assertWithinLimit(entry);
        assertTrue(entry, entry.contains("Building 2 replacements for failed tunnels"));
        assertTrue(entry, entry.contains("Fresh: 1 / 3"));
        assertTrue(entry, entry.contains("Failed: 4"));
        entry = TunnelPool.deficitBuildRow("Inbound exploratory pool", 1, "aging leases", 3, 4, 0);
        assertTrue(entry, !entry.contains("Failed:"));
        assertWithinLimit(entry);
    }

    /**
     * <p>A fresh build that cannot run names the gate that refused it. The old row
     * dumped three booleans - {@code alive: true * Inbound: true * Exploratory: false}
     * - and the reader had to know which one mattered.
     */
    @Test
    public void freshSkipRowNamesTheGateNotTheBooleans() {
        String entry = TunnelPool.freshSkipRow("Outbound exploratory pool",
                                               "Not an inbound server pool");
        assertWithinLimit(entry);
        assertEquals(entry, 1, entry.split("\n").length);
        assertTrue(entry, entry.equals("Outbound exploratory pool ->" +
                                       " Skipping a fresh build * Reason: Not an inbound" +
                                       " server pool"));
        assertTrue(entry, !entry.contains("alive:"));
    }


    /**
     * <p>A pool at its ceiling reports the counts that say whether the surplus was
     * wasted. The old row spent three lines on them and put the refused tunnel last.
     */
    @Test
    public void capacityRowNamesTheCountsNotTheParenthetical() {
        String entry = TunnelPool.capacityRow("Client pool I2PSnark - Pool 5", 5, 4, 3, 1, 2,
                                              "H0:1235 -> H1:2345 -> H2:2345");
        assertWithinLimit(entry);
        assertTrue(entry, entry.startsWith("Client pool I2PSnark - Pool 5 ->" +
                                          " Pool at capacity, all tunnels GOOD"));
        assertTrue(entry, entry.contains("Usable: 5"));
        assertTrue(entry, entry.contains("Capacity: 4"));
        assertTrue(entry, entry.contains("In flight: 2"));
        assertTrue(entry, entry.contains("Refused: H0:1235"));
        assertTrue(entry, !entry.contains("("));
    }

    /**
     * <p>A forced publish says so in words instead of a {@code force: true} flag in a
     * parenthetical, and the tunnel count carries its object.
     */
    @Test
    public void refreshRowSaysWhatForcedThePublish() {
        String forced = TunnelPool.refreshRow("Inbound exploratory pool", true, 3);
        String normal = TunnelPool.refreshRow("Inbound exploratory pool", false, 3);
        assertTrue(forced, forced.contains("Forcing a LeaseSet publish"));
        assertTrue(normal, normal.contains("Publishing the LeaseSet"));
        assertTrue(normal, normal.contains("Tunnels: 3"));
        assertTrue(normal, !normal.contains("force:"));
        assertEquals(normal, 1, normal.split("\n").length);
        assertWithinLimit(forced);
        assertWithinLimit(normal);
    }

    /**
     * <p>A build pass that started nothing keeps its four counts inside the page. The
     * old row spent three lines on them, one pair per line.
     */
    @Test
    public void buildCapRowKeepsTheFourCountsInsideThePage() {
        String entry = TunnelPool.buildCapRow("Outbound exploratory pool", 8, 8, 6, 3);
        assertWithinLimit(entry);
        assertTrue(entry, entry.startsWith("Outbound exploratory pool -> Skipping a build pass"));
        assertTrue(entry, entry.contains("In flight: 8"));
        assertTrue(entry, entry.contains("Build cap: 8"));
        assertTrue(entry, entry.contains("Safe: 3"));
    }


    private static void assertWithinLimit(String entry) {
        for (String line : entry.split("\n")) {
            assertTrue("line over 100 chars (" + line.length() + "): " + line, line.length() <= 100);
        }
    }
}
