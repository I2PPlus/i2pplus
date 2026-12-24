package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a finished build may enter a pool that is already at its ceiling.
 * <p>
 * The build pass credits the room a dying tunnel will free when it decides how many
 * replacements to start, and the add path used to count that same dying tunnel against
 * the ceiling and refuse the build it asked for. Measured on a live router across one
 * 46 MB proxy fetch: 1,289 of 1,441 finished builds were refused as "Pool at capacity,
 * all tunnels GOOD" - 271 a minute - and 277 of those refusals were pools sitting above
 * the ceiling they had now, every one of them paid for on the wire. These tests pin that
 * a pool whose tunnels are ageing keeps the builds it asked for, that a pool at its
 * ceiling with nothing dying still refuses, and that a pool past its ceiling for some
 * other reason is not owed more room.
 *
 * @since 0.9.72+
 */
public class TunnelPoolDyingCapDecisionTest {

    /** <p>Runs the decision helper; it holds no state. */
    public TunnelPoolDyingCapDecisionTest() {}

    /**
     * <p>Nothing inside the pre-build window means the ceiling is the whole story, and
     * the refusal is the pre-existing behaviour this change must not weaken.
     */
    @Test
    public void refusesWhenNothingIsDying() {
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(4, 4, 0));
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(9, 9, 0));
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(5, 4, 0));
    }

    /**
     * <p>A pool at its ceiling with a tunnel about to expire keeps the build that
     * replacement was for - the two shapes measured live, 4 at a ceiling of 4 and 9 at
     * a ceiling of 9.
     */
    @Test
    public void admitsAtTheCeilingWhenATunnelIsDying() {
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(4, 4, 1));
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(9, 9, 1));
    }

    /**
     * <p>One slot past the ceiling is still covered: the tunnel that pushed the pool
     * past it is the tunnel that is leaving.
     */
    @Test
    public void admitsOneSlotPastTheCeiling() {
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(5, 4, 2));
    }

    /**
     * <p>The overage is bounded by {@link TunnelPool#OVER_CAP_DYING_SLOTS}, the same
     * buffer the ceiling itself grants, so the pool cannot drift further past its
     * ceiling while a window is open. Pinned at the boundary rather than at an
     * arbitrary count: one slot inside it admits, the boundary itself refuses.
     */
    @Test
    public void boundsTheOverageAtTheBuffer() {
        int max = 6;
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(max + TunnelPool.OVER_CAP_DYING_SLOTS - 1,
                                                         max, 4));
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(max + TunnelPool.OVER_CAP_DYING_SLOTS,
                                                          max, 4));
    }

    /**
     * <p>A pool past its ceiling by more than the tunnels that are leaving is over it
     * for another reason - a ceiling that moved under it, or tunnels the prune pass has
     * not reached - and starting more builds there is the waste this change exists to
     * remove, not the waste it fixes.
     */
    @Test
    public void refusesAPoolOverItsCeilingForAnotherReason() {
        // one dying tunnel cannot account for being two slots over
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(6, 4, 1));
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(10, 4, 8));
    }

    /**
     * <p>Below the ceiling the add never reaches this decision - the plain path takes
     * the tunnel - so the helper is only asked at and past the ceiling.
     */
    @Test
    public void doesNotRefuseBelowTheCeiling() {
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(3, 4, 1));
    }

    /**
     * <p>Counts are read off live tallies, so a negative must not throw and must not
     * read as room: they are clamped to zero before the comparison.
     */
    @Test
    public void clampsNegativeCounts() {
        // a negative count of tunnels reads as an empty pool, not as room to spare
        assertTrue(TunnelPool.admitsBuildForDyingTunnels(-1, -1, 1));
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(-1, -1, 0));
        // a negative count of dying tunnels is no count at all
        assertFalse(TunnelPool.admitsBuildForDyingTunnels(4, 4, -1));
    }
}
