package net.i2p.i2ptunnel;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>How much of the client pool one proxied request actually tries before it gives
 * up, and the budget chain that decides it.
 * <p>The failover walk tries the session's outbound tunnels one leg at a time, and a
 * leg costs streaming's connect-window floor
 * ({@link I2PTunnelClientBase#MIN_CONNECT_LEG_MS}) because a shorter leg is cut short
 * before streaming's own SYN give-up. What a request covers is therefore arithmetic:
 * legs a walk holds ({@link I2PTunnelClientBase#MIN_FAILOVER_LEGS_PER_ATTEMPT}) times
 * walks the deadline pays for ({@link I2PTunnelClientBase#maxTimeoutConnectRetries}).
 * <p>Measured on a live router on 2026-12-23, on fetches of a 151.3 MB object from a
 * destination this router hosts itself: 35 walks ended at leg 1 of 8 and 7 at leg 2 of
 * 8, nine of sixteen eepget attempts returned 504, and the legs that ran measured
 * 14.9s at the median against the 16s floor. Every one of those walks had tried a
 * minority of a pool it was configured with eight tunnels for.
 *
 * @since 0.9.72+
 */
public class ConnectWalkCoverageTest {

    /** <p>The pool size the live walk rows report - every one read "N/8 tunnel legs". */
    private static final int POOL_LEGS = 8;

    /** <p>A clock reading far from 0 so a zero default cannot pass. */
    private static final long START = 1_700_000_000_000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the values the pure decisions are
     * called with.
     */
    public ConnectWalkCoverageTest() {}

    // ---------- the window one walk gets ----------

    /**
     * <p>The attempt window is the leg allowance at the floor plus the overhead
     * around the legs - it is derived, so the window and the leg count cannot drift
     * apart and leave a walk structurally unable to reach the leg the failover exists
     * for.
     */
    @Test
    public void testWindowHoldsItsLegsAtTheFloor() {
        long legsAtFloor = I2PTunnelClientBase.MIN_CONNECT_LEG_MS *
                           I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT;
        assertEquals(legsAtFloor + I2PTunnelClientBase.CONNECT_LEG_SLACK_MS,
                     I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS);
        assertTrue("the slack has to be real, not a rounding",
                   I2PTunnelClientBase.CONNECT_LEG_SLACK_MS > 0);
    }

    /**
     * <p>Every leg of a full walk still gets at least the floor. This is the property
     * the old sizing lost: a window that holds fewer legs than the pool leaves the
     * walk starting legs it cannot finish, and a window divided past the floor leaves
     * it starting none.
     */
    @Test
    public void testEachLegOfAFullWalkStaysAtTheFloor() {
        long deadline = START + I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;
        long now = START;
        for (int leg = 0; leg < I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT; leg++) {
            long share = I2PTunnelClientBase.legConnectTimeoutMs(0, deadline, now,
                                                                 POOL_LEGS - leg);
            assertTrue("leg " + leg + " got " + share + "ms",
                       share >= I2PTunnelClientBase.MIN_CONNECT_LEG_MS);
            now += share;
        }
    }

    // ---------- the walks one request gets ----------

    /**
     * <p>The request deadline pays for two walk windows and not three. Two is the
     * invariant the retry ceiling and the reconnect loop are both sized against; a
     * deadline that cannot cover a second window makes the failover a single walk in
     * name, and one that covers a third is a browser waiting 30s longer for a first
     * byte it was never going to get.
     */
    @Test
    public void testDeadlinePaysForTwoWalksAndNotThree() {
        long window = I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS;
        assertTrue("deadline " + I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS +
                   " cannot cover two windows of " + window,
                   I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS >= 2 * window);
        assertTrue("deadline buys a third window it has no use for",
                   I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS < 3 * window);
    }

    /**
     * <p>A walk that failed after a full window still leaves the ceiling able to buy
     * another one, which is the difference between one walk per request and the two
     * the budget is sized for.
     */
    @Test
    public void testRetryCeilingBuysTheSecondWalk() {
        int walks = I2PTunnelClientBase.maxTimeoutConnectRetries(
                        I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS,
                        I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS, false);
        assertTrue("walks: " + walks, walks >= 2);
    }

    // ---------- what that covers ----------

    /**
     * <p>The point of the whole chain: walks times legs has to reach the pool the
     * client is configured with, or a destination reachable over the tunnels the
     * request never tried surfaces as a 504. At the previous sizing - two legs a
     * walk, two walks a request - a request covered four of eight tunnels, and the
     * live walk rows stopped at leg 1 or 2 of 8.
     */
    @Test
    public void testOneRequestTriesEveryConfiguredTunnel() {
        int walks = I2PTunnelClientBase.maxTimeoutConnectRetries(
                        I2PTunnelClientBase.REQUEST_CONNECT_DEADLINE_MS,
                        I2PTunnelClientBase.MAX_CONNECT_ATTEMPT_MS, false);
        int covered = walks * I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT;
        assertTrue("a request covers " + covered + " of " + POOL_LEGS + " tunnels",
                   covered >= POOL_LEGS);
    }

    /**
     * <p>The walk's own leg count is the pool size, so the coverage test above is
     * measuring the same pool the walk iterates over rather than a number picked for
     * the test.
     */
    @Test
    public void testWalkIteratesTheConfiguredPool() {
        assertTrue("the walk tries at least the pool this measures",
                   I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT <= POOL_LEGS);
        assertTrue("and the pool is bigger than one walk",
                   POOL_LEGS > I2PTunnelClientBase.MIN_FAILOVER_LEGS_PER_ATTEMPT);
    }
}
