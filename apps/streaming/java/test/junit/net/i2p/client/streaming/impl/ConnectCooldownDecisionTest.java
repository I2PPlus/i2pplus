package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import net.i2p.data.Hash;
import org.junit.Test;

/**
 * <p>Tests the per-destination connect cooldown decisions: how long a destination
 * is held out of connect once it has failed, how the strike count that drives
 * that window grows, and when a failure record is old enough to forget.
 *
 * <p>{@link ConnectionManager} already cooled a failed destination down for a
 * flat window. Measured on a live router, one peer's stream established and then
 * died on the 90s liveness backstop six times in thirteen minutes, each attempt
 * reconnecting ~16s after the last - a flat 5s window against a 90s failure cost
 * waits 6% of the time it is spending on a path that keeps failing. The window
 * now doubles per consecutive failure up to a ceiling, so a peer that lost one
 * connect is still retried promptly.
 * <p>
 * The other half is what a caller does once that window is long. Measured in a
 * later 133-minute window: 539 failed connects to 24 destinations, 371 of them
 * within a minute of the previous failure to the same destination. Waiting out
 * the cooldown parked every thread dialing the peer and then let all of them
 * send at once, so the escalation bought a burst of attempts instead of one
 * attempt per window - each paying three SYNs, a fresh outbound tunnel and the
 * full connect timeout. These are the decisions that pace those extras, and the
 * ones that bound what a caller which stated its own connect window may be made
 * to wait by it.
 *
 * @since 0.9.72+
 */
public class ConnectCooldownDecisionTest {

    /** <p>Tuner-default base cooldown, the window a first failure arms. */
    private static final long BASE = 5 * 1000L;
    /** <p>Tuner-default ceiling for the escalating window. */
    private static final long MAX = 5 * 60 * 1000L;
    /** <p>Tuner-default cooldown length past which a connect is refused, not waited. */
    private static final long REFUSE_AFTER = 30 * 1000L;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state, only the configured base and
     * ceiling the pure decisions are called with.
     *
     * @since 0.9.72+
     */
    public ConnectCooldownDecisionTest() {}

    // ---- destCooldownMs ----

    /** <p>The first failure keeps the base window - one lost connect is not a dead peer. */
    @Test
    public void testFirstFailureUsesBase() {
        assertEquals(BASE, ConnectionManager.destCooldownMs(1, BASE, MAX));
    }

    /** <p>Each further failure doubles the window, up to the ceiling. */
    @Test
    public void testWindowDoublesPerFailure() {
        assertEquals(10 * 1000L, ConnectionManager.destCooldownMs(2, BASE, MAX));
        assertEquals(20 * 1000L, ConnectionManager.destCooldownMs(3, BASE, MAX));
        assertEquals(40 * 1000L, ConnectionManager.destCooldownMs(4, BASE, MAX));
        assertEquals(80 * 1000L, ConnectionManager.destCooldownMs(5, BASE, MAX));
        assertEquals(160 * 1000L, ConnectionManager.destCooldownMs(6, BASE, MAX));
    }

    /** <p>The escalation stops at the ceiling and never overshoots or wraps past it. */
    @Test
    public void testCeilingCapsTheEscalation() {
        assertEquals(MAX, ConnectionManager.destCooldownMs(7, BASE, MAX));
        assertEquals(MAX, ConnectionManager.destCooldownMs(8, BASE, MAX));
        assertEquals(MAX, ConnectionManager.destCooldownMs(100, BASE, MAX));
        assertEquals(MAX, ConnectionManager.destCooldownMs(Integer.MAX_VALUE, BASE, MAX));
    }

    /** <p>A ceiling below the base is not a way to shrink the window - the base wins. */
    @Test
    public void testCeilingBelowBaseUsesBase() {
        assertEquals(BASE, ConnectionManager.destCooldownMs(1, BASE, 1000L));
        assertEquals(BASE, ConnectionManager.destCooldownMs(9, BASE, 1000L));
        assertEquals(BASE, ConnectionManager.destCooldownMs(9, BASE, 0L));
    }

    /** <p>A non-positive base disables the cooldown at any strike count. */
    @Test
    public void testNonPositiveBaseDisables() {
        assertEquals(0, ConnectionManager.destCooldownMs(1, 0, MAX));
        assertEquals(0, ConnectionManager.destCooldownMs(12, 0, MAX));
        assertEquals(0, ConnectionManager.destCooldownMs(12, -1, MAX));
    }

    /** <p>No failures recorded is the base window, and a bogus count cannot crash or go negative. */
    @Test
    public void testZeroAndNegativeStrikes() {
        assertEquals(BASE, ConnectionManager.destCooldownMs(0, BASE, MAX));
        assertEquals(BASE, ConnectionManager.destCooldownMs(-3, BASE, MAX));
    }

    /**
     * <p>Doubling a long window cannot overflow into a negative cooldown, which would
     * make the caller skip the wait for a peer that has failed 60+ times.
     */
    @Test
    public void testNoOverflowWithHugeCeiling() {
        long ms = ConnectionManager.destCooldownMs(64, 1, Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, ms);
        ms = ConnectionManager.destCooldownMs(200, BASE, Long.MAX_VALUE);
        assertTrue("[" + ms + "]", ms > 0);
        assertEquals(Long.MAX_VALUE, ms);
    }

    // ---- recordFailure ----

    /** <p>Spacing disabled: every failure counts as its own event. */
    private static final long ANY_SPACING = 0;

    /** <p>The first failure against a destination is one strike. */
    @Test
    public void testFirstFailureIsOneStrike() {
        long[] rec = ConnectionManager.recordFailure(null, 1000L, false, ANY_SPACING);
        assertEquals(1000L, rec[0]);
        assertEquals(1, rec[1]);
        assertEquals(0, rec[2]);
    }

    /** <p>A second failure keeps the new timestamp and grows the strike count. */
    @Test
    public void testStrikesGrow() {
        long[] first = ConnectionManager.recordFailure(null, 1000L, false, ANY_SPACING);
        long[] second = ConnectionManager.recordFailure(first, 2500L, false, ANY_SPACING);
        assertEquals(2500L, second[0]);
        assertEquals(2, second[1]);
        long[] third = ConnectionManager.recordFailure(second, 3000L, false, ANY_SPACING);
        assertEquals(3, third[1]);
    }

