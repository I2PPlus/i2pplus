package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A build handler pool that has not started is not a mismatch to reconcile.
 *
 * <p>The parameter reads two counts: the thread count the manager holds, and the
 * threads running now. Before {@code startup()} has created them - and after shutdown
 * has cleared them - the running count is zero while the held count is what the
 * operator configured, and the old code read that as a disagreement. Measured at boot:
 * one pass reconciled a stored 4 down to 0, the floor rule then wrote 2, and 30s later
 * the started pool wrote 4 back - three WARN rows, two writes that answered nothing,
 * and a thread count changed under the operator who set it.
 *
 * @since 0.9.72+
 */
public class TunerBuildHandlerCountDecisionTest {

    /**
     * <p>Runs the decisions; they are static and pure, so the instance holds no state.
     */
    public TunerBuildHandlerCountDecisionTest() {
    }

    /** <p>The thread count the live router held at boot, from its own config. */
    private static final int STORED = 4;

    /**
     * <p>An empty handler pool is the state before the threads are created, not a
     * disagreement with the count that was asked for.
     */
    @Test
    public void anUnstartedPoolIsNotAMismatch() {
        assertFalse(Tuner.handlerCountDisagrees(STORED, 0));
        assertFalse(Tuner.handlerPoolIsRunning(0));
    }

    /**
     * <p>Once the pool is running, a count that differs from the held one is a real
     * mismatch, and a count that matches is not.
     */
    @Test
    public void aRunningPoolThatDiffersIsAMismatch() {
        assertTrue(Tuner.handlerCountDisagrees(2, STORED));
        assertTrue(Tuner.handlerCountDisagrees(STORED, 3));
        assertFalse(Tuner.handlerCountDisagrees(STORED, STORED));
    }

    /**
     * <p>The boot sequence the live router wrote: held 4 against an empty pool, then
     * the pool starts with 4. Neither step is a mismatch, so neither writes a row or
     * changes the count.
     */
    @Test
    public void theBootSequenceWritesNoMismatch() {
        assertFalse("empty pool against the configured count",
                    Tuner.handlerCountDisagrees(STORED, 0));
        assertFalse("the pool started with the configured count",
                    Tuner.handlerCountDisagrees(STORED, STORED));
        assertTrue("a pool resized while running",
                   Tuner.handlerCountDisagrees(STORED, STORED + 1));
    }

    /**
     * <p>The floor rule needs a running pool to resize, and a running pool of one
     * thread still needs it.
     */
    @Test
    public void theFloorRuleAppliesOnlyToARunningPool() {
        assertFalse(Tuner.handlerPoolIsRunning(0));
        assertTrue(Tuner.handlerPoolIsRunning(1));
        assertTrue(Tuner.handlerPoolIsRunning(STORED));
    }
}
