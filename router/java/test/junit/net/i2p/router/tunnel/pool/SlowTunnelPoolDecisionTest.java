package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which pools the slow-tunnel pass may touch at all.
 *
 * <p>The pass derives its latency threshold from an average and then compares each
 * candidate tunnel against it. The skip for server (inbound client) pools was written
 * only at the removal site, so the average was taken over every pool in the router -
 * including the tunnels the pass would never compare against that number. A hosted
 * destination's inbound tunnels are the slowest thing on a router that serves traffic,
 * so they pulled the threshold up and made the pass slower to replace the outbound
 * tunnels it can actually replace.
 *
 * <p>The same predicate now decides both halves, so the population the threshold is
 * measured over is the population it is applied to.
 *
 * @since 0.9.72+
 */
public class SlowTunnelPoolDecisionTest {

    /**
     * <p>Runs the pool predicate; it holds no state.
     */
    public SlowTunnelPoolDecisionTest() {
    }

    /**
     * <p>Every outbound pool is the pass's business: its tunnels carry our own sends,
     * so their latency is ours, exploratory or not.
     */
    @Test
    public void outboundPoolsAreAlwaysReplaceable() {
        assertTrue(TunnelPoolManager.poolIsReplaceable(false, false));
        assertTrue(TunnelPoolManager.poolIsReplaceable(false, true));
    }

    /**
     * <p>An inbound exploratory pool carries our own NetDb lookups, not a hosted
     * destination's traffic, so a slow one hurts us directly and replacing it is the
     * point of the pass.
     */
    @Test
    public void anInboundExploratoryPoolIsReplaceable() {
        assertTrue(TunnelPoolManager.poolIsReplaceable(true, true));
    }

    /**
     * <p>A server pool is the one case the pass must not touch: expiring one of its
     * tunnels early republishes the LeaseSet and opens a connectivity gap on the
     * hosted destination, and its latency does not affect our own sends. Those tunnels
     * go at natural expiry or through the excess-tunnel prune.
     */
    @Test
    public void anInboundServerPoolIsNotReplaceable() {
        assertFalse(TunnelPoolManager.poolIsReplaceable(true, false));
    }
}
