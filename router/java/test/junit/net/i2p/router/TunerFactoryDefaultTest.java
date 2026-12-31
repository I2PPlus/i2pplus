package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import net.i2p.router.networkdb.kademlia.IterativeSearchJob;
import net.i2p.router.transport.udp.EstablishmentManager;
import net.i2p.router.transport.udp.PeerState;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>What a tuned parameter treats as the value the code ships.
 * <p>A parameter used to take its factory default from its own runtime value, and
 * that value is whatever the subsystem holds when the Tuner is built - an
 * operator's {@code router.config} entry, or a cap an earlier session left
 * behind. Measured live on 2026-12-15: a {@code router.config} holding
 * {@code netdb.singleSearchTime=1000} made 1,000 the shipped default, 1,000 sat
 * below the parameter's 2,500-8,000 band, and the Tuner's own report said so -
 * {@code netdb.singleSearchTime default 1000 outside 2500-6000}. The revert
 * target was then pinned to the band floor, and because 1,000 also sat inside the
 * stored 1,000-6,000 range, that range read as a deliberate narrowing and pinned
 * the ceiling at 6,000 - exactly the value the code ships - so the per-peer search
 * budget could not grow above its own default while LeaseSet searches were failing
 * for hours.
 *
 * <p>Every case here forces the runtime value away from the shipped one before
 * the Tuner is built, so a parameter that still reads its default off the live
 * value fails instead of passing vacuously.
 *
 * @since 0.9.72+
 */
public class TunerFactoryDefaultTest {

    /** <p>The tuner under test, built once against an isolated context. */
    private static Tuner _tuner;

    /** <p>Context kept for the runtime-value assertions, never null once set up. */
    private static RouterContext _ctx;

    /** <p>Runtime values to put back after the cases, so the JVM is left clean. */
    private static long _prevMaxSearchTime;

