package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;

import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.pool.PooledTunnelCreatorConfig;
import net.i2p.router.tunnel.pool.TunnelPool;

import org.junit.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>The two byte counters of one of our own tunnels, and which of them is traffic.
 * <p>
 * A tunnel carries two independent totals. {@code incrementProcessedBytes()} is the
 * traffic counter: every hop role feeds it, and it is what the tunnels page and the
 * bandwidth page report per tunnel, per pool and per destination.
 * {@code incrementVerifiedBytesTransferred()} is the test-trust counter: it is
 * credited at the handful of sites that prove a tunnel has carried real traffic, and
 * by nothing on the main data path. The pages once read the second as if it were the
 * first, and every tunnel that carried payload without one of those few sends
 * reported 0 bytes out. These cases keep the two from being confused again.
 *
 * @since 0.9.72+
 */
public class TunnelCreatorConfigByteDirectionTest {

    /**
     * <p>Runs the cases; each one builds its own tunnel.
     */
    public TunnelCreatorConfigByteDirectionTest() {
    }

    /**
     * <p>Build a three-hop outbound tunnel with a stubbed pool. The constructor only
     * reads the pool's settings, and the byte path dereferences no router context, so
     * a null context is enough.
     *
     * @return a fresh tunnel configuration
     */
    private PooledTunnelCreatorConfig tunnel() {
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getSettings()).thenReturn(new TunnelPoolSettings(false));
        return new PooledTunnelCreatorConfig(null, 3, false, null, pool);
    }

    /**
     * <p>The traffic counter keeps the two directions apart, so a tunnel we put bytes
     * onto is not also reported as having taken bytes off itself.
     */
    @Test
    public void theTrafficCounterSplitsByDirection() {
        TunnelCreatorConfig cfg = tunnel();
        cfg.incrementProcessedBytes(100, true);
        cfg.incrementProcessedBytes(40, false);
        assertEquals(100, cfg.getProcessedBytesIn());
        assertEquals(40, cfg.getProcessedBytesOut());
    }

    /**
     * <p>The test-trust total is not traffic: crediting it leaves both traffic
     * directions at zero. This is the confusion that printed 0 bytes out for a tunnel
     * that had carried payload, because the page read this total instead.
     */
    @Test
    public void theVerifiedTotalIsNotTraffic() {
        TunnelCreatorConfig cfg = tunnel();
        cfg.incrementVerifiedBytesTransferred(1024);
        assertEquals(1024, cfg.getVerifiedBytesTransferred());
        assertEquals("the traffic counters stay where they were",
                     0, cfg.getProcessedBytesIn());
        assertEquals(0, cfg.getProcessedBytesOut());
    }

    /**
     * <p>A test round counts toward throughput and toward the trust total, but it is a
     * probe, not a transfer, so it never reaches the traffic counters the pages show.
     */
    @Test
    public void testRoundBytesAreNotTraffic() {
        TunnelCreatorConfig cfg = tunnel();
        cfg.incrementVerifiedBytesTransferred(1024, false);
        assertEquals(1024, cfg.getVerifiedBytesTransferred());
        assertEquals(0, cfg.getProcessedBytesIn());
        assertEquals(0, cfg.getProcessedBytesOut());
    }

    /**
     * <p>A tunnel that has carried nothing reads as zero in both directions, so the
     * page shows an idle destination rather than a missing one.
     */
    @Test
    public void aFreshTunnelReadsZero() {
        TunnelCreatorConfig cfg = tunnel();
        assertEquals(0, cfg.getProcessedBytesIn());
        assertEquals(0, cfg.getProcessedBytesOut());
        assertEquals(0, cfg.getVerifiedBytesTransferred());
    }
}
