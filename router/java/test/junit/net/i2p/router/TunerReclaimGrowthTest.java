package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests how an idle-thread reclaim and a demand signal are combined.
 * <p>A pool sampled by a point-in-time occupancy reading looks idle between two
 * work items, so a reclaim that wins outright keeps a busy-but-never-sampled
 * pool at its floor forever. Measured on a live router: six thread pools sat at
 * their band minimum of 2 threads on a 24-core box running 1-2% CPU, with queue
 * signals of 0.35 to 1.06 items - too shallow to trigger growth, too busy to be
 * called idle by any measure that integrates over a window.
 * <p>These tests pin the combination rule: demand outranks a reclaim, a reclaim
 * needs two consecutive idle samples before it sheds, and a pool already at its
 * floor is not held there by the reclaim.
 *
 * @since 0.9.72+
 */
public class TunerReclaimGrowthTest {

    /** <p>Band floor used throughout. */
    private static final int FLOOR = 2;

    /** <p>Band ceiling used throughout. */
    private static final int CEILING = 16;

    /** <p>A context real enough to build a Tuner parameter against. */
    private static RouterContext _ctx;

    /**
     * <p>JUnit creates one instance per test method; the context is built once in
     * {@link #setUpClass()} because the fixture parameters need it.
     */
    public TunerReclaimGrowthTest() {
    }

    /**
     * <p>The windowed reclaim is parameter state, so the fixture needs a context
     * real enough to build a parameter against.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A pool that is not idle imposes no suggestion, and the demand ladder's
     * value is applied unchanged in every direction.
     */
    @Test
    public void testNoReclaimPassesTargetThrough() {
        assertEquals(9, Tuner.BaseParam.combineReclaim(-1, 9, 8));
        assertEquals(7, Tuner.BaseParam.combineReclaim(-1, 7, 8));
        assertEquals(8, Tuner.BaseParam.combineReclaim(-1, 8, 8));
    }

    /**
     * <p>Demand outranks a reclaim: an idle sample must not veto a thread the
     * queue or CPU signals are asking for.
     */
    @Test
    public void testGrowthBeatsReclaim() {
        assertEquals(9, Tuner.BaseParam.combineReclaim(7, 9, 8));
        assertEquals(16, Tuner.BaseParam.combineReclaim(3, CEILING, 12));
        // A reclaim that lands on the same value as the growth is still growth.
        assertEquals(9, Tuner.BaseParam.combineReclaim(9, 9, 8));
    }

    /**
     * <p>With nothing asking for more threads, the reclaim still reclaims - the
     * rule does not park idle threads.
     */
    @Test
    public void testHoldYieldsToReclaim() {
        assertEquals(7, Tuner.BaseParam.combineReclaim(7, 8, 8));
        assertEquals(6, Tuner.BaseParam.combineReclaim(6, 8, 8));
    }

    /**
     * <p>Two independent idle signals shed further than either alone, and never
     * below the floor the reclaim already respects.
     */
    @Test
    public void testTwoIdleSignalsShedFurther() {
        assertEquals(6, Tuner.BaseParam.combineReclaim(7, 6, 8));
        assertEquals(FLOOR, Tuner.BaseParam.combineReclaim(FLOOR, FLOOR, 8));
    }

    /**
     * <p>A pool at its floor gets no reclaim suggestion at all, which is what
     * leaves the growth branches reachable.
     */
    @Test
    public void testReclaimSilentAtFloor() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0d, FLOOR, FLOOR, 0.05d));
        assertTrue(Tuner.BaseParam.reclaimIfIdle(0d, FLOOR + 2, FLOOR, 0.05d) < FLOOR + 2);
    }

    /**
     * <p>A utilization reading of NaN, the shape a pool that has not started its
     * runners gives, is not evidence of idleness.
     */
    @Test
    public void testUnknownUtilizationReclaimsNothing() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(Double.NaN, 12, FLOOR, 0.05d));
    }

    /**
     * <p>A busy pool is not reclaimed, so the demand ladder decides on its own.
     */
    @Test
    public void testBusyPoolNotReclaimed() {
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0.9d, 12, FLOOR, 0.05d));
        assertEquals(-1, Tuner.BaseParam.reclaimIfIdle(0.05d, 12, FLOOR, 0.05d));
    }

    // ---------- the two-sample reclaim window ----------

    /**
     * <p>One idle reading is not evidence: utilization is a count of threads inside
     * the loop at the instant the pass looked, and a pool that clears a burst
     * every few seconds reads zero at most samples. The first idle sample is
     * noted, the second consecutive one sheds.
     */
    @Test
    public void testOneIdleSampleDoesNotShed() {
        IdlePoolParam p = idleParam("reclaim.window.a");
        assertEquals(-1, p.reclaim(0d));
        assertEquals(6, p.reclaim(0d));
        assertEquals("the pool is unchanged after one sample", 8, p.getRuntimeValue());
    }

    /** <p>A busy sample in the middle clears the window. */
    @Test
    public void testBusySampleClearsTheWindow() {
        IdlePoolParam p = idleParam("reclaim.window.b");
        assertEquals(-1, p.reclaim(0d));
        assertEquals(-1, p.reclaim(0.9d));
        assertEquals(-1, p.reclaim(0d));
        assertEquals(6, p.reclaim(0d));
    }

    /** <p>The pure half of the window: how many prior idle samples suffice. */
    @Test
    public void testShedNeedsThePriorSample() {
        assertEquals(2, Tuner.BaseParam.IDLE_SAMPLES_TO_SHED);
        assertFalse(Tuner.BaseParam.idleShedDue(0));
        assertTrue(Tuner.BaseParam.idleShedDue(1));
        assertTrue(Tuner.BaseParam.idleShedDue(9));
    }

    /**
     * <p>A parameter shaped for the reclaim window, at the band default of 8.
     *
     * @param key the parameter's property key, distinct per test
     * @return a parameter holding 8 threads, at its band default
     */
    private IdlePoolParam idleParam(String key) {
        return new IdlePoolParam(_ctx, new Tuner.AutotuneConfig(_ctx), key);
    }

    /**
     * <p>A parameter shaped for the reclaim window: a fixed thread count, and a
     * reclaim call that goes through the windowed rule.
     */
    private static class IdlePoolParam extends Tuner.BaseParam {

        /** <p>The thread count the subsystem holds. */
        private int _threads;

        /**
         * @param ctx the router context the parameter reads through
         * @param config the autotune file holding this parameter's state
         * @param name the parameter's property key, distinct per test
         */
        IdlePoolParam(RouterContext ctx, Tuner.AutotuneConfig config, String name) {
            super(name, "test param", "Test", FLOOR, CEILING, 1,
                  "reclaim.window.stat", ctx, config, 8);
            _threads = 8;
            _autoTuning = true;
        }

        /**
         * <p>One pass of the windowed reclaim.
         *
         * @param utilization the utilization reading for this pass
         * @return the reclaim suggestion, or -1
         */
        int reclaim(double utilization) {
            return reclaimIfIdleWindowed(utilization, _threads, FLOOR, 0.05d);
        }

        @Override
        protected void applyValue(int value) {
            _threads = value;
        }

        @Override
        protected int getRuntimeValue() {
            return _threads;
        }

        @Override
        protected double getObservedStat(RouterContext ctx) {
            return 1d;
        }

        @Override
        protected int computeTarget(double observed) {
            return _threads;
        }
    }
}
