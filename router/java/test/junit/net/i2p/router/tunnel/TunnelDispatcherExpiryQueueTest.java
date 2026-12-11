package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.data.TunnelId;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>How much work it costs to take one participating tunnel out of the expiration
 * queue. The queue was a ConcurrentLinkedQueue, so removing one config walked
 * the whole list looking for it, and the sweep removes one config per expired
 * tunnel - a pass over n tunnels with e of them expired cost n&times;e node
 * traversals, on a dispatcher that reschedules itself every minute above 4000
 * participating tunnels. It is now a set, keyed on the same identity test the
 * queue used, because nothing reads the queue in join order: the expiry pass
 * walks every entry precisely because join order is not expiration order.
 *
 * @since 0.9.72+
 */
public class TunnelDispatcherExpiryQueueTest {

    /** <p>Participating tunnels queued before the one removal is timed. */
    private static final int QUEUED = 400;
    private static final int BW = 1000;
    private static final long MIN = 60 * 1000L;
    /** <p>The dispatcher's private expiry fudge, rebuilt from the public constant. */
    private static final long FUDGE = (3 * Router.CLOCK_FUDGE_FACTOR / 2) + 1000;

    /**
     * <p>Ceiling on how many queue entries one removal may compare against. A
     * linked queue compares against every entry, so it lands at QUEUED or just
     * under; a set compares only against the few entries sharing its bucket.
     */
    private static final int MAX_COMPARISONS = QUEUED / 8;

    /** <p>Context the dispatcher and its clock come from. */
    private RouterContext _ctx;
    /** <p>The dispatcher whose expiration queue the cases measure. */
    private TunnelDispatcher _dispatcher;
    /** <p>Dispatcher start time, the reference every expiry in the cases is set against. */
    private long _now;

    /** <p>Builds a dispatcher over a test context for each case. */
    public TunnelDispatcherExpiryQueueTest() {}

    /** <p>Fresh context and dispatcher, so the queued set starts empty. */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _now = _ctx.clock().now();
        _dispatcher = new TunnelDispatcher(_ctx);
    }

    /** <p>Clears the dispatcher's maps and its expiration queue. */
    @After
    public void tearDown() {
        if (_dispatcher != null)
            _dispatcher.shutdown();
    }

    /**
     * <p>A hop config that counts every time the queue compares it against another
     * entry. Identity semantics are kept exactly - the counter only observes
     * them - so the queue behaves the same with or without it.
     */
    private static class CountingConfig extends HopConfig {

        /** <p>Times this config has been compared against another queue entry. */
        private final AtomicInteger _comparisons = new AtomicInteger();

        @Override
        public boolean equals(Object obj) {
            _comparisons.incrementAndGet();
            return this == obj;
        }

        /**
         * <p>How many other entries this config has been compared against so far.
         *
         * @return the comparisons made by the queue's own lookup
         */
        int comparisons() {
            return _comparisons.get();
        }
    }

    /**
     * <p>A live participant joined with a bandwidth allocation, so the sweep has a
     * queue to search.
     *
     * @param id the receive tunnel id to join with, unique among the test's participants
     * @return the config that was joined
     */
    private HopConfig joinLive(long id) {
        HopConfig cfg = new HopConfig();
        cfg.setReceiveTunnelId(new TunnelId(id));
        cfg.setAllocatedBW(BW);
        cfg.setExpiration(_now + 60 * MIN);
        assertTrue("join failed", _dispatcher.joinParticipant(cfg));
        return cfg;
    }

    /**
     * <p>Taking one tunnel out of the expiration queue does not search it. The
     * sweep retires the expired config through remove(), which dequeues it from
     * the LeaveTunnel job's queue; on a linked queue that dequeue compared the
     * config against all QUEUED entries.
     */
    @Test
    public void testRemovingOneConfigDoesNotSearchTheQueue() {
        for (long i = 1; i < QUEUED; i++)
            joinLive(i);

        CountingConfig doomed = new CountingConfig();
        doomed.setReceiveTunnelId(new TunnelId(QUEUED));
        doomed.setAllocatedBW(BW);
        doomed.setExpiration(_now - FUDGE - MIN);
        assertTrue("join failed", _dispatcher.joinParticipant(doomed));

        int cleaned = _dispatcher.cleanupExpiredTunnels();
        assertEquals("only the expired tunnel is retired", 1, cleaned);
        int comparisons = doomed.comparisons();
        assertTrue("removing one of " + QUEUED + " queued tunnels compared it against "
                   + comparisons + " entries", comparisons < MAX_COMPARISONS);
    }

    /**
     * <p>The queue still holds every live tunnel after the sweep, and none of the
     * retired ones - a set that drops an entry the queue would have kept, or
     * keeps one it should have dropped, fails here.
     */
    @Test
    public void testSweepLeavesOnlyLiveTunnelsQueued() {
        HopConfig[] live = new HopConfig[QUEUED];
        for (int i = 0; i < QUEUED; i++)
            live[i] = joinLive(i + 1);

        HopConfig doomed = joinLive(QUEUED + 1);
        doomed.setExpiration(_now - FUDGE - MIN);

        assertEquals(1, _dispatcher.cleanupExpiredTunnels());
        assertEquals(QUEUED, _dispatcher.getParticipatingCount());
        List<HopConfig> listed = _dispatcher.listParticipatingTunnels();
        assertEquals(QUEUED, listed.size());
        assertFalse("the retired tunnel is still listed", listed.contains(doomed));
        for (HopConfig cfg : live)
            assertTrue("a live tunnel is missing", listed.contains(cfg));
    }
}
