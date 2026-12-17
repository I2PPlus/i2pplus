package net.i2p.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Tests for {@link LogSuppressor}, which collapses repeated occurrences of one log
 * condition.
 *
 * <p>The policy is pinned as a pure function so the edges can be tested without a
 * clock or a logger: what matters is that a first occurrence always survives, a slow
 * trickle is never hidden, and a flood is reduced without losing the fact that it was a
 * flood.
 *
 * @since 0.9.71+
 */
public class LogSuppressorDecisionTest {

    private static final int BURST = 1000;
    private static final long WINDOW = 60_000L;
    private static final long T0 = 1_700_000_000_000L;

    private static boolean due(long occurrences, long lastCount, long lastMs, long nowMs) {
        return LogSuppressor.isDue(occurrences, lastCount, lastMs, BURST, WINDOW, nowMs);
    }

    /////////////// the pure policy

    @Test
    public void firstOccurrenceAlwaysReports() {
        assertTrue("a condition seen once must never be hidden", due(1, 0, 0, T0));
    }

    @Test
    public void repeatsInsideTheWindowAreSuppressed() {
        assertFalse(due(2, 1, T0, T0 + 1000));
    }

    @Test
    public void repeatsInsideTheBurstAndWindowAreSuppressed() {
        assertFalse(due(999, 1, T0, T0 + 59_000));
    }

    @Test
    public void burstTriggersAReporDespiteTheWindow() {
        assertTrue("1000 repeats must report even inside the window", due(1001, 1, T0, T0 + 1000));
    }

    @Test
    public void windowTriggersAReporDespiteFewRepeats() {
        assertTrue("a slow trickle must stay visible", due(2, 1, T0, T0 + WINDOW));
    }

    @Test
    public void windowEdgeIsInclusive() {
        assertFalse("one ms short of the window is still suppressed",
                    due(2, 1, T0, T0 + WINDOW - 1));
        assertTrue(due(2, 1, T0, T0 + WINDOW));
    }

    /////////////// the recorded decision

