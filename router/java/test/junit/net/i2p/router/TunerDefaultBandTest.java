package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import net.i2p.router.transport.ntcp.NTCPTransport;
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
 * <p>Some bands exclude their shipped default on purpose - a sentinel default, or a
 * floor scaled from cores or heap. Those are listed with the reason, split into the
 * ones that violate on every machine and the ones whose violation follows the heap,
 * the slow flag, or whether the module holding the default is on this classpath.
 * Every violation must be in one of the two lists, so a new accidental one fails,
 * and every unconditional exception is still checked to be needed, so an exception
 * cannot outlive the band it was written for.
 *
 * @since 0.9.72+
 */
public class TunerDefaultBandTest {

    /** <p>The tuner under test, built once against an isolated context. */
    private static Tuner _tuner;

    /** <p>Accessor for the package-private factory default of a parameter. */
    private static Field _defaultField;

    /**
     * <p>Parameters whose band deliberately does not hold the shipped default on
     * any machine, and why. Keyed by parameter name.
     * <p>A parameter whose untuned value the Tuner reads through a band clamp is not
     * listed: the clamp makes the default the Tuner records an in-band value, so there
     * is no violation to excuse. {@code router.tunnel.perTunnelBweDivisor} is that
     * case - the dispatcher derives a divisor of 100, the band stops at 40, and
     * {@link TunerPerTunnelDivisorBandTest} pins the cap instead of this list.
     */
    private static final Map<String, String> DELIBERATE = new HashMap<String, String>();

    /**
     * <p>Parameters that violate on some machines and not on others, because the
     * band floor or the shipped default is scaled from heap, cores, the slow
     * flag, or whether the module that owns the default is on this classpath.
     * Listed so a violation here is recognised rather than mistaken for a broken
     * band, and so a violation of anything outside both maps still fails.
     */
    private static final Map<String, String> CONDITIONAL = new HashMap<String, String>();

