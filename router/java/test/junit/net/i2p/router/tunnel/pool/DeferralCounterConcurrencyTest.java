package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.tunnel.TunnelCreatorConfig;

import org.junit.Test;

/**
 * <p>Concurrency tests for the test-deferral counters held on a tunnel.
 *
 * <p>These counters are not bookkeeping - the value a bump returns is what the
 * caller compares against the cap, so a lost update is a round the budget
 * should have refused and a duplicate return is two rounds believing they were
 * the same one. {@code TestJob} runs on whichever job-queue thread picks the
 * round up, so rounds of one tunnel reach these fields from different threads.
 * A plain {@code volatile int} with {@code ++} is a read-modify-write and loses
 * updates there; these cases fail if any of the counters is not a true atomic
 * accumulator.
 */
public class DeferralCounterConcurrencyTest {

    private static final int THREADS = 8;
    private static final int BUMPS = 2000;
    private static final long TIMEOUT_MS = 30000;

    /**
     * <p>One of the tunnel's deferral counters, so the same contention probe can
     * run over all of them.
     */
    private interface Counter {
        /**
         * <p>Count one event.
         *
         * @return the count including this event, as the budget test sees it
         */
        int bump();

        /**
         * <p>The count without changing it.
         *
         * @return the count so far
         */
        int get();
    }

    /** <p>Runs the contention cases; it holds no state. */
    public DeferralCounterConcurrencyTest() {}

