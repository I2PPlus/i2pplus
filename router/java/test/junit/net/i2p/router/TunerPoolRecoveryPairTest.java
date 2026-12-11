package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the coupling between the two halves of the pool recovery pair - the
 * consecutive-failure count that starts a cool-off and the cool-off itself.
 * <p>Each half hill-climbs on the same build success rate and each moves in its
 * punishing direction when builds look weak: the count falls, the cool lengthens.
 * Read alone each is reasonable; read together a pool that gives up after five
 * failures and is then cooled for a full build round is out of the race exactly as
 * long as a tolerant pool would have been, and neither ladder has a reason to move
 * once it is there. Measured on a live router the pair sat at that corner - count
 * 5 of a 5-20 range, cool 15,000ms of a 1,000-15,000 range - with the build rate at
 * 65.6% holding both, and the symptom was an eepget run of attempts that
 * transferred nothing between each partial transfer.
 *
 * @since 0.9.72+
 */
public class TunerPoolRecoveryPairTest {

    /** <p>The shipped floor for the consecutive-failure count. */
    private static final int FLOOR = 5;
    /** <p>The ceiling for the pool cool-off, one build round. */
    private static final int COOL_CEILING_MS = Tuner.POOL_BACKOFF_CEILING_MS;

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerPoolRecoveryPairTest() {
    }

    /**
     * <p>The measured live state is the corner: the count at its floor and the cool
     * at its ceiling.
     */
    @Test
    public void theMeasuredLiveStateIsTheCorner() {
        assertTrue(Tuner.poolRecoveryPairAtCorner(5, FLOOR, 15_000, COOL_CEILING_MS));
    }

    /** <p>A count one step above its floor is not the corner - the pair has room. */
    @Test
    public void aCountAboveTheFloorIsNotTheCorner() {
        assertFalse(Tuner.poolRecoveryPairAtCorner(FLOOR + 2, FLOOR, 15_000, COOL_CEILING_MS));
    }

    /** <p>A short cool is not the corner however sensitive the count is. */
    @Test
    public void aShortCoolIsNotTheCorner() {
        assertFalse(Tuner.poolRecoveryPairAtCorner(FLOOR, FLOOR, 1_000, COOL_CEILING_MS));
    }

    /**
     * <p>The boundary is half the ceiling: the ceiling is itself one build round, so
     * half of it is already long enough to cost a pool a pass of the tuning cycle.
     */
    @Test
    public void theCoolBoundaryIsHalfTheCeiling() {
        assertTrue(Tuner.poolRecoveryPairAtCorner(FLOOR, FLOOR, COOL_CEILING_MS / 2, COOL_CEILING_MS));
        assertFalse(Tuner.poolRecoveryPairAtCorner(FLOOR, FLOOR, COOL_CEILING_MS / 2 - 1, COOL_CEILING_MS));
    }

    /**
     * <p>The escape has to be reachable: the count's range must be wide enough above
     * its floor that walking tolerance up actually leaves the corner.
     */
    @Test
    public void theCountRangeLeavesTheCorner() {
        assertTrue(Tuner.POOL_FAILURE_THRESHOLD_FLOOR + 1 < Tuner.POOL_FAILURE_THRESHOLD_CEILING);
        assertFalse(Tuner.poolRecoveryPairAtCorner(Tuner.POOL_FAILURE_THRESHOLD_FLOOR + 2,
                                                  Tuner.POOL_FAILURE_THRESHOLD_FLOOR,
                                                  COOL_CEILING_MS, COOL_CEILING_MS));
    }
}
