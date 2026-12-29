package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A clamp that heals an out-of-band runtime value is told apart from a ladder
 * pushing past a bound.
 *
 * <p>Both write a row beginning "Clamped target", and the first kind is not a range
 * defect at all: the value the router started from was outside the band before any
 * pass ran. Measured live, one boot wrote five of these - an operator's
 * {@code netdb.searchLimit=11} against a 16-40 band, a divisor the dispatcher derives
 * above its deliberate cap, a resend delay the stack ships below its floor, a spare
 * buffer sized under its floor, and a concurrency cap persisted under a floor scaled
 * from cores - and every one of them read as though the band were the thing at fault.
 *
 * @since 0.9.72+
 */
public class TunerClampHealDecisionTest {

    /**
     * <p>Runs the decision; it is static and pure, so the instance holds no state.
     */
    public TunerClampHealDecisionTest() {
    }

    /** <p>The live NetDb candidate-count band's floor, in peers per search. */
    private static final int SEARCH_FLOOR = 16;

    /** <p>The same band's ceiling, in peers per search. */
    private static final int SEARCH_CEILING = 40;

    /**
     * <p>A value an operator left below the floor is an input the band heals, and the
     * boundary itself is inside the band.
     */
    @Test
    public void aValueBelowTheFloorIsAHealedInput() {
        assertTrue(Tuner.BaseParam.outOfBandRuntimeValue(11, SEARCH_FLOOR, SEARCH_CEILING));
        assertTrue(Tuner.BaseParam.outOfBandRuntimeValue(SEARCH_FLOOR - 1,
                                                         SEARCH_FLOOR, SEARCH_CEILING));
        assertFalse(Tuner.BaseParam.outOfBandRuntimeValue(SEARCH_FLOOR,
                                                          SEARCH_FLOOR, SEARCH_CEILING));
    }

    /**
     * <p>A value above the ceiling is healed the same way - the deliberate per-tunnel
     * divisor the dispatcher derives, for instance.
     */
    @Test
    public void aValueAboveTheCeilingIsAHealedInput() {
        assertTrue(Tuner.BaseParam.outOfBandRuntimeValue(100, 2, 40));
        assertFalse(Tuner.BaseParam.outOfBandRuntimeValue(40, 2, 40));
    }

    /**
     * <p>A value inside the band is not a healed input, however far it sits from the
     * default: that is the ladder's own doing, and the row naming the target it asked
     * for is the right one to write.
     */
    @Test
    public void aValueInsideTheBandIsNotAHealedInput() {
        assertFalse(Tuner.BaseParam.outOfBandRuntimeValue(28, SEARCH_FLOOR, SEARCH_CEILING));
        assertFalse(Tuner.BaseParam.outOfBandRuntimeValue(SEARCH_CEILING,
                                                          SEARCH_FLOOR, SEARCH_CEILING));
    }
}
