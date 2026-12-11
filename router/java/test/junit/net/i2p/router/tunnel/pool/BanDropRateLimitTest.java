package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * <p>The rate limit on the banlisted-next-peer rejection line.
 * <p>
 * A starved pool rejects hundreds of builds a minute, all identical, and the
 * limit folds them into one line per interval. Build replies are handled on
 * several of the router's message threads at once, so the claim on the interval
 * has to be atomic: with a read followed by a write, two threads find the
 * interval elapsed at the same moment and both emit the line, each reporting the
 * same folded count, and a plain {@code ++} on the tally loses rejections
 * outright. These cases pin one line per interval and a tally that adds up.
 *
 * @since 0.9.72+
 */
public class BanDropRateLimitTest {

    /** <p>The interval the production code uses, in ms. */
    private static final long INTERVAL = 60_000L;

    /** <p>A time well past the epoch, so the first rejection is always due. */
    private static final long T0 = 1_700_000_000_000L;

    /** <p>Threads and calls per thread for the contention case. */
    private static final int THREADS = 8;
    private static final int CALLS = 500;

    /** <p>Runs the rate-limit cases; it holds no state. */
    public BanDropRateLimitTest() {}

    /**
     * <p>The first rejection after the interval opens a line, and reports one
     * rejection.
     */
    @Test
    public void firstRejectionOpensALine() {
        AtomicInteger since = new AtomicInteger();
        AtomicLong last = new AtomicLong();
        assertEquals(1, BuildHandler.noteBanDrop(since, last, T0, INTERVAL));
    }

    /**
     * <p>Rejections inside the interval are counted only - no line, and the tally
     * keeps growing so the next line can report them.
     */
    @Test
    public void rejectionsInsideTheIntervalAreOnlyCounted() {
        AtomicInteger since = new AtomicInteger();
        AtomicLong last = new AtomicLong();
        BuildHandler.noteBanDrop(since, last, T0, INTERVAL);
        for (int i = 1; i < 10; i++)
            assertEquals("rejection " + i + " inside the interval opened a line",
                         0, BuildHandler.noteBanDrop(since, last, T0 + i * 1000L, INTERVAL));
        assertEquals(9, since.get());
    }

    /**
     * <p>The line after the interval reports every rejection folded into it, and the
     * tally starts over for the next window.
     */
    @Test
    public void theNextLineReportsTheFoldedCount() {
        AtomicInteger since = new AtomicInteger();
        AtomicLong last = new AtomicLong();
        BuildHandler.noteBanDrop(since, last, T0, INTERVAL);
        for (int i = 1; i <= 4; i++)
            BuildHandler.noteBanDrop(since, last, T0 + i * 1000L, INTERVAL);
        assertEquals("the folded count left the previous window behind",
                     5, BuildHandler.noteBanDrop(since, last, T0 + INTERVAL, INTERVAL));
        assertEquals("the tally was not reset for the next window", 0, since.get());
        assertEquals("a fresh window reported the old total",
                     1, BuildHandler.noteBanDrop(since, last, T0 + 2 * INTERVAL, INTERVAL));
    }

    /**
     * <p>Exactly one thread may open a line for one interval, however many threads
     * handle a rejection at the same instant. A read-then-write claim lets two
     * through, and the log then carries the same line twice.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void oneLinePerIntervalUnderContention() throws Exception {
        final AtomicInteger since = new AtomicInteger();
        final AtomicLong last = new AtomicLong();
        final AtomicInteger lines = new AtomicInteger();
        final AtomicInteger reported = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < CALLS; n++) {
                            int line = BuildHandler.noteBanDrop(since, last, T0, INTERVAL);
                            if (line > 0) {
                                lines.incrementAndGet();
                                reported.addAndGet(line);
                            }
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }, "bandrop-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish", done.await(30, TimeUnit.SECONDS));
        for (Thread t : workers)
            t.join(30_000L);
        assertEquals("a worker thread failed", 0, failures.get());
        assertEquals("more than one line for one interval", 1, lines.get());
        assertEquals("rejections went unreported", THREADS * CALLS, reported.get() + since.get());
    }

    /**
     * <p>No rejection is lost from the tally across intervals: every call is either
     * counted or reported on a line, and the two add up to the number of calls.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void everyRejectionIsCountedOrReported() throws Exception {
        final AtomicInteger since = new AtomicInteger();
        final AtomicLong last = new AtomicLong();
        final AtomicInteger reported = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < CALLS; n++) {
                            // each call is due for its own line, so the claim on
                            // the interval is contested on every one of them
                            long now = T0 + n * INTERVAL;
                            int line = BuildHandler.noteBanDrop(since, last, now, INTERVAL);
                            if (line > 0)
                                reported.addAndGet(line);
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }, "bandrop-sum-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish", done.await(30, TimeUnit.SECONDS));
        for (Thread t : workers)
            t.join(30_000L);
        assertEquals("a worker thread failed", 0, failures.get());
        assertEquals("rejections were lost between the tally and the lines",
                     THREADS * CALLS, reported.get() + since.get());
    }
}
