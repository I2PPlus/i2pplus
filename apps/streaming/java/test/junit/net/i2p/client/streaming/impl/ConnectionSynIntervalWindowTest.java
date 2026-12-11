package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins {@link Connection#fitSynBudgetToWindow(int, long, int)}, the sizing of
 * the SYN retransmit interval on a path with no RTT evidence.
 *
 * <p>A connect with no measurement for its peer keeps the configured initial
 * RTO as its inter-SYN spacing — 9s by default, and measured at 12s once the
 * retransmit pass was counted. Against the 58s connect the proxy asks for, that
 * let roughly five SYNs go out before the window expired, so seven of the
 * twelve the operator configured through
 * {@code i2p.streaming.maxSYNRetransmissions} were never sent, and the
 * handshake reached only two or three outbound tunnels before the caller gave
 * up. The window is the deadline the caller actually set, so the interval is
 * now sized so the configured number of probes fits inside it.
 *
 * <p>Measured on the live router: 208 distinct handshake attempts to one
 * locally-served destination in 93 seconds, every one of them unanswered, and
 * 13,981 "SYN unacked after N sends, rotating to a fresh outbound tunnel" in
 * three hours.
 * <p>Dividing the window by the probe count is only half the rule. The phase's
 * wall-clock budget is a probe count at that spacing, so the window also decided
 * how long a handshake waited, and a 48s connect spaced its probes 4s apart on a
 * fabric whose smoothed round trip measured 1,222ms. Spacing is now capped at
 * {@link Connection#SYN_RTO_NO_EVIDENCE_MAX} as well: the probe count is
 * unchanged, they simply arrive at a pace the path can round trip, and the phase
 * ends in half the time so the caller's retry loop gets a fresh tunnel sooner.
 *
 * @since 0.9.72+
 */
public class ConnectionSynIntervalWindowTest {

    /** <p>The production SYN send budget, as shipped. */
    private static final int CONFIGURED_SENDS = 12;

    /** <p>The production initial RTO, as shipped. */
    private static final int INITIAL_RTO = 9000;

    /** <p>The connect window the I2P HTTP proxy measured on a live router. */
    private static final long PROXY_WINDOW_MS = 57950;

    /**
     * <p>The blind interval must be short enough that the configured probes all
     * fit the window the caller set.
     */
    @Test
    public void configuredProbesFitTheWindow() {
        int iv = Connection.fitSynBudgetToWindow(INITIAL_RTO, PROXY_WINDOW_MS, CONFIGURED_SENDS);
        // Probes start at 0, iv, 2*iv ... so all twelve start inside the window
        // when 11 * iv fits it.
        assertTrue("interval " + iv + " must let 12 probes start inside 57950ms",
                   (long) (CONFIGURED_SENDS - 1) * iv <= PROXY_WINDOW_MS);
        assertTrue(iv < INITIAL_RTO);
    }

    /**
     * <p>The sizing divides the window by the probe count, rounded up so the last
     * probe still starts inside the window.
     */
    @Test
    public void intervalIsTheWindowDividedByTheProbeCount() {
        assertEquals(1000, Connection.fitSynBudgetToWindow(INITIAL_RTO, 12000, 12));
        // 10001 / 12 rounds up to 834, not 833
        assertEquals(834, Connection.fitSynBudgetToWindow(INITIAL_RTO, 10001, 12));
    }

    /**
     * <p>A window long enough to pay for a configured interval that is already
     * plausible for the fabric leaves it alone: this only ever shortens the
     * spacing, never makes the handshake louder.
     */
    @Test
    public void longWindowKeepsAPlausibleConfiguredInterval() {
        assertEquals(1500, Connection.fitSynBudgetToWindow(1500, 120000, 12));
        assertEquals(Connection.SYN_RTO_MIN,
                     Connection.fitSynBudgetToWindow(Connection.SYN_RTO_MIN, 120000, 12));
    }

    /**
     * <p>A long window buys patience, not silence between probes: the spacing is a
     * property of the path, so it is capped at
     * {@link Connection#SYN_RTO_NO_EVIDENCE_MAX} however long the window is, and
     * the configured initial RTO is no longer what a long window ends up using.
     * Measured on a live router on 2026-12-04: a 48s connect spaced its probes 4s
     * apart and waited 32s for them, while the router's own smoothed round trip was
     * 1,222ms and healthy handshakes to the same destination opened in 0.8-4.4s;
     * {@code stream.connectFailed} averaged 54,475ms against 3,863ms for the
     * connects that opened.
     */
    @Test
    public void longWindowIsCappedAtAPlausibleSpacing() {
        assertEquals(Connection.SYN_RTO_NO_EVIDENCE_MAX,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, 48000, CONFIGURED_SENDS));
        assertEquals(Connection.SYN_RTO_NO_EVIDENCE_MAX,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, PROXY_WINDOW_MS,
                                                     CONFIGURED_SENDS));
        // a Snark window of nearly three minutes gets the same spacing, not 9s
        assertEquals(Connection.SYN_RTO_NO_EVIDENCE_MAX,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, 171950, CONFIGURED_SENDS));
        // the cap never raises a shorter configured interval
        assertEquals(1500, Connection.fitSynBudgetToWindow(1500, 171950, CONFIGURED_SENDS));
    }

    /**
     * <p>The cap is what makes the phase end sooner rather than the probes thin out:
     * the wall-clock budget is eight probes at the live spacing, so a capped 2s
     * spacing puts all eight on the fabric inside 16s where the window-derived 4s
     * spacing needed 32s, and the caller's retry loop gets its fresh outbound
     * tunnel twice as fast.
     */
    @Test
    public void cappedSpacingPutsEveryProbeOnTheFabricSooner() {
        long window = 48000;
        int capped = Connection.fitSynBudgetToWindow(INITIAL_RTO, window, CONFIGURED_SENDS);
        int derived = (int) ((window + CONFIGURED_SENDS - 1) / CONFIGURED_SENDS);
        assertEquals(4000, derived);
        long cappedBudget = Connection.computeSynPhaseBudgetMs(window, 0, capped);
        long derivedBudget = Connection.computeSynPhaseBudgetMs(window, 0, derived);
        assertEquals(16000, cappedBudget);
        assertEquals(32000, derivedBudget);
        // every probe starts at 0, iv, 2*iv ... so probe 8 starts at 7 * iv
        assertTrue("probe 8 must start inside the budget",
                   7 * capped < cappedBudget);
        assertTrue("the capped phase ends sooner", cappedBudget < derivedBudget);
    }

    /**
     * <p>A short window cannot push the cadence below the fabric's own round-trip
     * floor; the SYN budget then simply runs out before the window does, which
     * is what a caller asking for a third of a second deserves.
     */
    @Test
    public void shortWindowStopsAtTheRetransmitFloor() {
        assertEquals(Connection.SYN_RTO_MIN,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, 3000, 12));
        assertEquals(Connection.SYN_RTO_MIN,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, 1, 1));
    }

    /**
     * <p>No window, no budget, or a non-positive interval leaves the value
     * untouched — there is nothing to size against.
     */
    @Test
    public void nothingToSizeLeavesTheIntervalAlone() {
        assertEquals(INITIAL_RTO, Connection.fitSynBudgetToWindow(INITIAL_RTO, 0, 12));
        assertEquals(INITIAL_RTO, Connection.fitSynBudgetToWindow(INITIAL_RTO, -1, 12));
        assertEquals(INITIAL_RTO, Connection.fitSynBudgetToWindow(INITIAL_RTO, PROXY_WINDOW_MS, 0));
        assertEquals(-1, Connection.fitSynBudgetToWindow(-1, PROXY_WINDOW_MS, 12));
    }

    /**
     * <p>A smaller configured budget does not stretch the spacing past what the
     * fabric can round trip: sizing for three probes against the proxy's 58s
     * window would say 19s, and the cap holds it to
     * {@link Connection#SYN_RTO_NO_EVIDENCE_MAX}. A configured interval already
     * below the cap is left alone, because the sizing only ever shortens.
     */
    @Test
    public void smallerBudgetSizesTheWindowToo() {
        // 57950 / 3 rounds up to 19317ms, well past the configured 9s, and well
        // past a plausible round trip, so the cap is what binds.
        assertEquals(Connection.SYN_RTO_NO_EVIDENCE_MAX,
                     Connection.fitSynBudgetToWindow(INITIAL_RTO, PROXY_WINDOW_MS, 3));
        assertEquals(1500, Connection.fitSynBudgetToWindow(1500, PROXY_WINDOW_MS, 3));
    }

    /**
     * <p>The defect, pinned: the shipped 9s interval against the proxy's 58s
     * window starts only seven probes, so five of the twelve configured sends
     * never happen and the handshake reaches barely two outbound tunnels
     * (rotation is every third send) before the caller gives up.
     */
    @Test
    public void shippedIntervalStartsTooFewProbesInTheWindow() {
        int probes = (int) (PROXY_WINDOW_MS / INITIAL_RTO) + 1;
        assertEquals(7, probes);
        assertTrue(probes < CONFIGURED_SENDS);
    }

    /**
     * <p>The capped spacing is shorter than the window, so
     * {@link Connection#computeSynResendBudget} inflates the send count to cover
     * the window - and that count is not what ends the handshake anyway. The
     * wall-clock budget of {@link Connection#SYN_PHASE_BUDGET_MIN_PROBES} probes
     * at the live spacing fires first, which is why the live give-ups all sat at
     * that probe count ({@code stream.synUnackedSends} average 7.997).
     */
    @Test
    public void cappedSpacingInflatesTheCountButTheClockStillEndsIt() {
        int iv = Connection.fitSynBudgetToWindow(INITIAL_RTO, PROXY_WINDOW_MS, CONFIGURED_SENDS);
        int sends = Connection.computeSynResendBudget(CONFIGURED_SENDS, iv, PROXY_WINDOW_MS);
        assertEquals(Connection.SYN_RTO_NO_EVIDENCE_MAX, iv);
        assertEquals(29, sends);
        long budget = Connection.computeSynPhaseBudgetMs(PROXY_WINDOW_MS, 0, iv);
        assertEquals("eight probes at the capped spacing, well inside the window",
                     8L * Connection.SYN_RTO_NO_EVIDENCE_MAX, budget);
        assertTrue(budget < PROXY_WINDOW_MS);
        assertTrue(sends > Connection.SYN_PHASE_BUDGET_MIN_PROBES);
    }
}