    /**
     * <p>Builds a tuner with every runtime value below forced away from the value
     * the code ships. Without a context every case here is skipped rather than
     * passed.
     */
    @BeforeClass
    public static void setUp() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        _ctx = ctx;
        _prevMaxSearchTime = IterativeSearchJob.getMaxSearchTime();
        IterativeSearchJob.setSingleSearchTime(1000);
        IterativeSearchJob.setMaxSearchTime(10000);
        IterativeSearchJob.setSearchLimit(11);
        EstablishmentManager.setMaxConcurrentEstablish(1024);
        RouterThrottleImpl.setMaxProcessingTime(8000);
        RouterThrottleImpl.setThrottleRejectExponent(3);
        PeerState.setOutboundQueueSize(1000);
        try {
            _tuner = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner unavailable in this context", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /**
     * <p>Clears the tuner overrides the cases armed, so a later test in the same
     * JVM reads the un-tuned subsystem defaults as it expects to.
     */
    @AfterClass
    public static void tearDown() {
        IterativeSearchJob.setSingleSearchTime(-1);
        IterativeSearchJob.setMaxSearchTime((int) _prevMaxSearchTime);
        IterativeSearchJob.setSearchLimit(-1);
        EstablishmentManager.setMaxConcurrentEstablish(-1);
        RouterThrottleImpl.setMaxProcessingTime(-1);
        RouterThrottleImpl.setThrottleRejectExponent(-1);
        PeerState.setOutboundQueueSize(-1);
    }

    /** <p>Runs the cases against the tuner built above; it holds no state. */
    public TunerFactoryDefaultTest() {}

    /**
     * <p>The runtime values the cases armed really are what the subsystems report.
     * Without this the assertions below would pass on a tuner whose parameters were
     * never handed a foreign value at all.
     */
    @Test
    public void runtimeValuesAreForcedAwayFromTheShippedOnes() {
        assertEquals(1000, IterativeSearchJob.getSingleSearchTime(_ctx, 6000));
        assertEquals(10000, IterativeSearchJob.getMaxSearchTime());
        assertEquals(11, IterativeSearchJob.getSearchLimit(_ctx, 16));
        assertEquals(1024, EstablishmentManager.getMaxConcurrentEstablishTuned(_ctx));
        assertEquals(8000, RouterThrottleImpl.getMaxProcessingTimeTuned(_ctx));
        assertEquals(3, RouterThrottleImpl.getThrottleRejectExponent(_ctx));
        assertEquals(1000, PeerState.getOutboundQueueSize(_ctx, 0));
    }

    /**
     * <p>The parameters whose runtime value comes from an operator property or a
     * live static take their default from the code that ships it, with that value
     * sitting in the way.
     */
    @Test
    public void liveValueIsNotTheShippedDefault() {
        assertEquals("netdb.singleSearchTime",
                     IterativeSearchJob.getDefaultSingleSearchTimeMs(),
                     factoryDefault("netdb.singleSearchTime"));
        assertEquals("netdb.maxSearchTime",
                     IterativeSearchJob.getDefaultMaxSearchTimeMs(),
                     factoryDefault(IterativeSearchJob.PROP_MAX_SEARCH_TIME));
        assertEquals("netdb.searchLimit",
                     IterativeSearchJob.getDefaultSearchLimit(false, 0),
                     factoryDefault("netdb.searchLimit"));
        assertEquals("i2np.udp.maxConcurrentEstablish",
                     EstablishmentManager.getDefaultLowMaxConcurrentEstablish(),
                     factoryDefault("i2np.udp.maxConcurrentEstablish"));
        assertEquals("router.defaultProcessingTimeThrottle",
                     RouterThrottleImpl.getDefaultMaxProcessingTimeMs(),
                     factoryDefault("router.defaultProcessingTimeThrottle"));
        assertEquals("router.throttleRejectExponent",
                     RouterThrottleImpl.getDefaultThrottleRejectExponent(),
                     factoryDefault("router.throttleRejectExponent"));
        assertEquals("router.peerOutboundQueueSize",
                     Math.max(50, PeerState.getDefaultOutboundQueueSize()),
                     factoryDefault("router.peerOutboundQueueSize"));
        assertEquals("router.maxParticipatingTunnels",
                     RouterThrottleImpl.getDefaultMaxTunnels(),
                     factoryDefault("router.maxParticipatingTunnels"));
    }

    /**
     * <p>The shipped figures the parameters declare are the ones the code itself
     * runs with. If a constant moves, the case above follows it and this one pins
     * the numbers the tuning bands were sized around.
     */
    @Test
    public void theShippedDefaultsAreTheCodeOwnBudgets() {
        assertEquals(6000, IterativeSearchJob.getDefaultSingleSearchTimeMs());
        assertEquals(15000, IterativeSearchJob.getDefaultMaxSearchTimeMs());
        assertEquals(32, IterativeSearchJob.getDefaultSearchLimit(false, 0));
        assertEquals(24, IterativeSearchJob.getDefaultSearchLimit(true, 61 * 60 * 1000L));
        assertEquals(10, RouterThrottleImpl.getDefaultThrottleRejectExponent());
        assertTrue("low-profile handshake cap out of the expected range",
                   EstablishmentManager.getDefaultLowMaxConcurrentEstablish() >= 128 &&
                   EstablishmentManager.getDefaultLowMaxConcurrentEstablish() <= 512);
        assertTrue("shipped outbound queue depth out of the expected range",
                   PeerState.getDefaultOutboundQueueSize() >= 16 &&
                   PeerState.getDefaultOutboundQueueSize() <= 64);
    }

    /**
     * <p>A declared default has to be reachable: inside the band the parameter was
     * constructed with. A default outside it is clamped to the band edge, which is
     * what turned the stale 1,000 into a permanent pin at the floor, and the Tuner
     * reports it on every pinned-parameter row forever.
     */
    @Test
    public void declaredDefaultsSitInsideTheirBand() {
        for (String name : new String[] {"netdb.singleSearchTime",
                                         IterativeSearchJob.PROP_MAX_SEARCH_TIME,
                                         "netdb.searchLimit",
                                         "i2np.udp.maxConcurrentEstablish",
                                         "router.defaultProcessingTimeThrottle",
                                         "router.throttleRejectExponent",
                                         "router.peerOutboundQueueSize",
                                         "router.maxParticipatingTunnels"}) {
            int def = factoryDefault(name);
            int min = intField(param(name), "_defaultMin");
            int max = intField(param(name), "_defaultMax");
            assertTrue(name + " default " + def + " outside " + min + '-' + max,
                       def >= min && def <= max);
        }
    }

    /**
     * <p>The LeaseSet lookup ceiling tracks the search round above the shipped cap,
     * not just below it. The setter clamps to the live search-time cap, so a ceiling
     * min()'d with the constructor's 15s left the LeaseSet deadline 5s short of a
     * 20s search round this very tuner had widened - on a live router the parameter
     * read 15,000 of 15,000 while its own SEARCH_CAP sat at 20,000.
     */
    @Test
    public void lsLookupCeilingTracksTheSearchRoundUpward() {
        long searchBefore = IterativeSearchJob.getMaxSearchTime();
        try {
            IterativeSearchJob.setMaxSearchTime(20_000);
            Object p = param("MAX_LS_LOOKUP_TIME");
            Method m = null;
            for (Class<?> c = p.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    m = c.getDeclaredMethod("getDefaultMax", RouterContext.class);
                    break;
                } catch (NoSuchMethodException nsme) {
                    // keep walking up to the class that declares it
                }
            }
            if (m == null) {
                throw new AssertionError("no getDefaultMax on " + p.getClass());
            }
            m.setAccessible(true);
            int ceiling = (Integer) m.invoke(p, _ctx);
            assertEquals("the ceiling must reach a widened search round",
                         20_000, ceiling);
            assertEquals("the ceiling helper agrees with the setter",
                         Tuner.lsLookupCeilingMs(), ceiling);
        } catch (ReflectiveOperationException roe) {
            throw new AssertionError("getDefaultMax is not callable", roe);
        } finally {
            IterativeSearchJob.setMaxSearchTime((int) searchBefore);
        }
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

    /**
     * <p>The value a parameter treats as the one the code ships.
     *
     * @param name the parameter key
     * @return that value
     */
    private static int factoryDefault(String name) {
        return intField(param(name), "_factoryDefault");
    }

    /**
     * <p>Reads a private int off a parameter or one of its superclasses.
     *
     * @param param the parameter instance
     * @param field the field name
     * @return the field's value
     */
    private static int intField(Object param, String field) {
        for (Class<?> c = param.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(field);
                f.setAccessible(true);
                return f.getInt(param);
            } catch (NoSuchFieldException nsfe) {
                // keep walking up to BaseParam, which holds these
            } catch (IllegalAccessException iae) {
                throw new AssertionError(field + " is not readable", iae);
            }
        }
        throw new AssertionError("no " + field + " on " + param.getClass());
    }
}
