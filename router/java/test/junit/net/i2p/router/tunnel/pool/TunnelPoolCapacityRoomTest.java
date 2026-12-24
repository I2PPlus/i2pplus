package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests that the build-deficit path and the add path agree about how many tunnels
 * a pool can hold. They used to disagree: the deficit excludes every tunnel inside the
 * pre-build window, so a pool full of ageing-but-usable tunnels read as empty and
 * asked for a full target's worth, while addTunnel() counts those same tunnels against
 * its capacity ceiling and refuses the addition. The pool then spends its build
 * allowance on tunnels it throws away at the door and starves the builds it needs.
 * These pin the room calculation, the swap set the add path performs, and the bound
 * the deficit is now capped by.
 *
 * @since 0.9.72+
 */
public class TunnelPoolCapacityRoomTest {

    /** <p>A pool whose configured tunnel count is large enough that the replacement
     * buffer and the difficulty spare both move its ceiling. */
    private static final int TARGET = 4;

    /** <p>Build success high enough to take the tight replacement buffer. */
    private static final double GOOD_SUCCESS = 0.9D;

    /**
     * <p>Runs the room calculation; the fixtures are per test.
     */
    public TunnelPoolCapacityRoomTest() {}

    /**
     * <p>A pool holding its ceiling has no room, and the deficit must not start a
     * build at all - the shape that repeats on every pass while the pool sits full.
     */
    @Test
    public void testNoRoomAtTheCeiling() {
        int max = TunnelPool.maxPoolCapacity(TARGET, GOOD_SUCCESS, 0);
        assertEquals(TARGET + 2, max);
        assertEquals(0, TunnelPool.capacityRoom(max, max, 0));
        assertEquals(0, TunnelPool.capacityRoom(max + 1, max, 0));
        assertEquals(0, TunnelPool.capacityRoom(max, max, 3));
    }

    /**
     * <p>A build already in flight occupies the slot it will land in, so it is
     * subtracted from the room. Without that a pool asks again on every pass while
     * its own builds are still on the wire.
     */
    @Test
    public void testInProgressBuildsConsumeRoom() {
        int max = TunnelPool.maxPoolCapacity(TARGET, GOOD_SUCCESS, 0);
        assertEquals(max, TunnelPool.capacityRoom(0, max, 0));
        assertEquals(max - 1, TunnelPool.capacityRoom(0, max, 1));
        assertEquals(0, TunnelPool.capacityRoom(0, max, max));
    }

    /**
     * <p>The room must be computed against the same ceiling addTunnel() enforces,
     * including the difficulty spare and the buffer that tightens when build success
     * falls under the attack threshold. A pool that is rebuilding has one less slot of
     * headroom, and the deficit has to see the same number or it over-builds into a
     * refusal.
     */
    @Test
    public void testRoomTracksTheSameCeilingTheAddPathEnforces() {
        int good = TunnelPool.maxPoolCapacity(TARGET, 0.9D, 0);
        int poor = TunnelPool.maxPoolCapacity(TARGET, 0.35D, 0);
        assertEquals(TARGET + 2, good);
        assertEquals(TARGET + 1, poor);
        // The difficulty spare is added on top of the buffer, and the deficit may use
        // every bit of it.
        assertEquals(TARGET + 2 + 3, TunnelPool.maxPoolCapacity(TARGET, 0.9D, 3));
        assertEquals(3, TunnelPool.capacityRoom(TARGET + 2, TARGET + 2 + 3, 0));
        // NaN means no build data yet, which takes the normal buffer rather than the
        // tight one, so a pool at startup is not squeezed before it has been measured.
        assertEquals(good, TunnelPool.maxPoolCapacity(TARGET, Double.NaN, 0));
    }

    /** <p>The room is never negative, so a pool far over its ceiling asks for
     * nothing rather than a negative deficit. */
    @Test
    public void testRoomIsNeverNegative() {
        assertEquals(0, TunnelPool.capacityRoom(50, 6, 0));
        assertEquals(0, TunnelPool.capacityRoom(0, 2, 50));
    }