    /**
     * <p>A config with a mocked pool, enough for the counters, which need no
     * router context.
     *
     * @return a config to drive the counters through
     */
    private static PooledTunnelCreatorConfig config() {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getSettings()).thenReturn(new TunnelPoolSettings(false));
        return new PooledTunnelCreatorConfig(null, 3, false, null, pool);
    }

    /**
     * <p>Every bump from every thread must be counted exactly once, and, where the
     * counter's API hands back a number, no two bumps may return the same count.
     * Both halves are the budget test: a read-modify-write race on a plain int
     * fails here by dropping increments and by handing two rounds the same
     * number.
     *
     * @param counter the counter to drive
     * @param what named in the failure, so a regression names the field
     * @param returnsCount false when the counter's API returns nothing, since a
     *                     getter read after the increment races other writers and
     *                     may legitimately repeat a value
     * @throws Exception if a worker thread fails or does not finish
     */
    private static void assertNoLostUpdates(Counter counter, String what,
                                            boolean returnsCount) throws Exception {
        Set<Integer> returned = Collections.synchronizedSet(new HashSet<Integer>());
        AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        Thread[] workers = new Thread[THREADS];

        for (int i = 0; i < THREADS; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        startGate.await();
                        for (int n = 0; n < BUMPS; n++)
                            returned.add(Integer.valueOf(counter.bump()));
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }
            }, "deferral-" + what + '-' + i);
            workers[i].start();
        }

        startGate.countDown();
        assertTrue(what + ": workers did not finish within " + TIMEOUT_MS + "ms",
                   done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        for (Thread t : workers)
            t.join(TIMEOUT_MS);

        if (failure.get() != null)
            throw new AssertionError(what + ": worker thread failed: " + failure.get());
        assertEquals(what + " lost increments", THREADS * BUMPS, counter.get());
        if (returnsCount) {
            assertEquals(what + " returned the same count to two rounds",
                         THREADS * BUMPS, returned.size());
        }
    }

    /**
     * <p>The counter that bounds a paired-tunnel deferral before the pool is
     * rebuilt - the one whose return value is compared against
     * {@code TestJob.MAX_PARTNER_DEFERRALS}.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void testDeferralsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpTestDeferrals();}
            public int get() {return cfg.getTestDeferrals();}
        }, "testDeferrals", true);
    }

    /**
     * <p>The counter that bounds how long a busy GOOD tunnel may defer its test.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void trafficDeferralsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpTrafficDeferrals();}
            public int get() {return cfg.getTrafficDeferrals();}
        }, "trafficDeferrals", true);
    }

    /**
     * <p>The counter that bounds the rounds excused for a suspect partner leg.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void partnerDeferralsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpPartnerDeferrals();}
            public int get() {return cfg.getPartnerDeferrals();}
        }, "partnerDeferrals", true);
    }

    /**
     * <p>The counter that bounds the rounds deferred for an implicated reply
     * partner, the weaker evidence and smaller budget of the two.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void replyPartnerDeferralsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpReplyPartnerDeferrals();}
            public int get() {return cfg.getReplyPartnerDeferrals();}
        }, "replyPartnerDeferrals", true);
    }

    /**
     * <p>The counter that terminates the wait when a paired pool never comes back.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void postKickDeferralsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpPostKickDeferrals();}
            public int get() {return cfg.getPostKickDeferrals();}
        }, "postKickDeferrals", true);
    }

    /**
     * <p>The lifetime budget on how many rebuilds one tunnel may ask for. A lost
     * increment here hands a persistently failing tunnel a rebuild allowance it
     * had already spent.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void pairedPoolKicksAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {return cfg.bumpPairedPoolKicks();}
            public int get() {return cfg.getPairedPoolKicks();}
        }, "pairedPoolKicks", true);
    }

    /**
     * <p>The free passes a tunnel with recent verified traffic gets on test
     * failures. A lost increment is a pass that was never granted, which is how
     * a tunnel becomes immortal on the strength of a counter nobody counted.
     *
     * @throws Exception if a worker thread fails or does not finish
     */
    @Test
    public void recentTestExemptionsAreNotLostUnderContention() throws Exception {
        final TunnelCreatorConfig cfg = config();
        assertNoLostUpdates(new Counter() {
            public int bump() {
                cfg.incrementRecentTestExemptions();
                return cfg.getRecentTestExemptions();
            }
            public int get() {return cfg.getRecentTestExemptions();}
        }, "recentTestExemptions", false);
    }

    /**
     * <p>The single-threaded contract the budgets are written against: a bump
     * returns the count including itself, a clear zeroes it, and a clear of one
     * counter leaves its neighbours alone.
     */
    @Test
    public void countersCountAndClearIndependently() {
        final TunnelCreatorConfig cfg = config();
        assertEquals(1, cfg.bumpTestDeferrals());
        assertEquals(2, cfg.bumpTestDeferrals());
        assertEquals(2, cfg.getTestDeferrals());
        assertEquals(1, cfg.bumpTrafficDeferrals());
        assertEquals(1, cfg.bumpPairedPoolKicks());
        assertEquals(1, cfg.bumpPostKickDeferrals());
        assertEquals(1, cfg.bumpPartnerDeferrals());
        assertEquals(1, cfg.bumpReplyPartnerDeferrals());

        cfg.clearTestDeferrals();
        assertEquals(0, cfg.getTestDeferrals());
        assertEquals(1, cfg.getTrafficDeferrals());
        assertEquals(1, cfg.getPairedPoolKicks());
        assertEquals(1, cfg.getPostKickDeferrals());
        assertEquals(1, cfg.getPartnerDeferrals());
        assertEquals(1, cfg.getReplyPartnerDeferrals());

        cfg.clearTrafficDeferrals();
        cfg.clearPartnerDeferrals();
        cfg.clearReplyPartnerDeferrals();
        assertEquals(0, cfg.getTrafficDeferrals());
        assertEquals(0, cfg.getPartnerDeferrals());
        assertEquals(0, cfg.getReplyPartnerDeferrals());
        assertEquals(1, cfg.getPairedPoolKicks());
    }

    /**
     * <p>{@code clearTestFailures()} is the promotion path back to GOOD and must
     * drop the traffic-deferral wait with it, or a tunnel that proved itself
     * keeps deferring rounds it no longer needs to.
     */
    @Test
    public void clearingTestFailuresDropsTheTrafficWait() {
        PooledTunnelCreatorConfig cfg = config();
        cfg.bumpTrafficDeferrals();
        cfg.bumpTrafficDeferrals();
        cfg.incrementRecentTestExemptions();
        assertEquals(2, cfg.getTrafficDeferrals());
        assertEquals(1, cfg.getRecentTestExemptions());
        cfg.clearTestFailures();
        assertEquals(0, cfg.getTrafficDeferrals());
        assertEquals(0, cfg.getRecentTestExemptions());
        assertEquals("a promoted tunnel is back to GOOD", TunnelTestStatus.GOOD,
                     cfg.getTestStatus());
    }
}
