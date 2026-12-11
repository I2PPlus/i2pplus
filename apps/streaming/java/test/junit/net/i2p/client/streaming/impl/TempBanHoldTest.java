package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins which expiry {@link ConnectionManager} stores when a ban trigger fires.
 *
 * <p>A hold already in force is never re-timed, but the map entry outlives the
 * hold: {@code BanExpiry} prunes lapsed entries once a minute. Until that sweep
 * runs, the entry the trigger reads is already dead, and treating it as a ban in
 * force minted nothing - the row reported "a ban already in force is kept" with
 * a negative remaining, the escalation step was spent on nothing, and the
 * destination connected freely for up to a minute after its hold ended.
 * Measured 1,382 of those rows in one ring file.
 *
 * @since 0.9.72+
 */
public class TempBanHoldTest {

    /** <p>A clock far from "now" so a stored expiry is unmistakable. */
    private static final long NOW = 1_760_000_000_000L;

    /** <p>A five-minute hold, the configured first-offense length. */
    private static final long FIVE_MIN = 5 * 60 * 1000L;

    /**
     * <p>No entry at all: the new hold is stored.
     */
    @Test
    public void noEntryTakesTheNewHold() {
        assertEquals(NOW + FIVE_MIN, ConnectionManager.installHold(null, NOW + FIVE_MIN, NOW));
    }

    /**
     * <p>A hold still running keeps its own expiry - a shorter trigger must not
     * shorten it and a longer one must not lengthen it.
     */
    @Test
    public void aLiveHoldKeepsItsOwnExpiry() {
        Long inForce = Long.valueOf(NOW + FIVE_MIN);
        assertEquals(NOW + FIVE_MIN, ConnectionManager.installHold(inForce, NOW + 1000L, NOW));
        assertEquals(NOW + FIVE_MIN,
                     ConnectionManager.installHold(inForce, NOW + 60 * 60 * 1000L, NOW));
    }

    /**
     * <p>A lapsed entry is not a hold in force, so the new one replaces it. This is
     * the case the old putIfAbsent() got wrong.
     */
    @Test
    public void aLapsedEntryIsReplaced() {
        Long lapsed = Long.valueOf(NOW - 34 * 1000L);
        assertEquals(NOW + FIVE_MIN, ConnectionManager.installHold(lapsed, NOW + FIVE_MIN, NOW));
    }

    /**
     * <p>An entry expiring in this very instant counts as lapsed - the same
     * boundary {@link ConnectionManager#banActive} uses, so the row and the
     * admission check cannot disagree about whether a peer is held out.
     */
    @Test
    public void anEntryExpiringNowIsLapsed() {
        Long at = Long.valueOf(NOW);
        assertFalse(ConnectionManager.banActive(at, NOW));
        assertEquals(NOW + FIVE_MIN, ConnectionManager.installHold(at, NOW + FIVE_MIN, NOW));
    }

    /**
     * <p>One millisecond of life left is still a hold in force, and the remaining
     * time printed beside the row is positive for every entry installHold()
     * keeps - never the negative value the sweep gap used to produce.
     */
    @Test
    public void keptHoldsAlwaysReportPositiveRemaining() {
        long[] expiries = {NOW + 1L, NOW + 1000L, NOW + FIVE_MIN, NOW + 24 * 60 * 60 * 1000L};
        for (long expiry : expiries) {
            long kept = ConnectionManager.installHold(Long.valueOf(expiry), NOW + FIVE_MIN, NOW);
            assertEquals(expiry, kept);
            assertTrue(Long.toString(kept - NOW), kept - NOW > 0);
        }
    }
}