    /**
     * <p>A pool at its ceiling whose tunnels are all GOOD starts nothing at all: the
     * pool holds its cap of GOOD tunnels, the pre-build window makes the deficit read
     * non-zero, and every build that lands is refused.
     */
    @Test
    public void testFullPoolOfGoodTunnelsStartsNothing() {
        assertEquals(0, TunnelPool.buildsAllowedAtCap(0, 0, 0, 4));
        assertEquals(0, TunnelPool.buildsAllowedAtCap(0, 0, 0, 1));
    }

    /**
     * <p>At the ceiling a pool may still rebuild what it could displace, and no more.
     * The old code let the whole deficit through whenever the pool held any failing
     * tunnel, which under a constant trickle of data-phase failures is nearly always,
     * so the bound has to be the swap set rather than "is anything bad".
     */
    @Test
    public void testFullPoolReplacesOnlyWhatItCanDisplace() {
        assertEquals(2, TunnelPool.buildsAllowedAtCap(0, 2, 0, 4));
        assertEquals(1, TunnelPool.buildsAllowedAtCap(0, 1, 0, 4));
        // More tunnels could be displaced than were asked for.
        assertEquals(3, TunnelPool.buildsAllowedAtCap(0, 5, 0, 3));
    }

    /**
     * <p>A build already in flight for a swappable slot has claimed that slot, so the
     * next pass may not claim it again. One dead tunnel and five passes used to mean
     * five builds, four of them refused at the door - measured live on 2026-12-24 at
     * 162 refused builds a minute against 210 that reached the door at all.
     */
    @Test
    public void testBuildsInFlightClaimTheSwapAllowance() {
        // One dead tunnel, one build already flying: nothing left to start.
        assertEquals(0, TunnelPool.buildsAllowedAtCap(0, 1, 1, 4));
        // Two dead tunnels, one build flying: only the second slot is still free.
        assertEquals(1, TunnelPool.buildsAllowedAtCap(0, 2, 1, 4));
        // More builds flying than there are slots to displace starts nothing, and
        // the surplus does not turn into a negative count.
        assertEquals(0, TunnelPool.buildsAllowedAtCap(0, 2, 5, 4));
        // The charge is capped at the allowance, so a pool with builds flying for
        // other reasons can still replace what it can displace.
        assertEquals(1, TunnelPool.buildsAllowedAtCap(0, 3, 2, 4));
    }

    /**
     * <p>Below the ceiling the free room is the limit, and the swap set does not
     * license a build the pool has no slot for. Builds in flight are already charged
     * against the room by {@link TunnelPool#capacityRoom}, so they are not taken off
     * a second time here.
     */
    @Test
    public void testRoomStillBoundsBuildsBelowTheCap() {
        assertEquals(3, TunnelPool.buildsAllowedAtCap(3, 0, 0, 4));
        assertEquals(1, TunnelPool.buildsAllowedAtCap(1, 4, 0, 4));
        assertEquals(2, TunnelPool.buildsAllowedAtCap(3, 5, 0, 2));
        assertEquals(3, TunnelPool.buildsAllowedAtCap(3, 0, 9, 4));
    }

    /**
     * <p>No deficit means no builds, whatever the room, and a negative room from a
     * caller that forgot to clamp cannot produce a negative build count.
     */
    @Test
    public void testNoDeficitStartsNothing() {
        assertEquals(0, TunnelPool.buildsAllowedAtCap(4, 4, 0, 0));
        assertEquals(0, TunnelPool.buildsAllowedAtCap(4, 4, 0, -2));
        assertEquals(0, TunnelPool.buildsAllowedAtCap(-1, 0, 0, 3));
    }

