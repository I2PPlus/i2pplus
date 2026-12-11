package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.i2p.router.RouterContext;

import org.junit.Test;

/**
 * <p>The tuning knob for how many never-asked peers an exploratory draw takes.
 * <p>
 * Exploratory builds are how we learn which new peers answer a build request,
 * and that learning is paid for in failed builds: after the startup gate
 * lifted, 96% of exploratory selections drew from the not-failing pool and
 * answered at 31%, against 58% for the tiered draws. The default keeps one new
 * peer per draw - profiling continues on every build - instead of putting an
 * unknown in every middle hop.
 *
 * @since 0.9.72+
 */
public class ExploratoryPeerSelectorUnprovenHopTest {

    /** <p>The config key this selection reads. */
    private static final String KEY = "i2p.tunnel.exploratoryPeer.maxUnprovenHops";

    /** <p>Runs the config decisions; the class holds no state. */
    public ExploratoryPeerSelectorUnprovenHopTest() {
    }

    /**
     * <p>A context with nothing configured answers with the default it was handed,
     * the way {@code I2PAppContext.getProperty(String, int)} does.
     *
     * @return a context that falls through to the caller's default
     */
    private static RouterContext unconfiguredContext() {
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.getProperty(anyString(), anyInt()))
            .thenAnswer(inv -> inv.getArgument(1, Integer.class));
        return ctx;
    }

    /**
     * <p>A context holding a value for every int property request.
     *
     * @param value the value to return
     * @return a context that reports that value
     */
    private static RouterContext configuredContext(int value) {
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.getProperty(anyString(), anyInt())).thenReturn(value);
        return ctx;
    }

    /** <p>One new peer per draw is the shipped default. */
    @Test
    public void defaultIsOneNewPeerPerDraw() {
        assertEquals(1, ExploratoryPeerSelector.getMaxUnprovenHops(unconfiguredContext()));
    }

    /** <p>The key read is the documented one, not a literal invented at the call. */
    @Test
    public void readsTheDocumentedKey() {
        RouterContext ctx = unconfiguredContext();
        ExploratoryPeerSelector.getMaxUnprovenHops(ctx);
        verify(ctx).getProperty(KEY, 1);
    }

    /** <p>An operator may widen the draw, or set 0 to stop profiling this way. */
    @Test
    public void configuredValueIsHonoured() {
        assertEquals(3, ExploratoryPeerSelector.getMaxUnprovenHops(configuredContext(3)));
        assertEquals(0, ExploratoryPeerSelector.getMaxUnprovenHops(configuredContext(0)));
    }

    /**
     * <p>Below the stress floor the draw takes no never-asked peer: the pool they
     * come from answered 31% of its builds against 58% for the tiered draws, so
     * while the network is losing builds it should not be paying to teach it
     * new peers.
     */
    @Test
    public void stressStopsSpendingDrawsOnUnknownPeers() {
        assertEquals(0, ExploratoryPeerSelector.unprovenHops(1, 0.31D));
        assertEquals(0, ExploratoryPeerSelector.unprovenHops(2, 0.59D));
    }

    /** <p>At and above the floor, the tuned budget is used as configured. */
    @Test
    public void healthyBuildsKeepProfilingNewPeers() {
        double floor = ClientPeerSelector.CROSS_POOL_BUILD_SUCCESS_MIN;
        assertEquals(1, ExploratoryPeerSelector.unprovenHops(1, floor));
        assertEquals(2, ExploratoryPeerSelector.unprovenHops(2, 0.9D));
        assertEquals(0, ExploratoryPeerSelector.unprovenHops(0, 0.9D));
    }
}
