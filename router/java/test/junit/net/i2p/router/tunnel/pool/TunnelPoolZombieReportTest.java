package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * <p>The two health counts that hold tunnels out for want of a local transport session
 * have to name themselves in the log.
 *
 * <p>{@code getHealthyTunnelCount()} and {@code getUsableTunnelCount()} filter
 * differently - the healthy one additionally drops soft-degraded and backlogged
 * tunnels - and both report the same exclusion through the same throttle. The row
 * named neither, so the same text stood for two different findings, and it claimed
 * "Health drops tunnels" for a pass that removes nothing: the count stops reporting a
 * tunnel, which is what lets the pool decide to replace it.
 *
 * @since 0.9.72+
 */
public class TunnelPoolZombieReportTest {

    /**
     * <p>Builds nothing - the decision under test is a static.
     */
    public TunnelPoolZombieReportTest() {}

    /**
     * <p>Each count is named by the filter it ran, so two rows from one pool in one
     * minute can be told apart.
     */
    @Test
    public void testEachHealthCountNamesItself() {
        assertEquals("healthy count", TunnelPool.zombieCountLabel(TunnelPool.ZOMBIE_STAT_HEALTHY));
        assertEquals("usable count", TunnelPool.zombieCountLabel(TunnelPool.ZOMBIE_STAT_USABLE));
        assertNotEquals(TunnelPool.zombieCountLabel(TunnelPool.ZOMBIE_STAT_HEALTHY),
                        TunnelPool.zombieCountLabel(TunnelPool.ZOMBIE_STAT_USABLE));
    }

    /**
     * <p>A stat this class does not know about is not labelled with a filter it did
     * not run.
     */
    @Test
    public void testAnUnknownStatIsNotGivenAFilter() {
        assertEquals("health count", TunnelPool.zombieCountLabel("tunnel.somethingElse"));
        assertEquals("health count", TunnelPool.zombieCountLabel(null));
    }
}
