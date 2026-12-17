package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows the expire-and-refresh pass writes: one tally per pass for the lease
 * sets it re-fetched, one for the lease sets it dropped as expired, one for a trim
 * that took the database over its limit, and one per lease set it purges as stale.
 *
 * <p>The refresh tally replaced a row per lease set. Over 264 minutes on a live
 * router that family wrote 42,034 rows and 5.37 MB - the largest INFO family in the
 * log - and 78% of the rows put the last lease between 110 and 130 seconds away,
 * with none past 130s. The pass runs every {@link ExpireLeasesJob#RERUN_DELAY_MS}
 * and picks up anything inside a two-minute window, so that age was the window
 * wearing the costume of a measurement, repeated 42,034 times.
 *
 * @since 0.9.72+
 */
public class LeaseSetRefreshRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>Builds nothing - the rows are statics that take their inputs as arguments. */
    public LeaseSetRefreshRowTest() {}

    /**
     * <p>The pass row names the netdb it ran for - every client sub-NetDb runs its
     * own pass, so a bare count says whose lease sets were re-fetched - and states
     * the window it acted on instead of an age per lease set.
     */
    @Test
    public void thePassRowNamesTheNetDbAndPrintsTheWindowOnce() {
        assertEquals("Refreshing expiring LeaseSets -> MainNetDb refreshed 47 of 1234" +
                     " * Window: 120s",
                     ExpireLeasesJob.refreshPassRow("MainNetDb", 47, 1234,
                                                    ExpireLeasesJob.REFRESH_THRESHOLD_MS));
    }

    /**
     * <p>A client sub-NetDb is named in the same form the store rows use, so a row
     * from one of the sixteen segments can be told from the main netDb's.
     */
    @Test
    public void thePassRowNamesTheClientNetDb() {
        String row = ExpireLeasesJob.refreshPassRow("ClientNetDb [abcdefgh]", 1, 3,
                                                    ExpireLeasesJob.REFRESH_THRESHOLD_MS);
        assertTrue(row, row.contains("ClientNetDb [abcdefgh] refreshed 1 of 3"));
    }

    /**
     * <p>No lease set hash on the pass row. The per-lease-set rows named 42,034 of
     * them in 264 minutes and none was acted on; the destination stays on the DEBUG
     * row, where it is the thing being asked about.
     */
    @Test
    public void thePassRowNamesNoLeaseSet() {
        String row = ExpireLeasesJob.refreshPassRow("MainNetDb", 9, 400,
                                                    ExpireLeasesJob.REFRESH_THRESHOLD_MS);
        assertEquals(row, 1, row.split("\n").length);
        assertFalse(row, row.contains("LeaseSet ["));
    }

    /**
     * <p>The window is rendered as a duration, never as the milliseconds the
     * constant is held in - 120000 beside a count reads as a much larger quantity
     * of the same kind.
     */
    @Test
    public void theWindowIsADurationNotMilliseconds() {
        String row = ExpireLeasesJob.refreshPassRow("MainNetDb", 2, 5, 120_000L);
        assertTrue(row, row.contains("Window: 120s"));
        assertFalse(row, row.contains("120000"));
    }

    /**
     * <p>The widest row this pass can produce - a client netdb label, five-digit
     * counts - still fits the log page on one line.
     */
    @Test
    public void thePassRowFitsTheLogPage() {
        String row = ExpireLeasesJob.refreshPassRow("ClientNetDb [abcdefgh]", 99999, 99999,
                                                    ExpireLeasesJob.REFRESH_THRESHOLD_MS);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>A stale purge names its destination in the bracketed eight-character form
     * the console linkifier resolves, and how long past expiry it sat as a duration
     * - the old row printed the raw milliseconds, {@code expired 421000ms ago}.
     */
    @Test
    public void aStalePurgeNamesTheAgeAsADuration() {
        String row = ExpireLeasesJob.stalePurgeRow("abcdefgh", 421_000L);
        assertEquals("Purging a stale LeaseSet [abcdefgh] -> Expired 7m ago", row);
        assertFalse(row, row.contains("421000"));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The expiry row says what the pass did and to which database, not just how
     * many: the old {@code Leases expired: 3} named no netdb, and a router runs one
     * of these jobs per client sub-NetDb plus the main one, so the count could not
     * be attributed to anything.
     */
    @Test
    public void theExpiryRowNamesTheNetDbItDroppedFrom() {
        assertEquals("Expiring LeaseSets -> Dropping 3 from MainNetDb",
                     ExpireLeasesJob.expiryPassRow("MainNetDb", 3));
        String row = ExpireLeasesJob.expiryPassRow("ClientNetDb [abcdefgh]", 1);
        assertTrue(row, row.contains("from ClientNetDb [abcdefgh]"));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The trim writes one row for the whole pass, not one per lease set: 7,766
     * rows over 264 minutes each named one destination and none said that a netdb
     * had gone over its limit and was shedding entries oldest-first. The limit is a
     * constant of the build, so it is not printed as if it were a measurement - the
     * count shed is the only number that varies.
     */
    @Test
    public void theTrimWritesOneRowAndPrintsNoConstant() {
        assertEquals("Expiring LeaseSets over the limit -> " +
                     "Dropping 18 from ClientNetDb [abcdefgh]",
                     ExpireLeasesJob.aggressiveExpiryRow("ClientNetDb [abcdefgh]", 18));
        String row = ExpireLeasesJob.aggressiveExpiryRow("MainNetDb", 7);
        assertFalse("a build constant is not a measurement: " + row, row.contains("1250"));
        assertEquals(row, 1, row.split("\n").length);
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The stale threshold is what makes a purge worth a row at all, and the
     * window is what makes a refresh worth a search - the two must not be confused,
     * since a lease set inside the refresh window is not expired and one past the
     * stale threshold is not worth re-fetching.
     */
    @Test
    public void theWindowSitsBelowTheStaleThreshold() {
        assertTrue(ExpireLeasesJob.REFRESH_THRESHOLD_MS < ExpireLeasesJob.STALE_EXPIRED_MS);
        assertTrue("the pass must run inside the window it looks for",
                   ExpireLeasesJob.RERUN_DELAY_MS < ExpireLeasesJob.REFRESH_THRESHOLD_MS);
    }
}