    /**
     * <p>A build in flight that is replacing a tunnel inside the pre-build window
     * charges the pool once, not twice. Without the credit the window and the ceiling
     * cancel out: the deficit reads the pool as empty because everything in it is
     * ageing, the room reads it as full because nothing has left yet, and the pool
     * never starts the replacement the window exists to begin.
     */
    @Test
    public void testAReplacementInFlightPaysForTheTunnelItIsReplacing() {
        // Cap 10, holding 9, three builds on the way, four tunnels inside the window.
        assertEquals(0, TunnelPool.capacityRoom(9, 10, 3));
        assertEquals(1, TunnelPool.capacityRoom(9, 10, 3, 4));
        // The credit is capped at the builds in flight, and the ceiling still binds.
        assertEquals(0, TunnelPool.capacityRoom(10, 10, 3, 4));
    }

    /**
     * <p>The credit is capped at the tunnels actually inside the window, so a pool
     * whose builds are replacing GOOD tunnels still pays for them in full.
     */
    @Test
    public void testTheCreditIsCappedAtTunnelsInsideTheWindow() {
        assertEquals(1, TunnelPool.capacityRoom(7, 10, 3, 1));
        assertEquals(3, TunnelPool.capacityRoom(7, 10, 3, 3));
        assertEquals(0, TunnelPool.capacityRoom(7, 10, 3, 0));
        assertEquals(TunnelPool.capacityRoom(7, 10, 3),
                     TunnelPool.capacityRoom(7, 10, 3, 0));
    }

    /**
     * <p>The window-aware room is still never negative, and a pool far over its
     * ceiling with nothing in the window asks for nothing.
     */
    @Test
    public void testWindowAwareRoomIsNeverNegative() {
        assertEquals(0, TunnelPool.capacityRoom(50, 6, 0, 50));
        assertEquals(0, TunnelPool.capacityRoom(0, 2, 50, 1));
        assertEquals(0, TunnelPool.capacityRoom(10, 10, 0, 10));
    }

    /**
     * <p>The two bounds compose: a pool with room freed by the window credit uses it,
     * and a pool with nothing to displace and no credit still starts nothing.
     */
    @Test
    public void testWindowCreditFeedsTheBuildBound() {
        int room = TunnelPool.capacityRoom(9, 10, 3, 4);
        assertEquals(1, TunnelPool.buildsAllowedAtCap(room, 0, 0, 4));
        assertEquals(0, TunnelPool.buildsAllowedAtCap(
                     TunnelPool.capacityRoom(10, 10, 0, 10), 0, 0, 4));
    }

    /**
     * <p>The swap set is exactly what {@code findReplacee()} accepts: a FAILED tunnel
     * in any pool, a FAILING one only in a pool that does not host a destination. A
     * hosted pool that counted FAILING tunnels as swappable would start builds it
     * then refused, because taking a published lease out to make room for an
     * unproven tunnel is the bet the add path declines.
     */
    @Test
    public void testReplaceableMatchesTheSwapTheAddPathPerforms() {
        // failingCount already includes failedCount, as the sweep counts them.
        assertEquals(4, TunnelPool.replaceableTunnels(4, 4, false));
        assertEquals(2, TunnelPool.replaceableTunnels(2, 4, true));
        assertEquals(0, TunnelPool.replaceableTunnels(0, 4, true));
        assertEquals(0, TunnelPool.replaceableTunnels(0, 0, false));
        assertEquals(0, TunnelPool.replaceableTunnels(-1, -3, false));
    }

    /**
     * <p>The two bounds compose: a hosted pool at its cap holding two FAILED and two
     * FAILING tunnels may start two builds, not four, because the add path will only
     * displace the FAILED pair.
     */
    @Test
    public void testServerPoolAtCapIsBoundByItsFailedTunnelsOnly() {
        int replaceable = TunnelPool.replaceableTunnels(2, 4, true);
        assertEquals(2, TunnelPool.buildsAllowedAtCap(0, replaceable, 0, 4));
        // And once both replacements are flying, the pool starts no more.
        assertEquals(0, TunnelPool.buildsAllowedAtCap(0, replaceable, 2, 4));
    }
}
