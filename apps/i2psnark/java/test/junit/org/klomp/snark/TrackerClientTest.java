package org.klomp.snark;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests for TrackerClient.scrapeURL, the BEP 48 scrape URL builder, and
 * needBackupTrackers, the backup-tracker consultation policy for
 * trackerless torrents.
 */
public class TrackerClientTest {

    /** <p>The last path segment is replaced. */
    @Test
    public void testScrapeURL() {
        assertEquals("http://host/scrape", TrackerClient.scrapeURL("http://host/announce"));
    }

    /** <p>Query strings are dropped before replacing the last segment. */
    @Test
    public void testScrapeURLQuery() {
        assertEquals(
                "http://host/scrape",
                TrackerClient.scrapeURL("http://host/announce?info_hash=abc&port=123"));
    }

    /** <p>A trailing slash is ignored, so the last non-empty segment is replaced. */
    @Test
    public void testScrapeURLTrailingSlash() {
        assertEquals("http://host/scrape", TrackerClient.scrapeURL("http://host/announce/"));
    }

    /** <p>Only the last segment is replaced. */
    @Test
    public void testScrapeURLNested() {
        assertEquals(
                "http://host/tracker/scrape",
                TrackerClient.scrapeURL("http://host/tracker/announce"));
    }

    /** <p>A bare host gains a scrape segment. */
    @Test
    public void testScrapeURLBareHost() {
        assertEquals("http://host/scrape", TrackerClient.scrapeURL("http://host"));
        assertEquals("http://host/scrape", TrackerClient.scrapeURL("http://host/"));
    }

    /** <p>A downloading trackerless torrent consults backup trackers regardless of DHT size. */
    @Test
    public void testNeedBackupDownloadWithDHT() {
        assertTrue(
                TrackerClient.needBackupTrackers(false, true, true, 100, true));
    }

    /** <p>A downloading trackerless torrent consults backup trackers even with a tiny DHT. */
    @Test
    public void testNeedBackupDownloadTinyDHT() {
        assertTrue(
                TrackerClient.needBackupTrackers(false, true, true, 2, true));
    }

    /** <p>A downloading trackerless torrent consults backup trackers even with DHT disabled. */
    @Test
    public void testNeedBackupDownloadNoDHT() {
        assertTrue(
                TrackerClient.needBackupTrackers(false, true, false, 0, true));
    }

    /** <p>A seeding trackerless torrent is skipped once the DHT has enough nodes. */
    @Test
    public void testNeedBackupSeedHealthyDHT() {
        assertFalse(
                TrackerClient.needBackupTrackers(false, true, true, 100, false));
        assertFalse(
                TrackerClient.needBackupTrackers(false, true, true, 16, false));
    }

    /** <p>A seeding trackerless torrent still uses backup trackers while the DHT bootstraps. */
    @Test
    public void testNeedBackupSeedTinyDHT() {
        assertTrue(
                TrackerClient.needBackupTrackers(false, true, true, 15, false));
        assertTrue(
                TrackerClient.needBackupTrackers(false, true, true, 0, false));
    }

    /** <p>A seeding trackerless torrent with no DHT has nothing to bootstrap. */
    @Test
    public void testNeedBackupSeedNoDHT() {
        assertFalse(
                TrackerClient.needBackupTrackers(false, true, false, 0, false));
    }

    /** <p>Torrents with their own primary trackers never consult backup trackers. */
    @Test
    public void testNeedBackupHasPrimary() {
        assertFalse(
                TrackerClient.needBackupTrackers(true, true, true, 100, true));
        assertFalse(
                TrackerClient.needBackupTrackers(true, true, false, 0, true));
        assertFalse(
                TrackerClient.needBackupTrackers(true, false, true, 100, false));
    }

    /** <p>No backup trackers configured means nothing to consult. */
    @Test
    public void testNeedBackupNoneConfigured() {
        assertFalse(
                TrackerClient.needBackupTrackers(false, false, true, 100, true));
        assertFalse(
                TrackerClient.needBackupTrackers(false, false, false, 0, false));
    }

    // ---------- longSleepWithJitter (LONG_SLEEP = 120000, jitter cap = 30000) ----------

    /** <p>A below-floor interval is raised to the LONG_SLEEP floor. */
    @Test
    public void testLongSleepFloorsSmallInterval() {
        assertEquals(120_000L, TrackerClient.longSleepWithJitter(5_000L, 0L));
    }

    /** <p>Random jitter spreads the floor up to the cap. */
    @Test
    public void testLongSleepAddsJitter() {
        assertEquals(135_000L, TrackerClient.longSleepWithJitter(5_000L, 15_000L));
        assertEquals(150_000L, TrackerClient.longSleepWithJitter(5_000L, 30_000L));
    }

    /** <p>Out-of-range jitter is clamped to [0, cap]. */
    @Test
    public void testLongSleepClampsJitter() {
        assertEquals(150_000L, TrackerClient.longSleepWithJitter(0L, 999_999L));
        assertEquals(120_000L, TrackerClient.longSleepWithJitter(0L, -5L));
    }

    /** <p>Intervals already at or above the floor are left untouched. */
    @Test
    public void testLongSleepKeepsLargerInterval() {
        assertEquals(120_000L, TrackerClient.longSleepWithJitter(120_000L, 15_000L));
        assertEquals(600_000L, TrackerClient.longSleepWithJitter(600_000L, 15_000L));
    }

    /**
     * <p>The unannounce dispatch wait is live-pool-derived, so pin its bounds
     * contract: never below the minimum window, never above the cap, so a
     * stop never waits unbounded for the unannounce queue to drain.
     */
    @Test
    public void testUnannounceDispatchWaitBounds() {
        for (int i = 0; i < 100; i++) {
            long wait = TrackerClient.unannounceDispatchWait();
            assertTrue(wait >= TrackerClient.UNANNOUNCE_MIN_WAIT);
            assertTrue(wait <= TrackerClient.UNANNOUNCE_MAX_WAIT);
        }
    }
}
