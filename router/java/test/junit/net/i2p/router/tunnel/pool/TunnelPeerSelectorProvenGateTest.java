package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.TunnelHistory;

/**
 * <p>The proven-peer gate. A peer is proven when its build record says it answers
 * build requests often enough to be relied on - which means the record has to
 * exist, and has to be big enough to mean anything.
 *
 * @since 0.9.72+
 */
public class TunnelPeerSelectorProvenGateTest {

    private static final long MINUTE = 60 * 1000L;
    /** <p>Arbitrary positive "now" - the helpers use absolute timestamps, 0 means never. */
    private static final long NOW = 1_000_000_000L;
    private static final long HOUR = 60 * MINUTE;

    /**
     * <p>A profile carrying only what the gate reads.
     *
     * @param answerScore confidence-adjusted share of build requests answered
     * @param lastTested last successful tunnel test, ms since the epoch, 0 for never
     * @return a mock profile answering only those getters
     */
    private static PeerProfile profile(double answerScore, long lastTested) {
        PeerProfile p = mock(PeerProfile.class);
        when(p.getBuildAnswerScore()).thenReturn(answerScore);
        TunnelHistory th = mock(TunnelHistory.class);
        when(th.getLastTestedSuccessfully()).thenReturn(lastTested);
        when(p.getTunnelHistory()).thenReturn(th);
        return p;
    }

    /** <p>No profile is never proven - there is nothing to read. */
    @Test
    public void testNullProfileIsNotProven() {
        assertFalse(TunnelPeerSelector.isProvenByBuildRecord(null));
    }

    /**
     * <p>The defect this gate used to have: a peer with no build history scores an
     * acceptance ratio of 1.0, so every {@code ratio > 0.5} gate called it proven
     * and it beat every peer that had actually answered. Unknown is not proven.
     */
    @Test
    public void testNoBuildHistoryIsNotProven() {
        PeerProfile p = profile(0.0, NOW - 30 * HOUR);
        when(p.getTunnelAcceptanceRatio()).thenReturn(1.0);
        assertFalse(TunnelPeerSelector.isProvenByBuildRecord(p));
    }

    /** <p>One agreement in one ask is a lucky build, not a track record. */
    @Test
    public void testSingleAgreementIsNotProven() {
        // 1 of 1 scores 0.27, below the 0.4 floor
        assertFalse(TunnelPeerSelector.isProvenByBuildRecord(profile(0.27, NOW - 30 * HOUR)));
    }

    /** <p>Two agreements in two asks clear the floor. */
    @Test
    public void testTwoAgreementsAreProven() {
        // 2 of 2 scores 0.425
        assertTrue(TunnelPeerSelector.isProvenByBuildRecord(profile(0.425, NOW - 30 * HOUR)));
    }

    /** <p>A peer answering half its asks is a coin flip, however many asks it has. */
    @Test
    public void testHalfAcceptanceIsNotProven() {
        // 5 of 10 scores 0.29
        assertFalse(TunnelPeerSelector.isProvenByBuildRecord(profile(0.29, NOW - 30 * HOUR)));
    }

    /**
     * <p>The pre-qualification bar falls back to the build record only when there
     * is no recent test to read, and then only if that record proves something.
     */
    @Test
    public void testSignalNeedsProofWhenTestIsOld() {
        long activityWindow = 4 * HOUR;
        long staleTest = NOW - 30 * HOUR;
        // old test, no build record: no signal
        assertFalse(TunnelPeerSelector.hasConnectivitySignal(profile(0.0, staleTest),
                                                             NOW, activityWindow));
        // old test, record that proves the peer answers builds: signal
        assertTrue(TunnelPeerSelector.hasConnectivitySignal(profile(0.53, staleTest),
                                                           NOW, activityWindow));
    }

    /**
     * <p>A test inside the activity window is enough on its own - the record is a
     * fallback, not an extra requirement, so this path must not regress.
     */
    @Test
    public void testRecentTestStillPassesAlone() {
        assertTrue(TunnelPeerSelector.hasConnectivitySignal(profile(0.0, NOW - 2 * HOUR),
                                                           NOW, 4 * HOUR));
    }

    /** <p>A test that never happened cannot be rescued by a good record. */
    @Test
    public void testNoTestNeverPassesOnRecordAlone() {
        assertFalse(TunnelPeerSelector.hasConnectivitySignal(profile(0.9, 0), NOW, 4 * HOUR));
    }
}
