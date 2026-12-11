package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>Tests that one thin-pool shortfall dispatches one pre-emergency burst.
 * <p>The burst is paced by a timestamp floor, and the floor used to be written
 * after the dispatch loop. Every JobQueue thread that reached the shortfall
 * before the first burst finished read the same old timestamp, passed the floor,
 * and started its own burst: six "Below half the target, starting 4 builds"
 * rows inside 46ms for one client pool sitting at 2 tunnels of a target of 8,
 * 24 builds for a pool that needed four. The floor is now claimed with a
 * compare-and-set before anything is dispatched, so exactly one thread per
 * window gets through.
 *
 * @since 0.9.72+
 */
public class TunnelPoolBurstClaimTest {

    /** <p>Threads to release on the same shortfall at once. */
    private static final int THREADS = 8;

    private RouterContext _ctx;
    private TunnelPoolSettings _settings;

    /**
     * <p>JUnit creates one instance per test method; the fixture is rebuilt in
     * {@link #setUp()} so nothing is carried between tests.
     */
    public TunnelPoolBurstClaimTest() {
    }

    /**
     * <p>A client pool of eight tunnels with no tunnels in it, so every ensure
     * pass lands in the pre-emergency branch.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _settings = new TunnelPoolSettings(Hash.FAKE_HASH, false);
        _settings.setLength(3);
        _settings.setQuantity(8);
    }

    /**
     * <p>Eight threads released together over one empty pool must produce one
     * burst, not eight.
     */
    @Test
    public void testConcurrentEnsuresDispatchOneBurst() throws Exception {
        AtomicInteger dispatched = new AtomicInteger();
        BuildExecutor exec = mock(BuildExecutor.class);
        doAnswer(inv -> {
            dispatched.incrementAndGet();
            return null;
        }).when(exec).buildTunnel(any());
        TunnelPoolManager mgr = mock(TunnelPoolManager.class);
        when(mgr.getExecutor()).thenReturn(exec);
        TunnelPeerSelector sel = mock(TunnelPeerSelector.class);
        List<Hash> selfOnly = Collections.singletonList(_ctx.routerHash());
        when(sel.selectPeers(any(TunnelPoolSettings.class), any(Set.class))).thenReturn(selfOnly);
        TunnelPool pool = new TunnelPool(_ctx, mgr, _settings, sel);

        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        Thread[] threads = new Thread[THREADS];
        for (int i = 0; i < THREADS; i++) {
            threads[i] = new Thread(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    return;
                }
                pool.ensureSufficientTunnels();
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        assertEquals("one burst per shortfall", TunnelPool.PRE_EMERGENCY_BURST, dispatched.get());
    }
}
