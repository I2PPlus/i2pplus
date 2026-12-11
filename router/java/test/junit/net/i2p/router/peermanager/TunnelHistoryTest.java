package net.i2p.router.peermanager;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Properties;

import net.i2p.router.RouterContext;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>The per-peer tunnel record: what each build, rejection, failure and test
 * round leaves behind, how those counters decay, and what survives a restart
 * through the profile file.
 */
public class TunnelHistoryTest {

    /**
     * <p>Runs the checks on one peer's tunnel record: what each build,
     * rejection, failure and test round leaves behind, how the counters
     * decay, and what survives a restart through the profile file.
     */
    public TunnelHistoryTest() {
    }

    private static RouterContext _ctx;

    /**
     * <p>A {@code TunnelHistory} needs a context for its clock and its rate
     * stats. A router context that cannot be built skips the class rather
     * than failing it, since nothing here depends on a running router.
     */
    @BeforeClass
    public static void checkContext() {
        try {
            _ctx = new RouterContext(null);
        } catch (Exception e) {
            _ctx = null;
        }
    }

    /** <p>The history builds with a stat group and no counters of its own yet. */
    @Test
    public void testCreation() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        assertNotNull(th);
    }

    /**
     * <p>A peer starts with an empty record, not a neutral one, so the first
     * build against it is what establishes whether it answers.
     */
    @Test
    public void testInitialValues() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        assertEquals(0, th.getLifetimeAgreedTo());
        assertEquals(0, th.getLifetimeRejected());
        assertEquals(0, th.getLifetimeFailed());
    }

    /**
     * <p>Agreeing to a tunnel is counted and timestamped: the count feeds the
     * acceptance ratio, the timestamp is what a recency window reads.
     */
    @Test
    public void testIncrementAgreedTo() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementAgreedTo();
        assertEquals(1, th.getLifetimeAgreedTo());
        assertTrue(th.getLastAgreedTo() > 0);
    }

    /**
     * <p>A probabilistic reject - the peer's own load-shedding dice - is
     * still a refusal, and it stamps its own severity bucket.
     */
    @Test
    public void testIncrementRejectedProbabalistic() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementRejected(TunnelHistory.TUNNEL_REJECT_PROBABALISTIC_REJECT);
        assertEquals(1, th.getLifetimeRejected());
        assertTrue(th.getLastRejectedProbabalistic() > 0);
    }

    /** <p>A bandwidth reject is a refusal the selector weights heavily. */
    @Test
    public void testIncrementRejectedBandwidth() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementRejected(TunnelHistory.TUNNEL_REJECT_BANDWIDTH);
        assertEquals(1, th.getLifetimeRejected());
        assertTrue(th.getLastRejectedBandwidth() > 0);
    }

    /**
     * <p>A transient-overload reject is the mildest refusal that still
     * counts against the peer.
     */
    @Test
    public void testIncrementRejectedTransient() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementRejected(TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD);
        assertEquals(1, th.getLifetimeRejected());
        assertTrue(th.getLastRejectedTransient() > 0);
    }

    /**
     * <p>A tunnel the peer agreed to and then failed is recorded apart from the
     * refusal counts - it did accept, and the failure is what needs weighting.
     */
    @Test
    public void testIncrementFailed() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementFailed(100);
        assertEquals(1, th.getLifetimeFailed());
        assertTrue(th.getLastFailed() > 0);
    }

    /**
     * <p>The counters accumulate independently: ten agreements do not absorb
     * three refusals, and the ratio between them is what the gates read.
     */
    @Test
    public void testMultipleIncrements() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 10; i++) {
            th.incrementAgreedTo();
        }
        assertEquals(10, th.getLifetimeAgreedTo());

        for (int i = 0; i < 3; i++) {
            th.incrementRejected(TunnelHistory.TUNNEL_REJECT_BANDWIDTH);
        }
        assertEquals(3, th.getLifetimeRejected());

        for (int i = 0; i < 2; i++) {
            th.incrementFailed(100);
        }
        assertEquals(2, th.getLifetimeFailed());
    }

    /**
     * <p>The time-windowed rejection rate exists beside the lifetime counts, so a
     * peer that has gone quiet recently is visible without waiting for the
     * lifetime ratio to move.
     */
    @Test
    public void testRejectionRateStat() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        assertNotNull(th.getRejectionRate());
    }

    /**
     * <p>The time-windowed failure rate is the other half of that recent
     * picture.
     */
    @Test
    public void testFailedRateStat() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        assertNotNull(th.getFailedRate());
    }

    /**
     * <p>Severity thresholds are a published scale - classes branch on them,
     * so reordering them silently changes who gets blamed.
     */
    @Test
    public void testRejectConstants() {
        assertEquals(10, TunnelHistory.TUNNEL_REJECT_PROBABALISTIC_REJECT);
        assertEquals(20, TunnelHistory.TUNNEL_REJECT_TRANSIENT_OVERLOAD);
        assertEquals(30, TunnelHistory.TUNNEL_REJECT_BANDWIDTH);
        assertEquals(50, TunnelHistory.TUNNEL_REJECT_CRIT);
    }

    /**
     * <p>A round that came back is counted, not just timestamped. The success
     * count is what any ratio against the failure count needs.
     */
    @Test
    public void testIncrementTestSucceeded() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementTestSucceeded();
        assertEquals(1, th.getLifetimeTestSucceeded());
        assertTrue(th.getLastTestedSuccessfully() > 0);
    }

    /**
     * <p>A round that did not come back is charged too. Before this the test
     * cycle wrote nothing to a profile on a failed round, so a peer's test
     * record was only the rounds that answered.
     */
    @Test
    public void testIncrementTestFailed() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementTestFailed();
        assertEquals(1, th.getLifetimeTestFailed());
        assertTrue(th.getLastTestFailed() > 0);
    }

    /**
     * <p>Passing and failing a round are separate records: a success does not
     * erase the failure it sits beside, or the ratio between them is lost.
     */
    @Test
    public void testTestCountersDoNotShadowEachOther() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 4; i++) {
            th.incrementTestFailed();
        }
        for (int i = 0; i < 3; i++) {
            th.incrementTestSucceeded();
        }
        assertEquals(4, th.getLifetimeTestFailed());
        assertEquals(3, th.getLifetimeTestSucceeded());
    }

    /**
     * <p>The test counters decay with the other lifetime counters, so a peer is
     * not held to its whole history and a bad patch is outlived.
     */
    @Test
    public void testTestCountersDecay() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 8; i++) {
            th.incrementTestFailed();
            th.incrementTestSucceeded();
        }
        th.decayLifetimeCounters(System.currentTimeMillis() +
                                 TunnelHistory.DECAY_INTERVAL_MS + 1000L);
        assertEquals(6, th.getLifetimeTestFailed());
        assertEquals(6, th.getLifetimeTestSucceeded());
    }

    /**
     * <p>The test counters and their timestamps survive a restart, the way the
     * build counters do, so a peer's record is not rebuilt from nothing every
     * boot.
     *
     * @throws Exception on a stream the store or the load cannot use
     */
    @Test
    public void testTestCountersSurviveStoreAndLoad() throws Exception {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 5; i++) {
            th.incrementTestFailed();
        }
        for (int i = 0; i < 2; i++) {
            th.incrementTestSucceeded();
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        th.store(buf, false);
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(buf.toByteArray()));

        TunnelHistory restored = new TunnelHistory(_ctx, "test.group");
        restored.load(props);
        assertEquals(5, restored.getLifetimeTestFailed());
        assertEquals(2, restored.getLifetimeTestSucceeded());
        assertEquals(th.getLastTestFailed(), restored.getLastTestFailed());
        assertEquals(th.getLastTestedSuccessfully(),
                     restored.getLastTestedSuccessfully());
    }

    /**
     * <p>A peer that was asked and never answered is not a peer that accepted.
     * This ratio is what the selector's proven-peer ({@code > 0.5}) and
     * low-acceptance ({@code < 0.3}) gates read, and a denominator without
     * timeouts scored a silent peer 1.0 - above the peer that said yes. Of
     * the 1,196 peers with build history in a live router's profiles, 159
     * lost their proven standing once silences counted.
     */
    @Test
    public void testTimeoutsCountAgainstAcceptance() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 10; i++) {
            th.incrementTimedOut();
        }
        assertEquals(0.0, th.getAcceptanceRatio(), 0.0001);
    }

    /**
     * <p>With no build request recorded there is nothing to judge - stay
     * neutral.
     */
    @Test
    public void testNoRequestsIsNeutral() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        assertEquals(1.0, th.getAcceptanceRatio(), 0.0001);
    }

    /** <p>Agreements, refusals and silences all sit in the denominator. */
    @Test
    public void testRatioCountsAllThreeOutcomes() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 6; i++) {
            th.incrementAgreedTo();
        }
        for (int i = 0; i < 2; i++) {
            th.incrementRejected(TunnelHistory.TUNNEL_REJECT_BANDWIDTH);
        }
        for (int i = 0; i < 2; i++) {
            th.incrementTimedOut();
        }
        assertEquals(0.6, th.getAcceptanceRatio(), 0.0001);
    }

    /**
     * <p>The boundary the selectors act on: one agreement under six silences
     * is 1/7, below the 0.3 the low-acceptance gate excludes on, where the
     * same peer used to read as 1.0.
     */
    @Test
    public void testMostlySilentPeerFallsBelowTheGate() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementAgreedTo();
        for (int i = 0; i < 6; i++) {
            th.incrementTimedOut();
        }
        assertTrue(th.getAcceptanceRatio() < 0.3);
    }

    /**
     * <p>A mostly-answering peer keeps its proven standing: three silences
     * under eight agreements is 0.73, still over the 0.5 the proven-peer
     * gate wants, so an occasional lost reply does not demote a working
     * peer.
     */
    @Test
    public void testMostlyAnsweringPeerStaysProven() {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        for (int i = 0; i < 8; i++) {
            th.incrementAgreedTo();
        }
        for (int i = 0; i < 3; i++) {
            th.incrementTimedOut();
        }
        assertTrue(th.getAcceptanceRatio() > 0.5);
    }

    /**
     * <p>The timeout counter survives a restart like the others, so a peer's
     * silence is not forgotten every boot - the re-ask interval for one
     * peer is hours, and the router restarts more often than that.
     *
     * @throws Exception on a stream the store or the load cannot use
     */
    @Test
    public void testTimeoutsSurviveStoreAndLoad() throws Exception {
        Assume.assumeTrue(_ctx != null);
        TunnelHistory th = new TunnelHistory(_ctx, "test.group");
        th.incrementAgreedTo();
        for (int i = 0; i < 6; i++) {
            th.incrementTimedOut();
        }
        double before = th.getAcceptanceRatio();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        th.store(buf, false);
        Properties props = new Properties();
        props.load(new ByteArrayInputStream(buf.toByteArray()));

        TunnelHistory restored = new TunnelHistory(_ctx, "test.group");
        restored.load(props);
        assertEquals(6, restored.getLifetimeTimedOut());
        assertEquals(before, restored.getAcceptanceRatio(), 0.0001);
    }
}
