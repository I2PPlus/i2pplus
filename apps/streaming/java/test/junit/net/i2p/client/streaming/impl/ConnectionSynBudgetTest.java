package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the effective connect-timeout window and the scaled SYN give-up budget
 * in {@link Connection#computeEffectiveConnectTimeout(long, int, long)} and
 * {@link Connection#computeSynResendBudget(int, int, long)}.
 *
 * <p>These two helpers must agree on the connect window. The regression this
 * guards against: with RTT evidence the inter-SYN interval collapses toward
 * {@link Connection#SYN_RTO_MIN} (750ms), so a fixed {@code maxSynResends}
 * budget of 12 sends gives {@code 12 * 750ms = 9s} — <em>shorter</em> than the
 * {@link Connection#CONNECT_TIMEOUT_FLOOR_MS} floor of the effective connect
 * window. That let the retransmit timer
 * tear an outbound connection down error-free while
 * {@link Connection#waitForConnect(int)} was still waiting, so a live-but-slow
 * peer (e.g. an up IRC server) surfaced as the generic {@code "Connection failed"}
 * instead of connecting or reporting an accurate error. The budget must therefore
 * be scaled up so {@code budget * interval >= window}.
 *
 * @since 0.9.71+
 */
public class ConnectionSynBudgetTest {

    // --------------------------------------------------------------------
    // computeEffectiveConnectTimeout
    // --------------------------------------------------------------------

    /** <p>Default path: 100% multiplier leaves the base window unchanged. */
    @Test
    public void testEffectiveTimeoutDefaultMultiplier() {
        assertEquals(30150, Connection.computeEffectiveConnectTimeout(30150, 100, 75000));
        assertEquals(30000, Connection.computeEffectiveConnectTimeout(30000, 100, 75000));
    }

    /** <p>Fast-network multiplier scales down, floored at CONNECT_TIMEOUT_FLOOR_MS. */
    @Test
    public void testEffectiveTimeoutFloorApplied() {
        // 30150 * 30 / 100 = 9045, below the 10000 floor
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS,
                     Connection.computeEffectiveConnectTimeout(30150, 30, 75000));
        // a small base with a 100% multiplier is also floored
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS,
                     Connection.computeEffectiveConnectTimeout(5000, 100, 75000));
    }

    /** <p>Slow-network multiplier scales up but is capped at the absolute maximum. */
    @Test
    public void testEffectiveTimeoutCapApplied() {
        // 30150 * 200 / 100 = 60300 (below the 75000 cap)
        assertEquals(60300, Connection.computeEffectiveConnectTimeout(30150, 200, 75000));
        // a huge base is capped, not wrapped
        assertEquals(75000, Connection.computeEffectiveConnectTimeout(100000, 200, 75000));
        assertEquals(75000, Connection.computeEffectiveConnectTimeout(50000, 175, 75000));
    }

    /**
     * <p>A cap below the floor cannot take the window under the handshake patience
     * both ends commit to. A failover leg caps each connect at its own time
     * budget, so a short leg produced a short window and the SYN phase died at
     * 9s with the peer's server still answering: measured live on 2026-12-06,
     * 22 of 43 outbound give-ups closed at
     * {@code SYN sends: 11-13 * Age: 9s}.
     */
    @Test
    public void testFloorOutranksATightCap() {
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS,
                     Connection.computeEffectiveConnectTimeout(30000, 100, 10000));
        // the multiplier above 100 exits early, and is floored the same way
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS,
                     Connection.computeEffectiveConnectTimeout(30000, 200, 10000));
        // a cap above the floor still binds
        assertEquals(20000, Connection.computeEffectiveConnectTimeout(30000, 100, 20000));
    }

    /**
     * <p>The send budget is sized from the window the caller actually gets, so a
     * floored window buys enough probes to fill it: 12 sends at a 900ms interval
     * would end a 16s handshake at 10.8s.
     */
    @Test
    public void testBudgetCoversAFlooredWindow() {
        long window = Connection.computeEffectiveConnectTimeout(30000, 100, 10000);
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS, window);
        int budget = Connection.computeSynResendBudget(12, 900, window);
        assertTrue(budget * 900L >= window);
    }

    /** <p>No configured timeout means no window at all. */
    @Test
    public void testEffectiveTimeoutNoTimeout() {
        assertEquals(0, Connection.computeEffectiveConnectTimeout(0, 100, 75000));
        assertEquals(0, Connection.computeEffectiveConnectTimeout(0, 200, 75000));
        assertEquals(0, Connection.computeEffectiveConnectTimeout(-5, 100, 75000));
    }

    /** <p>Large bases must not overflow the long arithmetic. */
    @Test
    public void testEffectiveTimeoutNoOverflow() {
        long huge = Long.MAX_VALUE / 2;
        assertEquals(75000, Connection.computeEffectiveConnectTimeout(huge, 200, 75000));
    }

    // --------------------------------------------------------------------
    // computeSynResendBudget
    // --------------------------------------------------------------------

    /** <p>The classic dead-path budget (12 sends) fills the window, unchanged. */
    @Test
    public void testBudgetConfiguredWinsWhenSufficient() {
        // 30150ms window / 5000ms interval = 7 sends needed < 12 configured
        assertEquals(12, Connection.computeSynResendBudget(12, 5000, 30150));
        // exact fit: 12 sends * 5000ms = 60000ms >= 60000ms window
        assertEquals(12, Connection.computeSynResendBudget(12, 5000, 60000));
    }

    /** <p>At the default 9s initial RTO the fallback budget covers even the 75s cap. */
    @Test
    public void testBudgetDefaultIntervalCoversMaxWindow() {
        // 30150ms window / 9000ms interval = 4 sends needed < 12 configured
        assertEquals(12, Connection.computeSynResendBudget(12, 9000, 30150));
        // 75000ms cap / 9000ms interval = 9 sends needed < 12 configured
        assertEquals(12, Connection.computeSynResendBudget(12, 9000, 75000));
    }

    /** <p>RTT-evidence interval at the 750ms floor MUST scale past the configured count. */
    @Test
    public void testBudgetScalesToCoverWindow() {
        // The regression: 12 * 750ms = 9s < 10s floor window.
        assertEquals(14, Connection.computeSynResendBudget(12, 750, 10000));
        // 30150ms window / 750ms interval = 41 sends (ceil)
        assertEquals(41, Connection.computeSynResendBudget(12, 750, 30150));
        // Tuner-scaled window at 200% multiplier: 60300 / 750 = 81 sends (ceil)
        assertEquals(81, Connection.computeSynResendBudget(12, 750, 60300));
    }

    /** <p>Minimum configured count from the tuner clamp (3) still scales. */
    @Test
    public void testBudgetScalesFromFloorClamp() {
        assertEquals(41, Connection.computeSynResendBudget(3, 750, 30150));
    }

    /** <p>Give-up boundary: budget must cover the window, one-ms over is enough to trigger the next send count. */
    @Test
    public void testBudgetBoundary() {
        // ceil to always cover: 60001/5000 -> 13
        assertEquals(13, Connection.computeSynResendBudget(12, 5000, 60001));
        // 10000/1000 = 10 exactly, below configured -> configured wins
        assertEquals(12, Connection.computeSynResendBudget(12, 1000, 10000));
        // 10001/1000 -> 11, below configured
        assertEquals(12, Connection.computeSynResendBudget(12, 1000, 10001));
    }

    /** <p>Degenerate inputs pass the configured count through unchanged. */
    @Test
    public void testBudgetDegeneratesToConfigured() {
        assertEquals(12, Connection.computeSynResendBudget(12, 0, 30150));
        assertEquals(12, Connection.computeSynResendBudget(12, 750, 0));
        assertEquals(12, Connection.computeSynResendBudget(12, -750, 30150));
        assertEquals(0, Connection.computeSynResendBudget(0, 750, 30150));
        assertEquals(-1, Connection.computeSynResendBudget(-1, 750, 30150));
    }

    // --------------------------------------------------------------------
    // computeConnectBase (delayed-SYN base assembly)
    // --------------------------------------------------------------------

    /** <p>No connect delay: the base is just the connect timeout. */
    @Test
    public void testConnectBaseNoDelay() {
        assertEquals(30000, Connection.computeConnectBase(30000, 0));
        assertEquals(30000, Connection.computeConnectBase(30000, -1));
    }

    /** <p>Delayed-SYN path: connect delay is added so the handshake is not cut short. */
    @Test
    public void testConnectBaseWithDelay() {
        // IRC forces connectDelay=150, default connectTimeout=30s.
        assertEquals(30150, Connection.computeConnectBase(30000, 150));
    }

    /** <p>No configured timeout means no base window regardless of connect delay. */
    @Test
    public void testConnectBaseNoTimeout() {
        assertEquals(0, Connection.computeConnectBase(0, 150));
        assertEquals(0, Connection.computeConnectBase(-5, 150));
    }

    /**
     * <p>The effective connect window that the scheduler, waitForConnect and the SYN
     * budget share must:
     * - grow (never shrink) the base on slow paths (multiplier &gt; 100), which is
     *   exactly the case that used to let the scheduler tear the SYN down early;
     * - never fall below CONNECT_TIMEOUT_FLOOR_MS no matter how aggressive the
     *   fast-path Tuner multiplier is;
     * - stay pinned at the absolute max for oversized bases.
     */
    @Test
    public void testEffectiveWindowContract() {
        int[] bases = {30000, 30150, 60000, 120000};
        for (int base : bases) {
            for (int multiplier : new int[] {30, 100, 150, 200}) {
                long window = Connection.computeEffectiveConnectTimeout(base, multiplier, 75000);
                assertTrue("window " + window + " below floor at base " + base + " mul " + multiplier + "%",
                           window >= Connection.CONNECT_TIMEOUT_FLOOR_MS);
                assertTrue("window " + window + " above cap at base " + base + " mul " + multiplier + "%",
                           window <= 75000);
                if (base <= 75000 && multiplier > 100) {
                    // slow path: window grows (or is floored only if base already tiny)
                    assertTrue("slow path shrank window " + window + " below base " + base + " at " + multiplier + "%",
                               window >= base);
                }
                if (base > 75000) {
                    // oversized base: multiplier < 100 shrinks proportionally (no cap
                    // applies since the result stays under max), 100% and above pin at
                    // the absolute cap by design
                    if (multiplier < 100) {
                        assertEquals("base " + base + " at " + multiplier + "%",
                                     (long) base * multiplier / 100, window);
                    } else {
                        assertEquals("base " + base + " at " + multiplier + "%", 75000, window);
                    }
                }
            }
        }
        // A 30s base under a 30% fast-path multiplier is floored, never cut below 10s.
        long fastWindow = Connection.computeEffectiveConnectTimeout(30000, 30, 75000);
        assertTrue(fastWindow >= Connection.CONNECT_TIMEOUT_FLOOR_MS);
        // And a 10s base at 30% is exactly the floor.
        assertEquals(Connection.CONNECT_TIMEOUT_FLOOR_MS,
                     Connection.computeEffectiveConnectTimeout(10000, 30, 75000));
    }

    /** <p>Invariant sweep: for any sane interval/window, budget * interval covers the window. */
    @Test
    public void testBudgetInvariantCoversWindow() {
        for (int interval : new int[] {750, 1000, 1500, 3000, 5000}) {
            for (long window : new long[] {10000, 30150, 60300, 75000}) {
                int budget = Connection.computeSynResendBudget(12, interval, window);
                assertTrue("budget " + budget + " * interval " + interval + " < window " + window,
                           (long) budget * interval >= window);
            }
        }
    }

    /** <p>Full IRC-path simulation: effective window enters the budget and covers it. */
    @Test
    public void testIrcPathWindowFullyCovered() {
        // IRC forces connectDelay=150, default connectTimeout=30s -> base 30150ms.
        long window = Connection.computeEffectiveConnectTimeout(30150, 100, 75000);
        assertEquals(30150, window);
        // With fast RTT evidence the interval drops to the 750ms floor...
        assertEquals(Connection.SYN_RTO_MIN, Connection.computeSynRetransmitInterval(200, 5000));
        int budget = Connection.computeSynResendBudget(12, Connection.SYN_RTO_MIN, window);
        // ...and the budget must cover the entire window.
        assertTrue((long) budget * Connection.SYN_RTO_MIN >= window);
        // The disconnect-timeout gate (waitForConnect floor) must also be covered.
        assertTrue((long) budget * Connection.SYN_RTO_MIN >= Connection.CONNECT_TIMEOUT_FLOOR_MS);
    }
}