    /**
     * <p>The prior record is never written in place: a reader that grabbed it before
     * the update must still see a consistent record.
     */
    @Test
    public void testPriorRecordNotMutated() {
        long[] first = ConnectionManager.recordFailure(null, 1000L, false, ANY_SPACING);
        ConnectionManager.recordFailure(first, 2500L, true, ANY_SPACING);
        assertEquals(1000L, first[0]);
        assertEquals(1, first[1]);
        assertEquals(0, first[2]);
    }

    /** <p>A corrupt or hand-seeded record with no strikes still escalates from one. */
    @Test
    public void testNonPositivePriorStrikesCountsAsOne() {
        assertEquals(2, ConnectionManager.recordFailure(new long[] {1000L, 0, 0}, 2000L, false,
                                                        ANY_SPACING)[1]);
        assertEquals(2, ConnectionManager.recordFailure(new long[] {1000L, -4, 1}, 2000L, true,
                                                        ANY_SPACING)[1]);
    }

    /** <p>A path death is marked as one, so a later connect success cannot erase it. */
    @Test
    public void testPathDeathIsMarked() {
        assertEquals(1, ConnectionManager.recordFailure(null, 1000L, true, ANY_SPACING)[2]);
        long[] prior = ConnectionManager.recordFailure(null, 1000L, true, ANY_SPACING);
        assertEquals(1, ConnectionManager.recordFailure(prior, 2000L, true, ANY_SPACING)[2]);
    }

    // ---- one burst is one failure ----

    /**
     * <p>Failures closer together than the spacing are one event, not several
     * strikes, so the doubling escalation cannot be driven by a single local
     * stall.
     *
     * <p>The live shape this pins: eight asset connects a browser had opened to
     * one locally hosted destination all died inside the same millisecond when
     * the router's own send path stalled, and each was counted as a strike -
     * seven strikes, a 300s cooldown, and 616 refused connects to a destination
     * that was demonstrably alive within the next minute.
     */
    @Test
    public void testABurstIsOneStrikeNotSeveral() {
        long[] rec = ConnectionManager.recordFailure(null, 1000L, false, BASE);
        // the seven siblings of the measured burst, all within 1 ms
        for (int i = 0; i < 7; i++) {
            rec = ConnectionManager.recordFailure(rec, 1001L + i, false, BASE);
        }
        assertEquals(1, rec[1]);
        // one strike is a 5s window, below the 30s refuse threshold, so the
        // caller waits it out instead of being refused outright
        long window = ConnectionManager.destCooldownMs((int) rec[1], BASE, MAX);
        assertEquals(BASE, window);
        assertFalse(ConnectionManager.refuseCooldown(window, REFUSE_AFTER));
    }

    /**
     * <p>The timestamp still follows every failure, coalesced or not, so the
     * cooldown window is always measured from the most recent one and a
     * destination that keeps failing cannot be released early.
     */
    @Test
    public void testCoalescedFailureStillMovesTheWindow() {
        long[] rec = ConnectionManager.recordFailure(null, 1000L, false, BASE);
        rec = ConnectionManager.recordFailure(rec, 1200L, false, BASE);
        assertEquals(1200L, rec[0]);
        assertEquals(1, rec[1]);
    }

    /**
     * <p>Once the spacing passes, the next failure is a separate event and
     * escalates as before, so a destination that genuinely fails over and over
     * is still pushed back further each time.
     */
    @Test
    public void testSpacedFailuresStillEscalate() {
        long[] rec = ConnectionManager.recordFailure(null, 0L, false, BASE);
        for (int i = 1; i <= 6; i++) {
            rec = ConnectionManager.recordFailure(rec, i * (BASE + 1), false, BASE);
        }
        assertEquals(7, rec[1]);
        assertEquals(MAX, ConnectionManager.destCooldownMs((int) rec[1], BASE, MAX));
    }

    /**
     * <p>A failure exactly at the spacing boundary is a separate event; one
     * millisecond short of it is part of the same burst; and a disabled spacing
     * counts every failure on its own.
     */
    @Test
    public void testSpacingBoundaryCountsSeparately() {
        long[] rec = ConnectionManager.recordFailure(null, 0L, false, BASE);
        assertEquals(2, ConnectionManager.recordFailure(rec, BASE, false, BASE)[1]);
        assertEquals(1, ConnectionManager.recordFailure(rec, BASE - 1, false, BASE)[1]);
        assertEquals(2, ConnectionManager.recordFailure(rec, 1L, false, ANY_SPACING)[1]);
    }

    /** <p>The mark follows the newest failure, not the oldest. */
    @Test
    public void testMarkFollowsNewestFailure() {
        long[] path = ConnectionManager.recordFailure(null, 1000L, true, ANY_SPACING);
        assertEquals(0, ConnectionManager.recordFailure(path, 2000L, false, ANY_SPACING)[2]);
    }

    // ---- failureSpacingMs - the spacing a record can actually satisfy ----

    /**
     * <p>A destination that has never failed is spaced by the configured base, and a
     * disabled cooldown (base 0 or less) is spaced by 0 so that every failure stays
     * its own event and the caller's own escalation still runs.
     */
    @Test
    public void testNoRecordUsesTheBase() {
        assertEquals(BASE, ConnectionManager.failureSpacingMs(null, BASE, MAX, REFUSE_AFTER));
        assertEquals(0L, ConnectionManager.failureSpacingMs(null, 0L, MAX, REFUSE_AFTER));
        assertEquals(-1L, ConnectionManager.failureSpacingMs(new long[] {0L, 3, 0}, -1L, MAX,
                                                             REFUSE_AFTER));
    }

    /**
     * <p>The spacing must be the window the record has armed, not the base. The base
     * is the wrong spacing as soon as the record has escalated, because the wait the
     * record arms spaces the next attempt past it: every retry then lands outside the
     * merge window and buys a strike of its own, so the ladder can only climb and the
     * merge rule can never fire again.
     * <p>Measured on a live router on 2026-12-23 against a destination hosted here:
     * 21 consecutive failures, each one parked 11s by the window the previous failure
     * had armed, against a 5s merge window - so all 21 were counted apart.
     */
    @Test
    public void testSpacingFollowsTheArmedWindow() {
        long[] rec = new long[] {0L, 21, 0};
        long ceiling = ConnectionManager.destCooldownCeiling(rec, MAX, REFUSE_AFTER);
        long armed = ConnectionManager.destCooldownMs(21, BASE, ceiling);
        long spacing = ConnectionManager.failureSpacingMs(rec, BASE, MAX, REFUSE_AFTER);
        assertEquals(armed, spacing);
        assertTrue("the spacing must be past the base: " + armed, armed > BASE);
        // the measured 11s retry is inside that window, so it is the same stall
        assertEquals(21, ConnectionManager.recordFailure(rec, armed - 1, false, spacing)[1]);
    }

