package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests which reachability test {@link PeerTestEvent#selectTest} runs, the
 * decision the timer makes before it takes the manager's monitor.
 * <p>The forced-test intervals are the load-bearing part: a forced test may not
 * start while the previous test of that family is still running, so the floor is
 * MIN_TEST_FREQUENCY, and a family that is not forced is only re-tested after
 * TEST_FREQUENCY. The family filters are the other half - IPv6 is only tested
 * when we have an address for it, IPv4 only when IPv6 is not the sole family,
 * and a family configured firewalled is never tested at all.
 *
 * @since 0.9.72+
 */
public class PeerTestSelectionTest {

    /**
     * <p>Holds the selection cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public PeerTestSelectionTest() {
    }

    /** <p>Long enough that neither interval blocks a test. */
    private static final long DUE = PeerTestEvent.TEST_FREQUENCY * 4;

    /** <p>Short enough that the periodic interval blocks a test. */
    private static final long RECENT = PeerTestEvent.TEST_FREQUENCY / 4;

    /** <p>Between the two intervals - past the forced floor, before the periodic one. */
    private static final long SINCE_FORCED = PeerTestEvent.MIN_TEST_FREQUENCY;

    /**
     * <p>A forced test runs once the forced floor has passed, even though the
     * periodic interval has not.
     */
    @Test
    public void testForcedIPv4RunsBeforeThePeriodicInterval() {
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV4, SINCE_FORCED, DUE,
                                              false, false, false, true, false));
    }

    /**
     * <p>One ms short of the forced floor and the forced test does not run, so a
     * test cannot start while the previous one of that family may still be
     * running. The periodic arm is short too, so nothing runs at all.
     */
    @Test
    public void testForcedBelowTheFloorIsNotRun() {
        long justShort = PeerTestEvent.MIN_TEST_FREQUENCY - 1;
        assertEquals(PeerTestEvent.TEST_NONE,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV4, justShort, justShort,
                                              false, false, false, true, false));
    }

    /**
     * <p>A forced IPv6 test needs an IPv6 address - without one the force is
     * ignored and the periodic IPv4 test is what runs.
     */
    @Test
    public void testForcedIPv6WithoutAnAddressIsSkipped() {
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV6, DUE, SINCE_FORCED,
                                              false, false, false, false, false));
    }

    /**
     * <p>A family configured firewalled is never tested, forced or otherwise, and
     * the force flag does not override that.
     */
    @Test
    public void testFirewalledFamilyIsNeverTested() {
        assertEquals(PeerTestEvent.TEST_NONE,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV4, DUE, DUE,
                                              true, true, false, false, false));
        // IPv4 firewalled, IPv6 forced and due, and we do have an IPv6 address
        assertEquals(PeerTestEvent.TEST_V6,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV6, DUE, SINCE_FORCED,
                                              true, false, false, true, false));
    }

    /**
     * <p>With both families forced and both past the floor, IPv4 goes first, as
     * it did before the decision was extracted - the IPv6 force stays set and is
     * picked up on the next pass.
     */
    @Test
    public void testBothForcedRunsIPv4First() {
        int both = PeerTestEvent.FORCE_IPV4 | PeerTestEvent.FORCE_IPV6;
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(both, SINCE_FORCED, SINCE_FORCED,
                                              false, false, false, true, false));
    }

    /**
     * <p>The periodic pass alternates families: when the last test was IPv6, the
     * IPv4 test goes first, and when it was IPv4, IPv6 goes first if we have an
     * address for it. Neither family starves the other.
     */
    @Test
    public void testPeriodicPassAlternatesFamilies() {
        // last test was IPv6, so IPv4 is preferred
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, DUE, DUE,
                                              false, false, true, true, false));
        // last test was IPv4, so IPv6 goes first
        assertEquals(PeerTestEvent.TEST_V6,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, DUE, DUE,
                                              false, false, false, true, false));
        // and with no IPv6 address, IPv4 takes the pass
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, DUE, DUE,
                                              false, false, false, false, false));
    }

    /**
     * <p>An IPv6-only configuration never runs an IPv4 test - there is no IPv4
     * address to advertise, so the result could not be used.
     */
    @Test
    public void testIPv6OnlyNeverTestsIPv4() {
        assertEquals(PeerTestEvent.TEST_V6,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, DUE, DUE,
                                              false, false, true, true, true));
        // forced as well, and still no IPv4 test from the periodic arms. The forced
        // arm does not consult the family config, so an IPv4 force is honoured here
        // (pinned as the current behaviour, not asserted as desirable)
        assertEquals(PeerTestEvent.TEST_V6,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV6, DUE, SINCE_FORCED,
                                              false, false, true, true, true));
        // with no IPv6 address either, the IPv6 arms have nothing to run, and the
        // forced IPv4 arm is honoured because it does not consult the family config
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.FORCE_IPV4, DUE, DUE,
                                              false, false, true, false, true));
    }

    /**
     * <p>The periodic interval is inclusive at exactly TEST_FREQUENCY and refuses
     * one ms earlier, for both families.
     */
    @Test
    public void testPeriodicIntervalBoundary() {
        long at = PeerTestEvent.TEST_FREQUENCY;
        long short1 = PeerTestEvent.TEST_FREQUENCY - 1;
        assertEquals(PeerTestEvent.TEST_V4,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, at, at,
                                              false, false, true, true, false));
        assertEquals(PeerTestEvent.TEST_V6,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, short1, at,
                                              false, false, true, true, false));
        assertEquals(PeerTestEvent.TEST_NONE,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, short1, short1,
                                              false, false, true, true, false));
    }

    /**
     * <p>Nothing forced and nothing due: the timer runs no test, which is the
     * case that used to log two epoch dates for a family never tested.
     */
    @Test
    public void testNothingDueRunsNoTest() {
        assertEquals(PeerTestEvent.TEST_NONE,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, RECENT, RECENT,
                                              false, false, true, true, false));
        // a family never tested at all (age 0) is not due either
        assertEquals(PeerTestEvent.TEST_NONE,
                     PeerTestEvent.selectTest(PeerTestEvent.NO_FORCE, 0, 0,
                                              false, false, true, true, false));
    }

    /**
     * <p>A forced family that is not past the minimum interval yet is woken when
     * it becomes eligible, not a whole interval later - the delay a caller asked
     * for is a promise, and selectTest skips a forced family it considers too
     * recent.
     */
    @Test
    public void testAPendingForceWakesWhenTheFamilyIsEligible() {
        long min = PeerTestEvent.MIN_TEST_FREQUENCY;
        int v4 = PeerTestEvent.FORCE_IPV4;
        // forced 40 s after the last test of that family, so eligible in 5 s
        assertEquals(min - 40_000L, PeerTestEvent.forceDelay(v4, 40_000L, DUE));
        // already eligible: the next pass is an interval away, not a spin
        assertEquals(min, PeerTestEvent.forceDelay(v4, min, DUE));
        // a family never tested at all is eligible now
        assertEquals(min, PeerTestEvent.forceDelay(v4, 0, DUE));
    }

    /**
     * <p>Two families forced at different ages wake for the one that becomes
     * eligible first, and nothing pending leaves the ordinary interval alone.
     */
    @Test
    public void testTwoPendingForcesWakeForTheSoonest() {
        long min = PeerTestEvent.MIN_TEST_FREQUENCY;
        int both = PeerTestEvent.FORCE_IPV4 | PeerTestEvent.FORCE_IPV6;
        assertEquals(min - 44_000L, PeerTestEvent.forceDelay(both, 44_000L, 10_000L));
        int none = PeerTestEvent.NO_FORCE;
        assertEquals(min, PeerTestEvent.forceDelay(none, 10_000L, 10_000L));
    }
}
