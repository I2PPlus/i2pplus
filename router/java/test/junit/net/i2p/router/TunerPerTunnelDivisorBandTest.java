package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import net.i2p.router.tunnel.TunnelDispatcher;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>The per-tunnel bandwidth divisor the tuner reads is inside the band it tunes.
 *
 * <p>Until something tunes it, the dispatcher derives that divisor itself as
 * {@code min(max tunnels, 100)} - 100 on a router left at the default tunnel count -
 * while this parameter's band stops at 40, a deliberate cap so each transit tunnel
 * keeps at least a 2.5% share. The first pass after a boot therefore read 98 on the
 * measured router, asked to hold 98, and the range clamp answered with
 * {@code Clamped target 98 to 40 for router.tunnel.perTunnelBweDivisor}: the
 * ladder's own starting point reported as a range defect, and the parameter counted
 * among those pinned at a bound it never tried to cross.
 *
 * @since 0.9.72+
 */
public class TunerPerTunnelDivisorBandTest {

    /** <p>The band floor this parameter ships with. */
    private static final int FLOOR = 2;

    /** <p>The deliberate band ceiling this parameter ships with. */
    private static final int CEILING = 40;

    /** <p>The divisor the dispatcher derives on a router at the default tunnel count. */
    private static final int DERIVED = 100;

    /** <p>The divisor the measured live router derived, from its own tunnel count. */
    private static final int LIVE_DERIVED = 98;

    /** <p>The built tuner, or null when no context could be made. */
    private static Tuner _tuner;

    /**
     * <p>JUnit creates one instance per test method; the tuner is built once in
     * {@link #setUp()} and every case reads it.
     */
    public TunerPerTunnelDivisorBandTest() {
    }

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
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner parameters not reachable", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /**
     * <p>A divisor derived above the deliberate cap is read as the cap, not as the
     * derived figure.
     */
    @Test
    public void aDerivedDivisorAboveTheCeilingIsReadAsTheCeiling() {
        assertEquals(CEILING, Tuner.divisorInBand(LIVE_DERIVED, FLOOR, CEILING));
        assertEquals(CEILING, Tuner.divisorInBand(DERIVED, FLOOR, CEILING));
    }

    /**
     * <p>A divisor inside the band is read exactly as it stands - the band is a bound,
     * not a pull toward the ceiling.
     */
    @Test
    public void aDivisorInsideTheBandIsReadUnchanged() {
        assertEquals(20, Tuner.divisorInBand(20, FLOOR, CEILING));
        assertEquals(FLOOR, Tuner.divisorInBand(FLOOR, FLOOR, CEILING));
        assertEquals(CEILING, Tuner.divisorInBand(CEILING, FLOOR, CEILING));
    }

    /**
     * <p>A divisor an operator configured below the floor is read as the floor, so the
     * ladder never starts from an out-of-range value in either direction.
     */
    @Test
    public void aDivisorBelowTheFloorIsReadAsTheFloor() {
        assertEquals(FLOOR, Tuner.divisorInBand(1, FLOOR, CEILING));
        assertEquals(FLOOR, Tuner.divisorInBand(0, FLOOR, CEILING));
    }

    /**
     * <p>The registered parameter reads its own runtime value inside its own band on a
     * router nothing has tuned, which is the state at every boot.
     *
     * @throws ReflectiveOperationException when the parameter list or the runtime
     *                                      accessor is not reachable
     */
    @Test
    public void theRegisteredParamReadsItsRuntimeValueInBand()
                       throws ReflectiveOperationException {
        // clear anything another test tuned, so this is the derived state a boot sees
        TunnelDispatcher.setPerTunnelBweDivisor(0);
        Tuner.TunableParam tp = param("router.tunnel.perTunnelBweDivisor");
        Method m = tp.getClass().getDeclaredMethod("getRuntimeValue");
        m.setAccessible(true);
        int read = (Integer) m.invoke(tp);
        assertTrue("read " + read + " outside " + tp.getMin() + '-' + tp.getMax(),
                   read >= tp.getMin() && read <= tp.getMax());
    }

    /**
     * <p>The band of one parameter, as registered.
     *
     * @param name the registered parameter key
     * @return the parameter, never null - the case fails if the key is missing
     * @throws ReflectiveOperationException when {@code Tuner._params} is not reachable
     */
    private static Tuner.TunableParam param(String name)
                                          throws ReflectiveOperationException {
        Field f = Tuner.class.getDeclaredField("_params");
        f.setAccessible(true);
        for (Object p : (List<?>) f.get(_tuner)) {
            Tuner.TunableParam tp = (Tuner.TunableParam) p;
            if (tp.getName().equals(name))
                return tp;
        }
        throw new AssertionError(name + " is not registered");
    }
}
