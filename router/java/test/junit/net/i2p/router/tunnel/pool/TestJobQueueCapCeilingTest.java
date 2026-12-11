package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.Tuner;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Pins the relationship between the Tuner's ceiling for
 * {@code tunnel.testJob.maxQueued} and the TestJob instance bound
 * ({@link TestJob#DEFAULT_HARD_LIMIT_FAST}, {@link TestJob#HARD_LIMIT_HEADROOM}).
 *
 * <p>The parameter hill-climbs against {@code tunnel.testBatchDenied}, and the
 * batch pump emits that stat when it compares the instance counter against the
 * bound. With the parameter's ceiling below the bound, the knob could climb to
 * its maximum and still be unable to relieve the denials it was reacting to: a
 * live router held it at 256 while every denial came from a 512 bound. The
 * bound is now floored at twice the tuned cap, so the ceiling has to reach at
 * least half the bound for the loop to close.
 *
 * @since 0.9.72+
 */
public class TestJobQueueCapCeilingTest {

    /** <p>Key of the parameter that caps queued test jobs. */
    private static final String QUEUE_CAP = "tunnel.testJob.maxQueued";

    /** <p>The tuner under test, built once against an isolated context. */
    private static Tuner _tuner;

    /**
     * <p>Builds the tuner. It needs a context to read its parameters' runtime
     * values, so without one every case here is skipped rather than passed.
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

    /**
     * <p>Snapshot for one parameter key.
     *
     * @param name the registered parameter key
     * @return the snapshot, null when that key is not registered
     */
    private static Tuner.ParamSnapshot snapshot(String name) {
        for (Tuner.ParamSnapshot snap : _tuner.getSnapshots()) {
            if (snap.name.equals(name)) {
                return snap;
            }
        }
        return null;
    }

    /**
     * <p>The queue-cap parameter is registered and its ceiling can move the
     * instance bound that produced its own signal.
     */
    @Test
    public void queueCapCeilingCanMoveTheInstanceBound() {
        Tuner.ParamSnapshot snap = snapshot(QUEUE_CAP);
        assertNotNull("queue cap parameter is not registered", snap);
        int reachableBound = snap.max * TestJob.HARD_LIMIT_HEADROOM;
        assertTrue(QUEUE_CAP + " ceiling " + snap.max + " x headroom " +
                   TestJob.HARD_LIMIT_HEADROOM + " = " + reachableBound +
                   " cannot reach the " + TestJob.DEFAULT_HARD_LIMIT_FAST +
                   " instance bound",
                   reachableBound >= TestJob.DEFAULT_HARD_LIMIT_FAST);
    }

    /**
     * <p>The defaults the tuning page and the operator documentation quote.
     */
    @Test
    public void instanceBoundDefaultsAreTheDocumentedValues() {
        assertEquals(512, TestJob.DEFAULT_HARD_LIMIT_FAST);
        assertEquals(384, TestJob.DEFAULT_HARD_LIMIT_SLOW);
    }
}
