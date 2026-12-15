package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How far a rollback cycle moves when the signal has turned against the
 * divergence from the default.
 * <p>
 * The cap used to be twice the parameter's own tuning step. For a parameter whose
 * step is 1 and whose decision lands hundreds away from the running value, that
 * turned one decision into a walk: on a live router the shared I2PTunnel handler
 * ceiling reclaimed 2 threads every 15s for 31 minutes - 100 down-steps against 2
 * up-steps, 95 log rows, net -136 - and never reached the value the policy had
 * already chosen before the direction flipped. {@code udp.peer.maxRTO} walked its
 * whole band, 3,000 to 67,320 and back, across 112 rows the same way.
 * <p>
 * Removing that cap traded the walk for a jump. {@code udp.peer.maxSendWindow}
 * moved 32,768 to 2,129,920 bytes in one 15s cycle and back, a 65x swing in the
 * per-peer UDP send window handed straight to the transport, because the target of
 * a "recovery" is usually whatever this pass's signal derived, not the value the
 * router ships with. These tests pin the line between the two: a rollback to the
 * shipped default lands at once, and any other target is approached at a bounded
 * multiple of the running value.
 *
 * @since 0.9.72+
 */
public class TunerRecoveryStepTest {

    /** <p>The handler-ceiling case measured live: 250 away, step 1, default 96. */
    private static final int HANDLER_CURRENT = 2006;
    private static final int HANDLER_TARGET = 1756;
    private static final int HANDLER_DEFAULT = 96;

    /** <p>The send-window case measured live: step 512KB, default 128KB. */
    private static final int CWIN_STEP = 512 * 1024;
    private static final int CWIN_DEFAULT = 131_072;

    /** <p>Runs the step rule; it holds no state. */
    public TunerRecoveryStepTest() {}

    /**
     * <p>The measured handler case: a 250-thread reclaim at step 1 used to take 125
     * cycles and write 125 log rows. The policy asked for 1756, so 1756 is what the
     * next cycle holds - the ramp is a quarter of 2,006, well past the distance.
     */
    @Test
    public void aLargeReclaimLandsInTheCycleItWasAskedFor() {
        assertEquals(1, cyclesToLand(HANDLER_CURRENT, HANDLER_TARGET, 1, HANDLER_DEFAULT));
    }

    /**
     * <p>A rollback that reaches the shipped default is the one move with nothing left
     * to learn from a ramp: that value is what the router runs untuned, so the cycle
     * that asks for it gets it.
     */
    @Test
    public void aRollbackToTheDefaultLandsAtOnce() {
        assertEquals(45_000, Tuner.recoveryStep(60_000, 15_000, 1000, 15_000));
        assertEquals(1, cyclesToLand(16_777_216, CWIN_DEFAULT, CWIN_STEP, CWIN_DEFAULT));
        assertEquals(1, cyclesToLand(2, HANDLER_DEFAULT, 1, HANDLER_DEFAULT));
    }

    /**
     * <p>A move no larger than the ramp is answered with the distance itself, so a
     * parameter correcting a small divergence is not made to move further than it asked.
     */
    @Test
    public void aSmallCorrectionMovesExactlyThatFar() {
        assertEquals(1, Tuner.recoveryStep(100, 99, 1, 500));
        assertEquals(2, Tuner.recoveryStep(100, 98, 1, 500));
        assertEquals(4, Tuner.recoveryStep(100, 96, 2, 500));
        assertEquals(20, Tuner.recoveryStep(100, 80, 10, 500));
    }

    /**
     * <p>The measured send-window jump: 32,768 bytes asked for 2,129,920, and one cycle
     * delivered a 65x change because the parameter's 512KB step outran the value it was
     * moving. A cycle may now move at most twice the running value, so the window
     * doubles toward its target instead of teleporting.
     */
    @Test
    public void oneCycleNeverTeleportsATransportWindow() {
        int move = Tuner.recoveryStep(32_768, 2_129_920, CWIN_STEP, CWIN_DEFAULT);
        assertTrue("moved " + move + " from 32768", move <= 2 * 32_768);
        int down = Tuner.recoveryStep(16_777_216, 32_768, CWIN_STEP, CWIN_DEFAULT);
        assertTrue("moved " + down + " from 16777216", down <= 16_777_216 / 2);
    }

