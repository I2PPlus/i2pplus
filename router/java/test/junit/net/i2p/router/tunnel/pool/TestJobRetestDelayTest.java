package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import net.i2p.router.TunnelTestStatus;
import net.i2p.router.tunnel.TunnelCreatorConfig;

import org.junit.Test;

/**
 * <p>Contract tests for the retest cadence: {@link TestJob#suspectTunnel},
 * {@link TestJob#baseRetestDelay} and {@link TestJob#applyFailureBackoff}.
 *
 * <p>The cadence has to do two opposite jobs at once — keep the test queue from
 * saturating, and react to a failure inside the tunnel's remaining lifetime.
 * The old order asked the pool's success rate before the tunnel's own record,
 * so on a router whose tests pass every tunnel in the pool, including one
 * condemned a second earlier, got the healthy-tunnel 4x delay and then the
 * two-minute retest floor on top of it.
 *
 * @since 0.9.72+
 */
public class TestJobRetestDelayTest {

    /**
     * <p>The configured minimum test delay used throughout, in ms — the same
     * default {@code i2p.tunnel.testJob.minTestDelay} ships with.
     */
    private static final int MIN = 30_000;

    /**
     * <p>Runs the cadence cases; holds no state.
     */
    public TestJobRetestDelayTest() {}

    // ---- which tunnel is the one that needs a reading ----

    /** <p>A tunnel the pool has already condemned is the one it needs a reading on. */
    @Test
    public void aCondemnedTunnelIsSuspect() {
        assertTrue(TestJob.suspectTunnel(TunnelTestStatus.FAILING, 0, 0));
        assertTrue(TestJob.suspectTunnel(TunnelTestStatus.FAILED, 0, 0));
    }

    /** <p>A soft send failure is what condemns most tunnels in practice. */
    @Test
    public void aSoftSendFailureMakesTheTunnelSuspect() {
        assertTrue(TestJob.suspectTunnel(TunnelTestStatus.GOOD, 0, 1));
        assertTrue(TestJob.suspectTunnel(TunnelTestStatus.GOOD, 1, 0));
    }

    /** <p>A tunnel that has said nothing about itself is not the priority case. */
    @Test
    public void aCleanTunnelIsNotSuspect() {
        assertFalse(TestJob.suspectTunnel(TunnelTestStatus.GOOD, 0, 0));
        assertFalse("an untested tunnel has said nothing about itself",
                    TestJob.suspectTunnel(TunnelTestStatus.UNTESTED, 0, 0));
        assertFalse(TestJob.suspectTunnel(null, 0, 0));
    }

    // ---- the tunnel's own record comes before the pool's ----

    /** <p>The pool's success rate must not decide a suspect tunnel's cadence. */
    @Test
    public void suspectTunnelGetsTheFastestRetestWhateverThePoolRate() {
        for (float rate : new float[] {0f, 0.5f, 0.9f, 1.0f}) {
            assertEquals("rate " + rate, MIN, TestJob.baseRetestDelay(rate, true, MIN));
        }
    }

    /**
     * <p>The regression: a healthy tunnel in a pool whose tests pass keeps the
     * slow cadence — that is what keeps the queue free for the suspect ones.
     */
    @Test
    public void aHealthyTunnelInAPoolThatPassesWaits() {
        assertEquals(MIN * 4, TestJob.baseRetestDelay(1.0f, false, MIN));
        assertEquals(MIN * 3 / 2, TestJob.baseRetestDelay(0.75f, false, MIN));
    }

    /** <p>A flaky pool with a clean tunnel: unproven, not unreliable. */
    @Test
    public void anUnprovenTunnelInAFlakyPoolGetsRoomToSettle() {
        assertEquals(MIN * 2, TestJob.baseRetestDelay(0.5f, false, MIN));
        assertEquals(MIN * 2, TestJob.baseRetestDelay(0f, false, MIN));
    }

    // ---- the failure backoff is bounded, and it is about test failures ----

    /** <p>The backoff starts at three test failures and grows one step each. */
    @Test
    public void backoffStartsAtThreeTestFailures() {
        assertEquals(MIN, TestJob.applyFailureBackoff(MIN, 0, MIN));
        assertEquals(MIN, TestJob.applyFailureBackoff(MIN, 2, MIN));
        assertEquals(MIN + 2 * MIN, TestJob.applyFailureBackoff(MIN, 3, MIN));
        assertEquals(MIN + 3 * MIN, TestJob.applyFailureBackoff(MIN, 4, MIN));
    }

    /**
     * <p>The failure counter saturates, so an unbounded term was a constant for
     * every tunnel with three or more failures and the delay cap swallowed it.
     */
    @Test
    public void backoffStopsScalingOnceTheCounterSaturates() {
        assertEquals(TestJob.applyFailureBackoff(MIN, 4, MIN),
                     TestJob.applyFailureBackoff(MIN, TunnelCreatorConfig.FAILURE_COUNT_CEILING, MIN));
        assertEquals(MIN + TestJob.FAILURE_BACKOFF_MAX_STEPS * MIN,
                     TestJob.applyFailureBackoff(MIN, 1000, MIN));
    }

    /**
     * <p>The bounded backoff never leaves a failing tunnel waiting longer than a
     * healthy one in a healthy pool — the old unbounded term put every failing
     * tunnel at the delay cap, twice as long as a healthy tunnel's cadence.
     */
    @Test
    public void aFailingTunnelNeverWaitsLongerThanAHealthyOne() {
        int healthy = TestJob.baseRetestDelay(1.0f, false, MIN);
        int failing = TestJob.applyFailureBackoff(MIN, TunnelCreatorConfig.FAILURE_COUNT_CEILING, MIN);
        assertTrue("failing " + failing + " > healthy " + healthy, failing <= healthy);
    }

    /**
     * <p>The whole ordering, floor included: a failing tunnel is retested four
     * times as often as a healthy one in a pool whose tests pass. Without the
     * floor exemption the scaling above is decorative - both would come back at
     * the two-minute gap and the pool would learn about a condemnation a quarter
     * of the tunnel's lifetime later.
     */
    @Test
    public void aFailingTunnelIsRetestedSoonerThanAHealthyOne() {
        int gap = 120_000;
        int healthy = TestJob.applyMinRetestGap(TestJob.baseRetestDelay(1.0f, false, MIN), gap, false);
        int failing = TestJob.applyMinRetestGap(TestJob.baseRetestDelay(1.0f, true, MIN), gap, true);
        assertEquals(gap, healthy);
        assertEquals(MIN, failing);
        assertEquals("four times as often", healthy / failing, 4);
    }
}
