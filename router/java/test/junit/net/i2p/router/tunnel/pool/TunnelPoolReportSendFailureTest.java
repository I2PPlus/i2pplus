package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.router.ProfileManager;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.TunnelTestStatus;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.router.tunnel.TunnelCreatorConfig;

/**
 * <p>Tests for {@link TunnelPool#reportSendFailure(TunnelInfo, int)} and the
 * pure threshold helpers {@link TunnelPool#exceedsRemovalThreshold(int)} /
 * {@link TunnelPool#exceedsRemovalThreshold(int, boolean)}.
 * Hard statuses share the cumulative counter with TestJob and remove only
 * after the count exceeds MAX_CONSECUTIVE_TEST_FAILURES (3). Soft send
 * timeouts (status 3) increment only the soft counter and remove only above
 * SOFT_REMOVAL_THRESHOLD. They must not trip getTunnelFailed() or
 * selection gates at the hard bar.
 *
 * @since 0.9.71+
 */
public class TunnelPoolReportSendFailureTest {

    private RouterContext _ctx;
    private TunnelPoolSettings _settings;

    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _settings = new TunnelPoolSettings(Hash.FAKE_HASH, false);
        _settings.setLength(3);
    }

    // ---------- exceedsRemovalThreshold (pure) ----------

    @Test
    public void thresholdAtMaxIsFalse() {
        // Exactly MAX (3) is still under the removal bar
        assertFalse(TunnelPool.exceedsRemovalThreshold(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES));
    }

    @Test
    public void thresholdAboveMaxIsTrue() {
        assertTrue(TunnelPool.exceedsRemovalThreshold(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES + 1));
    }

    @Test
    public void thresholdZeroAndLowCountsAreFalse() {
        assertFalse(TunnelPool.exceedsRemovalThreshold(0));
        assertFalse(TunnelPool.exceedsRemovalThreshold(1));
        assertFalse(TunnelPool.exceedsRemovalThreshold(2));
    }

    // ---------- soft (status-3) threshold ----------

    @Test
    public void softThresholdBelowBarIsFalse() {
        int bar = TunnelPool.SOFT_REMOVAL_THRESHOLD;
        assertFalse(TunnelPool.exceedsRemovalThreshold(bar, true));
        assertFalse(TunnelPool.exceedsRemovalThreshold(0, true));
        assertFalse(TunnelPool.exceedsRemovalThreshold(bar - 3, true));
        assertFalse(TunnelPool.exceedsRemovalThreshold(bar - 1, true));
    }

    @Test
    public void softThresholdAboveBarIsTrue() {
        assertTrue(TunnelPool.exceedsRemovalThreshold(TunnelPool.SOFT_REMOVAL_THRESHOLD + 1, true));
    }

    @Test
    public void softStatusIsDetected() {
        assertTrue(TunnelPool.isSoftSendFailure(
                MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE));
        assertFalse(TunnelPool.isSoftSendFailure(
                MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL));
        assertFalse(TunnelPool.isSoftSendFailure(
                MessageStatusMessage.STATUS_SEND_FAILURE_NO_TUNNELS));
    }

    // ---------- reportSendFailure behavior ----------

    /**
     * <p>A single hard dispatch failure must increment the shared counter
     * but must NOT remove the tunnel.
     */
    @Test
    public void singleFailureDoesNotRemove() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);

        assertEquals(1, failures.get());
        assertEquals(0, soft.get());
        assertFalse(failed.get());
        assertFalse(TunnelPool.exceedsRemovalThreshold(failures.get()));
    }

    /**
     * <p>The fourth cumulative failure (count exceeds MAX=3) takes the removal path.
     * Use length 1 so tellProfileFailed returns early without touching profiles.
     */
    @Test
    public void fourthCumulativeFailureTakesRemovalPath() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);

        assertEquals(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES + 1, failures.get());
        assertTrue(TunnelPool.exceedsRemovalThreshold(failures.get()));
    }

    /**
     * <p>An already-failed tunnel is left alone.
     */
    @Test
    public void alreadyFailedTunnelIsSkipped() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(true);
        AtomicInteger failures = new AtomicInteger(99);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);

        // No increment — early return on getTunnelFailed()
        assertEquals(99, failures.get());
        assertEquals(0, soft.get());
    }

    /**
     * <p>A null tunnel must be a no-op (defensive — callers check _outTunnel).
     */
    @Test
    public void nullTunnelIsNoOp() {
        TunnelPool pool = createPool();
        pool.reportSendFailure(null, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);
        // Should not throw
    }

    /**
     * <p>Soft status-3 failures increment ONLY the soft counter and do not
     * remove at the hard bar (4) — only above SOFT_REMOVAL_THRESHOLD.
     * This is the fix: soft must not trip getTunnelFailed()/passesScanGates.
     */
    @Test
    public void softTimeoutDoesNotTouchHardCounterOrRemoveAtHardBar() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);

        // Soft only — hard counter unchanged, soft incremented once
        assertEquals(1, soft.get());
        assertEquals(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES, failures.get());
        assertFalse(failed.get());
        assertFalse(TunnelPool.exceedsRemovalThreshold(soft.get(), true));
        // Hard count still at MAX from setup — soft did not push it over
        assertFalse(TunnelPool.exceedsRemovalThreshold(failures.get(), false));
    }

    /**
     * <p>Soft status-3 failures remove once the soft counter exceeds
     * SOFT_REMOVAL_THRESHOLD. failWithCount uses the soft count so removal
     * works even when the hard counter is still 0.
     */
    @Test
    public void softTimeoutRemovesAboveSoftBar() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(TunnelPool.SOFT_REMOVAL_THRESHOLD);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);

        assertEquals(TunnelPool.SOFT_REMOVAL_THRESHOLD + 1, soft.get());
        // Hard counter must stay at 0 — soft never touches it
        assertEquals(0, failures.get());
        assertTrue(TunnelPool.exceedsRemovalThreshold(soft.get(), true));
        // getTunnelFailed must remain false so selection gates stay open
        assertFalse(failed.get());
    }

    /**
     * <p>A condemnation that came from sends asks for a prompt test. The sends
     * proved nothing about the tunnel itself, and a passing round is the only
     * thing that puts it back in service - the tunnel is out of selection from
     * the moment it is marked.
     */
    @Test
    public void condemnationRequestsAConfirmingTest() {
        RouterContext ctx = spy(_ctx);
        doReturn(mock(ProfileManager.class)).when(ctx).profileManager();
        TunnelPool pool = new TunnelPool(ctx, mock(TunnelPoolManager.class), _settings,
                                         mock(TunnelPeerSelector.class));
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(TunnelPool.SOFT_REMOVAL_THRESHOLD);
        TunnelCreatorConfig tunnel = (TunnelCreatorConfig) stubTunnel(failed, failures, soft, 3);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);

        verify(tunnel).setTestFailing();
        verify(tunnel).requestExpeditedTest();
    }

    /**
     * <p>Soft failures from a clean tunnel must not trip the scan gate
     * (consecutiveFailures &gt; MAX) after four soft timeouts.
     */
    @Test
    public void fourSoftTimeoutsDoNotTripScanGate() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        for (int i = 0; i < 4; i++) {
            pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);
        }

        assertEquals(4, soft.get());
        assertEquals(0, failures.get());
        assertFalse(failed.get());
        // Scan gate keys on getConsecutiveFailures() — still 0, so passes
        assertFalse(failures.get() > TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES);
        TunnelInfo clean = mock(TunnelInfo.class);
        when(clean.getTunnelFailed()).thenReturn(false);
        when(clean.getConsecutiveFailures()).thenReturn(failures.get());
        when(clean.getExpiration()).thenReturn(2_000_000L);
        when(clean.getLength()).thenReturn(3);
        // the gate dereferences the status; a bare mock returns null
        when(clean.getTestStatus()).thenReturn(TunnelTestStatus.GOOD);
        assertTrue(TunnelPool.passesScanGates(clean, 1_000_000L, false));
    }

    // ---------- destination attribution ----------

    /**
     * <p>A distinct unreachable peer per index — the attribution tally is keyed by
     * Hash, so the instances must not be equal.
     *
     * @param i the index, written into the first two bytes of the hash
     * @return a hash no other index produces
     */
    private static Hash peer(int i) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) i;
        data[1] = (byte) (i >>> 8);
        return new Hash(data);
    }

    /**
     * <p>The spiral fix: once one destination has spent its allowance of soft
     * timeouts, further timeouts to it must not keep charging the tunnel, or a
     * peer that never ACKs retires every egress tunnel that ever tried it while
     * replacement builds succeed only two thirds of the time.
     */
    @Test
    public void repeatedSoftTimeoutsToSamePeerStopChargingTheTunnel() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);
        Hash peer = peer(1);

        for (int i = 0; i < SoftFailureAttribution.DEST_CONTRIBUTION_CAP; i++) {
            pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, peer);
        }
        assertEquals(SoftFailureAttribution.DEST_CONTRIBUTION_CAP, soft.get());

        for (int i = 0; i < 40; i++) {
            pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, peer);
        }
        assertEquals("the peer is the common factor, not the tunnel",
                     SoftFailureAttribution.DEST_CONTRIBUTION_CAP, soft.get());
        assertEquals(0, failures.get());
        assertFalse(failed.get());
    }

    /**
     * <p>A tunnel that times out against many different peers is still condemned:
     * the allowance is per destination, so spreading the failures across peers
     * spends the soft bar exactly as before.
     */
    @Test
    public void softTimeoutsToDifferentPeersStillReachTheSoftBar() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        int n = TunnelPool.SOFT_REMOVAL_THRESHOLD + 1;
        for (int i = 0; i < n; i++) {
            pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, peer(i));
        }
        assertEquals(n, soft.get());
        assertTrue(TunnelPool.exceedsRemovalThreshold(soft.get(), true));
    }

    /**
     * <p>A hard dispatch failure is never attributed to the destination — the
     * message never left us, so the tunnel is the only actor that can be at
     * fault.
     */
    @Test
    public void hardFailureIsChargedToTheTunnelWhateverThePeer() {
        TunnelPool pool = createPool();
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);
        Hash peer = peer(2);

        for (int i = 0; i < SoftFailureAttribution.DEST_CONTRIBUTION_CAP + 3; i++) {
            pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL, peer);
        }
        assertEquals(SoftFailureAttribution.DEST_CONTRIBUTION_CAP + 3, failures.get());
        assertEquals(0, soft.get());
    }

    /**
     * <p>A tunnel that is already condemned charges nobody again. Its hops were
     * blamed when it was condemned and it is already out of selection, so every
     * later message that dies on it is a consequence of that decision, not fresh
     * evidence. The live log showed the same pair of WARNs and the same hop
     * charges repeated for every message a retained failing tunnel lost, which
     * pulled down the profiles of peers who had done nothing new.
     */
    @Test
    public void anAlreadyCondemnedTunnelChargesNobodyAgain() {
        ProfileManager pm = mock(ProfileManager.class);
        RouterContext ctx = spy(_ctx);
        doReturn(pm).when(ctx).profileManager();
        TunnelPool pool = new TunnelPool(ctx, mock(TunnelPoolManager.class), _settings,
                                         mock(TunnelPeerSelector.class));
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(TunnelPool.SOFT_REMOVAL_THRESHOLD);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 3);
        when(tunnel.getTestStatus()).thenReturn(TunnelTestStatus.FAILING);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE);

        // the report does cross the bar, so the guard is what keeps it quiet
        assertTrue(TunnelPool.exceedsRemovalThreshold(soft.get(), true));
        verify(pm, never()).tunnelFailed(any(Hash.class), anyInt());
        verify(tunnel, never()).setTestFailing();
    }

    /**
     * <p>The escalation case is unreachable from this entry point - a tunnel whose
     * hard counter is tripped is refused at the top of the method - so the only
     * charge that reaches the bar comes from a tunnel still in service.
     */
    @Test
    public void aHardFailedTunnelIsRefusedBeforeTheBar() {
        ProfileManager pm = mock(ProfileManager.class);
        RouterContext ctx = spy(_ctx);
        doReturn(pm).when(ctx).profileManager();
        TunnelPool pool = new TunnelPool(ctx, mock(TunnelPoolManager.class), _settings,
                                         mock(TunnelPeerSelector.class));
        AtomicBoolean failed = new AtomicBoolean(true);
        AtomicInteger failures = new AtomicInteger(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES + 1);
        AtomicInteger soft = new AtomicInteger(0);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 3);
        when(tunnel.getTestStatus()).thenReturn(TunnelTestStatus.FAILING);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_FAILURE_LOCAL);

        verify(pm, never()).tunnelFailed(any(Hash.class), anyInt());
        assertEquals(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES + 1, failures.get());
    }

    // ---------- LS thrash pure helpers ----------

    @Test
    public void shouldDeferMissingPublishedWhenRecentlyPublished() {
        long throttle = 2L * 60 * 1000;
        long now = 1_000_000L;
        // published within throttle → async in flight → defer
        assertTrue(TunnelPool.shouldDeferMissingPublished(now - 1, now, throttle));
        assertTrue(TunnelPool.shouldDeferMissingPublished(now - throttle + 1, now, throttle));
        // never published → force (first publish must go through)
        assertFalse(TunnelPool.shouldDeferMissingPublished(0, now, throttle));
        assertFalse(TunnelPool.shouldDeferMissingPublished(-throttle, now, throttle));
        // throttle expired → publish again
        assertFalse(TunnelPool.shouldDeferMissingPublished(now - throttle, now, throttle));
        assertFalse(TunnelPool.shouldDeferMissingPublished(now - throttle - 1, now, throttle));
    }

    @Test
    public void shouldSkipAsyncPublishOnlyWhenNullAndRecent() {
        long throttle = 2L * 60 * 1000;
        long now = 1_000_000L;
        // LS present → never skip based on async (caller may still throttle)
        assertFalse(TunnelPool.shouldSkipAsyncPublish(true, now - 1, now, throttle));
        assertFalse(TunnelPool.shouldSkipAsyncPublish(true, 0, now, throttle));
        // LS null + recent → skip (async in flight)
        assertTrue(TunnelPool.shouldSkipAsyncPublish(false, now - 1, now, throttle));
        assertTrue(TunnelPool.shouldSkipAsyncPublish(false, now - throttle + 1, now, throttle));
        // LS null + never published → do not skip (first publish)
        assertFalse(TunnelPool.shouldSkipAsyncPublish(false, 0, now, throttle));
        assertFalse(TunnelPool.shouldSkipAsyncPublish(false, -throttle, now, throttle));
        // LS null + throttle expired → publish again
        assertFalse(TunnelPool.shouldSkipAsyncPublish(false, now - throttle, now, throttle));
    }

    // ---------- build-stress gate ----------

    /**
     * <p>A pool whose recent tunnel builds succeed at the given ratio.
     *
     * @param buildSuccess the ratio ProfileOrganizer reports for this pool's
     *                     context, [0.0, 1.0]
     * @return a pool wired to that build success
     */
    private TunnelPool createPool(double buildSuccess) {
        RouterContext ctx = spy(_ctx);
        ProfileOrganizer org = mock(ProfileOrganizer.class);
        when(org.getTunnelBuildSuccess()).thenReturn(buildSuccess);
        doReturn(org).when(ctx).profileOrganizer();
        TunnelPoolManager mgr = mock(TunnelPoolManager.class);
        TunnelPeerSelector sel = mock(TunnelPeerSelector.class);
        return new TunnelPool(ctx, mgr, _settings, sel);
    }

    /**
     * <p>Unknown build success, a healthy ratio, and the neutral 1.0 are not
     * stress; the measured 64-70% of a drained router is.
     */
    @Test
    public void stressFlagIgnoresUnknownAndHealthyBuildSuccess() {
        assertFalse(TunnelPool.isBuildStressed(Double.NaN));
        assertFalse(TunnelPool.isBuildStressed(0));
        assertFalse(TunnelPool.isBuildStressed(1.0));
        assertFalse(TunnelPool.isBuildStressed(0.95));
        assertFalse(TunnelPool.isBuildStressed(TunnelPool.BUILD_STRESS_RATIO));
        assertTrue(TunnelPool.isBuildStressed(TunnelPool.BUILD_STRESS_RATIO - 0.01));
        assertTrue(TunnelPool.isBuildStressed(0.64));
    }

    /**
     * <p>The stressed bar is double the normal one, still above the pre-emptive
     * build window's floor and still below the point where the soft count
     * saturates and stops being a measurement.
     */
    @Test
    public void stressedSoftBarStaysBetweenTheDegradedFloorAndSaturation() {
        assertEquals(TunnelPool.SOFT_REMOVAL_THRESHOLD, TunnelPool.effectiveSoftRemovalBar(false));
        assertEquals(TunnelPool.SOFT_REMOVAL_THRESHOLD * 2, TunnelPool.effectiveSoftRemovalBar(true));
        assertTrue(TunnelPool.effectiveSoftRemovalBar(true) > TunnelPool.SOFT_DEGRADED_FOR_ENSURE);
        // TunnelCreatorConfig.MAX_SOFT_FAILURES, the saturation point of the count
        assertTrue(TunnelPool.effectiveSoftRemovalBar(true) < 32);
    }

    /**
     * <p>One past the normal soft bar marks a tunnel when builds succeed and does
     * not when they are failing. Hard failures are never held back: the message
     * never left us, so a replacement is wanted whatever the build rate is.
     */
    @Test
    public void stressedBarMarksWhereTheNormalOneWouldNot() {
        int onePast = TunnelPool.SOFT_REMOVAL_THRESHOLD + 1;
        assertFalse(TunnelPool.exceedsRemovalThreshold(onePast, true, true));
        assertTrue(TunnelPool.exceedsRemovalThreshold(onePast, true, false));
        assertTrue(TunnelPool.exceedsRemovalThreshold(onePast, false, true));
        // Even stressed, a long enough streak still goes — the tunnel is out.
        assertTrue(TunnelPool.exceedsRemovalThreshold(TunnelPool.SOFT_REMOVAL_THRESHOLD_STRESSED + 1,
                                                      true, true));
    }

    /**
     * <p>The wiring: a tunnel past the normal soft bar is left selectable while
     * the pool cannot replace it.
     */
    @Test
    public void softBarIsHeldWhileBuildsAreFailing() {
        TunnelPool pool = createPool(0.64);
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(TunnelPool.SOFT_REMOVAL_THRESHOLD);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, peer(5));

        assertEquals(TunnelPool.SOFT_REMOVAL_THRESHOLD + 1, soft.get());
        verify((TunnelCreatorConfig) tunnel, never()).setTestFailing();
        assertFalse(failed.get());
    }

    /**
     * <p>The same report at a healthy build rate does mark the tunnel, so the gate
     * only applies when removal would leave the pool shorter.
     */
    @Test
    public void softBarStillMarksWhenBuildsSucceed() {
        TunnelPool pool = createPool(0.95);
        AtomicBoolean failed = new AtomicBoolean(false);
        AtomicInteger failures = new AtomicInteger(0);
        AtomicInteger soft = new AtomicInteger(TunnelPool.SOFT_REMOVAL_THRESHOLD);
        TunnelInfo tunnel = stubTunnel(failed, failures, soft, 1);

        pool.reportSendFailure(tunnel, MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE, peer(6));

        assertEquals(TunnelPool.SOFT_REMOVAL_THRESHOLD + 1, soft.get());
        verify((TunnelCreatorConfig) tunnel).setTestFailing();
    }

    private TunnelPool createPool() {
        TunnelPoolManager mgr = mock(TunnelPoolManager.class);
        TunnelPeerSelector sel = mock(TunnelPeerSelector.class);
        return new TunnelPool(_ctx, mgr, _settings, sel);
    }

    /**
     * <p>Mock tunnel whose hard and soft counters and failed-flag behave like
     * TunnelCreatorConfig. Length 1 keeps tellProfileFailed on its early-return path.
     * getTunnelFailed is driven only by the explicit failed flag — soft
     * status-3 reports must not touch the hard counter at all.
     *
     * @param failed the flag getTunnelFailed() reports, flipped true by tunnelFailedCompletely()
     * @param failures the hard counter getConsecutiveFailures() reports
     * @param soft the soft counter getSoftFailures() reports
     * @param length the hop count getLength() reports; 1 exercises the early-return path
     * @return a mocked config wired to those three counters, typed as a TunnelInfo
     */
    private TunnelInfo stubTunnel(AtomicBoolean failed, AtomicInteger failures,
                                                 AtomicInteger soft, int length) {
        TunnelCreatorConfig cfg = mock(TunnelCreatorConfig.class);
        when(cfg.getTunnelFailed()).thenAnswer(inv -> failed.get());
        when(cfg.getConsecutiveFailures()).thenAnswer(inv -> failures.get());
        when(cfg.getSoftFailures()).thenAnswer(inv -> soft.get());
        when(cfg.getDestination()).thenReturn(_settings.getDestination());
        when(cfg.isInbound()).thenReturn(false);
        when(cfg.getPeer(0)).thenReturn(Hash.create(new byte[Hash.HASH_LENGTH]));
        when(cfg.getLength()).thenReturn(length);
        when(cfg.getLastLatency()).thenReturn(100);
        when(cfg.getAverageLatency()).thenReturn(100);
        doAnswer(inv -> { failures.incrementAndGet(); return null; }).when(cfg).incrementTestFailures();
        doAnswer(inv -> { soft.incrementAndGet(); return null; }).when(cfg).incrementSoftFailures();
        doAnswer(inv -> {
            failures.set(TunnelCreatorConfig.MAX_CONSECUTIVE_TEST_FAILURES + 1);
            failed.set(true);
            return null;
        }).when(cfg).tunnelFailedCompletely();
        return cfg;
    }
}
