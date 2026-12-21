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
 * and stays there: 707 parameter moves in 34 minutes, with the pinned tally
 * reporting 61, 112, 18, 11, 138 and 59 of them per row as reuses.
 * <p>{@link Tuner#stepIsEvidenceBacked(boolean, int, int)} now holds such a step,
 * so what this counter measures is the steps that still land on a window already
 * read - a parameter walking back to its factory default, the one move the Tuner
 * makes without waiting for new evidence.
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
     * <p>A parameter that asks for the same move every cycle and reports a window
     * stamp the test controls, so window reuse is the only variable. Its factory
     * default is 10, which is what it walks back to in the escape-hatch case.
     */
    private static class StampParam extends Tuner.BaseParam {

        /** <p>The close time of the window this parameter is reading. */
        double _stamp = 1_000.0;

        /** <p>The value the subsystem holds. */
        int _current;

        /** <p>How much the parameter asks for every cycle, signed. */
        int _delta = 1;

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
            // One fixed ask per cycle, so the direction never changes and no
            // reversal hold interferes with what the window stamp decides.
            return _current + _delta;
        }

        /**
         * <p>Consumes the first tick, which restores the persisted value - nothing is
         * persisted for a fresh key, so the parameter lands on its default - then puts
         * the value the test wants in place.
         *
         * @param start the value the subsystem should hold afterwards
         */
        void prime(int start) {
            int ask = _delta;
            _delta = 0;
            update();
            _current = start;
            _delta = ask;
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
     * <p>A step held because the window had not closed is not counted as a reuse -
     * nothing was taken on the old reading. The counter counts steps the Tuner
     * actually applied, so a pacing rule that works drives it toward zero.
     */
    @Test
    public void aHeldStepIsNotCountedAsAReuse() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.held");
        param.update();
        int afterFirst = param._current;
        param.update();
        param.update();
        param.update();
        assertTrue("the first step should have moved the param", afterFirst > 10);
        assertEquals("held on an already-read window", afterFirst, param._current);
        assertEquals(0, param.getSignalWindowReuse());
    }

    /**
     * <p>A step after the window closes is not a reuse. This is the case the pacing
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
        assertEquals("one step per closed window", 13, param._current);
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
        assertEquals("an unstammable signal is not paced", 12, param._current);
    }

    /**
     * <p>The one step that lands on a window already read is the walk back to the
     * factory default: that value is known good, so returning to it needs no new
     * evidence, and it is still counted as taken on a reused window.
     */
    @Test
    public void returningToTheDefaultLandsOnAReadWindow() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        StampParam param = new StampParam(_ctx, config, "windowReuse.param.default");
        param._delta = -5;
        param.prime(20);
        param.update();
        assertEquals("the first step is taken on a window never read", 15, param._current);
        param.update();
        assertEquals("the walk home is not held by the window", 10, param._current);
        assertEquals("one step landed on an already-read window", 1,
                     param.getSignalWindowReuse());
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