    /**
     * <p>A caller that waits the whole window and then fails is spaced exactly the
     * window apart, and that is a separate event: the escalation still runs at the
     * boundary, so a destination that keeps failing every window is still pushed
     * further out each time.
     */
    @Test
    public void testWaitingTheWholeWindowStillEscalates() {
        long[] rec = ConnectionManager.recordFailure(null, 0L, false, BASE);
        for (int i = 1; i <= 5; i++) {
            long spacing = ConnectionManager.failureSpacingMs(rec, BASE, MAX, REFUSE_AFTER);
            rec = ConnectionManager.recordFailure(rec, rec[0] + spacing, false, spacing);
            assertEquals(i + 1, rec[1]);
        }
    }

    /**
     * <p>The spacing is capped by the same ceiling the window is capped by, so the
     * merge rule cannot be pushed past the point where the cooldown stops pacing the
     * caller. A path death keeps the full configured ceiling; a connect failure keeps
     * the one doubling past the refuse threshold.
     */
    @Test
    public void testSpacingStaysUnderTheRecordCeiling() {
        long[] connect = new long[] {0L, 60, 0};
        long connectCeiling = ConnectionManager.destCooldownCeiling(connect, MAX, REFUSE_AFTER);
        assertEquals(connectCeiling,
                     ConnectionManager.failureSpacingMs(connect, BASE, MAX, REFUSE_AFTER));
        long[] path = new long[] {0L, 60, 1};
        assertEquals(MAX, ConnectionManager.failureSpacingMs(path, BASE, MAX, REFUSE_AFTER));
        // no refuse threshold, as the SYN-ACK cooldown passes it: the ceiling is the
        // configured one, not the one-past-threshold clamp
        assertEquals(MAX, ConnectionManager.failureSpacingMs(connect, BASE, MAX, -1));
    }

    /**
     * <p>The spacing never falls below the base, whatever the record says, so a
     * corrupt record with a huge or negative strike count cannot make failures merge
     * more aggressively than the operator configured.
     */
    @Test
    public void testSpacingNeverBelowTheBase() {
        for (long strikes : new long[] {0L, -9L, 1L}) {
            long spacing = ConnectionManager.failureSpacingMs(new long[] {0L, strikes, 0}, BASE,
                                                              MAX, REFUSE_AFTER);
            assertTrue("[" + strikes + " -> " + spacing + "]", spacing >= BASE);
        }
    }

    // ---- forgetsOnConnectSuccess ----

    /** <p>No record at all has nothing to forget. */
    @Test
    public void testNoRecordIsNotForgettable() {
        assertFalse(ConnectionManager.forgetsOnConnectSuccess(null));
    }

    /** <p>A connect that failed is forgotten once a connect succeeds. */
    @Test
    public void testConnectFailureIsForgottenOnSuccess() {
        assertTrue(ConnectionManager.forgetsOnConnectSuccess(new long[] {1000L, 3, 0}));
    }

    /**
     * <p>A stream that died after establishing is not forgotten: the connect before
     * the death succeeded too, so clearing on the next success puts the
     * destination back at the base window forever and the escalation never lands.
     */
    @Test
    public void testPathDeathSurvivesASuccess() {
        assertFalse(ConnectionManager.forgetsOnConnectSuccess(new long[] {1000L, 3, 1}));
    }

    /**
     * <p>The measured cycle: establish, stall 90s, die, reconnect ~16s later, six
     * times in thirteen minutes. A success cannot forget a path death, so the
     * window escalates across the whole cycle instead of resetting to the base
     * on every reconnect.
     */
    @Test
    public void testMeasuredDeathCycleEscalates() {
        long now = 0;
        long[] rec = null;
        long[] windows = new long[6];
        for (int i = 0; i < 6; i++) {
            rec = ConnectionManager.recordFailure(rec, now, true, BASE);
            assertFalse(ConnectionManager.forgetsOnConnectSuccess(rec));
            windows[i] = ConnectionManager.destCooldownMs((int) rec[1], BASE, MAX);
            now += 106 * 1000L;
        }
        assertEquals(5 * 1000L, windows[0]);
        assertEquals(160 * 1000L, windows[5]);
    }

    // ---- failureRecordExpired ----

    /**
     * <p>A record is kept for the whole ceiling, not the base window: pruning on the
     * base would drop a destination whose escalated cooldown has outgrown it while
     * that cooldown is still in force, letting the peer the escalation was for
     * connect immediately.
     */
    @Test
    public void testRecordLivesForTheFullCeiling() {
        assertFalse(ConnectionManager.failureRecordExpired(1000L, 1000L + MAX, MAX));
        assertTrue(ConnectionManager.failureRecordExpired(1000L, 1001L + MAX, MAX));
    }

    /** <p>A fresh record is never expired, and a clock that went backwards keeps it. */
    @Test
    public void testFreshRecordKept() {
        assertFalse(ConnectionManager.failureRecordExpired(1000L, 1000L, MAX));
        assertFalse(ConnectionManager.failureRecordExpired(5000L, 1000L, MAX));
    }

    /** <p>A zero ceiling prunes anything but a record from this instant. */
    @Test
    public void testZeroCeilingPrunesAtOnce() {
        assertFalse(ConnectionManager.failureRecordExpired(1000L, 1000L, 0L));
        assertTrue(ConnectionManager.failureRecordExpired(1000L, 1001L, 0L));
    }

    // ---- forgetsOnCooldownLapse ----

    /**
     * <p>A window that has run out is not a record that has outlived its use: the
     * record is 40s old, its window was 30s, and the ceiling it can still escalate
     * to is 5 minutes, so the next failure has to find the strikes already on it.
     */
    @Test
    public void testALapsedWindowKeepsARecordThatCanStillEscalate() {
        long now = 1_700_000_000_000L;
        long[] record = new long[] {now - 40 * 1000L, 3, 0};
        assertFalse(ConnectionManager.forgetsOnCooldownLapse(record, now, MAX));
    }

    /** <p>Older than any window it could arm, the record is spent and goes. */
    @Test
    public void testARecordPastTheCeilingIsForgotten() {
        long now = 1_700_000_000_000L;
        assertTrue(ConnectionManager.forgetsOnCooldownLapse(new long[] {now - MAX - 1000, 9, 0},
                                                            now, MAX));
    }

