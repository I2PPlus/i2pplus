package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests that the build-deficit path and the add path agree about how many tunnels
 * a pool can hold. They used to disagree: the deficit excludes every tunnel inside the
 * pre-build window, so a pool full of ageing-but-usable tunnels read as empty and
 * asked for a full target's worth, while addTunnel() counts those same tunnels against
 * its capacity ceiling and refuses the addition. Measured on a live router on
 * 2026-12-24 that produced 366 refused builds a minute, each one paid for with a peer
 * selection, the build crypto, a request on the wire and a first-hop slot held for its
 * whole deadline. These pin the room calculation the deficit is now bounded by.
 *
 * @since 0.9.72+
 */
public class TunnelPoolCapacityRoomTest {

    /** <p>The configured lifetime on a live router, so the buffer rules are the ones
     * that were actually in force when the refusals were counted. */
    private static final int TARGET = 4;

    /** <p>Build success high enough to take the tight replacement buffer. */
    private static final double GOOD_SUCCESS = 0.9D;

    /**
     * <p>Runs the room calculation; the fixtures are per test.
     */
    public TunnelPoolCapacityRoomTest() {}

    /**
     * <p>A pool holding its ceiling has no room, and the deficit must not start a
     * build at all. This is the live shape: 7 usable tunnels against a ceiling of 6
     * at target 4, repeated 366 times a minute.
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
}
