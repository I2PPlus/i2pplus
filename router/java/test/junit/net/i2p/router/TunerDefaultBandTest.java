package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import net.i2p.router.transport.udp.PeerState;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Guards that a parameter's tuning band can hold the value the router ships.
 *
 * <p>A band narrower than the value the transport starts from is not a
 * conservative range, it is a broken one: the Tuner's revert-to-default, its
 * healing of a persisted value, and the RTT-derived floor it raises a target to
 * are all clamped into the band, so each of them lands on a number the code
 * never ships. Measured live on {@code udp.peer.maxRTO}: the shipped default is
 * 60,000ms and the band stopped at 30,000ms, so a configured 57,000ms was
 * reported as "Clamped target 57000 to 30000", a persisted 3,000ms was "healed"
 * up to a 30,000ms default that does not exist, and the slow-peer floor the same
 * rule computes was cut to the band ceiling before it could be applied.
 *
 * <p>Some bands exclude their shipped default on purpose - a sentinel default,
 * or a floor scaled from cores or heap. Those are listed here with the reason,
 * and the list is checked to be exactly the set of violations, so an exception
 * cannot outlive the band it was written for and a new accidental one fails.
 *
 * @since 0.9.72+
 */
public class TunerDefaultBandTest {

    /** <p>The tuner under test, built once against an isolated context. */
    private static Tuner _tuner;

    /** <p>Accessor for the package-private factory default of a parameter. */
    private static Field _defaultField;

    /**
     * <p>Parameters whose band deliberately does not hold the shipped default, and
     * why. Keyed by parameter name.
     */
    private static final Map<String, String> DELIBERATE = new HashMap<String, String>();

    static {
        DELIBERATE.put("i2p.tunnel.targetBuffer",
                       "the shipped 0 means unset; the rule never parks a pool at zero spares");
        DELIBERATE.put("router.tunnel.perTunnelBweDivisor",
                       "the band ceiling is a deliberate cap so each tunnel keeps a usable share");
        DELIBERATE.put("i2p.streaming.minResendDelay",
                       "the band floor is above the shipped value so a fast path cannot resend every 100ms");
        DELIBERATE.put("udp.peer.concurrentMaxMessages",
                       "the band floor is scaled from cores, and the shipped value is a starting window, not a cap");
        DELIBERATE.put("ntcp.sendPool.capacity",
                       "the band floor is scaled from cores, above the shipped pool size");
        DELIBERATE.put("crypto.x25519.precalcMin",
                       "the band floor is scaled from cores and heap, far above the shipped pool size");
    }

