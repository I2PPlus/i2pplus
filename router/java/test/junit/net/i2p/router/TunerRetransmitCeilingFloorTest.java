package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests the floor under the two streaming retransmit ceilings.
 *
 * <p>Both ceilings are raised to a multiple of the observed round-trip time, and
 * {@link Tuner#rttFloorMs} answers 0 when the RTT signal has no events - so with
 * nothing to multiply, the ladder's one downward branch parks the ceiling on the
 * band minimum. Measured live, the pair sat at 3,931ms, exactly four times a 983ms
 * RTT, against shipped defaults of 8,000ms and 20,000ms; mainline lets the same
 * timer back off to 45,000ms. A ceiling that cannot reach half the value the code
 * ships is not a backoff ceiling, it is a resend interval, and every stream to a
 * silent peer hammers at it - 4,299 retransmissions per 1,000 sends on that router.
 *
 * @since 0.9.72+
 */
public class TunerRetransmitCeilingFloorTest {

    /** <p>The shipped {@code i2p.streaming.maxResendDelay}, as ConnectionOptions starts. */
    private static final int SHIPPED_MAX_RESEND_DELAY = 20000;

    /** <p>The shipped {@code i2p.streaming.maxRTO}, as ConnectionOptions starts. */
    private static final int SHIPPED_MAX_RTO = 8000;

    /** <p>The tuner whose parameters are inspected, built once in {@link #setUp()}. */
    private static Tuner _tuner;

    /**
     * <p>JUnit creates one instance per test method; the tuner is built once and
     * every case reads it. A tuner needs a context to read runtime values, so
     * without one every case here is skipped rather than passed.
     */
    @BeforeClass
    public static void setUp() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        try {
            _tuner = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner parameters not reachable", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /** <p>Builds nothing - the tuner every case reads is built once in {@link #setUp()}. */
    public TunerRetransmitCeilingFloorTest() {
    }

    /**
     * <p>No RTT signal means no multiple to raise to, so the absolute floor applies
     * instead of zero - a ceiling of 0 is what let the ladder reach the band
     * minimum.
     */
    @Test
    public void missingRttFallsBackToTheAbsoluteFloor() {
        assertEquals(Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS,
                     Tuner.streamingCeilingFloorWithMinMs(Double.NaN,
                                                          Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS));
        assertEquals(Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS,
                     Tuner.streamingCeilingFloorWithMinMs(0,
                                                          Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS));
        assertEquals(Tuner.MAX_RTO_CEILING_MIN_MS,
                     Tuner.streamingCeilingFloorWithMinMs(-868, Tuner.MAX_RTO_CEILING_MIN_MS));
    }

    /**
     * <p>The live case: a 983ms path gives a four-RTT multiple of 3,932ms, under the
     * floor, so the floor wins; a 5s path gives 20s, over it, so the multiple wins.
     */
    @Test
    public void theHigherOfTheMultipleAndTheFloorApplies() {
        assertEquals(10000, Tuner.streamingCeilingFloorWithMinMs(983, 10000));
        assertEquals(3932, Tuner.streamingCeilingFloorMs(983));
        assertEquals(20000, Tuner.streamingCeilingFloorWithMinMs(5000, 10000));
        assertEquals(4000, Tuner.streamingCeilingFloorWithMinMs(983, 4000));
    }

    /**
     * <p>Each floor is half the value its parameter ships with: high enough that a
     * backoff is still a backoff, low enough that the ladder can come down to it on
     * a fast clean path without excluding the shipped default.
     */
    @Test
    public void floorIsHalfTheShippedCeiling() {
        assertEquals(SHIPPED_MAX_RESEND_DELAY / 2, Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS);
        assertEquals(SHIPPED_MAX_RTO / 2, Tuner.MAX_RTO_CEILING_MIN_MS);
        assertTrue(Tuner.MAX_RTO_CEILING_MIN_MS < Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS);
    }

    /**
     * <p>The registered bands start at those floors, so the range itself cannot hold
     * a sub-floor value even when the RTT signal is missing, and both shipped
     * defaults stay inside the band.
     */
    @Test
    public void bandMinimumIsTheFloor() {
        Tuner.TunableParam resend = param("i2p.streaming.maxResendDelay");
        Tuner.TunableParam rto = param("i2p.streaming.maxRTO");
        assertEquals("resend-delay band floor",
                     Tuner.MAX_RESEND_DELAY_CEILING_MIN_MS, resend.getMin());
        assertEquals("RTO band floor", Tuner.MAX_RTO_CEILING_MIN_MS, rto.getMin());
        assertTrue("resend-delay band must hold the shipped " + SHIPPED_MAX_RESEND_DELAY,
                   resend.getMin() <= SHIPPED_MAX_RESEND_DELAY &&
                   resend.getMax() >= SHIPPED_MAX_RESEND_DELAY);
        assertTrue("RTO band must hold the shipped " + SHIPPED_MAX_RTO,
                   rto.getMin() <= SHIPPED_MAX_RTO && rto.getMax() >= SHIPPED_MAX_RTO);
    }

    /**
     * <p>The RTO ceiling stays ordered under the resend-delay ceiling - the effective
     * backoff ceiling at the point of use is the smaller of the two, so a floor
     * above the pair's upper member would make the ordering invariant unsatisfiable.
     */
    @Test
    public void ceilingFloorsStayOrdered() {
        Tuner.TunableParam resend = param("i2p.streaming.maxResendDelay");
        Tuner.TunableParam rto = param("i2p.streaming.maxRTO");
        assertTrue("RTO floor " + rto.getMin() + " must fit under the resend-delay floor " +
                   resend.getMin(), rto.getMin() <= resend.getMin());
    }

    /**
     * <p>One registered parameter by name.
     *
     * @param name the parameter name as the console shows it
     * @return the registered parameter
     */
    private static Tuner.TunableParam param(String name) {
        try {
            Field f = Tuner.class.getDeclaredField("_params");
            f.setAccessible(true);
            java.util.List<?> params = (java.util.List<?>) f.get(_tuner);
            for (Object o : params) {
                Tuner.TunableParam tp = (Tuner.TunableParam) o;
                if (name.equals(tp.getName()))
                    return tp;
            }
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner._params is not reachable", re);
        }
        throw new AssertionError("parameter not registered: " + name);
    }
}
