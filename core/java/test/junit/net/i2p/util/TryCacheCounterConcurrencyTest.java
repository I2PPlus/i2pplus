package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <p>Tests for the counters a {@link TryCache} keeps of what it did.
 *
 * <p>The caches whose counters these are are static and shared - the UDP packet
 * cache, the NTCP buffer and write-buffer caches, and the byte caches behind
 * {@code SimpleByteCache} - so the event pumpers, the SSU threads and the
 * torrent workers all write them at once. A {@code volatile long} with
 * {@code ++} is a read-modify-write, and under that two threads read the same
 * value and write back the same increment, so the tally ends up below what the
 * cache actually did and never catches up. These cases fail if an increment is
 * not atomic.
 *
 * @since 0.9.72+
 */
public class TryCacheCounterConcurrencyTest {

    /** <p>Threads using one cache at once. */
    private static final int THREADS = 8;

    /** <p>Calls each thread makes. */
    private static final int CALLS = 1000;

    /** <p>How long a contention case waits for its workers. */
    private static final long TIMEOUT_MS = 30000;

    /** <p>Runs the cases; it holds no state. */
    public TryCacheCounterConcurrencyTest() {}

    /**
     * <p>A cache of tiny objects, so a case can make thousands of calls without
     * holding anything worth calling a buffer.
     *
     * @param capacity the greatest number of objects to retain
     * @return a cache to drive the counters through
     */
    private static TryCache<Object> cache(int capacity) {
        return new TryCache<>(Object::new, capacity);
    }

    /**
     * <p>Runs {@code CALLS} uses of the cache on each of {@value #THREADS} threads.
     *
     * @param cache the cache to contend on
     * @param acquire true to take an object out, false to hand one back
     * @throws Exception if a worker thread fails or does not finish
     */
    private static void runConcurrently(TryCache<Object> cache,
                                        boolean acquire) throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < CALLS; n++) {
                            if (acquire) {
                                cache.acquire();
                            } else {
                                cache.release(new Object());
                            }
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                }
            }, "try-cache-counter-" + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue("workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers) {
            t.join(TIMEOUT_MS);
        }
        assertEquals("a worker thread threw", 0, failures.get());
    }

    /**
     * <p>Every take from an empty cache is both an acquire and a miss, and no
     * thread's call may go uncounted.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void acquiresAndMissesAreNotLostUnderContention() throws Exception {
        TryCache<Object> cache = cache(0);
        runConcurrently(cache, true);
        assertEquals("an acquire was lost", THREADS * CALLS, cache.getAcquireCount());
        assertEquals("a miss was lost", THREADS * CALLS, cache.getMissCount());
    }

    /**
     * <p>A cache with no room discards every hand-back, and each discard has to be
     * counted once.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void discardsAreNotLostUnderContention() throws Exception {
        TryCache<Object> cache = cache(0);
        runConcurrently(cache, false);
        assertEquals("a discard was lost", THREADS * CALLS, cache.getDiscardCount());
        assertEquals("a discard was also counted as a release", 0, cache.getReleaseCount());
    }

    /**
     * <p>The same hand-backs against a cache with room for all of them: every one
     * is a release and none is a discard.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void releasesAreNotLostUnderContention() throws Exception {
        TryCache<Object> cache = cache(THREADS * CALLS);
        runConcurrently(cache, false);
        assertEquals("a release was lost", THREADS * CALLS, cache.getReleaseCount());
        assertEquals("a release was also counted as a discard", 0, cache.getDiscardCount());
    }

    /**
     * <p>What each counter means, one thread at a time: a take from an empty cache
     * is a miss and an acquire, a take that finds an object is an acquire only,
     * and a hand-back to a full cache is a discard, never a release.
     */
    @Test
    public void countersReportWhatTheCacheDid() {
        TryCache<Object> cache = cache(1);
        Object first = cache.acquire();
        assertEquals(1, cache.getAcquireCount());
        assertEquals("the cache was empty", 1, cache.getMissCount());

        cache.release(first);
        assertEquals(1, cache.getReleaseCount());

        // The single slot is taken, so a second hand-back has nowhere to go.
        cache.release(new Object());
        assertEquals("the cache was full", 1, cache.getDiscardCount());
        assertEquals(1, cache.getReleaseCount());

        cache.acquire();
        assertEquals(2, cache.getAcquireCount());
        assertEquals("a hit is not a miss", 1, cache.getMissCount());
    }
}
