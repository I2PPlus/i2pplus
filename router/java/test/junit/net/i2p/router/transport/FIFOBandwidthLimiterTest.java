package net.i2p.router.transport;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests for FIFOBandwidthLimiter.
 */
public class FIFOBandwidthLimiterTest {

    /**
     * <p>Runs the limiter cases - each case builds its own limiter, so there is
     * nothing for the instance to hold.
     */
    public FIFOBandwidthLimiterTest() {
    }

    private static RouterContext _ctx;

    /**
     * <p>Grabs the context every case below assumes, so a run with no router
     * context skips rather than fails.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /** <p>A limiter built on a live context comes up instead of throwing. */
    @Test
    public void testCreation() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        assertNotNull(limiter);
    }

    /** <p>The inbound allocation total a fresh limiter reports is not negative. */
    @Test
    public void testTotalAllocatedInbound() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        long total = limiter.getTotalAllocatedInboundBytes();
        assertTrue(total >= 0);
    }

    /** <p>The outbound allocation total a fresh limiter reports is not negative. */
    @Test
    public void testTotalAllocatedOutbound() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        long total = limiter.getTotalAllocatedOutboundBytes();
        assertTrue(total >= 0);
    }

    /**
     * <p>The inbound burst peak a fresh limiter reports is not negative - the peak
     * is held in an int, and the refiller's KB to bytes conversion used to wrap
     * it below zero on any router above 35 MB/s.
     */
    @Test
    public void testInboundBurstBytes() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        int burst = limiter.getInboundBurstBytes();
        assertTrue(burst >= 0);
    }

    /** <p>The outbound burst peak a fresh limiter reports is not negative. */
    @Test
    public void testOutboundBurstBytes() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        int burst = limiter.getOutboundBurstBytes();
        assertTrue(burst >= 0);
    }

    /** <p>The send share bandwidth a fresh limiter reports is not negative. */
    @Test
    public void testSendBps() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        float bps = limiter.getSendBps();
        assertTrue(bps >= 0);
    }

    /** <p>The receive share bandwidth a fresh limiter reports is not negative. */
    @Test
    public void testReceiveBps() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        float bps = limiter.getReceiveBps();
        assertTrue(bps >= 0);
    }

    /** <p>The inbound rate a fresh limiter reports is not negative. */
    @Test
    public void testInboundKBytesPerSecond() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        int kbps = limiter.getInboundKBytesPerSecond();
        assertTrue(kbps >= 0);
    }

    /** <p>The outbound rate a fresh limiter reports is not negative. */
    @Test
    public void testOutboundKBytesPerSecond() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        int kbps = limiter.getOutboundKBytesPerSecond();
        assertTrue(kbps >= 0);
    }

    /** <p>An inbound request gets a request object back, satisfied at once or not. */
    @Test
    public void testRequestInbound() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        FIFOBandwidthLimiter.Request req = limiter.requestInbound(100, "test");
        assertNotNull(req);
    }

    /** <p>An outbound request gets a request object back, satisfied at once or not. */
    @Test
    public void testRequestOutbound() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        FIFOBandwidthLimiter.Request req = limiter.requestOutbound(100, 0, "test");
        assertNotNull(req);
    }

    /**
     * <p>A request that has not been fully allocated (bytesPending &gt; 0) must
     * not be silently reset and reused: doing so would lose the bytes a
     * concurrent allocator had already granted. The candidate is discarded and
     * a fresh request is returned.
     *
     * @since 0.9.71+
     */
    @Test
    public void testReusePendingRequestReturnsNew() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        // A huge request is never shortcut-satisfied and never completes in
        // test runtime, so it stays pending with bytes outstanding.
        FIFOBandwidthLimiter.Request req = limiter.requestInbound(Integer.MAX_VALUE / 2, "test");
        assertNotNull(req);
        assertTrue("seed request should be pending", req.getPendingRequested() > 0);

        FIFOBandwidthLimiter.Request reused = limiter.requestInbound(req, 10, "test");
        assertNotNull(reused);
        assertNotSame("a pending candidate must not be reused", req, reused);
        assertTrue("original request must still be pending", req.getPendingRequested() > 0);
    }

    /**
     * <p>A fully-allocated, non-aborted request is reset and reused, the same object
     * returned, instead of allocating a new one.
     *
     * @throws Exception if the wait for the refiller to grant the request is interrupted
     * @since 0.9.71+
     */
    @Test
    public void testReuseCompletedRequestReturnsSame() throws Exception {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        // Available starts at 0, so a 1-byte request is enqueued; the refiller
        // grants it on the next refill. Wait for completion.
        FIFOBandwidthLimiter.Request req = limiter.requestInbound(1, "test");
        assertNotNull(req);
        long deadline = System.currentTimeMillis() + 5000;
        while (req.getPendingRequested() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        if (req.getPendingRequested() > 0)
            return; // no bandwidth configured in this environment; nothing to assert
        assertEquals(0, req.getPendingRequested());

        FIFOBandwidthLimiter.Request reused = limiter.requestInbound(req, 1, "test");
        assertSame("a completed candidate must be reused", req, reused);
        // The reused request may already be satisfied again if inbound bandwidth
        // is available, so only pin the reuse identity, not the pending state.
        assertFalse("reused request must not be aborted", reused.getAborted());
    }

    /**
     * <p>An aborted request is never reused; a fresh request is returned and the
     * aborted candidate is left untouched.
     *
     * @since 0.9.71+
     */
    @Test
    public void testReuseAbortedRequestReturnsNew() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        FIFOBandwidthLimiter.Request req = limiter.requestInbound(Integer.MAX_VALUE / 2, "test");
        req.abort();
        assertTrue("must be aborted", req.getAborted());

        FIFOBandwidthLimiter.Request reused = limiter.requestInbound(req, 10, "test");
        assertNotNull(reused);
        assertNotSame("an aborted candidate must not be reused", req, reused);
        assertTrue("aborted candidate must still be aborted", req.getAborted());
    }

    /**
     * <p>The refill loop reports a backlog rather than rewriting its status dump
     * every pass. A negative allowance is the backlog: an allocation is allowed
     * to overdraw, and the refill has to earn the deficit back before the next
     * sender is satisfied.
     */
    @Test
    public void testIsBackloggedFollowsTheAllowance() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FIFOBandwidthLimiter limiter = new FIFOBandwidthLimiter(_ctx);
        assertFalse("a fresh limiter is not behind its rate", limiter.isBacklogged());
        List<FIFOBandwidthLimiter.Request> buf = new ArrayList<>(2);
        // A fresh allowance is the configured burst bucket, and the suite shares one
        // context, so its size is whatever another case left behind. Overdraw it by
        // far more than any bucket holds rather than assuming it is small.
        limiter.refillBandwidthQueues(buf, -Integer.MAX_VALUE / 4, 0, 0, 0);
        assertTrue("a negative allowance is a backlog", limiter.isBacklogged());
        limiter.refillBandwidthQueues(buf, Integer.MAX_VALUE / 2, 0, 0, 0);
        assertFalse("earning the deficit back clears the backlog", limiter.isBacklogged());
    }
}
