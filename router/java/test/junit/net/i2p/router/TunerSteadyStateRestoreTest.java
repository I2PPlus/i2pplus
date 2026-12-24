package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the rule that lets a load-driven parameter walk back to its default.
 * <p>Two SSU parameters lower themselves under a send backlog and restore
 * themselves once it clears, and both restore branches also required the router to
 * have few peers. A peer count over that bar is not a load signal but the ordinary
 * state of a busy router, so once a transient backlog had walked either value to its
 * floor nothing could bring it back: the backlog cleared, the lowering branches
 * stopped firing, and the parameter sat at the floor for the rest of the process's
 * life - an SSU message lifetime of seconds on a router whose send backlog measured
 * zero.
 *
 * @since 0.9.72+
 */
public class TunerSteadyStateRestoreTest {

    /** <p>The floor an SSU parameter walks to under a send backlog. */
    private static final int FLOOR = 5000;

    /** <p>The factory default the parameter returns to once the load clears. */
    private static final int DEFAULT = 60000;

    /**
     * <p>Runs the restore rule; the fixtures are per test.
     */
    public TunerSteadyStateRestoreTest() {}

    /**
     * <p>A router that is merely busy, with no backlog to justify the reduced value,
     * walks back toward the default. This is the case the old gate dropped.
     */
    @Test
    public void testABusyRouterWithNoBacklogWalksBack() {
        assertTrue(Tuner.canWalkBackToDefault(false, FLOOR, DEFAULT));
    }

    /**
     * <p>While the load that justified the reduction still holds, the reduced value
     * stays - a walk back must not undo a decision the network still needs.
     */
    @Test
    public void testLoadHoldsTheReducedValue() {
        assertFalse(Tuner.canWalkBackToDefault(true, FLOOR, DEFAULT));
    }

    /**
     * <p>Nothing walks when the value is already at or above the default, so the
     * helper cannot push a parameter past the default it is meant to return to.
     */
    @Test
    public void testNothingWalksAtOrAboveTheDefault() {
        assertFalse(Tuner.canWalkBackToDefault(false, DEFAULT, DEFAULT));
        assertFalse(Tuner.canWalkBackToDefault(false, DEFAULT + 5000, DEFAULT));
    }

    /**
     * <p>A parameter whose default sits on its own floor has nothing to restore, even
     * with no load - the helper walks back to the default and no further.
     */
    @Test
    public void testAFloorDefaultHasNothingToRestore() {
        assertFalse(Tuner.canWalkBackToDefault(false, FLOOR, FLOOR));
    }
}
