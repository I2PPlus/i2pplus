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
 * A recovery move now goes to its target in the cycle the policy asked for. These
 * tests pin that, pin that the move never overshoots once the caller clamps it, and
 * pin that a move inside twice the step is left exactly as it was, so the small
 * parameters the Tuner mostly tunes are unchanged.
 *
 * @since 0.9.72+
 */
public class TunerRecoveryStepTest {

    /** <p>The handler-ceiling case measured live: 250 away, step 1. */
    private static final int HANDLER_CURRENT = 2006;
    private static final int HANDLER_TARGET = 1756;

    /** <p>Runs the step rule; it holds no state. */
    public TunerRecoveryStepTest() {}

    /**
     * <p>The measured case: a 250-thread reclaim at step 1 used to take 125 cycles
     * and write 125 log rows. The policy asked for 1756, so 1756 is what the next
     * cycle holds.
     */
    @Test
    public void aLargeReclaimLandsInTheCycleItWasAskedFor() {
        assertEquals(1, cyclesToLand(HANDLER_CURRENT, HANDLER_TARGET, 1));
    }

    /**
     * <p>The same across the band sizes the Tuner actually moves: the retransmit
     * ceiling walking 57 seconds of range, the send window walking 16 million, the
     * search budget walking 15s, a thread ceiling walking 250.
     */
    @Test
    public void everyRecoveryLandsInTheCycleItWasAskedFor() {
        int[][] cases = {
            {60_000, 3_000, 1000},      // udp.peer.maxRTO, measured sawtooth
            {3_000, 67_320, 1000},      // the same param walking back up
            {16_777_216, 32_768, 1},    // udp.peer.maxSendWindow
            {HANDLER_CURRENT, HANDLER_TARGET, 1},
            {30_000, 15_000, 1000},     // netdb.maxSearchTime
        };
        for (int[] c : cases) {
            assertEquals(c[0] + " -> " + c[1], 1, cyclesToLand(c[0], c[1], c[2]));
        }
    }

    /**
     * <p>A move no larger than twice the step is answered with twice the step, as
     * before, so a parameter that corrects a step at a time does not start jumping
     * further than it did.
     */
    @Test
    public void aMoveInsideTwiceTheStepKeepsTheOldSize() {
        assertEquals(2, Tuner.recoveryStep(100, 99, 1));
        assertEquals(2, Tuner.recoveryStep(100, 98, 1));
        assertEquals(4, Tuner.recoveryStep(100, 96, 2));
        assertEquals(20, Tuner.recoveryStep(100, 80, 10));
    }

    /**
     * <p>A move larger than twice the step is answered in full - that is the whole
     * change - and never with less than twice the step.
     */
    @Test
    public void aMovePastTwiceTheStepIsAnsweredInFull() {
        assertEquals(5, Tuner.recoveryStep(100, 95, 2));
        assertEquals(250, Tuner.recoveryStep(HANDLER_CURRENT, HANDLER_TARGET, 1));
        assertEquals(57_000, Tuner.recoveryStep(60_000, 3_000, 1000));
        for (int step = 1; step <= 4096; step *= 2) {
            int moved = Tuner.recoveryStep(100_000, 100_000 - step, step);
            assertTrue("step " + step + " moved " + moved, moved >= step * 2);
        }
    }

    /**
     * <p>The rule is symmetric: reclaiming and growing are bounded the same way, so
     * the two halves of the policy stay proportional to each other.
     */
    @Test
    public void theRuleIsSymmetric() {
        assertEquals(Tuner.recoveryStep(2006, 1756, 1), Tuner.recoveryStep(1756, 2006, 1));
        assertEquals(Tuner.recoveryStep(60_000, 3_000, 1000),
                     Tuner.recoveryStep(3_000, 60_000, 1000));
    }

    /**
     * <p>A step of zero or less is a construction slip, not a licence to stop
     * moving: it counts as one, so a recovery cycle always advances.
     */
    @Test
    public void aZeroStepStillMoves() {
        assertEquals(50, Tuner.recoveryStep(100, 50, 0));
        assertEquals(50, Tuner.recoveryStep(100, 50, -7));
        assertEquals(1, cyclesToLand(100, 50, 0));
    }

    /**
     * <p>A walk converges without overshooting: every cycle clamps to the target
     * the way {@code applyTarget()} does, so the value stops on the target rather
     * than oscillating across it, whatever the step.
     */
    @Test
    public void aWalkNeverOvershootsItsTarget() {
        assertConverges(2006, 1756, 1);
        assertConverges(60_000, 3_000, 1000);
        assertConverges(3_000, 67_320, 1000);
        assertConverges(100, 97, 1);
        assertConverges(100, 99, 1);
    }

    /**
     * <p>Walks one value to its target and fails if any step passes the target or
     * moves away from it.
     *
     * @param current the value to start from
     * @param target the value the policy asked for
     * @param step the parameter's tuning step
     */
    private static void assertConverges(int current, int target, int step) {
        int dir = Integer.signum(target - current);
        int previous = current;
        int cycles = 0;
        while (current != target && cycles < 10_000) {
            int move = Tuner.recoveryStep(current, target, step);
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
     * <p>Walks a value to its target the way {@code applyTarget()} does and counts
     * the cycles, which is the number of log rows the walk used to write.
     *
     * @param current the value to start from
     * @param target the value the policy asked for
     * @param step the parameter's tuning step
     * @return the cycles needed to reach the target
     */
    private static int cyclesToLand(int current, int target, int step) {
        int cycles = 0;
        while (current != target && cycles < 10_000) {
            int move = Tuner.recoveryStep(current, target, step);
            current = target < current ? Math.max(target, current - move)
                                       : Math.min(target, current + move);
            cycles++;
        }
        assertEquals("never reached " + target, target, current);
        return cycles;
    }
}
