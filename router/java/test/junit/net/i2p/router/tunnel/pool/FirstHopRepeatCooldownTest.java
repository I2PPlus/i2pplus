package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests how long a peer that keeps failing as first hop is kept out of
 * selection.
 * <p>A flat five-minute cooldown re-admits a dead peer on a timer no matter how
 * often it has just refused a build: measured over 5h20m one router was marked
 * unreachable 58 times, one mark every 5.5 minutes, each one followed by the
 * next attempt. The stamp written at record time scales with the peer's ghost
 * offense count, and the cap bounds it.
 * <p>The fail map's value is a fail time and every reader compares it as
 * {@code now - stamp < cooldown}, so these cases pin the stamp plus the reader
 * comparison - the escalation only exists if the readers still read it as an
 * exclusion.
 *
 * @since 0.9.72+
 */
public class FirstHopRepeatCooldownTest {

    /** <p>Cases call a static helper, so no context or transport is needed. */
    public FirstHopRepeatCooldownTest() {
    }

    /** <p>Fixed start time every case stamps from, in ms. */
    private static final long NOW = 1_000_000_000L;

    /** <p>The flat cooldown one failure buys, the shipped five minutes. */
    private static final long COOLDOWN = TunnelPeerSelector.FIRST_HOP_FAIL_COOLDOWN_MS;

    /** <p>The cap on the escalated exclusion, the shipped twenty minutes. */
    private static final long MAX = TunnelPeerSelector.FIRST_HOP_FAIL_COOLDOWN_MAX_MS;

    /**
     * <p>The reader's own comparison, from {@code isFirstHopFailing}: a peer is
     * excluded while the stamp is younger than the cooldown.
     *
     * @param stamp the value stored in the fail map
     * @param cooldownMs the effective cooldown the reader applies
     * @param at the time the selection runs
     * @return true if that selection excludes the peer
     */
    private static boolean excluded(long stamp, long cooldownMs, long at) {
        return at - stamp <= cooldownMs;
    }

    /**
     * <p>A peer that has never been marked unreachable before sits out the flat
     * window and nothing more - the escalation is for repeat offenders only.
     */
    @Test
    public void aFirstFailureIsNotEscalated() {
        long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, 0, MAX);
        assertEquals(NOW, stamp);
        assertTrue(excluded(stamp, COOLDOWN, NOW + COOLDOWN));
        assertFalse("back after the flat window", excluded(stamp, COOLDOWN, NOW + COOLDOWN + 1));
    }

    /**
     * <p>One prior offense buys a second window: the stamp is written a cooldown
     * in the future, and the readers' unchanged comparison holds the peer out
     * for twice the flat window.
     */
    @Test
    public void onePriorOffenseDoublesTheWindow() {
        long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, 1, MAX);
        assertEquals(NOW + COOLDOWN, stamp);
        assertTrue(excluded(stamp, COOLDOWN, NOW + 2 * COOLDOWN));
        assertFalse(excluded(stamp, COOLDOWN, NOW + 2 * COOLDOWN + 1));
    }

    /**
     * <p>The window grows with the offense count and stops at the cap, so a peer
     * behind a flaky address cannot be lost for a day.
     */
    @Test
    public void escalationStopsAtTheCap() {
        for (int offenses = 1; offenses * COOLDOWN < MAX; offenses++) {
            long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, offenses, MAX);
            assertEquals("offenses " + offenses, NOW + offenses * COOLDOWN, stamp);
        }
        long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, 99, MAX);
        assertEquals(NOW + MAX - COOLDOWN, stamp);
        assertTrue(excluded(stamp, COOLDOWN, NOW + MAX));
        assertFalse(excluded(stamp, COOLDOWN, NOW + MAX + 1));
    }

    /**
     * <p>The escalation is relative to the cooldown the caller settled on, not to
     * the shipped constant: a cascade's 60s window escalates in 60s steps.
     */
    @Test
    public void escalationScalesTheCooldownItIsGiven() {
        long cascade = 60 * 1000L;
        long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, cascade, 2, MAX);
        assertEquals(NOW + 2 * cascade, stamp);
        assertTrue(excluded(stamp, cascade, NOW + 3 * cascade));
    }

    /**
     * <p>Degenerate inputs leave the flat stamp: no cooldown to scale, a cap that
     * does not exceed the window, or a nonsense offense count.
     */
    @Test
    public void degenerateInputsLeaveTheFlatStamp() {
        assertEquals(NOW, TunnelPeerSelector.firstHopFailStamp(NOW, 0, 5, MAX));
        assertEquals(NOW, TunnelPeerSelector.firstHopFailStamp(NOW, -1, 5, MAX));
        assertEquals(NOW, TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, -3, MAX));
        assertEquals(NOW, TunnelPeerSelector.firstHopFailStamp(NOW, MAX, 5, MAX));
        assertEquals(NOW, TunnelPeerSelector.firstHopFailStamp(NOW, MAX + 1, 5, MAX));
    }

    /**
     * <p>The stamp never reaches further out than the cap, whatever the caller
     * passes: an unbounded offense count must not turn into a year.
     */
    @Test
    public void theStampNeverPassesTheCap() {
        for (int offenses : new int[] {1, 2, 3, 10, 1000, Integer.MAX_VALUE - 1}) {
            long stamp = TunnelPeerSelector.firstHopFailStamp(NOW, COOLDOWN, offenses, MAX);
            assertTrue("offenses " + offenses + " stamp " + (stamp - NOW),
                       stamp - NOW <= MAX - COOLDOWN);
        }
    }
}