    /** <p>No record, nothing to forget - the predicate never invents a removal. */
    @Test
    public void testNoRecordIsNothingToForget() {
        assertFalse(ConnectionManager.forgetsOnCooldownLapse(null, 1_700_000_000_000L, MAX));
    }

    /**
     * <p>The measured dead-peer cadence, and the defect the reset caused: one
     * destination dialed by three threads, 42 connects in 63 minutes, each
     * handshake 48s, each dial starting about a minute after the previous failure
     * - always past the 5s-to-30s window. Every arrival found the record, retired
     * it because the window had lapsed, and failed into a fresh strike-1 record, so
     * the escalation never reached its second step and 255 failed connects produced
     * 4 refusals. Keeping the record makes the same cadence escalate.
     */
    @Test
    public void testFailuresSpacedPastTheWindowStillEscalate() {
        long t = 1_700_000_000_000L;
        long[] record = null;
        long[] armed = new long[5];
        for (int i = 0; i < 5; i++) {
            ConnectionManager.CooldownGate g = gate(record, t);
            assertFalse("attempt " + (i + 1) + " arrives past the window", g.refused);
            if (ConnectionManager.forgetsOnCooldownLapse(record, t, MAX)) {
                record = null;
            }
            // the attempt runs its 48s and dies with the SYN unacknowledged
            record = ConnectionManager.recordFailure(record, t + 48 * 1000L, false, BASE);
            armed[i] = ConnectionManager.destCooldownMs((int) record[1], BASE,
                                                        ConnectionManager.destCooldownCeiling(
                                                            record, MAX, REFUSE_AFTER));
            t += 108 * 1000L;
        }
        assertArrayEquals(new long[] {5000L, 10000L, 20000L, 40000L, 60000L}, armed);
    }

    /**
     * <p>What the surviving record buys: the concurrent dialers. Measured, 75 of 255
     * failed connects landed within 20s of the previous failure to the same
     * destination - threads parked by the window, all sending the moment it lapsed,
     * each paying a fresh handshake, SYNs and an outbound tunnel. With the record
     * carried to 5 strikes the window is 60s, so a dialer arriving 1s in is refused
     * with 59s left instead of paying 48s of SYN.
     */
    @Test
    public void testConcurrentDialersAreRefusedInsideTheEscalatedWindow() {
        long now = 1_700_000_000_000L;
        long[] record = new long[] {now - 1000, 5, 0};
        ConnectionManager.CooldownGate g = gate(record, now);
        assertTrue(g.refused);
        assertEquals(60 * 1000L - 1000, g.remainingMs);
        // the same arrival against a reset record sends a full handshake instead
        assertFalse(gate(null, now).refused);
        assertEquals(0, gate(null, now).waitMs);
    }

    // ---- refuseCooldown ----

    /**
     * <p>A short cooldown is still sat out: the application expects connect() to
     * block, and a peer that lost one connect should be retried as soon as its
     * own window ends.
     */
    @Test
    public void testShortCooldownIsWaitedOut() {
        assertFalse(ConnectionManager.refuseCooldown(0, REFUSE_AFTER));
        assertFalse(ConnectionManager.refuseCooldown(BASE, REFUSE_AFTER));
        assertFalse(ConnectionManager.refuseCooldown(20 * 1000L, REFUSE_AFTER));
    }

    /**
     * <p>The threshold itself is waited: exactly thirty seconds left is the last
     * window a caller still sits through, and one ms past it is refused.
     */
    @Test
    public void testThresholdIsWaited() {
        assertFalse(ConnectionManager.refuseCooldown(REFUSE_AFTER, REFUSE_AFTER));
        assertTrue(ConnectionManager.refuseCooldown(REFUSE_AFTER + 1, REFUSE_AFTER));
        assertTrue(ConnectionManager.refuseCooldown(MAX, REFUSE_AFTER));
    }

    /**
     * <p>A non-positive threshold turns the refusal off entirely and restores the
     * old behaviour of waiting out even a full ceiling-length window - the kill
     * switch for an operator who wants every connect to block.
     */
    @Test
    public void testNonPositiveThresholdAlwaysWaits() {
        assertFalse(ConnectionManager.refuseCooldown(MAX, 0));
        assertFalse(ConnectionManager.refuseCooldown(MAX, -1));
        assertFalse(ConnectionManager.refuseCooldown(Long.MAX_VALUE, 0));
    }

    /**
     * <p>The two decisions composed, which is what the change actually turns on:
     * with the Tuner defaults, the first three failures are still waited out and
     * the fourth - a 40s window - is refused. That is where the measured burst
     * of concurrent dialers stops costing SYNs and outbound tunnels.
     */
    @Test
    public void testEscalationReachesRefusalAtTheFourthFailure() {
        for (int strikes = 1; strikes <= 3; strikes++) {
            long window = ConnectionManager.destCooldownMs(strikes, BASE, MAX);
            assertFalse("strike " + strikes + " window " + window,
                        ConnectionManager.refuseCooldown(window, REFUSE_AFTER));
        }
        for (int strikes = 4; strikes <= 9; strikes++) {
            long window = ConnectionManager.destCooldownMs(strikes, BASE, MAX);
            assertTrue("strike " + strikes + " window " + window,
                       ConnectionManager.refuseCooldown(window, REFUSE_AFTER));
        }
    }

    /**
     * <p>The measured shape: one destination at its fourth consecutive failure, a
     * 40s window, with threads dialing it throughout. Pre-change every one of
     * them waited the window out and then sent - three SYNs and a fresh outbound
     * tunnel each, which is how 371 of 539 failures landed within a minute of
     * the previous failure to the same destination. Now a dialer that arrives
     * while more than the threshold is left is refused at once; one that arrives
     * near the end just waits out what remains, which costs nothing.
     */
    @Test
    public void testDialersArrivingEarlyInALongWindowAreRefused() {
        long window = ConnectionManager.destCooldownMs(4, BASE, MAX);
        assertEquals(40 * 1000L, window);
        int refused = 0;
        int waited = 0;
        for (long arrived = 1; arrived <= 40; arrived++) {
            long elapsed = arrived * 1000L;
            if (!ConnectionManager.cooldownRunning(elapsed, window)) {continue;}
            if (ConnectionManager.refuseCooldown(window - elapsed, REFUSE_AFTER)) {refused++;}
            else {waited++;}
        }
        assertEquals("refused with more than the threshold left", 9, refused);
        assertEquals("waited out 30s or less", 30, waited);
    }

