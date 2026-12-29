package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Guards that a tuning band offers something to choose between.
 *
 * <p>The step is the quantum of every move the ladder makes and the increment the
 * console's tuning page offers an operator, so a band of five positions is a switch
 * rather than a range: the tuner either takes the whole step or does not move at all,
 * and a signal that wants a tenth of the span cannot be met. Measured on the live
 * router's stored ranges, {@code tunnel.build.firstHopCooldown} ran 60,000-180,000ms in
 * 30,000ms steps and {@code udp.peer.concurrentMaxMessages} ran 768-1,024 in steps of
 * 64 - five values each, a quarter of the span per move, on bands wide enough to be
 * worth tuning at all.
 *
 * <p>A band whose span is itself small is exempt: a multiplier of 1 to 4 has four
 * positions whatever its step. Every other band has to reach
 * {@link Tuner#MIN_BAND_POSITIONS} values, and no parameter in the tree needs a named
 * exemption today, so the rule is unconditional - a band that goes coarse fails the test
 * and the choice is to shrink the step or to make the band small on purpose.
 *
 * @since 0.9.72+
 */
public class TunerStepResolutionTest {

    /**
     * <p>Runs the band-resolution cases; the tuner is built once against an isolated
     * context and no case changes it.
     */
    public TunerStepResolutionTest() {
    }

    /** <p>The tuner under test, built once against an isolated context. */
    private static Tuner _tuner;

    /** <p>Accessor for the package-private band floor of a parameter. */
    private static Field _minField;

    /** <p>Accessor for the package-private band ceiling of a parameter. */
    private static Field _maxField;

    /** <p>Accessor for the package-private step of a parameter. */
    private static Field _stepField;

    /**
     * <p>Builds the tuner. A tuner needs a context to read its parameters' runtime
     * values, so without one every case here is skipped rather than passed.
     */
    @BeforeClass
    public static void setUp() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        try {
            _tuner = new Tuner(ctx);
            Class<?> base = Class.forName("net.i2p.router.Tuner$BaseParam");
            _minField = base.getDeclaredField("_min");
            _maxField = base.getDeclaredField("_max");
            _stepField = base.getDeclaredField("_step");
            for (Field f : new Field[] {_minField, _maxField, _stepField})
                f.setAccessible(true);
        } catch (ReflectiveOperationException re) {
            Assume.assumeNoException("Tuner parameters not reachable", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /**
     * <p>The tuner's registered parameters.
     *
     * @return one entry per registered parameter
     */
    @SuppressWarnings("unchecked")
    private static List<Tuner.TunableParam> params() {
        try {
            Field f = Tuner.class.getDeclaredField("_params");
            f.setAccessible(true);
            return (List<Tuner.TunableParam>) f.get(_tuner);
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner._params is not reachable", re);
        }
    }

    /**
     * <p>One parameter's band, as floor, ceiling and step.
     *
     * @param param the registered parameter
     * @return the three numbers that decide how the parameter can move
     */
    private static int[] bandOf(Tuner.TunableParam param) {
        try {
            return new int[] {_minField.getInt(param), _maxField.getInt(param),
                              _stepField.getInt(param)};
        } catch (IllegalAccessException ie) {
            throw new AssertionError("parameter band not readable", ie);
        }
    }

    /**
     * <p>No band with real span may stop at a handful of positions. The failure names the
     * parameter, its band and its step, because the fix is one number in that
     * parameter's constructor.
     */
    @Test
    public void everyWideBandOffersEnoughPositions() {
        List<String> coarse = new ArrayList<String>();
        for (Tuner.TunableParam param : params()) {
            int[] band = bandOf(param);
            if (Tuner.stepTooCoarse(band[0], band[1], band[2]))
                coarse.add(param.getName() + ' ' + band[0] + '-' + band[1] + " step " + band[2] +
                           " -> " + Tuner.bandPositions(band[0], band[1], band[2]) + " positions");
        }
        assertEquals("bands with too few positions: " + coarse, 0, coarse.size());
    }

    /**
     * <p>The position count is what the rule measures, so it is pinned: a wide band in
     * steps of a quarter of its span is five positions, and the same band in steps of a
     * twelfth is eleven.
     */
    @Test
    public void positionCountFollowsTheStep() {
        assertEquals(5, Tuner.bandPositions(60_000, 180_000, 30_000));
        assertEquals(11, Tuner.bandPositions(60_000, 180_000, 12_000));
        assertEquals(5, Tuner.bandPositions(768, 1_024, 64));
        assertEquals(9, Tuner.bandPositions(768, 1_024, 32));
    }

    /**
     * <p>The live coarse bands fail the rule, and the steps this change ships pass it.
     */
    @Test
    public void theLiveCoarseBandsAreFixed() {
        assertTrue(Tuner.stepTooCoarse(60_000, 180_000, 30_000));
        assertFalse(Tuner.stepTooCoarse(60_000, 180_000, 5_000));
        assertTrue(Tuner.stepTooCoarse(768, 1_024, 64));
        assertFalse(Tuner.stepTooCoarse(768, 1_024, 32));
    }

    /**
     * <p>A band whose whole span is a few values is sized by those values, not by a step:
     * a multiplier of 1 to 4 is not a band that needs more positions.
     */
    @Test
    public void aBandOfWholeMultipliersIsNotCoarse() {
        assertFalse(Tuner.stepTooCoarse(1, 4, 1));
        assertFalse(Tuner.stepTooCoarse(1, 3, 1));
        assertFalse(Tuner.stepTooCoarse(2, 8, 1));
    }

    /**
     * <p>A band with no span, and a step that cannot move, are not coarse - they are
     * fixed values, and the report has its own segments for a parameter that cannot
     * move.
     */
    @Test
    public void aBandThatCannotMoveIsNotCoarse() {
        assertFalse(Tuner.stepTooCoarse(64, 64, 1));
        assertFalse(Tuner.stepTooCoarse(100, 1_000, 0));
        assertFalse(Tuner.stepTooCoarse(100, 1_000, -5));
        assertFalse(Tuner.stepTooCoarse(1_000, 100, 50));
        assertEquals(1, Tuner.bandPositions(64, 64, 1));
        assertEquals(1, Tuner.bandPositions(100, 1_000, 0));
    }
}
