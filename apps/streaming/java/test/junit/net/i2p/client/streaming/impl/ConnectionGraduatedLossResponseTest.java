package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the graduated loss response in {@link Connection}: the congestion
 * window is cut by an amount that scales with consecutive loss events
 * ({@link Connection#graduatedLossWindow(int, int)}), the slow-start
 * threshold keeps that graduated window as a floor so the connection can
 * regrow quickly after recovery ({@link Connection#graduatedLossSsthresh(int, int, int)}),
 * and a stale lone strike decays back toward the gentle tier once the path has gone
 * several smoothed round trips without conceding capacity again, through
 * {@link Connection#decayLossStrikes(int, long, long, long)} and
 * {@link Connection#strikeDecayIntervalMs(long)}.
 *
 * <p>The 0.9.71+ profile implements "ramp fast, decline slowly": the tiers
 * are gentler (7/8, 3/4, 1/2 instead of 3/4, 1/2, 1/4) so a single loss on a
 * high-BDP connection does not undo an RTT of window growth, while genuinely
 * persistent loss still concedes half the window.
 *
 * <p>These are the pure decision helpers behind the RetransmitEvent RTO cut
 * and the ResendPacketEvent fast-retransmit cut.  A single failed packet
 * must not collapse the connection (total-collapse was the freeze symptom:
 * window pinned at ssthresh~4 for minutes), while persistent loss still backs
 * off progressively.
 *
 * <p>Both methods are static and stateless: testable without a running router.
 *
 * @since 0.9.71+
 */
public class ConnectionGraduatedLossResponseTest {

    /** <p>First loss: mild 7/8 cut, so a single failed packet keeps most of the window. */
    @Test
    public void testFirstStrikeWindowIsMild() {
        assertEquals(224, Connection.graduatedLossWindow(1, 256));
        assertEquals(448, Connection.graduatedLossWindow(1, 512));
        assertEquals(7, Connection.graduatedLossWindow(1, 8));   // 7/8 rounds down
    }

    /** <p>Second consecutive loss: 3/4 cut — still gentle, not the classic halving. */
    @Test
    public void testSecondStrikeWindowThreeQuarters() {
        assertEquals(192, Connection.graduatedLossWindow(2, 256));
        assertEquals(384, Connection.graduatedLossWindow(2, 512));
        assertEquals(7, Connection.graduatedLossWindow(2, 10));
    }

    /** <p>Three or more consecutive losses: halve the window (persistent loss). */
    @Test
    public void testThirdStrikeWindowHalves() {
        assertEquals(128, Connection.graduatedLossWindow(3, 256));
        assertEquals(128, Connection.graduatedLossWindow(4, 256));
        assertEquals(12, Connection.graduatedLossWindow(3, 24));
    }

    /** <p>Never collapse below a usable minimum, no matter how many strikes. */
    @Test
    public void testWindowNeverBelowFour() {
        assertEquals(4, Connection.graduatedLossWindow(3, 8));
        assertEquals(4, Connection.graduatedLossWindow(5, 2));
        assertEquals(4, Connection.graduatedLossWindow(9, 1));
        assertEquals(4, Connection.graduatedLossWindow(1, 1));
    }

    /** <p>Strikes never shrink the window: monotone non-increasing in strikes. */
    @Test
    public void testWindowMonotoneInStrikes() {
        for (int wsize : new int[] {4, 16, 64, 256, 1024}) {
            int prev = Connection.graduatedLossWindow(1, wsize);
            for (int s = 2; s <= 6; s++) {
                int next = Connection.graduatedLossWindow(s, wsize);
                assertTrue("strike escalation must not grow the window", next <= prev);
                prev = next;
            }
        }
    }

    /** <p>Ssthresh is never below the graduated window, so slow-start can regrow. */
    @Test
    public void testSsthreshAtLeastGraduatedWindow() {
        for (int strikes = 1; strikes <= 4; strikes++) {
            for (int wsize : new int[] {4, 128, 256, 1024}) {
                // tiny bandwidth estimate: regression crawl must be prevented by the floor
                int low = Connection.graduatedLossSsthresh(strikes, wsize, 1);
                assertTrue(low >= Connection.graduatedLossWindow(strikes, wsize));
            }
        }
    }

    /** <p>Ssthresh respects a healthy bandwidth estimate (Westwood-style factor). */
    @Test
    public void testSsthreshUsesBandwidthEstimate() {
        // healthy link bandwidth estimate implies ssthresh well above the graduated floor
        assertEquals(512, Connection.graduatedLossSsthresh(1, 256, 512));
        assertEquals(512, Connection.graduatedLossSsthresh(3, 256, 512));
    }

    /** <p>Ssthresh is monotone non-increasing in strikes, like the window. */
    @Test
    public void testSsthreshMonotoneInStrikes() {
        for (int wsize : new int[] {16, 256, 1024}) {
            int prev = Connection.graduatedLossSsthresh(1, wsize, 1);
            for (int s = 2; s <= 6; s++) {
                int next = Connection.graduatedLossSsthresh(s, wsize, 1);
                assertTrue("ssthresh must not grow with strikes", next <= prev);
                prev = next;
            }
        }
    }

    /** <p>Persistent loss still converges to the deep tier, not total collapse. */
    @Test
    public void testPersistentLossConverges() {
        int wsize = 256;
        // repeated strikes converge to wsize/2, never below 4
        assertEquals(128, Connection.graduatedLossWindow(10, wsize));
        assertEquals(128, Connection.graduatedLossSsthresh(10, wsize, 1));
    }

    // =====================================================================
    // Strike decay
    // =====================================================================

    /** <p>No strikes: nothing to decay. */
    @Test
    public void testDecayNoStrikesIsZero() {
        assertEquals(0, Connection.decayLossStrikes(0, 1_000L, 1_100L, 500L));
        assertEquals(0, Connection.decayLossStrikes(-3, 1_000L, 1_600L, 500L));
    }

    /** <p>A strike inside the quiet window never decays — escalation stays intact. */
    @Test
    public void testDecayFreshStrikeHolds() {
        // 1.1s round trip -> 5s floor, so 4.9s of quiet is still too fresh
        assertEquals(3, Connection.decayLossStrikes(3, 1_000L, 5_899L, 1_100L));
        assertEquals(2, Connection.decayLossStrikes(2, 1_000L, 1_499L, 500L));
    }

    /** <p>A strike older than the quiet window decays by one tier. */
    @Test
    public void testDecayStaleStrikeFires() {
        // floor applies below 1.25s RTT: 4 x 1100 = 4400 < 5000
        assertEquals(2, Connection.decayLossStrikes(3, 1_000L, 6_000L, 1_100L));
        // 2s round trip -> 8s window
        assertEquals(1, Connection.decayLossStrikes(2, 1_000L, 9_000L, 2_000L));
    }

    /** <p>Never drops below zero. */
    @Test
    public void testDecayFlooredAtZero() {
        assertEquals(0, Connection.decayLossStrikes(1, 1_000L, 6_001L, 500L));
        assertEquals(0, Connection.decayLossStrikes(1, 1_000L, Long.MAX_VALUE, 500L));
    }

    /** <p>Unknown RTT uses the floor interval; an unknown last-loss time never decays. */
    @Test
    public void testDecayRttFloorAndUnknownTime() {
        assertEquals(2, Connection.decayLossStrikes(2, 1_000L, 5_550L, 0));
        // no recorded loss time: cannot prove the strike is stale
        assertEquals(2, Connection.decayLossStrikes(2, 0, 100_000L, 500L));
        assertEquals(2, Connection.decayLossStrikes(2, -1, 100_000L, 500L));
    }

    /**
     * <p>The quiet window is several round trips, floored at 5s: the floor carries the
     * fast paths, the multiple the slow ones. A never-measured RTT, which is the
     * 24-day sentinel, is not a measurement and uses the floor rather than decades.
     */
    @Test
    public void testDecayIntervalIsRoundTripsWithAFloor() {
        assertEquals(Connection.STRIKE_DECAY_MIN_MS, Connection.strikeDecayIntervalMs(0));
        assertEquals(Connection.STRIKE_DECAY_MIN_MS, Connection.strikeDecayIntervalMs(-1));
        assertEquals(5_000L, Connection.strikeDecayIntervalMs(1_100L));
        assertEquals(8_000L, Connection.strikeDecayIntervalMs(2_000L));
        assertEquals(240_000L, Connection.strikeDecayIntervalMs(60_000L));
        // the never-measured sentinel
        assertEquals(Connection.STRIKE_DECAY_MIN_MS,
                     Connection.strikeDecayIntervalMs(Integer.MAX_VALUE));
    }

    /**
     * <p>The reason the window is several round trips and not one: on the measured
     * bulk transfer an RTO fires about every round trip, 8-13.6% of data sends
     * retransmitted, so a one-RTT decay forgave each strike immediately before the
     * next one landed. The strike count then never left 1 and the graduated response
     * never left its gentlest 1/8 tier, so a path that kept running over its own
     * capacity was treated exactly like a path that lost a single packet.
     */
    @Test
    public void aPathThatLosesEveryRoundTripEscalatesToTheDeepTier() {
        int strikes = 0;
        long lastStrike = 0;
        long rtt = 1_100L;
        long now = 0;
        for (int rttCount = 0; rttCount < 4; rttCount++) {
            now += rtt;
            strikes = Connection.decayLossStrikes(strikes, lastStrike, now, rtt);
            strikes++;
            lastStrike = now;
        }
        assertTrue("strikes were " + strikes, strikes >= 3);
        // and that escalation is what halves the window
        assertEquals(40, Connection.graduatedLossWindow(strikes, 80));
    }

    /**
     * <p>The other half of the contract: a path that loses once and then carries
     * traffic quietly is forgiven, so a one-off loss does not leave the connection
     * permanently at the halving tier.
     */
    @Test
    public void aLoneStrikeIsForgivenAfterTheQuietWindow() {
        long rtt = 1_100L;
        long quiet = Connection.strikeDecayIntervalMs(rtt);
        int strikes = Connection.decayLossStrikes(3, 10_000L, 10_000L + quiet, rtt);
        assertEquals(2, strikes);
        strikes = Connection.decayLossStrikes(strikes, 10_000L + quiet, 10_000L + 2 * quiet, rtt);
        assertEquals(1, strikes);
    }
}