    /**
     * <p>JUnit creates one instance per test method; the tuner and the field
     * accessor are built once in {@link #setUp()} and every case reads them.
     */
    public TunerDefaultBandTest() {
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
            _defaultField = Class.forName("net.i2p.router.Tuner$BaseParam")
                                 .getDeclaredField("_factoryDefault");
            _defaultField.setAccessible(true);
        } catch (ReflectiveOperationException re) {
            Assume.assumeNoException("Tuner parameters not reachable", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /**
     * <p>The tuner's registered parameters.
     *
     * @return one entry per registered parameter
     */
    private static List<?> params() {
        try {
            Field f = Tuner.class.getDeclaredField("_params");
            f.setAccessible(true);
            return (List<?>) f.get(_tuner);
        } catch (ReflectiveOperationException re) {
            throw new AssertionError("Tuner._params is not reachable", re);
        }
    }

    /**
     * <p>The value the code ships for one parameter, before any persisted default.
     *
     * @param param the registered parameter
     * @return the factory default captured when the parameter was constructed
     */
    private static int factoryDefault(Object param) {
        try {
            return _defaultField.getInt(param);
        } catch (IllegalAccessException ie) {
            throw new AssertionError("factory default not readable", ie);
        }
    }

    /**
     * <p>Parameters whose shipped default falls outside their own band.
     *
     * @return the offending parameter names, in sorted order for the failure text
     */
    private static Set<String> outOfBand() {
        Set<String> rv = new TreeSet<String>();
        for (Object param : params()) {
            Tuner.TunableParam tp = (Tuner.TunableParam) param;
            int def = factoryDefault(param);
            if (def < tp.getMin() || def > tp.getMax())
                rv.add(tp.getName());
        }
        return rv;
    }

    /**
     * <p>Every band either holds its shipped default or is listed as deliberate.
     */
    @Test
    public void everyBandHoldsItsDefaultOrIsListed() {
        Set<String> found = outOfBand();
        Set<String> expected = new TreeSet<String>(DELIBERATE.keySet());
        assertEquals("parameters whose band cannot hold the shipped default", expected, found);
    }

    /**
     * <p>Every listed exception is still needed - a band that has since been widened
     * must drop its exception rather than hide the fix.
     */
    @Test
    public void everyListedExceptionIsStillTrue() {
        Set<String> found = outOfBand();
        for (Map.Entry<String, String> entry : DELIBERATE.entrySet()) {
            assertTrue(entry.getKey() + " no longer excludes its default (" + entry.getValue() +
                       ')', found.contains(entry.getKey()));
        }
    }

    /**
     * <p>The UDP retransmit-timeout bands are the transport's own clamp bounds, so
     * the Tuner can hold every value {@code PeerState} accepts, including the
     * defaults it ships.
     */
    @Test
    public void udpRtoBandsMatchTheTransportClamp() {
        assertBandHolds("udp.peer.minRTO", PeerState.MIN_RTO_FLOOR, PeerState.MIN_RTO_CEILING,
                        PeerState.DEFAULT_MIN_RTO);
        assertBandHolds("udp.peer.maxRTO", PeerState.MAX_RTO_FLOOR, PeerState.MAX_RTO_CEILING,
                        PeerState.DEFAULT_MAX_RTO);
        // The initial RTO band starts above the transport's floor on purpose - a
        // 250ms first timer retransmits inside a normal tunnel round trip - but it
        // still has to reach the shipped default and the setter's ceiling.
        Tuner.TunableParam init = param("udp.peer.initRTO");
        assertTrue("initRTO ceiling must reach the setter's clamp",
                   init.getMax() >= PeerState.INIT_RTO_CEILING);
        assertTrue("initRTO band must hold the shipped default",
                   init.getMin() <= PeerState.DEFAULT_INIT_RTO &&
                   init.getMax() >= PeerState.DEFAULT_INIT_RTO);
    }

    /**
     * <p>The SYN send band reaches the streaming setter's own clamp bounds, so the
     * raise branch has room above the shipped default and the band can hold
     * every value the callee accepts. At a band ceiling equal to the shipped
     * default 12, the "raise when connects are failing" branch was a no-op:
     * {@code Math.min(_max, current + _step)} at 12 is 12.
     */
    @Test
    public void synSendBandReachesTheSetterCeiling() {
        Class<?> cls;
        try {
            cls = Class.forName("net.i2p.client.streaming.impl.Connection");
        } catch (ReflectiveOperationException re) {
            Assume.assumeNoException("streaming is not on this test classpath", re);
            return;
        }
        try {
            int shipped = callStreamingStatic(cls, "getMaxSynResendsStatic", null);
            callStreamingStatic(cls, "setMaxSynResends", 99);
            int ceiling = callStreamingStatic(cls, "getMaxSynResendsStatic", null);
            callStreamingStatic(cls, "setMaxSynResends", 0);
            int floor = callStreamingStatic(cls, "getMaxSynResendsStatic", null);
            callStreamingStatic(cls, "setMaxSynResends", shipped);
            Tuner.TunableParam tp = param("i2p.streaming.maxSynResends");
            assertEquals("band floor equals the setter's floor", floor, tp.getMin());
            assertEquals("band ceiling equals the setter's ceiling", ceiling, tp.getMax());
            assertTrue("band must hold the shipped default " + shipped,
                       tp.getMin() <= shipped && tp.getMax() >= shipped);
        } catch (ReflectiveOperationException re) {
            Assume.assumeNoException("streaming statics are not reachable", re);
        }
    }

    /**
     * <p>Reads or writes one streaming static reflectively - streaming is not on
     * the router's compile classpath.
     *
     * @param cls the streaming class holding the static
     * @param name the getter or setter to call
     * @param arg the value for a setter, or null to call the no-arg getter
     * @return the getter's value, or 0 after a setter call
     * @throws ReflectiveOperationException if the static is not reachable
     */
    private static int callStreamingStatic(Class<?> cls, String name, Integer arg)
            throws ReflectiveOperationException {
        if (arg == null)
            return ((Integer) cls.getMethod(name).invoke(null)).intValue();
        cls.getMethod(name, int.class).invoke(null, arg);
        return 0;
    }

    /**
     * <p>The band of one parameter, as a registered pair of bounds.
     *
     * @param name the registered parameter key
     * @return the parameter, never null - the case fails if the key is missing
     */
    private static Tuner.TunableParam param(String name) {
        for (Object p : params()) {
            Tuner.TunableParam tp = (Tuner.TunableParam) p;
            if (tp.getName().equals(name))
                return tp;
        }
        throw new AssertionError(name + " is not registered");
    }

    /**
     * <p>Asserts one band equals the transport's clamp bounds and holds its default.
     *
     * @param name the registered parameter key
     * @param floor the bound {@code PeerState} clamps up to
     * @param ceiling the bound {@code PeerState} clamps down to
     * @param shippedDefault the value {@code PeerState} uses when unconfigured
     */
    private static void assertBandHolds(String name, int floor, int ceiling, int shippedDefault) {
        Tuner.TunableParam tp = param(name);
        assertEquals(name + " band floor", floor, tp.getMin());
        assertEquals(name + " band ceiling", ceiling, tp.getMax());
        assertTrue(name + " band must hold the shipped default " + shippedDefault,
                   tp.getMin() <= shippedDefault && tp.getMax() >= shippedDefault);
    }
}