    static {
        DELIBERATE.put("i2p.tunnel.targetBuffer",
                       "the shipped 0 means unset; the rule never parks a pool at zero spares");
        DELIBERATE.put("ntcp.sendPool.capacity",
                       "the band floor is scaled from cores, above the shipped pool size");
        DELIBERATE.put("crypto.x25519.precalcMin",
                       "the band floor is scaled from cores and heap, far above the shipped pool size");
        CONDITIONAL.put("i2p.streaming.minResendDelay",
                        "the band floor is above the shipped 100ms, but only where streaming is on the "
                        + "classpath — without it the runtime value reads as the 300ms floor itself");
        CONDITIONAL.put("crypto.edh.precalcMin",
                        "the band floor and the factory's own default scale from heap on different divisors "
                        + "(256MB in the Tuner, 128MB in Elg2KeyFactory), so which is higher follows the heap");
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
     * <p>Calls one of the two report-exemption hooks of a parameter.
     *
     * @param param the registered parameter
     * @param name the hook name, {@code rangeTracksLiveState} or
     *             {@code bandExcludesShippedDefault}
     * @return what the hook answers for that parameter
     */
    private static boolean hook(Object param, String name) {
        for (Class<?> c = param.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return (Boolean) m.invoke(param);
            } catch (NoSuchMethodException nsme) {
                // keep walking up to BaseParam, which declares both hooks
            } catch (ReflectiveOperationException re) {
                throw new AssertionError(name + " is not callable", re);
            }
        }
        throw new AssertionError("no " + name + " on " + param.getClass());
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
     * <p>Every band either holds its shipped default or is listed as deliberate or
     * machine-conditional. An unlisted violation is a band narrower than the value
     * the code ships, which is the defect this class exists to catch.
     */
    @Test
    public void everyBandHoldsItsDefaultOrIsListed() {
        Set<String> found = new TreeSet<String>(outOfBand());
        found.removeAll(DELIBERATE.keySet());
        found.removeAll(CONDITIONAL.keySet());
        assertEquals("parameters whose band cannot hold the shipped default",
                     Collections.emptySet(), found);
    }

    /**
     * <p>Every unconditional exception is still needed - a band that has since been
     * widened must drop its exception rather than hide the fix. Conditional
     * exceptions are not checked here: they hold on some machines by construction.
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
     * <p>Every unconditional exception is exempt from the pinned-parameter report
     * as well as from this list. The report calls a default that sits outside its
     * band a range that needs editing, and for these parameters the band was sized
     * that way on purpose, so the row is something nobody can act on - measured live
     * it wrote {@code udp.peer.concurrentMaxMessages default 256 outside 768-1024}
     * into every report on a 24-core router. A parameter listed here as deliberate
     * but not exempted in the Tuner is that row coming back.
     */
    @Test
    public void everyDeliberateExceptionIsExemptFromTheReport() {
        for (Map.Entry<String, String> entry : DELIBERATE.entrySet()) {
            Object p = param(entry.getKey());
            assertTrue(entry.getKey() + " is deliberate but the report still names it (" +
                       entry.getValue() + ')',
                       hook(p, "rangeTracksLiveState") || hook(p, "bandExcludesShippedDefault"));
        }
    }

    /**
     * <p>Does this parameter compute a band bound instead of using the one its
     * constructor was handed?
     *
     * @param param the registered parameter
     * @param name the band method, {@code getDefaultMin} or {@code getDefaultMax}
     * @return true when a parameter class, and not the base, declares the method
     */
    private static boolean overridesBandMethod(Object param, String name) {
        for (Class<?> c = param.getClass(); c != null; c = c.getSuperclass()) {
            if ("BaseParam".equals(c.getSimpleName()))
                return false;
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == 1)
                    return true;
            }
        }
        return false;
    }

    /**
     * <p>Every parameter that recomputes its band from live state says so. The band a
     * constructor is handed is what a persisted value is clamped against at startup,
     * and for these parameters it is a placeholder: measured on a live router the RED
     * queue thresholds lost a tuned 2,352,751 bytes to a 131,072-byte placeholder
     * ceiling on every startup, and the ladder started again from that ceiling.
     */
    @Test
    public void everyScaledBandSaysSo() {
        Set<String> silent = new TreeSet<String>();
        for (Object p : params()) {
            Tuner.TunableParam tp = (Tuner.TunableParam) p;
            if ((overridesBandMethod(p, "getDefaultMin") ||
                 overridesBandMethod(p, "getDefaultMax")) &&
                !hook(p, "bandScalesWithLiveState"))
                silent.add(tp.getName());
        }
        assertEquals("parameters with a band computed from live state that do not say so",
                     Collections.emptySet(), silent);
    }

    /**
     * <p>The RED queue thresholds are exempt from the same row. Their band brackets the
     * threshold {@code SyntheticREDQueue} ships with at the router's bandwidth share,
     * and the constant the parameter is constructed with is a placeholder a fast
     * router's floor sits eight times above - measured live, 65,536 against a floor of
     * 583,437 - so the row named both parameters in every report with nothing in it to
     * act on.
     */
    @Test
    public void redPairIsExemptFromTheDefaultOutOfRangeRow() {
        for (String name : new String[] {"RED_MIN_THRESHOLD", "RED_MAX_THRESHOLD"}) {
            Object p = param(name);
            assertTrue(name + " has a placeholder default but the report still names it",
                       hook(p, "bandExcludesShippedDefault") || hook(p, "rangeTracksLiveState"));
        }
    }

    /**
     * <p>The UDP concurrent-message floor is the cap the transport ships, not a figure
     * scaled from cores.
     * <p>The floor was {@code cores * 32} - 768 on a 24-core router - for a per-peer
     * flow-control window, and the transport ships 256. A persisted 288 was therefore
     * out of range and every pass raised it to 768, while the peers on that router held
     * 1.8 messages in flight. A floor above the shipped cap means the ladder can never
     * return the cap the stack chose, whatever its signals say.
     */
    @Test
    public void concurrentMessagesFloorIsTheShippedCap() {
        Tuner.TunableParam tp = param("udp.peer.concurrentMaxMessages");
        int shipped = PeerState.getDefaultMaxConcurrentMessages();
        assertEquals("floor is not the cap the transport ships", shipped, tp.getMin());
        assertTrue("ceiling " + tp.getMax() + " must still leave the ladder room",
                   tp.getMax() > shipped);
    }

    /**
     * <p>The UDP send-window band is the transport's own clamp bounds, so it holds
     * the 32KB a slow system ships with as well as the 128KB a normal one does.
     * Floored at 64KB it could not: on a slow router the Tuner's revert-to-default
     * and its healing of a persisted value both landed above the value
     * {@code PeerState} starts from.
     */
    @Test
    public void sendWindowBandMatchesTheTransportClamp() {
        assertBandHolds("udp.peer.maxSendWindow", PeerState.getMinSendWindowFloor(),
                        PeerState.getMaxSendWindowCeiling(), PeerState.getMaxSendWindow());
    }

    /**
     * <p>The NTCP selector band reaches the ceiling {@code EventPumper} clamps to,
     * which on a slow system is the 100ms idle delay it ships with, not the 20ms
     * the idle-spin controller raises to on its own. A band stopping at 20 could
     * neither hold nor restore the slow system's default.
     */
    @Test
    public void selectorDelayBandMatchesTheTransportClamp() {
        Tuner.TunableParam tp = param("SELECTOR_LOOP_DELAY");
        int ceiling = (int) NTCPTransport.getSelectorLoopDelayCeiling();
        long shipped = NTCPTransport.getSelectorLoopDelay();
        assertEquals("SELECTOR_LOOP_DELAY band ceiling equals the setter's clamp", ceiling, tp.getMax());
        assertTrue("SELECTOR_LOOP_DELAY band must hold the shipped default " + shipped,
                   tp.getMin() <= shipped && tp.getMax() >= shipped);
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
