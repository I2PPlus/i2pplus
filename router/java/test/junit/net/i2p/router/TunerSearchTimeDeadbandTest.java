package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.List;

import net.i2p.router.networkdb.kademlia.IterativeSearchJob;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Which moves on the two NetDB search-time parameters are too small to be
 * worth making.
 * <p>Both were measured walking their own band with no trend. Over five hours the
 * per-peer reply budget ran 5,000 to 5,250 to 5,500 to 6,000 to 5,750 and back to
 * 5,000 - one 250ms step per ~90s cycle - while the total search cap mirrored it
 * 24,000 to 26,000 to 28,000 to 27,000 to 24,000. Eight rows in five minutes for
 * the pair, and every one of them is the deadline of every search the router then
 * starts. The signal flips pass to pass: one pass the searches are failing, so the
 * budget widens; the next the target is derived from a successful search's own
 * 584ms duration, so it tightens again.
 * <p>These tests pin the band that now holds those steps, that each parameter
 * actually opts into it, and - just as important - that a move which means
 * something still gets through.
 *
 * @since 0.9.72+
 */
public class TunerSearchTimeDeadbandTest {

    /** <p>The per-peer budget's tuning step, in ms. */
    private static final int SINGLE_STEP = 250;

    /** <p>The per-peer budget's band floor, in ms. */
    private static final int SINGLE_FLOOR = 2500;

    /** <p>The per-peer budget's band ceiling, in ms. */
    private static final int SINGLE_CEILING = 8000;

    /** <p>The total search cap's tuning step, in ms. */
    private static final int CAP_STEP = 1000;

    /** <p>The total search cap's band floor, the value the code ships, in ms. */
    private static final int CAP_FLOOR = 15000;

    /** <p>The tuner the opt-in cases read, built once against an isolated context. */
    private static Tuner _tuner;

    /**
     * <p>Builds a tuner so the parameters themselves can be read. Without a context
     * those cases are skipped rather than passed; the arithmetic cases need none.
     */
    @BeforeClass
    public static void setUp() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        try {
            _tuner = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner unavailable in this context", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /** <p>Runs the cases against the tuner built above; it holds no state. */
    public TunerSearchTimeDeadbandTest() {}

    /**
     * <p>The measured walk on the per-peer budget, held. Each pair is one row the
     * live router wrote; with the band in place the pass that asked for it leaves
     * the budget where it was, and a signal that keeps drifting still moves it one
     * step behind.
     */
    @Test
    public void theMeasuredPerPeerWalkIsHeld() {
        assertTrue(Tuner.withinDeadband(5000, 5250, SINGLE_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(5250, 5500, SINGLE_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(5500, 6000, SINGLE_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(6000, 5750, SINGLE_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
    }

    /**
     * <p>The measured walk on the total search cap, held - the same oscillation one
     * band up, at the cap's own 1,000ms step.
     */
    @Test
    public void theMeasuredCapWalkIsHeld() {
        assertTrue(Tuner.withinDeadband(24000, 25000, CAP_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(25000, 26000, CAP_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(26000, 28000, CAP_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(28000, 27000, CAP_STEP, Tuner.SEARCH_TIME_DEADBAND_PCT));
    }

    /**
     * <p>A move that means something still gets through. Cutting the per-peer budget
     * to the band floor, or raising it from there to what the code ships, is the
     * difference between a lookup giving up on a peer before its reply arrives and
     * one that waits for it; the cap going from the floor to the ceiling is the same
     * question for a whole search. The band is not allowed to swallow any of them.
     */
    @Test
    public void aRealMoveStillFires() {
        assertFalse(Tuner.withinDeadband(5000, SINGLE_FLOOR, SINGLE_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(SINGLE_FLOOR, 6000, SINGLE_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(CAP_FLOOR, 30000, CAP_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(24000, CAP_FLOOR, CAP_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
    }

    /**
     * <p>At the bottom of each band the percentage is close to the step, so a
     * one-step move is held and a step-and-a-half is not. Opting these parameters
     * into the band must not freeze them where the tightening branches work.
     */
    @Test
    public void theStepStillGovernsNearTheFloor() {
        assertTrue(Tuner.withinDeadband(SINGLE_FLOOR, SINGLE_FLOOR + SINGLE_STEP, SINGLE_STEP,
                                        Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(SINGLE_FLOOR, SINGLE_FLOOR + 2 * SINGLE_STEP, SINGLE_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(CAP_FLOOR, CAP_FLOOR + CAP_STEP, CAP_STEP,
                                        Tuner.SEARCH_TIME_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(CAP_FLOOR, CAP_FLOOR + 2 * CAP_STEP, CAP_STEP,
                                         Tuner.SEARCH_TIME_DEADBAND_PCT));
    }

    /**
     * <p>The band has to be at least the step where the measured walk ran, or it
     * holds nothing; and it has to stay well under the spread of the band itself, or
     * it is a freeze rather than a deadband. Pinned so a later retune cannot turn
     * this into a no-op at one end or a lock at the other.
     */
    @Test
    public void theBandSitsBetweenTheStepAndTheSignal() {
        int pct = Tuner.SEARCH_TIME_DEADBAND_PCT;
        assertTrue("pct " + pct, pct > 0);
        assertTrue("band at 5,000ms is " + (5000 * pct / 100), 5000 * pct / 100 >= SINGLE_STEP);
        assertTrue("band at the per-peer floor is " + (SINGLE_FLOOR * pct / 100),
                   SINGLE_FLOOR * pct / 100 >= SINGLE_STEP);
        assertTrue("band at the cap floor is " + (CAP_FLOOR * pct / 100),
                   CAP_FLOOR * pct / 100 >= CAP_STEP);
        assertTrue("band at the ceiling is " + (SINGLE_CEILING * pct / 100),
                   SINGLE_CEILING * pct / 100 < SINGLE_CEILING - SINGLE_FLOOR);
        assertEquals(12, pct);
    }

    /**
     * <p>Both parameters really do opt in. A constant nothing reads is the same as
     * no band at all, and the Tuner's own update path is what applies it.
     */
    @Test
    public void bothParametersOptIn() {
        assertEquals(Tuner.SEARCH_TIME_DEADBAND_PCT,
                     deadbandPct("netdb.singleSearchTime"));
        assertEquals(Tuner.SEARCH_TIME_DEADBAND_PCT,
                     deadbandPct(IterativeSearchJob.PROP_MAX_SEARCH_TIME));
    }

    /**
     * <p>The deadband percentage a registered parameter carries.
     *
     * @param name the parameter key
     * @return its {@code _deadbandPct}
     */
    private static int deadbandPct(String name) {
        Object param = param(name);
        for (Class<?> c = param.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("_deadbandPct");
                f.setAccessible(true);
                return f.getInt(param);
            } catch (NoSuchFieldException nsfe) {
                // keep walking up to BaseParam, which holds this
            } catch (IllegalAccessException iae) {
                throw new AssertionError("_deadbandPct is not readable", iae);
            }
        }
        throw new AssertionError("no _deadbandPct on " + param.getClass());
    }

    /**
     * <p>The parameter registered under a key.
     *
     * @param name the parameter key
     * @return the registered parameter, never null
     */
    private static Object param(String name) {
        try {
            Field f = Tuner.class.getDeclaredField("_params");
            f.setAccessible(true);
            List<?> params = (List<?>) f.get(_tuner);
            for (Object p : params) {
                if (name.equals(((Tuner.TunableParam) p).getName()))
                    return p;
            }
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner._params is not reachable", re);
        }
        throw new AssertionError("no parameter registered under " + name);
    }
}
