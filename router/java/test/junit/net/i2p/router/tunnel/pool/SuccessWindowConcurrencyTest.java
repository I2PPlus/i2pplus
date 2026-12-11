package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * <p>Tests for the rolling window of test results the pool's success rate is read
 * from.
 *
 * <p>The success count is derived state: it has to equal the successes held in
 * the ring buffer, so reading the entry being pushed out, writing the new one
 * and adjusting the count are one step. Two completion jobs - the reply and the
 * timeout - reach the window from different job-queue threads, and each one
 * releases its round claim before recording, so a late reply to an earlier
 * round records while the next round is already under way. A plain
 * {@code volatile int} with {@code ++} and {@code --} loses those updates, and
 * the drift is permanent: count and buffer then disagree for the rest of the
 * tunnel's life, and {@code getDelay()} retests it on a rate it never earned.
 * The contention cases below fail if a record is not one atomic step.
 *
 * @since 0.9.72+
 */
public class SuccessWindowConcurrencyTest {

    /** <p>Results the window keeps, the size {@code TestJob} builds it at. */
    private static final int SIZE = 3;

    /** <p>Threads contending on one window. */
    private static final int THREADS = 8;

    /** <p>Records each thread makes. */
    private static final int RECORDS = 2000;

    /** <p>How long a contention case waits for its workers. */
    private static final long TIMEOUT_MS = 30000;

    /** <p>The neutral rate a tunnel with nothing recorded is given. */
    private static final float NEUTRAL_RATE = 0.5f;

    /** <p>Runs the cases; it holds no state. */
    public SuccessWindowConcurrencyTest() {}

    /**
     * <p>Drives one window from several threads at once.
     *
     * @param window the window to contend on
     * @param success the result every thread records
     * @throws Exception if a worker thread fails or does not finish
     */
    private static void recordConcurrently(TestJob.SuccessWindow window,
                                           boolean success) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < RECORDS; n++) {
                            window.record(success);
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }
            }, "success-window-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        if (failure.get() != null) {
            throw new AssertionError("worker thread failed: " + failure.get());
        }
    }

    /**
     * <p>The single-threaded contract: the count is the successes in the last
     * {@code SIZE} results, the oldest result is the one dropped, and a window
     * with no successes in it reports the neutral rate rather than zero.
     */
    @Test
    public void successesTrackTheBuffer() {
        TestJob.SuccessWindow window = new TestJob.SuccessWindow(SIZE);
        assertEquals("nothing recorded yet", NEUTRAL_RATE, window.rate(), 0f);

        window.record(true);
        window.record(true);
        assertEquals(2, window.successes());
        assertEquals(2f / SIZE, window.rate(), 0f);

        window.record(true);
        assertEquals("window full", SIZE, window.successes());
        assertEquals(1f, window.rate(), 0f);

        // The fourth success pushes out the first, so the count holds.
        window.record(true);
        assertEquals(SIZE, window.successes());

        window.record(false);
        window.record(false);
        assertEquals(1, window.successes());

        window.record(false);
        assertEquals("every held result failed", 0, window.successes());
        assertEquals("a window of failures is not a rate of zero",
                     NEUTRAL_RATE, window.rate(), 0f);
    }

    /**
     * <p>Every success replaces an older success, so a window hammered from eight
     * threads must end exactly full. A lost increment or decrement leaves it
     * short of the buffer size for good.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void allSuccessesKeepAFullWindowFull() throws Exception {
        TestJob.SuccessWindow window = new TestJob.SuccessWindow(SIZE);
        for (int i = 0; i < SIZE; i++) {
            window.record(true);
        }
        recordConcurrently(window, true);
        assertEquals("a record was lost", SIZE, window.successes());
        assertEquals(1f, window.rate(), 0f);
    }

    /**
     * <p>The mirror case: a full window hammered with failures must end empty,
     * however the threads interleave. A lost decrement leaves a tunnel holding
     * successes it no longer has, which is the drift that makes
     * {@code getDelay()} treat a failing tunnel as a reliable one.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void allFailuresEmptyAFullWindow() throws Exception {
        TestJob.SuccessWindow window = new TestJob.SuccessWindow(SIZE);
        for (int i = 0; i < SIZE; i++) {
            window.record(true);
        }
        recordConcurrently(window, false);
        assertEquals("a decrement was lost", 0, window.successes());
    }

    /**
     * <p>Successes and failures contending at once, then a closing run of failures
     * long enough to flush the window. Whatever order the contending records
     * landed in, the window holds only failures at the end, so the count has to
     * be zero - and it may never leave the range the buffer can hold.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void mixedRecordsNeverStrandTheCount() throws Exception {
        final TestJob.SuccessWindow window = new TestJob.SuccessWindow(SIZE);
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            final boolean first = (i % 2) == 0;
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < RECORDS; n++) {
                            window.record((n % 2) == 0 ? first : !first);
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }
            }, "success-window-mixed-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        if (failure.get() != null) {
            throw new AssertionError("worker thread failed: " + failure.get());
        }

        int stranded = window.successes();
        assertTrue("count left outside the window: " + stranded,
                   stranded >= 0 && stranded <= SIZE);
        for (int i = 0; i < SIZE; i++) {
            window.record(false);
        }
        assertEquals("count stranded by a lost update", 0, window.successes());
    }
}
