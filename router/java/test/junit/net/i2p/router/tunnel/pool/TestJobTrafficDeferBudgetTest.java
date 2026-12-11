package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import net.i2p.router.TunnelTestStatus;

import org.junit.Test;

/**
 * <p>Unit tests for the traffic-defer budget
 * ({@link TestJob#trafficDeferDecision}).  The GOOD-tunnel traffic defer
 * re-checks contention every 5-30 s and had no exit: a tunnel on a busy pool
 * deferred for its whole lifetime, each poll holding a job, an instance slot
 * and a test registration. Measured over 25 minutes: 1,622 deferral rounds
 * against 335 rounds that sent a test. These tests pin the bound that makes
 * it terminate, and that spending it is distinguishable from an ebb.
 *
 * @since 0.9.72+
 */
public class TestJobTrafficDeferBudgetTest {

    private static final long NOW = 1_000_000L;

    /** <p>A GOOD tunnel that carried traffic 30 s ago, with slots contended. */
    private static final long BUSY_TRAFFIC = NOW - 30_000L;

    /** <p>In-flight and cap with no free test slot. */
    private static final int CONTENDED = 64;
    private static final int CAP = 64;

    /**
     * <p>Below the budget, a contended round on a busy GOOD tunnel waits.
     */
    @Test
    public void testDefersWhileBudgetRemains() {
        for (int spent = 0; spent < TestJob.MAX_TRAFFIC_DEFERRALS; spent++) {
            assertEquals("spent " + spent, TestJob.TrafficDeferDecision.DEFER,
                         TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                      CONTENDED, CAP, spent));
        }
    }

    /**
     * <p>At the budget the round runs anyway, and says so — the budget spent is
     * not the same event as an ebb, and counting only one of them would hide
     * the bound's effect.
     */
    @Test
    public void testRunsOnceBudgetSpent() {
        assertEquals(TestJob.TrafficDeferDecision.RUN_BUDGET_SPENT,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  CONTENDED, CAP, TestJob.MAX_TRAFFIC_DEFERRALS));
        int over = TestJob.MAX_TRAFFIC_DEFERRALS + 7;
        assertEquals(TestJob.TrafficDeferDecision.RUN_BUDGET_SPENT,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  CONTENDED, CAP, over));
    }

    /**
     * <p>A free test slot runs the round and the budget is irrelevant — the
     * traffic alone is not a reason to wait, since waiting costs the tunnel
     * the latency sample the console shows for it.
     */
    @Test
    public void testFreeSlotRunsRegardlessOfBudget() {
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  0, CAP, 0));
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  0, CAP, TestJob.MAX_TRAFFIC_DEFERRALS));
        assertEquals("one slot spare is capacity", TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  CAP - 1, CAP, 0));
    }

    /**
     * <p>Nothing is being waited out when the tunnel has carried no traffic, or
     * its traffic is older than the defer window.
     */
    @Test
    public void testNoRecentTrafficRuns() {
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(0, NOW, TunnelTestStatus.GOOD,
                                                  CONTENDED, CAP, 0));
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(NOW - TestJob.TRAFFIC_DEFER_MS, NOW,
                                                  TunnelTestStatus.GOOD, CONTENDED, CAP, 0));
    }

    /**
     * <p>Untested and failing tunnels keep strict priority — the budget never
     * turns a defer into a wait for them, because they never defer at all.
     */
    @Test
    public void testNonGoodStatusNeverDefers() {
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.UNTESTED,
                                                  CONTENDED, CAP, 0));
        assertEquals(TestJob.TrafficDeferDecision.RUN,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.FAILING,
                                                  CONTENDED, CAP, TestJob.MAX_TRAFFIC_DEFERRALS));
    }

    /**
     * <p>A zero or negative cap means "always defer" in the contention test, and
     * the budget still bounds it.
     */
    @Test
    public void testZeroCapIsStillBounded() {
        assertEquals(TestJob.TrafficDeferDecision.DEFER,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  0, 0, 0));
        assertEquals(TestJob.TrafficDeferDecision.RUN_BUDGET_SPENT,
                     TestJob.trafficDeferDecision(BUSY_TRAFFIC, NOW, TunnelTestStatus.GOOD,
                                                  0, 0, TestJob.MAX_TRAFFIC_DEFERRALS));
    }

    /**
     * <p>The budget is four rounds of the 5-30 s ebb poll — long enough for a
     * burst to clear, short enough that a permanently busy GOOD tunnel is
     * still sampled.
     */
    @Test
    public void testBudgetIsFourPolls() {
        assertEquals(4, TestJob.MAX_TRAFFIC_DEFERRALS);
        assertTrue(TestJob.MAX_TRAFFIC_DEFERRALS * TestJob.EBB_RETRY_FLOOR_MS
                   <= TestJob.TRAFFIC_DEFER_MS);
    }
}
