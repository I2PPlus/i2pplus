package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Every branch of the send-window ladder names itself, and the name fits the row it
 * is printed on.
 *
 * <p>{@code i2p.udp.peer.maxSendWindow} was rewritten 42 times in 46 minutes, swinging
 * between its 131,072-byte default and 2,228,224 bytes, and the change row carried no
 * reason at all. Four of the ladder's branches raise the window and three lower it, and
 * all seven printed the same pair of numbers, so the log could not say which of them was
 * running - which is how a round of tuning had to reconstruct the cause from the values
 * after the fact.
 *
 * <p>The label rides after the arrow on a prefix this parameter writes at 81 characters
 * for its widest value pair, so the second test pins the width: a label that does not
 * fit is a log line wrapped in the middle of a value.
 *
 * @since 0.9.72+
 */
public class TunerSendWindowBranchTest {

    private static final int MIN = 64 * 1024, MAX = 4 * 1024 * 1024, STEP = 64 * 1024;
    private static final int DEFAULT = 128 * 1024;
    private static final int IDLE_FLOOR = Math.max(DEFAULT, MIN);
    private static final int BASE = 512 * 1024;

    /**
     * <p>Runs the ladder; it holds no state.
     */
    public TunerSendWindowBranchTest() {
    }

    /**
     * <p>The widest prefix the row can carry: both values at their maximum width, plus
     * the default and the arrow.
     */
    private static final String ROW_PREFIX =
        "Changing i2p.udp.peer.maxSendWindow from 4194304 to 3571712 (default: 131072) -> ";

    /**
     * <p>Runs the ladder with everything healthy and only the named signal set.
     *
     * @param current the CWIN being adjusted, in bytes
     * @param observed the {@code udp.avgSendWindow} usage in bytes, also fed to the
     *                 collapse check; NaN means no data
     * @return the branch that answered
     */
    private static String branch(int current, double observed) {
        return Tuner.sendWindowDecision(current, MIN, MAX, STEP, IDLE_FLOOR,
                                        observed, 0.0, 0.2,
                                        0.0, 0.0, observed,
                                        0.0, 0.0, 0.0).branch;
    }

    /**
     * <p>Each branch of the ladder is named, so the change row can say which one fired
     * instead of leaving the reader to re-derive it from the readings.
     */
    @Test
    public void everyBranchNamesItself() {
        assertEquals(Tuner.WINDOW_BRANCH_MEMORY,
                     Tuner.sendWindowDecision(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                              0.0, 0.0, 0.9,
                                              0.0, 0.0, 0.0,
                                              0.0, 0.0, 0.0).branch);
        assertEquals(Tuner.WINDOW_BRANCH_STREAMING_LOSS,
                     Tuner.sendWindowDecision(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                              0.0, 0.0, 0.2,
                                              0.0, 0.0, 0.0,
                                              0.75, 0.0, 0.0).branch);
        assertEquals(Tuner.WINDOW_BRANCH_MTU_SHRINK,
                     Tuner.sendWindowDecision(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                              0.0, 0.0, 0.2,
                                              0.0, 0.0, 0.0,
                                              0.0, 3.0, 7.0).branch);
        assertEquals(Tuner.WINDOW_BRANCH_COLLAPSE,
                     Tuner.sendWindowDecision(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                              10000.0, 0.0, 0.2,
                                              1.0, 0.0, 4000.0,
                                              0.0, 0.0, 0.0).branch);
        double used = BASE * 0.8;
        assertEquals(Tuner.WINDOW_BRANCH_SATURATED, branch(BASE, used));
        assertEquals(Tuner.WINDOW_BRANCH_CLEAN_PATH, branch(BASE, BASE * 0.5));
        assertEquals(Tuner.WINDOW_BRANCH_IDLE, branch(BASE, BASE * 0.1));
        assertEquals(Tuner.WINDOW_BRANCH_BELOW_FLOOR, branch(MIN, MIN * 0.2));
    }

    /**
     * <p>A pass that asked for nothing is named too, so a caller cannot read an empty
     * reason as a bug in the row. Nothing fires when the window is already at the
     * anti-ratchet floor and usage is low: the shrink is floored there and the pre-ramp
     * is gated off by the low usage.
     */
    @Test
    public void aPassThatAskedForNothingSaysSo() {
        assertEquals(Tuner.WINDOW_BRANCH_NONE, branch(IDLE_FLOOR, IDLE_FLOOR * 0.1));
    }

    /**
     * <p>The branch label rides on the change row after the arrow, beside a prefix this
     * parameter writes at 81 characters for its widest value pair, so no label may be
     * long enough to push the emitted line past the house limit.
     */
    @Test
    public void everyBranchLabelFitsTheChangeRow() {
        String[] labels = {Tuner.WINDOW_BRANCH_MEMORY, Tuner.WINDOW_BRANCH_STREAMING_LOSS,
                           Tuner.WINDOW_BRANCH_MTU_SHRINK, Tuner.WINDOW_BRANCH_COLLAPSE,
                           Tuner.WINDOW_BRANCH_SATURATED, Tuner.WINDOW_BRANCH_BELOW_FLOOR,
                           Tuner.WINDOW_BRANCH_CLEAN_PATH, Tuner.WINDOW_BRANCH_IDLE,
                           Tuner.WINDOW_BRANCH_NONE};
        for (String label : labels) {
            org.junit.Assert.assertTrue(label + " with prefix is " + (ROW_PREFIX + label).length(),
                                        (ROW_PREFIX + label).length() <= 100);
        }
    }

    /**
     * <p>The value-only wrapper and the ladder are the same decision: a caller that
     * does not need the branch must not get a different window.
     */
    @Test
    public void theWrapperAndTheLadderAgree() {
        int target = Tuner.sendWindowTarget(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                            BASE * 0.8, 0.0, 0.2,
                                            0.0, 0.0, BASE * 0.8,
                                            0.0, 0.0, 0.0);
        Tuner.WindowDecision decision =
            Tuner.sendWindowDecision(BASE, MIN, MAX, STEP, IDLE_FLOOR,
                                     BASE * 0.8, 0.0, 0.2,
                                     0.0, 0.0, BASE * 0.8,
                                     0.0, 0.0, 0.0);
        assertEquals(target, decision.value);
        assertEquals(Tuner.WINDOW_BRANCH_SATURATED, decision.branch);
    }
}