    /**
     * <p>The attempt that arrives when the window has lapsed runs: one real probe
     * goes out per window, which is the whole point of refusing the ones inside it.
     */
    @Test
    public void testAttemptAtTheWindowBoundaryRuns() {
        long window = ConnectionManager.destCooldownMs(4, BASE, MAX);
        assertTrue(ConnectionManager.cooldownRunning(window - 1, window));
        assertFalse(ConnectionManager.cooldownRunning(window, window));
        assertFalse(ConnectionManager.cooldownRunning(window + 1, window));
    }

    /**
     * <p>A clock that moved backwards leaves a negative elapsed: the record counts
     * as spent rather than armed, so an adjustment cannot hold a reachable peer
     * out of connect for a full window.
     */
    @Test
    public void testClockBackwardsDoesNotArmTheCooldown() {
        assertFalse(ConnectionManager.cooldownRunning(-1, MAX));
        assertFalse(ConnectionManager.cooldownRunning(-MAX, MAX));
        assertTrue(ConnectionManager.cooldownRunning(0, MAX));
        assertFalse(ConnectionManager.cooldownRunning(0, 0));
    }

    /**
     * <p>A refused connect is not a peer failure: the attempt never reached the
     * network, so it must not be counted as another strike. The error string it
     * carries is how the caller tells the two apart, and it must not collide
     * with anything a peer caused.
     */
    @Test
    public void testRefusalIsNotAPeerFailure() {
        assertTrue(ConnectionManager.isBackoffRefusal(ConnectionManager.ERR_CONNECT_BACKOFF));
        assertFalse(ConnectionManager.isBackoffRefusal(null));
        assertFalse(ConnectionManager.isBackoffRefusal(""));
        assertFalse(ConnectionManager.isBackoffRefusal(Connection.ERR_SYN_NOT_ACKNOWLEDGED));
        assertFalse(ConnectionManager.isBackoffRefusal(Connection.ERR_CONNECTION_REFUSED));
        assertFalse(ConnectionManager.isBackoffRefusal(Connection.ERR_CONNECTION_TIMED_OUT));
    }

    /**
     * <p>The refusal wording is a contract, not prose: I2PTunnelClientBase matches
     * this exact string to tell a refusal from a path failure, because
     * ConnectionManager is package-private and cannot be referenced from there.
     * Pinned here so a reword has to be changed on both sides in the same commit.
     */
    @Test
    public void testRefusalWordingIsTheContractTheProxyMirrors() {
        assertEquals("Connect deferred: destination in connect cooldown",
                     ConnectionManager.ERR_CONNECT_BACKOFF);
        assertEquals(" * Cooldown left: ", ConnectionManager.BACKOFF_LEFT);
    }

    /**
     * <p>A refusal has to say how long it lasts. Measured on a live router on
     * 2026-11-24, a proxy connect slept its fixed 1s, 2s, 4s, 8s, 16s and 32s
     * ladder — 63s — against a 39s window, and reached its deadline without ever
     * attempting again after the window lapsed.
     */
    @Test
    public void testRefusalCarriesItsWindow() {
        String err = ConnectionManager.backoffError(39_412);
        assertTrue(err.startsWith(ConnectionManager.ERR_CONNECT_BACKOFF));
        assertTrue(ConnectionManager.isBackoffRefusal(err));
        // whole seconds, rounded up: wait slightly long rather than slightly short
        assertEquals(ConnectionManager.ERR_CONNECT_BACKOFF + " * Cooldown left: 40s", err);
        assertEquals(40_000L, ConnectionManager.backoffRefusalMs(err));
    }

    /**
     * <p>The window survives the round trip, including the values a duration
     * formatter would have rendered as minutes.
     */
    @Test
    public void testRefusalWindowRoundTrips() {
        long[] windows = {0, 1, 999, 1000, 1001, 30_000, 39_412, 60_000, 300_000, 599_999};
        for (long ms : windows) {
            long read = ConnectionManager.backoffRefusalMs(ConnectionManager.backoffError(ms));
            assertTrue("window " + ms + " read back as " + read,
                       read >= ms && read - ms < 1000);
        }
    }

