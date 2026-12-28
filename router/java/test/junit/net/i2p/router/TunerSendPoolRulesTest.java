package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two decisions that let the NTCP send pool come back down again.
 *
 * <p>The pool is sized from a utilization percentage the transport records only while
 * it is sending, so an idle router reads it as no data at all, and the branch that
 * grows the pool requires a number there. The branch that shrinks it required a
 * number from a second stat, {@code transport.expiredOnQueueLifetime}, which records a
 * reading only when a message was dropped for waiting too long - so a queue that
 * dropped nothing failed the test for a healthy queue, and the two guards together
 * left every branch false. Measured on a live router the pool sat at 12,288 slots,
 * 32 times the shipped 384, against a utilization of 0, and no cycle changed it.
 *
 * <p>The other half is how far the healthy branch may grow. Below the peer-scaled
 * target, growing absorbs a burst before the utilization signal can see it; at or
 * above the target nothing has asked for more, and a branch that grew anyway walked
 * the pool to its ceiling and never came back.
 *
 * @since 0.9.72+
 */
public class TunerSendPoolRulesTest {

    /**
     * <p>Runs the sizing cases; both helpers are pure, so the instance holds no state.
     */
    public TunerSendPoolRulesTest() {
    }

    /** <p>The band ceiling measured on the live router, the setter's own cap. */
    private static final int MAX = 12_288;

    /** <p>The change one cycle may make, in slots. */
    private static final int STEP = 384;

    /**
     * <p>Below the peer-scaled target the healthy branch grows, one step at a time and
     * no further than the target - the step is what keeps a single quiet cycle from
     * jumping the pool across its whole band.
     */
    @Test
    public void aPoolShortOfItsTargetGrowsByOneStep() {
        assertEquals(1_000 + STEP, Tuner.healthySendPoolTarget(1_000, 4_000, MAX, STEP));
        // and the step is what lands it exactly on the target, not past it
        assertEquals(4_000, Tuner.healthySendPoolTarget(3_900, 4_000, MAX, STEP));
    }

    /**
     * <p>At or above the peer-scaled target the healthy branch asks for nothing. This
     * is the ratchet: the live router's pool was already 70 times its target of 177
     * slots and the branch still returned {@code current + step}, so every quiet cycle
     * pushed it further up a band it had left hours earlier.
     */
    @Test
    public void aPoolAtItsTargetDoesNotGrow() {
        assertEquals(4_000, Tuner.healthySendPoolTarget(4_000, 4_000, MAX, STEP));
        // already past the target it holds the value - coming down is the shrink
        // branch's job, not this one's
        assertEquals(4_001, Tuner.healthySendPoolTarget(4_001, 4_000, MAX, STEP));
        // the measured live state: at the ceiling, far above the target, unchanged
        assertEquals(MAX, Tuner.healthySendPoolTarget(MAX, 177, MAX, STEP));
    }

    /**
     * <p>Growth never crosses the band ceiling, whatever the target says - a target
     * derived from a live peer count can outrun what the setter accepts.
     */
    @Test
    public void growthStaysInsideTheCeiling() {
        assertEquals(MAX, Tuner.healthySendPoolTarget(MAX - 10, 20_000, MAX, STEP));
        assertEquals(MAX, Tuner.healthySendPoolTarget(MAX, 20_000, MAX, STEP));
    }

    /**
     * <p>A degenerate band with one value in it grows nowhere, and a zero step cannot
     * move a value at all: both cases stay put rather than looping.
     */
    @Test
    public void aBandOfOneValueGrowsNowhere() {
        assertEquals(500, Tuner.healthySendPoolTarget(500, 900, 500, STEP));
        assertEquals(1_000, Tuner.healthySendPoolTarget(1_000, 4_000, MAX, 0));
    }

    /**
     * <p>No expiries is the healthy case, not an unknown one. The stat records a
     * reading only when a message was dropped for waiting too long, so requiring a
     * number before calling the queue healthy made the shrink path unreachable on
     * every router that was not dropping sends - which is every healthy one.
     */
    @Test
    public void aQueueThatDroppedNothingIsNotStalling() {
        assertTrue(Tuner.queueNotStalling(Double.NaN));
        assertTrue(Tuner.queueNotStalling(0));
        assertTrue(Tuner.queueNotStalling(999));
    }

    /**
     * <p>A queue whose messages wait a second or more before being sent is buffering
     * depth the pool is absorbing, and shrinking it then would add backpressure to a
     * transport that is already behind.
     */
    @Test
    public void aQueueThatHoldsMessagesIsStalling() {
        assertFalse(Tuner.queueNotStalling(1_000));
        assertFalse(Tuner.queueNotStalling(10_001));
    }

    /**
     * <p>The two helpers together have to leave a decision for every reading the
     * transport can produce: an idle router reports no utilization and no expiries, and
     * a pool frozen at its ceiling is the bug this pair exists to close.
     */
    @Test
    public void anIdleRouterStillHasAWayDown() {
        assertTrue(Tuner.queueNotStalling(Double.NaN));
        // the healthy branch cannot fire on no data, so the shrink branch owns this
        // state - and it now passes its guard
        assertEquals(12_288, Tuner.healthySendPoolTarget(12_288, 177, MAX, STEP));
    }
}
