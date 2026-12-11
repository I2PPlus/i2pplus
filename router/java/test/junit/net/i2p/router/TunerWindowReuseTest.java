package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests the counter behind the Tuner's cadence question: how many steps it takes
 * on a stat window it has already acted on.
 * <p>The tuning cycle runs every 15s while the shortest bucket any rule reads is
 * a minute, so one closed window is what a step should cost and a step taken
 * before the window closes is taken on a reading the parameter already used. On a
 * live router each 1-minute window was consumed about four times per parameter,
 * which is how a range of a handful of steps reaches its bound inside a minute
 * and stays there. Nothing is paced yet - the count is what makes a pacing
 * constant an informed choice rather than a guess.
 *
 * @since 0.9.72+
 */
public class TunerWindowReuseTest {

    /** <p>A context real enough to build a parameter's autotune state from. */
    private static RouterContext _ctx;

    /**
     * <p>The parameter constructor dereferences a real {@code LogManager} and
     * autotune file, so these tests use the same context the other Tuner tests
     * use.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A parameter that moves one step every cycle and reports a window stamp the
     * test controls, so window reuse is the only variable.
     */
    private static class StampParam extends Tuner.BaseParam {

        /** <p>The close time of the window this parameter is reading. */
        double _stamp = 1_000.0;

        /** <p>The value the subsystem holds. */
        int _current;

        /**
         * @param ctx the router context the parameter reads through
         * @param config the autotune file holding this parameter's state
         * @param name the parameter's property key, distinct per test
         */
        StampParam(RouterContext ctx, Tuner.AutotuneConfig config, String name) {
            super(name, "test param", "Test", 1, 1000, 1, "windowReuse.test.stat",
                  ctx, config, 10);
            _autoTuning = true;
            _current = 10;
        }

        @Override
        protected double getStatPeriodStamp(RouterContext ctx, String statName) {
            return _stamp;
        }

        @Override
        protected void applyValue(int value) {
            _current = value;
        }

        @Override
        protected int getRuntimeValue() {
            return _current;
        }

        @Override
        protected double getObservedStat(RouterContext ctx) {
            return 500;
        }

        @Override
        protected int computeTarget(double observed) {
            // Always wants higher, so every cycle asks for a move in the same
            // direction and no reversal hold interferes.
            return _current + 1;
        }
    }

    /**
     * <p>The first step is never a reuse: there is no earlier window to have read.
     */
    @Test
    public void theFirstStepIsNotAReuse() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.first");
        param.update();
        assertEquals(0, param.getSignalWindowReuse());
    }

    /**
     * <p>A second step inside the same window is a reuse - the reading behind it is
     * the reading the first step already acted on.
     */
    @Test
    public void aSecondStepInOneWindowIsAReuse() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.same");
        param.update();
        param.update();
        param.update();
        assertEquals("two steps on an already-read window", 2, param.getSignalWindowReuse());
    }

    /**
     * <p>A step after the window closes is not a reuse. This is the case a pacing
     * rule must not suppress: it is the only step that carries new evidence.
     */
    @Test
    public void aStepAfterTheWindowClosesIsNotAReuse() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.closed");
        param.update();
        param._stamp = 61_000.0;
        param.update();
        param._stamp = 121_000.0;
        param.update();
        assertEquals("every step followed a closed window", 0, param.getSignalWindowReuse());
    }

    /**
     * <p>A parameter whose window cannot be stamped is not counted as reusing one.
     * An unreadable stamp falls back to acting, so the counter does not blame a
     * parameter for a stat that reports no coalesce time.
     */
    @Test
    public void anUnknownStampIsNotCountedAsReuse() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.unknown");
        param._stamp = Double.NaN;
        param.update();
        param.update();
        assertEquals(0, param.getSignalWindowReuse());
    }

    /**
     * <p>The reuse counter is a stat the console can graph, so it has to be created
     * under the name the Tuner writes it to.
     */
    @Test
    public void theReuseCounterIsRegisteredUnderItsName() {
        _ctx.statManager().createRequiredRateStat(Tuner.PARAM_WINDOW_REUSE_STAT,
                                                  "test registration", "Tuner",
                                                  new long[] {60 * 1000L});
        assertNotNull(_ctx.statManager().getRate(Tuner.PARAM_WINDOW_REUSE_STAT));
        assertTrue(Tuner.PARAM_WINDOW_REUSE_STAT.startsWith("tuner."));
    }

    /**
     * <p>JUnit creates one instance per test method; the shared context holds no
     * per-test state and each test builds its own parameter and key.
     */
    public TunerWindowReuseTest() {
    }
}
