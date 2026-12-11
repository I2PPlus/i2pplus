package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>How far a well-connected router may lean on its high-capacity tier.
 * <p>
 * The fallback exists for the case where exploratory builds fail far more often
 * than client builds, and it used to be switched off by the same condition that
 * makes that case common: being well connected. Measured on a live router with
 * 3,262 established peers, the gate returned out of the decision before the
 * exploratory fail rate was read, so 96% of selections drew from the wider
 * not-failing pool and answered 31% of them while the relief valve never ran.
 *
 * @since 0.9.72+
 */
public class ExploratoryPeerSelectorHighCapFallbackTest {

    /** <p>Runs the fallback ceilings; the class holds no state. */
    public ExploratoryPeerSelectorHighCapFallbackTest() {
    }

    /** <p>A router that is not well connected is bounded only by the profiling floor. */
    @Test
    public void poorlyConnectedRouterMayLeanHardOnTheTiers() {
        assertEquals(80, ExploratoryPeerSelector.highCapFailPct(80, 15, 35, false));
        // 85, not 95: the profiling floor binds for every router, connected or not
        assertEquals(85, ExploratoryPeerSelector.highCapFailPct(95, 15, 35, false));
    }

    /**
     * <p>The profiling floor still applies: some share of selections must keep
     * drawing from the wider pool, or no new peer is ever profiled.
     */
    @Test
    public void profilingFloorAlwaysApplies() {
        assertEquals(85, ExploratoryPeerSelector.highCapFailPct(95, 15, 100, false));
        assertEquals(50, ExploratoryPeerSelector.highCapFailPct(95, 50, 100, false));
    }

    /** <p>A well-connected router gets the tighter of the two ceilings. */
    @Test
    public void wellConnectedRouterIsCapped() {
        assertEquals(35, ExploratoryPeerSelector.highCapFailPct(80, 15, 35, true));
        assertEquals(35, ExploratoryPeerSelector.highCapFailPct(95, 15, 35, true));
    }

    /** <p>The cap is a ceiling, not a floor - a healthy router is untouched. */
    @Test
    public void capDoesNotRaiseAFallbackThatIsAlreadySmall() {
        assertEquals(0, ExploratoryPeerSelector.highCapFailPct(0, 15, 35, true));
        assertEquals(20, ExploratoryPeerSelector.highCapFailPct(20, 15, 35, true));
    }

    /** <p>The two ceilings compose: the smaller of them wins. */
    @Test
    public void smallerCeilingWins() {
        assertEquals(25, ExploratoryPeerSelector.highCapFailPct(95, 15, 25, true));
        assertEquals(40, ExploratoryPeerSelector.highCapFailPct(95, 60, 40, true));
    }
}