    /**
     * <p>Only our own refusal reports a window. A refusal written before this
     * carried one, and anything that merely resembles the wording, reads as no
     * window at all rather than as a wait the caller should take.
     */
    @Test
    public void testRefusalWindowAbsentIsNotAGuess() {
        assertEquals(-1, ConnectionManager.backoffRefusalMs(null));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(""));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(
                ConnectionManager.ERR_CONNECT_BACKOFF));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(Connection.ERR_SYN_NOT_ACKNOWLEDGED));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(
                ConnectionManager.ERR_CONNECT_BACKOFF + ConnectionManager.BACKOFF_LEFT + "s"));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(
                ConnectionManager.ERR_CONNECT_BACKOFF + ConnectionManager.BACKOFF_LEFT + "39"));
        assertEquals(-1, ConnectionManager.backoffRefusalMs(
                ConnectionManager.ERR_CONNECT_BACKOFF + ConnectionManager.BACKOFF_LEFT + "39m"));
    }

    // ---- cooldownGate ----

    /**
     * <p>Consults the gate with the class's configured base, ceiling and refuse
     * threshold, so each case below reads as the record and the moment the
     * attempt arrives, not as five arguments.
     *
     * @param record the destination's failure record, or null when it has never failed
     * @param now the clock reading the attempt arrives at, in ms since the epoch
     * @return the outcome to assert on, never null
     */
    private static ConnectionManager.CooldownGate gate(long[] record, long now) {
        return ConnectionManager.cooldownGate(record, now, BASE, MAX, REFUSE_AFTER);
    }

    /**
     * <p>A destination with no failure record, and a cooldown switched off, runs the
     * connect at once: nothing refused, nothing held, nothing left to report.
     */
    @Test
    public void testGateRunsWhenNothingIsArmed() {
        long now = 1_700_000_000_000L;
        ConnectionManager.CooldownGate none = gate(null, now);
        assertFalse(none.refused);
        assertEquals(0, none.waitMs);
        assertEquals(0, none.strikes);
        assertEquals(0, none.remainingMs);

        // A base of 0 switches the cooldown off even against an escalated record.
        long[] escalated = new long[] {now - 1000, 6, 1};
        ConnectionManager.CooldownGate off =
            ConnectionManager.cooldownGate(escalated, now, 0, MAX, REFUSE_AFTER);
        assertFalse(off.refused);
        assertEquals(0, off.waitMs);
    }

    /**
     * <p>The first failure holds the caller for the rest of the base window and does
     * not refuse it - one lost connect is a retry, not a dead destination.
     */
    @Test
    public void testGateHoldsTheFirstFailure() {
        long now = 1_700_000_000_000L;
        ConnectionManager.CooldownGate g = gate(new long[] {now - 1000, 1, 0}, now);
        assertFalse(g.refused);
        assertEquals(BASE - 1000, g.waitMs);
        assertEquals(1, g.strikes);
        assertEquals(BASE - 1000, g.remainingMs);
    }

    /**
     * <p>The refusals a live router actually wrote, reproduced from the record that
     * armed them: "Cooldown left: 39s * Consecutive failures: 4" and
     * "Cooldown left: 148s * Consecutive failures: 6". Both must come back as a
     * refusal carrying the same window and the same strike count, because those
     * two values are all the log line has to report.
     */
    @Test
    public void testGateRefusesTheMeasuredWindows() {
        long now = 1_700_000_000_000L;
        // 4 strikes arm 40s; the attempt arrived 1s in, so 39s were left.
        ConnectionManager.CooldownGate four = gate(new long[] {now - 1000, 4, 1}, now);
        assertTrue(four.refused);
        assertEquals(39 * 1000L, four.remainingMs);
        assertEquals(4, four.strikes);
        assertEquals(0, four.waitMs);

        // 6 strikes arm 160s; the attempt arrived 12s in, so 148s were left.
        ConnectionManager.CooldownGate six = gate(new long[] {now - 12 * 1000, 6, 1}, now);
        assertTrue(six.refused);
        assertEquals(148 * 1000L, six.remainingMs);
        assertEquals(6, six.strikes);
    }

    /**
     * <p>The escalation a connect-phase failure buys stops one doubling past the
     * point where the gate stops waiting and refuses. Capping it at the threshold
     * itself made the refusal unreachable: the window could never hold more than
     * the threshold, and a refusal needs strictly more than it, so a connect
     * record escalated 5s, 10s, 20s, 30s and then stopped mattering. The bound is
     * still what a connect failure deserves: in a tunnel network a connect failure
     * is evidence about one of our outbound tunnels at least as often as about the
     * peer. Measured live on 2026-11-24: a destination whose server re-sent the
     * SYN-ACK two seconds after our client gave up reached 4 strikes, and 308 legs
     * were then refused in 0 ms against 49 that ever sent a SYN - so the window
     * stops at 60s here, not at the 160s a path death arms.
     */
    @Test
    public void testConnectPhaseEscalationStopsOneDoublingPastTheRefuseThreshold() {
        long now = 1_700_000_000_000L;
        // 6 strikes: 160s for a stream that died after it established, 60s for a
        // connect that never did.
        long[] connect = new long[] {now - 1000, 6, 0};
        long[] path = new long[] {now - 1000, 6, 1};
        ConnectionManager.CooldownGate capped = gate(connect, now);
        ConnectionManager.CooldownGate full = gate(path, now);
        assertEquals(2 * REFUSE_AFTER - 1000, capped.remainingMs);
        assertTrue(capped.refused);
        assertEquals(0, capped.waitMs);
        assertTrue(full.refused);
        assertEquals(160 * 1000L - 1000, full.remainingMs);
        // the strike count is still reported, capped window or not
        assertEquals(6, capped.strikes);
        // the fourth failure is where a connect record crosses the threshold
        ConnectionManager.CooldownGate four = gate(new long[] {now - 1000, 4, 0}, now);
        assertEquals(40 * 1000L - 1000, four.remainingMs);
        assertTrue(four.refused);
        // the third is still short enough to sit out
        ConnectionManager.CooldownGate three = gate(new long[] {now - 1000, 3, 0}, now);
        assertEquals(20 * 1000L - 1000, three.waitMs);
        assertFalse(three.refused);
    }

    /**
     * <p>Capping the escalation does not disarm the gate for a caller that stated no
     * window: a 60s cooldown left is refused outright, which is what makes the
     * escalation cost anything instead of just parking every thread dialing the
     * peer until the window lapses. A caller that did state a window is held, not
     * refused - see {@link #testMeasuredBrowserLegIsHeldNotRefused()}.
     */
    @Test
    public void testCappedWindowStillRefusesACallerThatStatedNoWindow() {
        long now = 1_700_000_000_000L;
        long[] connect = new long[] {now - 1000, 6, 0};
        ConnectionManager.CooldownGate unbudgeted = gate(connect, now);
        assertTrue(unbudgeted.refused);
        assertEquals(2 * REFUSE_AFTER - 1000, unbudgeted.remainingMs);
        // under the threshold, even an unbounded caller just sits the window out
        ConnectionManager.CooldownGate held = gate(new long[] {now - 1000, 3, 0}, now);
        assertFalse(held.refused);
        assertEquals(20 * 1000L - 1000, held.waitMs);
    }

    /** <p>The ceiling is a cap, never a floor, and switching refusal off leaves it alone. */
    @Test
    public void testCeilingFollowsTheRecordAndTheRefuseThreshold() {
        long now = 1_700_000_000_000L;
        long[] connect = new long[] {now - 1000, 3, 0};
        long[] path = new long[] {now - 1000, 3, 1};
        // one doubling past the threshold, so the fourth failure can be refused
        assertEquals(2 * REFUSE_AFTER,
                     ConnectionManager.destCooldownCeiling(connect, MAX, REFUSE_AFTER));
        assertEquals(MAX, ConnectionManager.destCooldownCeiling(path, MAX, REFUSE_AFTER));
        assertEquals(MAX, ConnectionManager.destCooldownCeiling(null, MAX, REFUSE_AFTER));
        // refusal switched off: nothing to cap at, the configured ceiling stands
        assertEquals(MAX, ConnectionManager.destCooldownCeiling(connect, MAX, 0));
        // a refuse threshold above the ceiling cannot raise the ceiling
        assertEquals(MAX, ConnectionManager.destCooldownCeiling(connect, MAX, MAX * 2));
        // a threshold at the ceiling leaves the ceiling, and a huge one cannot
        // overflow the doubling into a negative cap
        assertEquals(MAX, ConnectionManager.destCooldownCeiling(connect, MAX, MAX));
        assertEquals(Long.MAX_VALUE, ConnectionManager.destCooldownCeiling(
                                          connect, Long.MAX_VALUE, Long.MAX_VALUE - 1));
    }

    /**
     * <p>Once the window has run out the connect goes through - the gate must not
     * hold a destination past the window its failures bought, and it must not
     * refuse an attempt that is already allowed to run.
     */
    @Test
    public void testGateRunsOnceTheWindowHasRun() {
        long now = 1_700_000_000_000L;
        // 4 strikes arm 40s; this attempt is 60s after the failure that armed it.
        ConnectionManager.CooldownGate g = gate(new long[] {now - 60 * 1000, 4, 1}, now);
        assertFalse(g.refused);
        assertEquals(0, g.waitMs);
        assertEquals(0, g.remainingMs);
        assertEquals(4, g.strikes);
    }

    /**
     * <p>A clock that stepped backwards leaves a negative elapsed: the record counts
     * as spent, so the connect runs instead of sitting out a window the clock
     * invented.
     */
    @Test
    public void testGateRunsOnAClockStepBackwards() {
        long now = 1_700_000_000_000L;
        ConnectionManager.CooldownGate g = gate(new long[] {now + 30 * 1000, 6, 1}, now);
        assertFalse(g.refused);
        assertEquals(0, g.waitMs);
        assertEquals(0, g.remainingMs);
    }

    /**
     * <p>Switching the refuse threshold off restores the old behaviour in full: even
     * a window escalated to the ceiling is waited out rather than refused.
     */
    @Test
    public void testGateWaitsWhenRefusalIsDisabled() {
        long now = 1_700_000_000_000L;
        long[] record = new long[] {now - 1000, 20, 1};
        ConnectionManager.CooldownGate g =
            ConnectionManager.cooldownGate(record, now, BASE, MAX, 0);
        assertFalse(g.refused);
        assertEquals(MAX - 1000, g.waitMs);
        assertEquals(MAX - 1000, g.remainingMs);
    }

    // ---- cooldownGate, caller budget ----

    /**
     * <p>Consults the gate with a caller window, so the budget cases read as the
     * record, the moment and the time the caller has left.
     *
     * @param record the destination's failure record, or null when it has never failed
     * @param now the clock reading the attempt arrives at, in ms since the epoch
     * @param callerBudgetMs milliseconds left in the caller's own connect window
     * @return the outcome to assert on, never null
     */
    private static ConnectionManager.CooldownGate gate(long[] record, long now,
                                                       long callerBudgetMs) {
        return ConnectionManager.cooldownGate(record, now, BASE, MAX, REFUSE_AFTER,
                                              callerBudgetMs);
    }

    /**
     * <p>A cooldown longer than the time the caller has left is held down to half that
     * window, not refused and not waited out in full. The wait is not part of the
     * connect timeout the caller asked for, so parking there spends time that was
     * never offered - a live router reported failed connects averaging 49,894ms
     * against a 30,000ms connect timeout, the wait stacked on top of the handshake
     * window - while refusing the leg leaves the caller's transfer unserved.
     */
    @Test
    public void testGateHoldsHalfTheWindowWhenTheCooldownOutlivesTheCaller() {
        long now = 1_700_000_000_000L;
        // 3 strikes arm 20s with 19s left - under the 30s refuse threshold, so on
        // its own that is a wait. With 8s left of the caller's window it is a 4s
        // wait, and the handshake keeps the other 4s.
        long[] record = new long[] {now - 1000, 3, 1};
        assertFalse(gate(record, now).refused);
        ConnectionManager.CooldownGate g = gate(record, now, 8 * 1000);
        assertFalse(g.refused);
        assertEquals(4 * 1000L, g.waitMs);
        assertEquals(19 * 1000L, g.remainingMs);
        assertEquals(3, g.strikes);
    }

    /**
     * <p>A caller whose window is already spent is refused: there is no time in which
     * a handshake could run, so queueing the SYN would buy the 49,894ms leg again
     * while serving nothing. One millisecond left is not spent time, and the
     * attempt still runs - with no hold, since half a millisecond buys nothing.
     */
    @Test
    public void testGateRefusesOnlyACallerWhoseWindowIsSpent() {
        long now = 1_700_000_000_000L;
        long[] record = new long[] {now - 1000, 1, 0};
        ConnectionManager.CooldownGate spent = gate(record, now, 0);
        assertTrue(spent.refused);
        assertEquals(0, spent.waitMs);
        assertEquals(BASE - 1000, spent.remainingMs);
        ConnectionManager.CooldownGate lastMs = gate(record, now, 1);
        assertFalse(lastMs.refused);
        assertEquals(0, lastMs.waitMs);
    }

    /**
     * <p>A caller with twice the cooldown left or more keeps the old behaviour: it
     * waits the window out and connects, because for it the wait is affordable.
     * A negative budget means the caller set no window and stays unbounded.
     */
    @Test
    public void testGateWaitsWhenTheCallerCanAffordIt() {
        long now = 1_700_000_000_000L;
        long[] record = new long[] {now - 1000, 3, 1};
        ConnectionManager.CooldownGate wide = gate(record, now, 60 * 1000);
        assertFalse(wide.refused);
        assertEquals(19 * 1000L, wide.waitMs);

        ConnectionManager.CooldownGate unbounded = gate(record, now, -1);
        assertFalse(unbounded.refused);
        assertEquals(19 * 1000L, unbounded.waitMs);
    }

    /**
     * <p>The regression this replaces: a browser leg with 8.4s of connect window
     * against a destination whose connect-phase record had reached 7 strikes -
     * 60s armed, 59s left. The old gate refused it in 0 ms ("Cooldown left: 60s"),
     * the page's retry ladder burned 35 attempts in seconds, and a 4MB transfer
     * over a working tunnel ended having sent no bytes. Now the leg waits 4.2s and
     * sends its SYN, and the ladder keeps making attempts that reach the peer.
     */
    @Test
    public void testMeasuredBrowserLegIsHeldNotRefused() {
        long now = 1_700_000_000_000L;
        long[] seven = new long[] {now - 1000, 7, 0};
        ConnectionManager.CooldownGate leg = gate(seven, now, 8400);
        assertFalse(leg.refused);
        assertEquals(4200, leg.waitMs);
        assertEquals(2 * REFUSE_AFTER - 1000, leg.remainingMs);
        assertEquals(7, leg.strikes);
        // the same record does refuse a caller that stated no window at all
        assertTrue(gate(seven, now).refused);
    }

    /**
     * <p>The whole cycle end to end: failures arriving a few seconds apart, each one
     * recorded through recordFailure() and each later attempt consulted through
     * the gate. This is the sequence the counting defect hid - the refusals were
     * happening and the stat that reports them stayed empty.
     * <p>A connect that never established escalates to one doubling past the
     * refuse threshold, so the fourth failure is refused outright and the fifth
     * cannot push the window past 60s.
     */
    @Test
    public void testSustainedFailuresEscalateToARefusal() {
        long t = 1_700_000_000_000L;
        long[] record = null;
        // One failure: the next attempt is held for what is left of the base window.
        record = ConnectionManager.recordFailure(record, t, false, BASE);
        assertEquals(1, record[1]);
        assertEquals(BASE - 1000, gate(record, t + 1000).waitMs);

        // Failures spaced past the base window are separate events, so each one
        // buys the next doubling: 10s, then 20s, still inside the threshold.
        record = ConnectionManager.recordFailure(record, t + 8 * 1000, false, BASE);
        record = ConnectionManager.recordFailure(record, t + 20 * 1000, false, BASE);
        assertEquals(3, record[1]);
        assertFalse(gate(record, t + 21 * 1000).refused);

        record = ConnectionManager.recordFailure(record, t + 42 * 1000, false, BASE);
        assertEquals(4, record[1]);
        ConnectionManager.CooldownGate g = gate(record, t + 43 * 1000);
        assertTrue(g.refused);
        assertEquals(40 * 1000L - 1000, g.remainingMs);
        // The escalation stops one doubling past the threshold: a fifth failure
        // cannot push a connect-phase record past 60s.
        record = ConnectionManager.recordFailure(record, t + 80 * 1000, false, BASE);
        assertEquals(5, record[1]);
        assertEquals(2 * REFUSE_AFTER - 1000, gate(record, t + 81 * 1000).remainingMs);
        // A caller that stated a 10s window is held 5s of it and still attempts.
        ConnectionManager.CooldownGate shortLeg = gate(record, t + 81 * 1000, 10 * 1000);
        assertFalse(shortLeg.refused);
        assertEquals(5 * 1000L, shortLeg.waitMs);
        assertEquals(2 * REFUSE_AFTER - 1000, shortLeg.remainingMs);
    }

    /**
     * <p>The refusal line names the destination, how much of its window is left,
     * and how many failures put it there - and the duration comes from the house
     * formatter, so a 40s window reads as 40s and not as 40000ms.
     */
    @Test
    public void testRefusalLineNamesTheWindowAndTheStrikes() {
        String line = ConnectionManager.backoffRefusal(hash(0x41), 40 * 1000L, 4);
        assertTrue("destination bracketed: " + line,
                   line.contains("[" + hash(0x41).toShortBase64() + "]"));
        assertTrue("outcome after the arrow: " + line,
                   line.contains(" -> Still cooling down"));
        assertTrue("window carries a unit: " + line,
                   line.contains(" * Cooldown left: 40s"));
        assertTrue("strikes named: " + line,
                   line.contains(" * Consecutive failures: 4"));
        assertTrue("no raw milliseconds: " + line, !line.contains("40000"));
        assertTrue("no key=value: " + line, !line.contains("="));
    }

    /**
     * <p>A ceiling-length window renders in minutes, the same way every other
     * duration in the log does.
     */
    @Test
    public void testRefusalLineFormatsALongWindow() {
        String line = ConnectionManager.backoffRefusal(hash(0x42), MAX, 7);
        assertTrue("minutes, not seconds: " + line,
                   line.contains(" * Cooldown left: 5m"));
    }

    /**
     * <p>The refusal line is one line an operator can read at a glance, so it stays
     * inside the house length limit for an emitted log line.
     */
    @Test
    public void testRefusalLineFitsOneLogLine() {
        String line = ConnectionManager.backoffRefusal(hash(0x43), MAX, 99);
        assertTrue("[" + line.length() + " chars] " + line, line.length() <= 100);
    }

    /**
     * <p>A pooled connect, or one the caller has marked as a leg of a
     * tunnel-failover walk, never reaches the cooldown gate.
     * <p>The walk reaches one destination over several of our outbound tunnels,
     * and the strike that would refuse its second leg was earned by its first leg
     * on a different tunnel. Measured on a live router on 2026-12-06: 138 walks
     * stopped at leg 1 of 4 and only 15 reached leg 2, because the refusal lands
     * before any SYN of the next leg is queued and the walk reads a refusal as a
     * reason to stop.
     */
    @Test
    public void testPoolAndFailoverLegsSkipTheGate() {
        assertFalse(ConnectionManager.connectCooldownApplies(true, false, false));
        assertFalse(ConnectionManager.connectCooldownApplies(false, true, false));
        assertFalse(ConnectionManager.connectCooldownApplies(true, true, false));
    }

    /**
     * <p>A destination this router hosts never reaches the gate either. There is no
     * peer to pace - the answer is local - and what failed is one of our own
     * tunnels, which the pool machinery already sees and repairs.
     * <p>Measured on a live router on 2026-12-23 loading a page from a destination
     * hosted here: 21 consecutive failures against that destination, each later
     * asset's connect parked 11s by the window the previous failure armed, while
     * the destination's pool held 11 of its 8 configured inbound tunnels the whole
     * time. Every asset on the page paid for the first one.
     */
    @Test
    public void testLocallyHostedDestinationSkipsTheGate() {
        assertFalse(ConnectionManager.connectCooldownApplies(false, false, true));
        assertFalse(ConnectionManager.connectCooldownApplies(true, false, true));
        assertFalse(ConnectionManager.connectCooldownApplies(false, true, true));
    }

    /**
     * <p>The ordinary caller still gets the gate. Exempting the walk and the local
     * destination must not switch the cooldown off for everyone: 371 of 539 failed
     * connects in one measured window landed within a minute of the previous failure
     * to the same destination, and the gate is what stops those from dialling at once.
     */
    @Test
    public void testOrdinaryConnectStillConsultsTheGate() {
        assertTrue(ConnectionManager.connectCooldownApplies(false, false, false));
    }

    /**
     * <p>A null destination is not one of ours, and a hash of ours is. The exemption
     * is keyed on the static set of locally hosted destinations, so a null must not
     * be read as "hosted" - that would switch the cooldown off for every connect that
     * arrived without a peer identity.
     */
    @Test
    public void testNoDestinationIsNotTreatedAsHosted() {
        assertFalse(ConnectionManager.isLocalDestination(null));
    }

    /**
     * <p>The 32-byte hash whose first byte is given, the rest zero, for the
     * destination form the refusal line prints.
     *
     * @param first the first byte of the hash
     * @return a hash whose short form is fixed by that byte
     */
    private static Hash hash(int first) {
        byte[] data = new byte[32];
        data[0] = (byte) first;
        return new Hash(data);
    }
}
