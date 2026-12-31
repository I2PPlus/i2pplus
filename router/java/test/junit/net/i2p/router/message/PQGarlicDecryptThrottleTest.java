package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.LogSuppressor;

/**
 * <p>What the throttle on the failed post-quantum garlic decrypt row costs, and what it buys.
 *
 * <p>The row is keyed by the destination it was addressed to, so the cost of the throttle is no
 * longer one row per window for the whole family but one per destination per window - and the
 * default shape's 60-second window makes that scale with how many services a router runs. These
 * cases drive the suppressor with explicit timestamps at the rate a live router measured:
 * 775,272 failures in 5h21m, 40 a second, spread over about 16 client destinations, so about 2.5
 * a second for one of them. Each case uses its own key, so none of them inherits another's
 * bookkeeping.
 *
 * @since 0.9.72+
 */
public class PQGarlicDecryptThrottleTest {

    /**
     * <p>Runs the throttle cases; the suppressor under test is a static and the clock is passed
     * in, so the instance holds no state.
     */
    public PQGarlicDecryptThrottleTest() {
    }

    /** <p>Start of every simulated window, in ms. */
    private static final long T0 = 1_700_000_000_000L;

    /** <p>One destination's measured failure rate, in events per second. */
    private static final double PER_DEST_RATE = 2.5D;

    /** <p>The live window that produced the 482 rows, in ms. */
    private static final long MEASURED_WINDOW_MS = (3 * 60 + 19) * 60 * 1000L;

    /**
     * <p>A destination's first failure is written at once. A service that starts failing has to
     * show up immediately; the collapsing only applies to what comes after.
     */
    @Test
    public void theFirstFailureOfADestinationIsWritten() {
        LogSuppressor sup = GarlicMessageParser.PQ_DECRYPT_ROW_SUPPRESSOR;
        assertTrue("the first occurrence reports", sup.record("pq-decrypt-fail-first", T0).log);
    }

    /**
     * <p>At the measured rate one destination writes one row per window and nothing else. This is
     * the whole point of the window: the row rate is set by time, so a router that sees more
     * failures prints the same rows and a bigger collapsed count, not more rows.
     */
    @Test
    public void oneDestinationWritesOneRowPerWindowAtTheMeasuredRate() {
        int writes = feed(GarlicMessageParser.PQ_DECRYPT_ROW_SUPPRESSOR, "pq-decrypt-fail-rate",
                          T0, MEASURED_WINDOW_MS, PER_DEST_RATE);
        int windows = (int) (MEASURED_WINDOW_MS / GarlicMessageParser.PQ_DECRYPT_ROW_WINDOW_MS);
        assertEquals("one row per window plus the first: " + writes, 1 + windows, writes);
    }

    /**
     * <p>The default shape at the same rate is nearly ten times as busy, because its 60-second
     * window always expires before its 1,000-repeat burst is reached at this rate. That is what
     * the live router showed: 434 of 482 rows carried the same {@code (1/1000 shown)} tally, so
     * the count was pacing the row and the tally said nothing.
     */
    @Test
    public void theDefaultShapeWouldPrintNearlyTenTimesAsMuch() {
        int deflt = feed(new LogSuppressor(), "pq-decrypt-fail-default", T0, MEASURED_WINDOW_MS,
                         PER_DEST_RATE);
        int chosen = feed(GarlicMessageParser.PQ_DECRYPT_ROW_SUPPRESSOR,
                          "pq-decrypt-fail-chosen-rate", T0, MEASURED_WINDOW_MS, PER_DEST_RATE);
        assertTrue("default " + deflt + " vs chosen " + chosen, deflt > 9 * chosen);
    }

    /**
     * <p>The burst is a flood cap, not decoration. A destination failing 100 times a second for
     * the whole window is 71,700 events, and the window alone would hide all of them behind 20
     * rows; the burst keeps a row coming every {@code PQ_DECRYPT_ROW_BURST} events, so a router
     * in real trouble is not silent for ten minutes. The burst is still above what one
     * destination collects in a window at the measured rate, which is what keeps the window - and
     * not the burst - in charge under normal traffic.
     */
    @Test
    public void aFloodStillReportsEveryBurst() {
        int writes = feed(GarlicMessageParser.PQ_DECRYPT_ROW_SUPPRESSOR, "pq-decrypt-fail-flood",
                          T0, MEASURED_WINDOW_MS, 100D);
        int events = (int) (100D * MEASURED_WINDOW_MS / 1000D);
        assertEquals("the burst paces a flood: " + writes,
                     1 + events / GarlicMessageParser.PQ_DECRYPT_ROW_BURST, writes);
        assertTrue("the burst is above a measured window's worth of events",
                   GarlicMessageParser.PQ_DECRYPT_ROW_BURST >
                   (int) (PER_DEST_RATE * GarlicMessageParser.PQ_DECRYPT_ROW_WINDOW_MS / 1000D));
    }

    /**
     * <p>Two destinations are suppressed apart. One service taking a flood of traffic must not
     * silence another one's first failure, which is why the key carries the destination tag at
     * all. Under the single key this router ran with, the flood below would have spent the whole
     * allowance and the second service's failure would never have been written.
     */
    @Test
    public void oneBusyDestinationDoesNotSilenceAnother() {
        LogSuppressor sup = GarlicMessageParser.PQ_DECRYPT_ROW_SUPPRESSOR;
        String busy = "pq-decrypt-fail-busy";
        for (int i = 0; i < GarlicMessageParser.PQ_DECRYPT_ROW_BURST - 1; i++) {
            sup.record(busy, T0 + i);
        }
        // One short of the burst, so the busy key is suppressed here - the shape the test needs.
        assertFalse("the flooded key is suppressed",
                    sup.record(busy, T0 + GarlicMessageParser.PQ_DECRYPT_ROW_BURST - 1).log);
        assertTrue("a second destination reports its own first failure", sup.record(
                       "pq-decrypt-fail-quiet", T0 + GarlicMessageParser.PQ_DECRYPT_ROW_BURST).log);
    }

    /**
     * <p>Feeds one key a measured number of occurrences spread evenly over a window and counts
     * what the suppressor writes.
     *
     * @param sup the suppressor under test
     * @param key the throttle key, as the parser builds it
     * @param startMs first occurrence time
     * @param windowMs how long to feed, in ms
     * @param rate occurrences per second
     * @return how many occurrences were written
     */
    private static int feed(LogSuppressor sup, String key, long startMs, long windowMs,
                            double rate) {
        int events = (int) (rate * windowMs / 1000D);
        long step = (long) (1000D / rate);
        int writes = 0;
        for (int i = 0; i < events; i++) {
            if (sup.record(key, startMs + i * step).log) {writes++;}
        }
        return writes;
    }
}
