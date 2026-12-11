package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Test;

/**
 * <p>Concurrency pin for the counter that records how many lookups one search
 * actually put on a tunnel.
 *
 * <p>That count is not bookkeeping. It is what the query budget in
 * {@code IterativeSearchJob.retry()}, the beta-confirmation widening gate and
 * the negative-cache guard in {@code failed()} are all measured against, so a
 * lost update is a question that was asked, spent a tunnel, and was never
 * counted - and a duplicated return is two threads believing they were the
 * search's first query, which is the case that picks the tunnel whose far end
 * is closest to the peer. One search reaches the counter from several job-queue
 * runners: its own job, a reply ({@code failed(Hash, boolean)}), a peer named in
 * a search reply, and the timeout sweep, and {@code JobQueue.addJob()} dedupes
 * only queued jobs, never a running one. A {@code volatile int} with {@code ++}
 * is a read-modify-write and loses updates there, so these cases fail if the
 * counter is not a true atomic accumulator.
 */
public class SearchQueryCounterTest {

    private static final int THREADS = 8;
    private static final int QUERIES = 2000;
    private static final long TIMEOUT_MS = 30000;

    /** <p>Runs the contention cases; the search it hammers is built per case. */
    public SearchQueryCounterTest() {}

    /**
     * <p>Every concurrent claim is counted, and no two claims are told they sent
     * the same number of queries.
     *
     * @throws Exception if a worker never finishes
     */
    @Test
    public void testEveryQueryIsCountedUnderContention() throws Exception {
        IterativeSearchJob job = newSearch();
        Set<Integer> returned = new HashSet<>(THREADS * QUERIES);
        AtomicReference<AssertionError> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        for (int i = 0; i < THREADS; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int n = 0; n < QUERIES; n++) {
                        int sent = job.recordQuerySent();
                        synchronized (returned) {
                            if (!returned.add(sent))
                                throw new AssertionError("two claims returned query number " + sent);
                        }
                    }
                } catch (AssertionError e) {
                    failure.compareAndSet(null, e);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "QueryClaim" + i).start();
        }
        start.countDown();
        assertTrue("workers did not finish", done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        if (failure.get() != null)
            throw failure.get();
        assertEquals(THREADS * QUERIES, returned.size());
        for (int n = 1; n <= THREADS * QUERIES; n++)
            assertTrue("query number " + n + " was never returned", returned.contains(n));
    }

    /**
     * <p>The count starts at zero and advances by one per query, which is the
     * sequence the budget check reads.
     *
     * @throws Exception if the search cannot be built
     */
    @Test
    public void testClaimsAreSequentialOnOneThread() throws Exception {
        IterativeSearchJob job = newSearch();
        for (int n = 1; n <= 25; n++)
            assertEquals(n, job.recordQuerySent());
    }

    /**
     * <p>A search with the counters the production constructor builds, on a context
     * with dummy subsystems.
     *
     * @return a search nobody has run
     * @throws IllegalStateException if the test context could not be built
     */
    private static IterativeSearchJob newSearch() {
        RouterContext ctx = RouterTestHelper.newContext(false);
        if (ctx == null)
            throw new IllegalStateException("no test router context");
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) 0x5a;
        return new IterativeSearchJob(ctx, new FloodfillNetworkDatabaseFacade(ctx), Hash.create(data),
                                      null, null, 30 * 1000, false, null);
    }
}
