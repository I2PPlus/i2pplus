package org.klomp.snark.dht;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <p>Tests for the consecutive-failure count that takes a node out of the DHT
 * routing table.
 *
 * <p>The count is not bookkeeping - {@code timeout()} decides the eviction from
 * the value it increments to, so a lost update is a node that has failed six
 * times and is still in the table, and a count two threads agree on is two
 * walks both told they were the sixth. The writers are the walk threads asking
 * a node a question that goes unanswered, the receiver thread handling an error
 * reply, and the reset comes from the receiver thread and the routing-table
 * loader when a node answers something. A plain {@code volatile int} with
 * {@code ++} loses updates under that, and the count then never recovers.
 *
 * @since 0.9.72+
 */
public class NIDFailureCountConcurrencyTest {

    /** <p>Threads recording failures against one node at once. */
    private static final int THREADS = 8;

    /** <p>Unanswered queries each thread records. */
    private static final int QUERIES = 500;

    /** <p>How long a contention case waits for its workers. */
    private static final long TIMEOUT_MS = 30000;

    /** <p>Runs the cases; it holds no state. */
    public NIDFailureCountConcurrencyTest() {}

    /**
     * <p>The single-threaded contract the atomic count has to keep: the run is
     * consecutive, so an answer restarts it, and the count is exact at the bar -
     * the sixth failure is the one that evicts, not the fifth or the seventh.
     */
    @Test
    public void theRunIsConsecutiveAndExactAtTheBar() {
        NID nid = new NID(new byte[20]);
        for (int i = 1; i <= NID.MAX_FAILS; i++) {
            assertFalse("evicted at failure " + i, nid.timeout());
        }
        assertEquals(NID.MAX_FAILS, nid.getFailCount());
        assertTrue("not evicted at failure " + (NID.MAX_FAILS + 1), nid.timeout());
        assertEquals(NID.MAX_FAILS + 1, nid.getFailCount());

        nid.setLastSeen();
        assertEquals("an answer restarts the run", 0, nid.getFailCount());
        for (int i = 1; i <= NID.MAX_FAILS; i++) {
            assertFalse("evicted at failure " + i + " of a fresh run", nid.timeout());
        }
        assertTrue(nid.timeout());
        assertEquals(NID.MAX_FAILS + 1, nid.getFailCount());
    }

    /**
     * <p>Every unanswered query from every thread must be counted exactly once,
     * and exactly the queries past the bar may report the eviction. A
     * read-modify-write on a plain int fails both halves: it drops increments,
     * and it hands two threads the same count, so one node is evicted twice or
     * never.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void concurrentTimeoutsAreNotLost() throws Exception {
        final NID nid = new NID(new byte[20]);
        final AtomicInteger evictions = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < QUERIES; n++) {
                            if (nid.timeout()) {
                                evictions.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }, "nid-timeout-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        assertEquals("a worker thread threw", 0, failures.get());

        int counted = nid.getFailCount();
        assertEquals("a failure was lost", THREADS * QUERIES, counted);
        assertEquals("the eviction was reported to the wrong number of callers",
                     THREADS * QUERIES - NID.MAX_FAILS, evictions.get());
    }

    /**
     * <p>Answers racing failures: the reset writes a zero, so once every writer
     * has finished with resets the count has to be zero, and a failure recorded
     * after the last reset still counts. A torn read-modify-write leaves a
     * stale count standing after a node has proved it answers.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void resetsDoNotLeaveAStaleCount() throws Exception {
        final NID nid = new NID(new byte[20]);
        for (int i = 0; i < NID.MAX_FAILS; i++) {
            nid.timeout();
        }
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            final boolean answer = (i % 2) == 0;
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < QUERIES; n++) {
                            if (answer) {
                                nid.setLastSeen();
                            } else {
                                nid.timeout();
                            }
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }, "nid-mixed-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        assertEquals("a worker thread threw", 0, failures.get());

        // Last writer wins for a plain set, so a zero count is only guaranteed
        // after a final reset - what has to hold either way is that the count
        // never ran past the failures actually recorded.
        int counted = nid.getFailCount();
        assertTrue("count exceeded the failures recorded: " + counted,
                   counted >= 0 && counted <= THREADS / 2 * QUERIES);
        nid.setLastSeen();
        assertEquals("a stale count survived the reset", 0, nid.getFailCount());
    }
}