    /**
     * <p>The ramp still reaches across a band: the send window crosses from its floor
     * to multi-megabyte in tens of 15s cycles, and the retransmit ceiling across its
     * 57 seconds of range in a handful, so bounding the jump does not restore the
     * 31-minute walk this rule replaced.
     */
    @Test
    public void aBoundedRampStillConvergesQuickly() {
        int cwin = cyclesToLand(32_768, 2_129_920, CWIN_STEP, CWIN_DEFAULT);
        assertTrue("cycles " + cwin, cwin <= 30);
        int rto = cyclesToLand(60_000, 3_000, 1000, 15_000);
        assertTrue("cycles " + rto, rto <= 10);
        int handler = cyclesToLand(HANDLER_CURRENT, HANDLER_TARGET, 1, HANDLER_DEFAULT);
        assertTrue("cycles " + handler, handler <= 2);
    }

    /**
     * <p>The bound is relative to the running value, so the same distance is crossed in
     * different absolute steps by direction - a 16MB window sheds megabytes a cycle and
     * a 32KB one gains kilobytes - and what stays equal is the ratio: no cycle moves the
     * value by more than a factor of three either way.
     */
    @Test
    public void theBoundIsProportionalInBothDirections() {
        int down = Tuner.recoveryStep(60_000, 3_000, 1000, 15_000);
        int up = Tuner.recoveryStep(3_000, 60_000, 1000, 15_000);
        assertTrue("down " + down + " of 60000", down <= 60_000 / 2);
        assertTrue("up " + up + " from 3000", up <= 2 * 3_000);
        assertEquals(Tuner.recoveryStep(2006, 1756, 1, HANDLER_DEFAULT),
                     Tuner.recoveryStep(1756, 2006, 1, HANDLER_DEFAULT));
    }

    /**
     * <p>A step of zero or less is a construction slip, not a licence to stop moving:
     * it counts as one, so a recovery cycle always advances and the walk still lands.
     */
    @Test
    public void aZeroStepStillMoves() {
        assertEquals(25, Tuner.recoveryStep(100, 50, 0, 500));
        assertEquals(25, Tuner.recoveryStep(100, 50, -7, 500));
        assertTrue("cycles " + cyclesToLand(100, 50, 0, 500),
                   cyclesToLand(100, 50, 0, 500) <= 5);
    }

    /**
     * <p>A walk converges without overshooting: every cycle clamps to the target the way
     * {@code applyTarget()} does, so the value stops on the target rather than
     * oscillating across it, whatever the step or the default.
     */
    @Test
    public void aWalkNeverOvershootsItsTarget() {
        assertConverges(2006, 1756, 1, HANDLER_DEFAULT);
        assertConverges(60_000, 3_000, 1000, 15_000);
        assertConverges(3_000, 67_320, 1000, 15_000);
        assertConverges(32_768, 2_129_920, CWIN_STEP, CWIN_DEFAULT);
        assertConverges(100, 97, 1, 500);
        assertConverges(100, 99, 1, 500);
    }

    /**
     * <p>Walks one value to its target and fails if any step passes the target or moves
     * away from it.
     *
     * @param current the value to start from
     * @param target the value the policy asked for
     * @param step the parameter's tuning step
     * @param defaultValue the value the parameter ships with
     */
    private static void assertConverges(int current, int target, int step,
                                        int defaultValue) {
        int dir = Integer.signum(target - current);
        int previous = current;
        int cycles = 0;
        while (current != target && cycles < 10_000) {
            int move = Tuner.recoveryStep(current, target, step, defaultValue);
            current = target < current ? Math.max(target, current - move)
                                       : Math.min(target, current + move);
            assertEquals("overshot " + target + " from " + previous,
                         dir, Integer.signum(current - previous));
            previous = current;
            cycles++;
        }
        assertEquals("never reached " + target, target, current);
    }

    /**
     * <p>Walks a value to its target the way {@code applyTarget()} does and counts the
     * cycles, which is the number of log rows the walk used to write.
     *
     * @param current the value to start from
     * @param target the value the policy asked for
     * @param step the parameter's tuning step
     * @param defaultValue the value the parameter ships with
     * @return the cycles needed to reach the target
     */
    private static int cyclesToLand(int current, int target, int step, int defaultValue) {
        int cycles = 0;
        while (current != target && cycles < 10_000) {
            int move = Tuner.recoveryStep(current, target, step, defaultValue);
            current = target < current ? Math.max(target, current - move)
                                       : Math.min(target, current + move);
            cycles++;
        }
        assertEquals("never reached " + target, target, current);
        return cycles;
    }
}