    @Test
    public void firstRecordReportsWithNothingSuppressed() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        LogSuppressor.Decision d = s.record("k", T0);
        assertTrue(d.log);
        assertEquals(0L, d.suppressed);
    }

    @Test
    public void floodIsCollapsedAndTheCountIsReported() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        s.record("k", T0);
        for (int i = 2; i <= 1000; i++) {
            LogSuppressor.Decision d = s.record("k", T0 + i);
            assertFalse("occurrence " + i + " inside the burst must be suppressed", d.log);
        }
        // The 1001st crosses the burst threshold and reports the 999 it collapsed.
        LogSuppressor.Decision d = s.record("k", T0 + 1001);
        assertTrue(d.log);
        assertEquals("every occurrence since the first must be accounted for",
                     999L, d.suppressed);
    }

    @Test
    public void windowReportAlsoCarriesTheCollapsedCount() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        s.record("k", T0);
        s.record("k", T0 + 1000);
        LogSuppressor.Decision d = s.record("k", T0 + WINDOW);
        assertTrue(d.log);
        assertEquals(1L, d.suppressed);
    }

    @Test
    public void keysAreIndependent() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        assertTrue(s.record("a", T0).log);
        assertTrue("a second key must not be suppressed by the first",
                   s.record("b", T0).log);
        assertFalse(s.record("a", T0 + 1).log);
        assertFalse(s.record("b", T0 + 1).log);
    }

    @Test
    public void resetForgetsEverything() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        s.record("k", T0);
        s.record("k", T0 + 1);
        assertFalse(s.record("k", T0 + 2).log);
        s.reset();
        assertEquals(0, s.size());
        assertTrue("after a reset the next occurrence is a first occurrence again",
                   s.record("k", T0 + 3).log);
    }

    /////////////// bounded memory

    @Test
    public void perOccurrenceKeysDoNotGrowForever() {
        LogSuppressor s = new LogSuppressor(1, 1L);
        // Every key is unique, which is the pathological usage a caller could get wrong.
        for (int i = 0; i < LogSuppressor.MAX_KEYS * 4; i++) {
            s.record("key-" + i, T0 + i);
        }
        assertTrue("the key table must stay bounded, was " + s.size(),
                   s.size() <= LogSuppressor.MAX_KEYS);
    }

    /**
     * <p>A key the table has no room for is still written - a first occurrence is
     * never hidden - it is simply not tracked. Measured on a live floodfill: three
     * NetDb families alone used 4,034 distinct keys in 13 minutes against the cap,
     * and the old policy cleared an arbitrary half of the table to make room, so
     * the families that do repeat lost their bookkeeping with it - 2,634 of their
     * 3,358 rows carried no collapsed count at all.
     */
    @Test
    public void aFullTableStillReportsANewKeyAndTracksNothing() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        for (int i = 0; i < LogSuppressor.MAX_KEYS; i++) {
            assertTrue("every first occurrence reports", s.record("k" + i, T0).log);
        }
        assertTrue("a new key reports when the table is full", s.record("late", T0).log);
        assertTrue("and is not tracked, table was " + s.size(),
                   s.size() <= LogSuppressor.MAX_KEYS);
    }

    /**
     * <p>A full table keeps tracking what it already holds. Nothing here depends on
     * which key happens to sit in which hash bucket: once the table is at the cap and
     * no key's window has expired, the only correct move is to leave the live keys
     * alone, so every key already in the table must still be suppressed afterwards.
     * The old policy cleared an arbitrary half of the table instead, and a sampled
     * half of these keys would report again.
     */
    @Test
    public void aFullTableKeepsSuppressingTheKeysItAlreadyHolds() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        for (int i = 0; i < LogSuppressor.MAX_KEYS; i++) {
            s.record("held-" + i, T0);
        }
        // a tail of one-shot keys, all inside the window, so nothing is old enough to drop
        for (int i = 0; i < LogSuppressor.MAX_KEYS; i++) {
            s.record("tail-" + i, T0 + 1);
        }
        for (int i = 0; i < LogSuppressor.MAX_KEYS; i += 17) {
            assertFalse("held-" + i + " lost its bookkeeping",
                        s.record("held-" + i, T0 + 1_000).log);
        }
    }

    /**
     * <p>The long tail of one-shot keys must not evict a family that repeats. This
     * is the whole point of the cap: a family keyed once for itself, firing 258
     * times a minute, is reduced to one row a minute standing in for the rest -
     * which only holds if the 4,000 single-occurrence keys beside it cannot push
     * its bookkeeping out.
     */
    @Test
    public void aTrackedFamilySurvivesTheLongTail() {
        LogSuppressor s = new LogSuppressor(BURST, WINDOW);
        assertTrue(s.record("ri-store-dup", T0).log);
        for (int i = 0; i < LogSuppressor.MAX_KEYS * 2; i++) {
            // one occurrence each, all inside the window - the per-key NetDb shape
            s.record("search-" + i, T0 + 1);
        }
        for (int i = 0; i < 200; i++) {
            assertFalse("the family stays suppressed",
                        s.record("ri-store-dup", T0 + 2_000 + i).log);
        }
        LogSuppressor.Decision d = s.record("ri-store-dup", T0 + WINDOW);
        assertTrue("the window report is still due", d.log);
        assertTrue("and stands in for the whole run, was " + d.suppressed, d.suppressed >= 200);
    }

    /**
     * <p>Keying a throttle on something that never repeats inside the window collapses
     * nothing. Measured on a live floodfill over 264 minutes: 217,544 duplicate-
     * RouterInfo rows spread over 14,239 routers, an average of 15 refusals per router
     * but spaced further apart than the 60s window, so a per-router key wrote 1.2 rows
     * per event and held a table slot for every router - and the table is capped at
     * {@link LogSuppressor#MAX_KEYS}, so it was evicting its own bookkeeping. One key
     * for the family turns the same stream into a row a minute.
     */
    @Test
    public void aKeyThatNeverRepeatsInsideTheWindowCollapsesNothing() {
        LogSuppressor perKey = new LogSuppressor(BURST, WINDOW);
        int written = 0;
        for (int i = 0; i < 1000; i++) {
            for (int j = 0; j < 15; j++) {
                // 15 occurrences of each key, 16 minutes apart - the measured shape
                long at = T0 + i * 1000L + j * 950_000L;
                if (perKey.record("ri-store-dup " + i, at).log) {written++;}
            }
        }
        assertEquals("every router's refusal is its own first occurrence in a window",
                     15_000, written);

        LogSuppressor family = new LogSuppressor(BURST, WINDOW);
        written = 0;
        for (int i = 0; i < 1000; i++) {
            for (int j = 0; j < 15; j++) {
                long at = T0 + i * 1000L + j * 950_000L;
                if (family.record("ri-store-dup", at).log) {written++;}
            }
        }
        assertTrue("one key per family writes a row per window, not per router: " + written,
                   written <= 300);
    }

    @Test
    public void degenerateParametersAreClamped() {
        // A burst or window of zero would otherwise suppress everything after the first
        // occurrence, or never suppress anything.
        LogSuppressor s = new LogSuppressor(0, 0L);
        assertTrue(s.record("k", T0).log);
        assertTrue("a clamped burst of 1 means the next occurrence reports",
                   s.record("k", T0).log);
    }
}
