package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What an eepget progress line reports for the transfer rate.
 *
 * <p>Pins {@link EepGet.RateWindow}: the figure has to be the bytes delivered over
 * a trailing window of time, not an average of the rate of each progress line. The
 * lines are a fixed number of bytes apart, so on a bursty path the per-line rates
 * differ by orders of magnitude and their average is set by the shortest interval.
 * Measured live: a fetch moving 111 KB/s displayed 1.5 MB/s and an eta thirteen
 * times too short, and a run containing one 21s gap displayed 1 KB/s.
 *
 * @since 0.9.72+
 */
public class EepGetRateWindowTest {

    /** <p>Bytes between progress lines at eepget's default mark and line size. */
    private static final long LINE = 40_960;

    /** <p>The window the readout is measured over, as the listener uses it. */
    private static final long WINDOW = 15_000;

    /**
     * <p>Builds nothing; the window under test is a plain object holding two arrays.
     */
    public EepGetRateWindowTest() {
    }

    /**
     * <p>A bursty transfer reports its average, not its burst. Ten lines arrive 27 ms
     * apart - 1.5 MB/s while it lasts - then the path waits 3.985 s for the next
     * window's worth, for an average of 103 KB/s.
     */
    @Test
    public void testBurstsReportTheAverageNotTheBurst() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        long now = 0;
        long delivered = 0;
        win.add(now, delivered);
        for (int i = 0; i < 400; i++) {
            now += (i % 10 == 9) ? 3_547 : 27;
            delivered += LINE;
            win.add(now, delivered);
        }
        double rate = win.bytesPerSecond(WINDOW);
        double average = delivered * 1000d / now;
        assertTrue("the readout must sit near the transfer's real average, got " + rate +
                   " against " + average, Math.abs(rate - average) < average * 0.15);
        assertTrue("a 100 KB/s path must not be shown as MB/s: " + EepGet.formatProgressRate(rate),
                   EepGet.formatProgressRate(rate).contains("KB/s"));
    }

    /**
     * <p>The old estimator, kept here as the counter-example: averaging each line's
     * rate over the same bursty run lands an order of magnitude high, because the
     * 27 ms lines count as much as the 3.5 s one.
     */
    @Test
    public void testAveragingPerLineRatesIsTheWrongEstimator() {
        double sum = 0;
        int n = 0;
        for (int i = 0; i < 400; i++) {
            long interval = (i % 10 == 9) ? 3_547 : 27;
            sum += EepGet.rateBytesPerSecond(LINE, interval);
            n++;
        }
        double meanOfRates = sum / n;
        double trueRate = 400 * LINE * 1000d / (40 * (9 * 27 + 3_547));
        assertTrue("the mean of the per-line rates must be far above the real rate: " + meanOfRates,
                   meanOfRates > trueRate * 5);
    }

    /**
     * <p>An interval longer than the window still reports that interval, rather than
     * nothing: a 21 s stall between two lines is 1.9 KB/s, and that is what the eta
     * beside it should be computed from.
     */
    @Test
    public void testAStallLongerThanTheWindowStillReports() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        win.add(0, 0);
        win.add(21_000, LINE);
        assertEquals(1_950.48d, win.bytesPerSecond(WINDOW), 0.01);
    }

    /**
     * <p>The window does not reach further back than it is told to: a path that speeds
     * up mid-fetch reports the new speed, not the average of both halves.
     */
    @Test
    public void testTheWindowDoesNotReachPastItsSpan() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        long now = 0;
        long delivered = 0;
        for (int i = 0; i < 30; i++) {
            win.add(now, delivered);
            now += 1_000;
            delivered += 10_000;
        }
        for (int i = 0; i < 30; i++) {
            win.add(now, delivered);
            now += 1_000;
            delivered += 1_000_000;
        }
        win.add(now, delivered);
        double rate = win.bytesPerSecond(WINDOW);
        assertTrue("the last 15 s moved a MB per second, the first half must not drag it down: "
                   + rate, rate > 900_000);
    }

    /** <p>One sample is not a rate; the caller falls back to the line it has. */
    @Test
    public void testOneSampleIsNotARate() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        assertEquals(-1d, win.bytesPerSecond(WINDOW), 0d);
        win.add(1_000, LINE);
        assertEquals(-1d, win.bytesPerSecond(WINDOW), 0d);
        win.add(1_000, 2 * LINE);
        assertEquals("a sample 1 ms after the last is not a new sample", -1d, win.bytesPerSecond(WINDOW), 0d);
    }

    /**
     * <p>A fast path prints a progress line every few ms. Sampling every one of them
     * would leave the window holding only the last second of a bursty transfer, so
     * samples are taken on the clock and the byte deltas between them carry the rest.
     */
    @Test
    public void testSamplesAreTakenOnTheClock() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        long now = 0;
        long delivered = 0;
        for (int i = 0; i < 5_000; i++) {
            win.add(now, delivered);
            now += 2;
            delivered += LINE;
        }
        win.add(now, delivered);
        // 10 MB/s, and the 15 s window still reaches back 15 s, not 0.25 s
        assertEquals(20_480_000d, win.bytesPerSecond(WINDOW), 20_480_000d * 0.05);
    }

    /**
     * <p>A resume the server refused moves the byte counter backwards. Nothing measured
     * before that is comparable with what comes after, so the window starts over
     * rather than reporting the discarded bytes as delivered in negative.
     */
    @Test
    public void testADiscardedResumeStartsTheWindowOver() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        win.add(0, 12_404_418);
        win.add(1_000, 12_445_378);
        win.add(2_000, 40_960);
        assertEquals("the reset leaves one sample", -1d, win.bytesPerSecond(WINDOW), 0d);
        win.add(3_000, 81_920);
        assertEquals(40_960d, win.bytesPerSecond(WINDOW), 0d);
    }

    /**
     * <p>A fast path prints more lines than the ring holds, and the window is then the
     * ring's span rather than the whole transfer: 1,000 lines at 27 ms apart still
     * reports the current speed.
     */
    @Test
    public void testMoreLinesThanTheRingHoldsStillReportTheCurrentSpeed() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        long now = 0;
        long delivered = 0;
        for (int i = 0; i < 1_000; i++) {
            win.add(now, delivered);
            now += 27;
            delivered += LINE;
        }
        win.add(now, delivered);
        double rate = win.bytesPerSecond(WINDOW);
        assertEquals(1_517_037d, rate, 1_517_037d * 0.02);
    }

    /**
     * <p>A clock that does not move between two lines cannot make the rate infinite or
     * negative: the span is what it is, and an unmeasurable span reports nothing.
     */
    @Test
    public void testASampleOutOfOrderIsNotARate() {
        EepGet.RateWindow win = new EepGet.RateWindow();
        win.add(10_000, LINE);
        win.add(10_000, 2 * LINE);
        win.add(10_000, 3 * LINE);
        assertEquals(-1d, win.bytesPerSecond(WINDOW), 0d);
    }
}
