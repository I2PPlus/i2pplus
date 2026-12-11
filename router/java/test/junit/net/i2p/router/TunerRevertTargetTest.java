package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.List;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests that a Tuner parameter reverts to a value its own range can hold.
 * <p>A parameter's range is not fixed: it is recomputed from live conditions -
 * the bandwidth share a throttle is sized against, the ceiling another parameter
 * tuned to. A default that was inside the band when the parameter was written can
 * fall outside it later. Measured on a live router, {@code i2p.streaming.maxRTO}
 * carried a factory default of 8,000ms against a range of 1,000-2,511, because
 * the resend-delay parameter its ceiling derives from had tuned itself down to
 * 2,511. Writing the default anyway puts a value the range forbids into the
 * subsystem, and the next cycle's clamp pulls it back, so a degraded router
 * oscillates instead of settling.
 *
 * @since 0.9.72+
 */
public class TunerRevertTargetTest {

    /** <p>The range the live defect was measured under. */
    private static final int BAND_FLOOR = 1000;
    /** <p>See {@link #BAND_FLOOR}. */
    private static final int BAND_CEILING = 2511;
    /** <p>The code default that no longer fits, as measured on a live router. */
    private static final int OUT_OF_BAND_DEFAULT = 8000;

    /** <p>A context real enough to build a {@code SystemHealth} score from. */
    private static RouterContext _ctx;

    /**
     * <p>A health score is built from a live context's uptime and stats, so these
     * tests need the real thing rather than a mock.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A parameter shaped like the live case: a code default above its ceiling, a
     * runtime value inside the band, and a rule that would otherwise leave the
     * value where it is.
     */
    private static class OutOfBandParam extends Tuner.BaseParam {

        /** <p>Every value pushed into the subsystem, in order. */
        final List<Integer> _applied = new ArrayList<>();

        /** <p>The value the subsystem currently holds. */
        int _current;

        /**
         * @param ctx the router context the parameter reads through
         * @param config the autotune file holding this parameter's state
         * @param name the parameter's property key, distinct per test so one
         *             test's persisted value cannot decide another's
         */
        OutOfBandParam(RouterContext ctx, Tuner.AutotuneConfig config, String name) {
            super(name, "test param", "Test",
                  BAND_FLOOR, BAND_CEILING, 500, "revert.test.stat", ctx, config,
                  OUT_OF_BAND_DEFAULT);
            _autoTuning = true;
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
            return _current;
        }
    }

    /**
     * <p>A default inside its range reverts to the default itself - the clamp must
     * not become a way of never reaching the default.
     */
    @Test
    public void anInBandDefaultIsUsedAsIs() {
        assertEquals(2000, Tuner.BaseParam.revertTarget(2000, BAND_FLOOR, BAND_CEILING));
    }

    /** <p>A default above the ceiling reverts to the ceiling. */
    @Test
    public void aDefaultAboveTheCeilingRevertsToTheCeiling() {
        assertEquals(BAND_CEILING,
                     Tuner.BaseParam.revertTarget(OUT_OF_BAND_DEFAULT, BAND_FLOOR, BAND_CEILING));
    }

    /** <p>A default below the floor reverts to the floor. */
    @Test
    public void aDefaultBelowTheFloorRevertsToTheFloor() {
        assertEquals(BAND_FLOOR, Tuner.BaseParam.revertTarget(3, BAND_FLOOR, BAND_CEILING));
    }

    /**
     * <p>A band with one value in it reverts to that value. A range collapsed to a
     * single point by a scaling function is a degenerate case, not a licence to
     * write anything.
     */
    @Test
    public void aBandOfOneValueRevertsToThatValue() {
        assertEquals(7, Tuner.BaseParam.revertTarget(9999, 7, 7));
        assertEquals(7, Tuner.BaseParam.revertTarget(1, 7, 7));
    }

    /**
     * <p>The behaviour the helper exists for: on a degraded router the parameter is
     * pushed to the bound nearest its default, and the out-of-band default is
     * never handed to the subsystem at all. Before the clamp, a degraded router
     * wrote 8,000 into a range ending at 2,511, the next cycle's clamp pulled it
     * back to 2,511, and the two alternated for as long as health stayed
     * degraded - two writes per cycle and a value that never settled.
     */
    @Test
    public void aDegradedRouterRevertsToTheBoundNotTheDefault() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        OutOfBandParam param = new OutOfBandParam(_ctx, config, "revert.param.degraded");
        param.update();
        param.setHealth(degradedHealth());
        // Several cycles, because the defect was a fight between the revert and
        // the clamp: one cycle can settle by accident.
        for (int cycle = 0; cycle < 4; cycle++) {
            param.update();
        }
        assertFalse("the out-of-band default was written anyway: " + param._applied,
                    param._applied.contains(Integer.valueOf(OUT_OF_BAND_DEFAULT)));
        assertEquals("the value settles on the nearest bound", BAND_CEILING, param._current);
        assertEquals("the revert and the clamp alternated: " + param._applied,
                     1, param._applied.size());
    }

    /**
     * <p>The same parameter on a healthy router moves once - the first tick putting
     * it inside the band - and adds nothing after that, so the clamp above is
     * about the revert path and not a new way of pinning a value.
     */
    @Test
    public void aHealthyRouterDoesNotRevert() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        OutOfBandParam param = new OutOfBandParam(_ctx, config, "revert.param.healthy");
        param._current = 1500;
        param.setHealth(healthyHealth());
        param.update();
        param.update();
        assertEquals("a healthy router moved the value once: " + param._applied,
                     1, param._applied.size());
        assertEquals("and left it at the in-band default", BAND_CEILING, param._current);
    }

    /**
     * <p>A health score below {@code BaseParam.DEGRADED_THRESHOLD}, which is the
     * state that triggers a revert to the factory default.
     *
     * @return a score of 0.1, usable by one parameter
     */
    private static Tuner.SystemHealth degradedHealth() {
        return new Tuner.SystemHealth(_ctx) {
            @Override
            public double getScore() {
                return 0.1;
            }
        };
    }

    /**
     * <p>A health score comfortably above {@code BaseParam.DEGRADED_THRESHOLD}, so
     * the revert path is not taken at all.
     *
     * @return a score of 0.9, usable by one parameter
     */
    private static Tuner.SystemHealth healthyHealth() {
        return new Tuner.SystemHealth(_ctx) {
            @Override
            public double getScore() {
                return 0.9;
            }
        };
    }

    /**
     * <p>JUnit creates one instance per test method; the context is shared across
     * them and each test builds its own parameter and autotune state.
     */
    public TunerRevertTargetTest() {
    }
}
