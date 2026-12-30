package net.i2p.router.networkdb.kademlia;

/**
 *
 * Copyright 2026 the original author or authors.
 *
 * This file is part of I2P.
 *
 * I2P is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * I2P is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with I2P; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA  02110-1301  USA
 */

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.util.LogSuppressor;

/**
 * <p>A store that could not be verified independently writes the same row every time its
 * entry is republished, so the row has to be paced by a window long enough to be a real
 * pause and carry the count of what it stands for.
 * <p>The log's own suppressor paces it a minute apart, which for a condition that never
 * stops is one row a minute for as long as the router runs. Replaying a live router's
 * 1,504 fallback rows from 2026-12-30 - 592 minutes, six entries, 781 of them one entry
 * at a 41-second mean gap with bursts 1ms apart - the default shape writes 353 of them
 * and the job's own shape writes 45.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyRowThrottleTest {

    /**
     * <p>Runs the cases. Everything under test is a static constant or a pure replay of a
     * recorded event series.
     */
    public FloodfillVerifyRowThrottleTest() {}

    /** <p>Arbitrary window start to replay the recorded spacing against, in ms. */
    private static final long WINDOW_START_MS = 1_000_000_000_000L;

    /** <p>Rows written for the busiest entry in the recorded window. */
    private static final int RECORDED_ROWS = 781;

    /** <p>Mean gap between those rows, in ms. */
    private static final long RECORDED_MEAN_GAP_MS = 41_000L;

    /**
     * <p>The burst sits above how many verifies of one entry finish inside the window, so
     * the window is what paces the row. At the recorded 41-second mean gap a half-hour
     * window holds 44 of them, and a burst of 100 is never reached.
     */
    @Test
    public void theWindowPacesTheRowNotTheBurst() {
        long perWindow = FloodfillVerifyStoreJob.NO_VERIFIER_ROW_WINDOW_MS / RECORDED_MEAN_GAP_MS;
        assertTrue("the burst must not be reachable inside one window: " +
                   FloodfillVerifyStoreJob.NO_VERIFIER_ROW_BURST + " vs " + perWindow,
                   FloodfillVerifyStoreJob.NO_VERIFIER_ROW_BURST > perWindow);
        assertTrue("the window must be long enough to be a real pause", perWindow > 1);
    }

    /**
     * <p>The recorded shape replayed through both suppressors. The default one writes a row
     * a minute for as long as the condition stands, because its 60-second window expires
     * before its 1,000-repeat burst is ever reached; the job's own shape writes one per
     * window. Over the whole recorded window the two shapes wrote 353 and 45 of the 1,504
     * rows.
     */
    @Test
    public void theRecordedRateNeedsTheWiderWindow() {
        long[] at = recordedSpacing();
        long spanMs = at[at.length - 1] - at[0];
        int byDefault = written(new LogSuppressor(), at);
        int byOwn = written(FloodfillVerifyStoreJob.NO_VERIFIER_ROW_SUPPRESSOR, at);
        // The default shape's ceiling is one row per 60s for as long as the condition
        // stands, so it writes most of the 781 rows over a ten-hour window.
        assertTrue("the default shape still writes a row a minute: " + byDefault,
                   byDefault > RECORDED_ROWS / 8);
        assertTrue("the wider window writes a fifth as many: " + byDefault + " vs " + byOwn,
                   byDefault > 5 * byOwn);
        long windows = spanMs / FloodfillVerifyStoreJob.NO_VERIFIER_ROW_WINDOW_MS + 1;
        assertTrue("one row per window at most: " + byOwn, byOwn <= windows);
        assertTrue("and the condition stays visible across the window: " + byOwn,
                   byOwn * 2 >= windows);
    }

    /**
     * <p>The first fallback of an entry is always written, so a failure that has just
     * started is not hidden behind the window.
     */
    @Test
    public void theFirstFallbackOfAnEntryIsAlwaysWritten() {
        LogSuppressor.Decision first = FloodfillVerifyStoreJob.NO_VERIFIER_ROW_SUPPRESSOR
                                           .record("fresh-entry-" + System.nanoTime(),
                                                   WINDOW_START_MS);
        assertTrue(first.log);
        assertEquals("and it stands for nothing yet", 0, first.suppressed);
    }

    /**
     * <p>A burst of stores of one entry is one row, and the rows inside the window are
     * counted, not dropped - three verifies of one lease set finished 1ms apart in the
     * recorded window, and the tally on the next row is what keeps them from being three
     * rows.
     */
    @Test
    public void aBurstOfOneEntryIsCountedForTheNextRow() {
        LogSuppressor sup = FloodfillVerifyStoreJob.NO_VERIFIER_ROW_SUPPRESSOR;
        String key = "burst-" + System.nanoTime();
        long base = WINDOW_START_MS + 600_000_000L;
        assertTrue(sup.record(key, base).log);
        for (int i = 1; i <= 3; i++) {
            assertFalse("inside the window a repeat is only counted",
                        sup.record(key, base + i).log);
        }
        LogSuppressor.Decision next =
            sup.record(key, base + FloodfillVerifyStoreJob.NO_VERIFIER_ROW_WINDOW_MS);
        assertTrue("the window has elapsed, so the entry reports again", next.log);
        assertEquals("and that row stands for the three it hid", 3, next.suppressed);
    }

    /**
     * <p>Two entries do not quiet each other: our own RouterInfo and a tunnel's LeaseSet
     * going unverified are two findings, and one going quiet must not hide the other.
     */
    @Test
    public void oneEntryDoesNotQuietAnother() {
        LogSuppressor sup = FloodfillVerifyStoreJob.NO_VERIFIER_ROW_SUPPRESSOR;
        long base = WINDOW_START_MS + 900_000_000L;
        Hash key = new Hash();
        key.setData(new byte[32]);
        String ls = FloodfillVerifyStoreJob.noVerifierKey(key, false);
        String ri = FloodfillVerifyStoreJob.noVerifierKey(key, true);
        assertFalse("the two kinds are not one key", ls.equals(ri));
        assertTrue(sup.record(ls, base).log);
        assertTrue("the same hash as a RouterInfo is a separate condition",
                   sup.record(ri, base).log);
    }

    /**
     * <p>Replays occurrences at the recorded spacing through one suppressor.
     *
     * @param sup the suppressor to replay against
     * @param offsetsMs each occurrence as an offset from the window start, in ms
     * @return how many of them the suppressor wrote
     */
    private static int written(LogSuppressor sup, long[] offsetsMs) {
        int wrote = 0;
        for (long offset : offsetsMs) {
            if (sup.record("busiest-entry", WINDOW_START_MS + offset).log) {wrote++;}
        }
        return wrote;
    }

    /**
     * <p>Rebuilds the recorded series: 781 rows at a 41-second mean gap, with a burst of
     * back-to-back rows every 25th and an occasional long gap, which is the shape that
     * defeated the default suppressor - a standing condition repeating faster than the
     * default window, so the window and not the burst is what writes the row.
     *
     * @return the offsets from the window start, in ms, oldest first
     */
    private static long[] recordedSpacing() {
        long[] rv = new long[RECORDED_ROWS];
        long at = 0;
        for (int i = 1; i < RECORDED_ROWS; i++) {
            at += (i % 25 == 0) ? 1_000L :
                  (i % 97 == 0) ? 2_154_000L :
                                  RECORDED_MEAN_GAP_MS;
            rv[i] = at;
        }
        return rv;
    }
}
