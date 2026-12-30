package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A caller-supplied {@link LogSuppressor} decides what a throttled row costs.
 *
 * <p>The suppressor a {@link Log} builds for itself allows
 * {@value LogSuppressor#DEFAULT_BURST} repeats and then stays quiet for
 * {@value LogSuppressor#DEFAULT_WINDOW_MS} ms. That shape is chosen for a condition firing
 * thousands of times a minute. A condition that fires once a minute clears the window
 * before its next occurrence arrives, so every occurrence is due on time and the throttle
 * collapses nothing while the call reads as though it did. Measured on a live router on
 * 2026-12-30: 663 abandoned connects in 240 minutes, 188 of them to one destination at one
 * every 77 seconds, and not one of those rows carried a tally.
 *
 * @since 0.9.72+
 */
public class LogThrottleWindowTest {

    /** <p>Start of the replayed live window, an arbitrary fixed wall-clock ms. */
    private static final long T0 = 1700000000000L;

    /** <p>Spacing between retries of one destination, as measured on a live router. */
    private static final long LIVE_SPACING_MS = 77 * 1000L;

    /** <p>Abandon rows for one destination in the measured 240-minute window. */
    private static final int LIVE_OCCURRENCES = 188;

    /** <p>Log under test, opened to WARN so the throttled calls reach the suppressor. */
    private final Log _log = new Log(LogThrottleWindowTest.class);

    /**
     * <p>Runs the cases. The log's minimum priority comes from the test context's logger
     * config, which is above WARN, and a call below the minimum never reaches the
     * suppressor at all.
     */
    public LogThrottleWindowTest() {
        _log.setMinimumPriority(Log.WARN);
    }

    /**
     * <p>The burst the caller asks for is the burst that applies: with a burst of three,
     * the first occurrence and then the fourth are written and the two between them are
     * collapsed into the tally on the fourth.
     */
    @Test
    public void theCallersBurstApplies() {
        LogSuppressor sup = new LogSuppressor(3, 60 * 1000L);
        String key = "burst-" + System.nanoTime();
        assertTrue("first occurrence always reports", _log.warnThrottled(sup, key, "one"));
        assertFalse(_log.warnThrottled(sup, key, "two"));
        assertFalse(_log.warnThrottled(sup, key, "three"));
        assertTrue("the fourth stands in for the two it hid", _log.warnThrottled(sup, key, "four"));
    }

    /**
     * <p>The caller's suppressor is the one consulted: a key the log has already recorded
     * in its own suppressor is still new to a suppressor handed in by the caller, and the
     * two do not share state.
     */
    @Test
    public void theCallersSuppressorIsNotTheLogsOwn() {
        String key = "separate-" + System.nanoTime();
        assertTrue(_log.warnThrottled(key, "through the log's own suppressor"));
        LogSuppressor sup = new LogSuppressor(1000, 60 * 1000L);
        assertTrue("a fresh suppressor has not seen this key",
                   _log.warnThrottled(sup, key, "through the caller's suppressor"));
    }

    /**
     * <p>The measured live rate replayed against both shapes. The default one writes all
     * 188 rows for one destination - the window is always expired by the time the next
     * retry lands - and a ten-minute window writes 24, each standing for the retries it
     * hid. The burst sits above how many retries fit in the window, so the window is what
     * paces the row.
     */
    @Test
    public void theMeasuredRateCollapsesOnlyWithAWiderWindow() {
        assertEquals("the default shape collapses nothing at this rate",
                     LIVE_OCCURRENCES, written(new LogSuppressor(), LIVE_OCCURRENCES));
        assertEquals(24, written(new LogSuppressor(10, 10 * 60 * 1000L), LIVE_OCCURRENCES));
    }

    /**
     * <p>Replays occurrences at the measured spacing through one suppressor.
     *
     * @param sup the suppressor to replay against
     * @param occurrences how many occurrences to replay
     * @return how many of them the suppressor wrote
     */
    private static int written(LogSuppressor sup, int occurrences) {
        int wrote = 0;
        for (int i = 0; i < occurrences; i++) {
            if (sup.record("one-destination", T0 + i * LIVE_SPACING_MS).log) {wrote++;}
        }
        return wrote;
    }
}
