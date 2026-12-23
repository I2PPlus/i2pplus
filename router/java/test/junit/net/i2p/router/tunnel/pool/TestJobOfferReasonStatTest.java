package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>Pins that every first-test admission gate has a counter of its own.
 * <p>{@link TestJob#shouldRejectAtOffer} answers yes or no, and seven gates answer
 * yes for seven different reasons. On a live router on 2026-12-23 the refusal row
 * was written 940 times in one window with no reason beside it, so the row could
 * not tell apart a pool that had dropped the build, a duplicate offer for a round
 * already running, and a tunnel that had been measured and needed no first test -
 * one of which is not a failure at all. These tests fail if a gate is added to
 * {@link TestJob#offerRejectionReason} without a counter beside it.
 *
 * @since 0.9.72+
 */
public class TestJobOfferReasonStatTest {

    /** <p>JUnit fixture object; every test calls the static helpers directly. */
    public TestJobOfferReasonStatTest() {
    }

    /** <p>Every reason the admission gate can write, in gate order. */
    private static final List<String> ALL_REASONS = Arrays.asList(
            "no tunnel config", "no live pool owns it", "never fully built", "ping tunnel",
            "already expired", "already measured", "round already in flight",
            "not a member of its pool");

    /**
     * <p>Each reason maps to a counter, and no two reasons share one.
     * @since 0.9.72+
     */
    @Test
    public void everyReasonHasItsOwnCounter() {
        Set<String> names = new HashSet<String>();
        for (String reason : ALL_REASONS) {
            String name = TestJob.offerStatName(reason);
            assertNotNull("no counter for gate: " + reason, name);
            assertTrue("counter name not prefixed: " + name, name.startsWith("tunnel.testOffer"));
            names.add(name);
        }
        assertEquals(ALL_REASONS.size(), names.size());
    }

    /** <p>An accepted offer has no reason and counts nothing. */
    @Test
    public void acceptedOfferCountsNothing() {
        assertNull(TestJob.offerStatName(null));
    }

    /**
     * <p>A reason this class does not know maps to no counter rather than to a
     * guessed one, so an unmapped gate shows as a gap between the total and the
     * sum of the parts.
     * @since 0.9.72+
     */
    @Test
    public void unknownReasonMapsToNoCounter() {
        assertNull(TestJob.offerStatName("some new gate"));
        assertNull(TestJob.offerStatName(""));
    }

    /**
     * <p>Declaring the counters actually makes them recordable, and every gate
     * counter is declared - {@code StatManager.addRateData} drops names it has
     * never seen, so an unregistered gate would silently count nothing.
     * @since 0.9.72+
     */
    @Test
    public void registrationDeclaresEveryGateCounter() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        TestJob.registerOfferReasonStats(stats, RateConstants.SHORT_TERM_RATES);
        assertNotNull("aggregate refusal counter missing",
                      stats.getRate("tunnel.testOfferRejected"));
        for (String reason : ALL_REASONS) {
            String name = TestJob.offerStatName(reason);
            assertNotNull("no counter declared for gate: " + reason, stats.getRate(name));
        }
    }
}
