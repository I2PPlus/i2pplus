package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.DataHelper;
import net.i2p.stat.RateConstants;

/**
 * <p>Tests which stat window a slow signal is read from.
 * <p>A slow signal is read over a long window so a one-minute dip cannot move a
 * parameter, and a window that has not closed holds no events. Stats do not
 * cross a restart, so for the first hour of every session the hourly window is
 * empty and a rule written to act on it does nothing at all. Measured live, the
 * spare tunnel buffer and the untested cap both walked to their ceilings of 8
 * against a default of 2 inside that first hour while 27.6% of builds were
 * timing out.
 *
 * @since 0.9.72+
 */
public class TunerStatWindowTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerStatWindowTest() {
    }

    /** <p>The hour is the answer whenever it has closed. */
    @Test
    public void testLongestClosedWindowWins() {
        double got = Tuner.firstClosedWindowAverage(new long[] {120, 40, 8},
                                                    new double[] {72, 40, 12});
        assertEquals(72, got, 0.001);
    }

    /** <p>An hour that has not closed is skipped, not read as zero. */
    @Test
    public void testEmptyHourFallsToTheNextWindow() {
        double got = Tuner.firstClosedWindowAverage(new long[] {0, 40, 8},
                                                    new double[] {0, 40, 12});
        assertEquals(40, got, 0.001);
        got = Tuner.firstClosedWindowAverage(new long[] {0, 0, 8},
                                             new double[] {0, 0, 12});
        assertEquals(12, got, 0.001);
    }

    /** <p>No closed window with events is no evidence at all. */
    @Test
    public void testNoClosedWindowIsNaN() {
        double got = Tuner.firstClosedWindowAverage(new long[] {0, 0, 0},
                                                    new double[] {0, 0, 0});
        assertTrue(Double.isNaN(got));
        assertTrue(Double.isNaN(Tuner.firstClosedWindowAverage(null, null)));
        assertTrue(Double.isNaN(Tuner.firstClosedWindowAverage(new long[0], new double[0])));
    }

    /** <p>A short array on either side is judged over the shorter of the two. */
    @Test
    public void testMismatchedArraysUseTheShorter() {
        double got = Tuner.firstClosedWindowAverage(new long[] {0, 5},
                                                    new double[] {90});
        assertTrue(Double.isNaN(got));
        got = Tuner.firstClosedWindowAverage(new long[] {0, 5},
                                             new double[] {90, 60});
        assertEquals(60, got, 0.001);
    }

    /**
     * <p>A window with events whose average cannot be read stays the answer: the
     * events happened, and a NaN average is a fact about the reading, not an
     * empty window.
     */
    @Test
    public void testWindowWithEventsIsChosenEvenIfUnreadable() {
        double got = Tuner.firstClosedWindowAverage(new long[] {3, 9},
                                                    new double[] {Double.NaN, 60});
        assertTrue(Double.isNaN(got));
    }

    /** <p>The windows are the three the Tuner knows, longest first. */
    @Test
    public void testWindowOrderIsLongestFirst() {
        assertEquals(3, Tuner.STAT_WINDOWS.length);
        assertEquals(RateConstants.ONE_HOUR, Tuner.STAT_WINDOWS[0]);
        assertEquals(RateConstants.FIVE_MINUTES, Tuner.STAT_WINDOWS[1]);
        assertEquals(RateConstants.ONE_MINUTE, Tuner.STAT_WINDOWS[2]);
        assertTrue(Tuner.STAT_WINDOWS[0] > Tuner.STAT_WINDOWS[1]);
        assertTrue(Tuner.STAT_WINDOWS[1] > Tuner.STAT_WINDOWS[2]);
    }

    /** <p>The windows are durations the house formatter names. */
    @Test
    public void testWindowsAreDurations() {
        assertEquals("60m", DataHelper.formatDuration(Tuner.STAT_WINDOWS[0]));
        assertEquals("5m", DataHelper.formatDuration(Tuner.STAT_WINDOWS[1]));
        assertEquals("60s", DataHelper.formatDuration(Tuner.STAT_WINDOWS[2]));
    }

    /**
     * <p>A trend is confirmed over the hour or five minutes, never over a minute -
     * the one-minute average is the spike a trend read exists to look past.
     */
    @Test
    public void testTrendWindowsExcludeTheShortest() {
        assertEquals(2, Tuner.TREND_WINDOWS.length);
        assertEquals(RateConstants.ONE_HOUR, Tuner.TREND_WINDOWS[0]);
        assertEquals(RateConstants.FIVE_MINUTES, Tuner.TREND_WINDOWS[1]);
        for (long window : Tuner.TREND_WINDOWS) {
            assertTrue(window > Tuner.STAT_WINDOWS[2]);
        }
    }
}
