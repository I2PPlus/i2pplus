package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests the Tuner's cadence rule: a parameter may not step twice on one stat
 * window.
 * <p>The tuning cycle runs every 15s (5s for the fast-cycle parameters) while the
 * shortest bucket any rule reads is a minute, so a second step inside one window is
 * taken on the reading the first step already acted on. Measured live over one log
 * rotation, 707 parameters moved in 34 minutes and the pinned tally reported 61,
 * 112, 18, 11, 138 and 59 of them per row as taken on an already-read window. The
 * streaming delay parameters show this worst: {@code i2p.streaming.minResendDelay}
 * (factory default 300 ms, running 600-1,900 ms) was moved 15 times in 34 minutes
 * because a move back toward the default is exempt from the reversal gate, so the
 * downward half of every oscillation arrived ungated, several times per window.
 * <p>The rule is {@link Tuner#stepIsEvidenceBacked(boolean, int, int)}: hold the
 * step until the window closes. The exception is a step to the parameter's default,
 * the one value the Tuner returns to without new evidence.
 *
 * @since 0.9.72+
 */
public class TunerStaleWindowPacingTest {

    /** <p>A context real enough to build a parameter's autotune state from. */
    private static RouterContext _ctx;

    /**
     * <p>The parameter constructor dereferences a real {@code LogManager} and
     * autotune file, so these tests use the same context the other Tuner tests use.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A parameter shaped like {@code i2p.streaming.minResendDelay}: a factory
     * default well below where it runs, a 100 ms step, and a target the test sets by
     * hand so the window stamp is the only variable.
     */
    private static class DelayParam extends Tuner.BaseParam {

        /** <p>The close time of the window this parameter is reading. */
        double _stamp = 1_000.0;

        /** <p>The value the subsystem holds. */
        int _current;

        /** <p>What this cycle's rule asks for. */
        int _ask;

        /**
         * @param ctx the router context the parameter reads through
         * @param config the autotune file holding this parameter's state
         * @param name the parameter's property key, distinct per test
         * @param defaultValue the parameter's factory default, the value the Tuner
         *                     treats as known-good and the pivot of the recovery
         *                     exemption, so a test picks it to choose which gate a
         *                     move reaches
         */
        DelayParam(RouterContext ctx, Tuner.AutotuneConfig config, String name,
                   int defaultValue) {
            super(name, "test delay param", "Test", 300, 5000, 100, "staleWindow.test.stat",
                  ctx, config, defaultValue);
            _autoTuning = true;
            _current = 900;
            _ask = 800;
        }

        /**
         * <p>Consumes the first tick, which restores the persisted value - nothing is
         * persisted for a fresh key, so the parameter lands on its default - and then
         * puts the value the test wants in place. Without this the restore overwrites
         * whatever the test set in the constructor and the first cycle is spent
         * walking back up from the default.
         *
         * @param start the value the subsystem should hold afterwards
         */
        void prime(int start) {
            _ask = _defaultValue;
            update();
            _current = start;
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
            return 1000;
        }

        @Override
        protected int computeTarget(double observed) {
            return _ask;
        }
    }

    /**
     * <p>A step on a closed window is evidence-backed whatever its size or
     * direction, and a step to the default is backed even on a window already read.
     */
    @Test
    public void onlyAStepOnAReadWindowIsHeld() {
        assertTrue(Tuner.stepIsEvidenceBacked(true, 800, 300));
        assertTrue("the factory default needs no new evidence",
                   Tuner.stepIsEvidenceBacked(false, 300, 300));
        assertFalse(Tuner.stepIsEvidenceBacked(false, 800, 300));
        assertFalse("a step away from the default is held too",
                    Tuner.stepIsEvidenceBacked(false, 1900, 300));
    }

    /**
     * <p>An unreadable stamp counts as a closed window, so a parameter whose stat
     * reports no coalesce time keeps the prior behaviour: the pacing rule cannot be
     * the reason a value stops moving.
     */
    @Test
    public void anUnreadableStampIsTreatedAsFresh() {
        assertTrue("no stamp to read means no window to have acted on",
                   Tuner.BaseParam.signalIsFresh(Double.NaN, Double.NaN));
        assertTrue(Tuner.BaseParam.signalIsFresh(Double.NaN, 61_000.0));
        assertFalse(Tuner.BaseParam.signalIsFresh(61_000.0, 61_000.0));
        assertTrue(Tuner.BaseParam.signalIsFresh(121_000.0, 61_000.0));
    }

    /**
     * <p>The measured case: a delay parameter running above its default asks for a
     * lower value, the direction that reaches the apply path ungated because a
     * rollback toward the default is exempt from the reversal gate. On a window it
     * already acted on, the ask is held; the same ask lands as soon as the window
     * closes.
     */
    @Test
    public void aRollbackOnAReadWindowIsHeldUntilTheWindowCloses() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        DelayParam param = new DelayParam(_ctx, config, "staleWindow.param.rollback", 300);
        param.prime(900);
        param._ask = 800;
        param.update();
        assertEquals("the first step follows a window never read", 800, param._current);
        param._ask = 700;
        param.update();
        assertEquals("the same window cannot pay for a second step", 800, param._current);
        param._stamp = 61_000.0;
        param.update();
        assertEquals("a closed window pays", 700, param._current);
    }

    /**
     * <p>The cadence the rule buys: one step per closed window, whatever the cycle
     * count between them. Eight 15s cycles across two one-minute windows produce
     * two moves, not eight, and each avoided move is one less write to
     * autotune.config.
     */
    @Test
    public void oneWindowBuysOneStep() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        DelayParam param = new DelayParam(_ctx, config, "staleWindow.param.cadence", 300);
        param.prime(900);
        double[] stamps = {1_000, 1_000, 1_000, 1_000, 61_000, 61_000, 61_000, 61_000};
        for (double stamp : stamps) {
            param._stamp = stamp;
            param._ask = param._current - 100;
            param.update();
        }
        // Two windows, so two steps: 900 to 800 on the first, 800 to 700 on the
        // second. The six cycles in between asked for a move and were held.
        assertEquals("one step per closed window", 700, param._current);
    }

    /**
     * <p>A parameter walking all the way back to its default is not paced, even
     * though every step of the walk is on a window it has already read. The default
     * is the known-good value, and a parameter the signal no longer wants should get
     * home without waiting on a bucket.
     */
    @Test
    public void theWalkToTheDefaultIsNotHeld() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        DelayParam param = new DelayParam(_ctx, config, "staleWindow.param.home", 300);
        param.prime(900);
        for (int i = 0; i < 6; i++) {
            param._ask = 300;
            param.update();
        }
        assertEquals("every step asked for the default", 300, param._current);
    }

    /**
     * <p>A step held for the window is not a reversal the parameter is confirming,
     * so it does not spend the reversal budget: the ask lands on its second fresh
     * window, exactly as it would have without the pacing rule. The default sits
     * above these values so the rollback is not the recovery exemption's direction
     * and the reversal gate is the one being reached.
     */
    @Test
    public void aHeldStepIsNotAReversalConfirmation() {
        Tuner.AutotuneConfig config = new Tuner.AutotuneConfig(_ctx);
        DelayParam param = new DelayParam(_ctx, config, "staleWindow.param.reversal", 1500);
        param.prime(900);
        param._ask = 1000;
        param.update();
        assertEquals("upward step applied", 1000, param._current);
        // A reversal asked for on the window the upward step already used: held by
        // the pacing rule, before the reversal gate is reached at all.
        param._ask = 800;
        param.update();
        assertEquals(1000, param._current);
        // First ask on a new window: the reversal gate holds it, pass 1 of 2.
        param._stamp = 61_000.0;
        param.update();
        assertEquals(1000, param._current);
        // Second ask, on a window after that: confirmed, and applied.
        param._stamp = 121_000.0;
        param.update();
        assertEquals("the reversal is confirmed by a second window", 800, param._current);
    }

    /**
     * <p>JUnit creates one instance per test method; the shared context holds no
     * per-test state and each test builds its own parameter and key.
     */
    public TunerStaleWindowPacingTest() {
    }
}
