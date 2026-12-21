package net.i2p.router;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests the per-cycle intent count behind the pinned-parameter row,
 * {@link Tuner.BaseParam#getPushedCycles} and its decision helper
 * {@link Tuner.BaseParam#heldAskDirection}.
 *
 * <p>A parameter sitting on a range bound is either content there or being driven
 * there, and the row tells an operator which by counting the cycles that asked to
 * move and were held. The count used to be taken at the range clamp, asking whether
 * a target landed outside {@code [min, max]} - and that measured almost nothing.
 * Most rules clamp their own arithmetic with {@code Math.max(min, ...)} before
 * returning, so the band never saw a request past it, and the two brakes that
 * actually held the values on a live router, a paired parameter and the dead band,
 * sit after that clamp. Measured over 20 minutes, one parameter reported the band
 * clamp once while the same rule was held by its pair 172 times.
 *
 * <p>The count is therefore taken at the end of the cycle: asked for something
 * other than the running value, ended the cycle on the running value.
 *
 * @since 0.9.72+
 */
public class TunerHeldAskCyclesTest {

    /** <p>Band the test parameter is tuned inside.</p> */
    private static final int FLOOR = 1000;
    /** <p>See {@link #FLOOR}. */
    private static final int CEILING = 10000;
    /** <p>Per-cycle tuning step, also the smallest move the dead band allows.</p> */
    private static final int STEP = 500;
    /** <p>A value comfortably inside the band.</p> */
    private static final int MID = 5000;

    /** <p>A context real enough to build a parameter against.</p> */
    private static RouterContext _ctx;

    /**
     * <p>A parameter needs a live context for its stat reads and its autotune file,
     * so these tests use the real thing rather than a mock.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A parameter whose rule asks for whatever the case names, so a held cycle is
     * held by the brake under test and not by a rule of its own.
     */
    private static class AskParam extends Tuner.BaseParam {

        /** <p>Every value pushed into the subsystem, in order.</p> */
        final List<Integer> _applied = new ArrayList<>();

        /** <p>The value the subsystem currently holds.</p> */
        int _current;

        /** <p>What the next cycle's {@code computeTarget()} asks for.</p> */
        int _ask;

        /**
         * @param ctx the router context the parameter reads through
         * @param config the autotune file holding this parameter's state
         * @param name the parameter's property key, distinct per test so one
         *             test's persisted value cannot decide another's
         */
        AskParam(RouterContext ctx, Tuner.AutotuneConfig config, String name) {
            super(name, "test param", "Test", FLOOR, CEILING, STEP, "held.ask.test.stat",
                  ctx, config, MID);
            _autoTuning = true;
            _current = MID;
            _ask = MID;
        }

        @Override
        protected void applyValue(int value) {
            _applied.add(Integer.valueOf(value));
            _current = value;
        }

        @Override
        protected int getRuntimeValue() {
            return _current;
        }

        @Override
        protected double getObservedStat(RouterContext ctx) {
            return 42;
        }

        @Override
        protected int computeTarget(double observed) {
            return _ask;
        }
    }

    /**
     * <p>Builds a parameter that has settled on the mid value, so the first counted
     * cycle starts from a known value with no pending reversal.
     * <p>The first tick is spent restoring whatever autotune.config holds for the
     * name instead of tuning, so it is burned here: otherwise the restore, not the
     * ask under test, is what moves the value on the cycle being counted.
     *
     * @param ctx the router context to build against
     * @param name the parameter's property key
     * @return a parameter holding {@link #MID} with no counted cycle behind it
     */
    private static AskParam param(RouterContext ctx, String name) {
        AskParam param = new AskParam(ctx, new Tuner.AutotuneConfig(ctx), name);
        param.update();
        param._current = MID;
        param._ask = MID;
        return param;
    }

    // ----- the decision helper -----

    /**
     * <p>The helper in isolation: a cycle that moved is not pressure, a cycle that
     * asked for the value it already has is not pressure, and a held cycle is
     * pressure in the direction it asked for.
     */
    @Test
    public void onlyAHeldAskOfAnotherValueCounts() {
        assertEquals(-1, Tuner.BaseParam.heldAskDirection(4000, 5000, false));
        assertEquals(1, Tuner.BaseParam.heldAskDirection(6000, 5000, false));
        assertEquals(0, Tuner.BaseParam.heldAskDirection(6000, 5000, true));
        assertEquals(0, Tuner.BaseParam.heldAskDirection(5000, 5000, false));
    }

    // ----- the cycle, end to end -----

    /**
     * <p>A rule asking below the band floor while the value sits on it: the band is
     * what stops the move, and that is the case the old clamp-time count did see.
     * It counts downward only - the ceiling side stays clean.
     */
    @Test
    public void aFloorThatStopsAMoveIsCountedAsPressureDownward() {
        AskParam param = param(_ctx, "held.ask.floor");
        param._current = FLOOR;
        param._ask = FLOOR - STEP * 3;
        param.update();
        assertEquals(1, param.getPushedCycles(true));
        assertEquals(0, param.getPushedCycles(false));
        assertEquals("the value stayed on the floor", FLOOR, param._current);
    }

    /**
     * <p>The case the old count was blind to. A dead-band hold happens after the
     * range clamp, so a parameter held there reported nothing at all while its rule
     * asked on every pass - the shape measured 172 times in 20 minutes on a live
     * router. A held ask upward counts upward, and one downward counts downward.
     */
    @Test
    public void aDeadBandHoldIsCountedInTheDirectionItAsked() {
        AskParam param = param(_ctx, "held.ask.deadband");
        param._deadbandPct = 10;
        param._ask = MID + 400;
        param.update();
        assertEquals(1, param.getPushedCycles(false));
        assertEquals(0, param.getPushedCycles(true));

        param._ask = MID - 400;
        param.update();
        assertEquals(1, param.getPushedCycles(true));
        assertEquals("the upward count is not charged for a downward ask", 1,
                     param.getPushedCycles(false));
        assertEquals("the value stayed inside the dead band", MID, param._current);
    }

    /**
     * <p>A cycle that gets its move is not pressure, and a cycle that asks for the
     * value it already holds is not pressure either - a parameter content at a bound
     * reports 0, which is what separates it from a driven one.
     */
    @Test
    public void aMoveOrNoAskIsNotPressure() {
        AskParam moved = param(_ctx, "held.ask.moved");
        moved._ask = MID + STEP * 4;
        moved.update();
        assertEquals("the move landed: " + moved._applied, MID + STEP * 4,
                     moved._current);
        assertEquals(0, moved.getPushedCycles(true));
        assertEquals(0, moved.getPushedCycles(false));

        AskParam content = param(_ctx, "held.ask.content");
        for (int cycle = 0; cycle < 3; cycle++) {
            content.update();
        }
        assertEquals(0, content.getPushedCycles(true));
        assertEquals(0, content.getPushedCycles(false));
    }

    /**
     * <p>The count accumulates over cycles rather than resetting, because the point
     * of it is a rate: one held ask in a hundred is a rule that mostly agrees with
     * the bound, one every cycle is a condition that never turns off.
     */
    @Test
    public void heldCyclesAccumulate() {
        AskParam param = param(_ctx, "held.ask.accumulate");
        param._current = FLOOR;
        param._ask = FLOOR - 1;
        for (int cycle = 0; cycle < 5; cycle++) {
            param.update();
        }
        assertEquals(5, param.getPushedCycles(true));
    }
}
