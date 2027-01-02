package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;

import org.junit.Test;

/**
 * <p>Pins the one definition of a usable tunnel that every fullness tally in the
 * pool shares: the capacity ceiling the add path enforces, the deficit the build
 * pass asks for, and the urgency score that orders the build queue.
 * <p>They used to disagree about the outright-failed flag. The build pass and the
 * pool sweep both treated a flagged tunnel as dead and counted the slot as free,
 * while the add path counted it as usable and filled the pool to its ceiling - so
 * the pass started a build, the build finished, and the door refused it as "pool at
 * capacity, all tunnels GOOD". Measured live on 2026-12-24, 162 refused builds a
 * minute against 210 that reached the door at all.
 * <p>A tunnel that cannot carry traffic is not a slot the pool can use, whatever
 * its last test round wrote down, and the same tunnel has to be the first one the
 * swap path evicts - otherwise the pool counts the slot free, builds into it, and
 * then finds nothing to displace.
 *
 * @since 0.9.72+
 */
public class TunnelPoolUsableTunnelTest {

    /**
     * <p>Runs the fullness rules; the fixtures are per test.
     */
    public TunnelPoolUsableTunnelTest() {}

    /**
     * <p>Builds a tunnel carrying the given failure flag and test status.
     *
     * @param failed the outright-failed flag, set once the test rounds have failed
     *               the tunnel enough times in a row
     * @param status what the last test round reported
     * @return a tunnel info for the gate to classify
     */
    private static TunnelInfo info(boolean failed, TunnelTestStatus status) {
        TunnelInfo info = mock(TunnelInfo.class);
        when(info.getTunnelFailed()).thenReturn(failed);
        // must be stubbed: the gate dereferences it, and an unstubbed mock
        // returns null rather than a default enum constant
        when(info.getTestStatus()).thenReturn(status);
        return info;
    }

    /** <p>A tunnel that passed its last round and is not flagged carries traffic. */
    @Test
    public void testAGoodTunnelIsUsable() {
        assertTrue(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.GOOD)));
    }

    /**
     * <p>UNTESTED and TESTING tunnels hold their slot so the test round can score
     * them; refusing a build because the pool is "full" of unproven tunnels is the
     * other half of the same rule.
     */
    @Test
    public void testAnUnprovenTunnelStillHoldsItsSlot() {
        assertTrue(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.UNTESTED)));
        assertTrue(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.TESTING)));
    }

    /**
     * <p>A soft verdict - too slow, over budget - is a tunnel that is still
     * carrying, and the pool rotates it out through its own soft-removal bar, not
     * by calling the slot free here.
     */
    @Test
    public void testASoftVerdictStillCarriesTraffic() {
        assertTrue(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.TOO_SLOW)));
        assertTrue(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.OVER_BUDGET)));
    }

    /** <p>A FAILED or FAILING round means the tunnel is not carrying anything. */
    @Test
    public void testAFailedOrFailingRoundIsNotUsable() {
        assertFalse(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.FAILED)));
        assertFalse(TunnelPool.isUsableTunnel(info(false, TunnelTestStatus.FAILING)));
    }

    /**
     * <p>The flag is the case the add path used to miss. A tunnel can carry a GOOD
     * status from its last round and still be flagged failed by the accumulated
     * round count; every other tally already treats that slot as free, so the add
     * path has to agree or the replacement built for it is thrown away at the door.
     */
    @Test
    public void testAGoodStatusDoesNotOutrankTheFailedFlag() {
        assertFalse(TunnelPool.isUsableTunnel(info(true, TunnelTestStatus.GOOD)));
        assertFalse(TunnelPool.isUsableTunnel(info(true, TunnelTestStatus.UNTESTED)));
        assertFalse(TunnelPool.isUsableTunnel(info(true, TunnelTestStatus.TOO_SLOW)));
    }

    /**
     * <p>The flag is also the reason the swap path gives, so a row about the swap
     * cannot read "Removed: GOOD" for a tunnel that was removed because it had
     * failed outright.
     */
    @Test
    public void testTheReplacementRowNamesTheFailedFlag() {
        assertEquals("Failed outright", TunnelPool.replaceeReason(info(true, TunnelTestStatus.GOOD)));
        assertEquals("Failing its tests", TunnelPool.replaceeReason(info(false, TunnelTestStatus.FAILING)));
        assertEquals("Failed its tests", TunnelPool.replaceeReason(info(false, TunnelTestStatus.FAILED)));
    }
}
