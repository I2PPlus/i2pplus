package net.i2p.util;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Tests the stall registry that lets the router prefer a different outbound
 * tunnel for a path whose stream stopped delivering.
 *
 * <p>The load-bearing property is that this is a <b>hint, not a veto</b>: a
 * destination whose every tunnel is inside its cooldown must still be sent to,
 * or a slow path becomes a dead one. That is a property of the caller, but the
 * registry must at least never report a mark as permanent, or a single stall
 * would sideline a destination for the life of the process.
 *
 * <p>The other load-bearing property is the <b>key</b>: a mark belongs to one
 * (local, remote) path, not to a remote destination. Keying by peer alone made one
 * client's bad path every client's - measured on a live router, one destination was
 * marked 304 times a minute by connects giving up on an unacknowledged SYN while
 * nine server tunnels and the HTTP proxy all sent to it.
 *
 * @since 0.9.71+
 */
public class StallRegistryTest {

    private static final long COOLDOWN = 3 * 60 * 1000L;

    private Hash _a;
    private Hash _b;
    private Hash _local;
    private Hash _otherLocal;

    /** <p>Runs the cases; the registry is static and holds no per-test state.</p> */
    public StallRegistryTest() {}

    /**
     * <p>Deterministic distinct destination, so key collisions cannot pass silently.
     *
     * @param seed written big-endian into the first four bytes of the hash, so every
     *             distinct seed yields a different destination
     * @return a destination of Hash.HASH_LENGTH bytes, the last 28 of them zero
     */
    private static Hash hashOf(int seed) {
        byte[] b = new byte[Hash.HASH_LENGTH];
        b[0] = (byte) (seed >>> 24);
        b[1] = (byte) (seed >>> 16);
        b[2] = (byte) (seed >>> 8);
        b[3] = (byte) seed;
        return new Hash(b);
    }

    /**
     * <p>Empties the registry and builds two distinct destinations, so no case can
     * pass on a mark a previous one left behind.
     */
    @Before
    public void setUp() {
        StallRegistry.clear();
        _a = hashOf(0xA0A0);
        _b = hashOf(0xB0B0);
        _local = hashOf(0xC0C0);
        _otherLocal = hashOf(0xD0D0);
    }

    /** <p>Empties the registry again so a case cannot leak its marks forward.</p> */
    @After
    public void tearDown() {StallRegistry.clear();}

    /** <p>An unmarked path is never in cooldown. */
    @Test
    public void testUnmarkedIsNotStalled() {
        assertFalse(StallRegistry.recentlyStalled(_local, _a, 1000, COOLDOWN));
    }

    /** <p>A mark takes effect immediately. */
    @Test
    public void testMarkIsImmediate() {
        StallRegistry.markStalled(_local, _a, 1000);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, 1000, COOLDOWN));
    }

    /** <p>A different peer is unaffected: the key is per-path. */
    @Test
    public void testOtherDestinationUnaffected() {
        StallRegistry.markStalled(_local, _a, 1000);
        assertFalse(StallRegistry.recentlyStalled(_local, _b, 1000, COOLDOWN));
    }

    /**
     * <p>The regression this key exists for: a stall seen by one local destination
     * must not rotate another local destination's sends to the same peer. Measured
     * on a live router, the proxy's failed connects to an eepsite moved nine server
     * tunnels off healthy established paths to that same peer.
     */
    @Test
    public void testAnotherLocalDestinationIsNotMarked() {
        StallRegistry.markStalled(_local, _a, 1000);
        assertFalse("a different local destination to the same peer is not stalled",
                    StallRegistry.recentlyStalled(_otherLocal, _a, 1000, COOLDOWN));
        assertEquals(COOLDOWN, StallRegistry.stallAge(_otherLocal, _a, 1000, COOLDOWN));
    }

    /**
     * <p>The two halves are equally load-bearing: a mark written without a local
     * destination is a different key from one written with it, so a caller that can
     * name its own destination must, and a mark it cannot name does not silently
     * stand in for every local destination.
     */
    @Test
    public void testUnknownLocalDoesNotMatchAKnownOne() {
        StallRegistry.markStalled(null, _a, 1000);
        assertFalse(StallRegistry.recentlyStalled(_local, _a, 1000, COOLDOWN));
        StallRegistry.clear();
        StallRegistry.markStalled(_local, _a, 1000);
        assertFalse(StallRegistry.recentlyStalled(null, _a, 1000, COOLDOWN));
    }

    /**
     * <p>The same peer reached from two local destinations is two paths: each gets
     * its own mark and its own write window, so one client's stall cannot damp the
     * other's.
     */
    @Test
    public void testSamePeerFromTwoLocalsIsTwoPaths() {
        assertTrue(StallRegistry.markStalled(_local, _a, 1000));
        assertTrue("the other local destination is not inside the first one's window",
                   StallRegistry.markStalled(_otherLocal, _a, 1001));
        assertEquals(2, StallRegistry.size());
    }

    /** <p>Just inside the cooldown, the mark still holds. */
    @Test
    public void testStillStalledJustBeforeCooldown() {
        StallRegistry.markStalled(_local, _a, 0);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
    }

    /**
     * <p>The cooldown boundary is exclusive: a mark exactly at the cooldown has
     * expired, so the tunnel becomes eligible again.
     */
    @Test
    public void testExpiredExactlyAtCooldown() {
        StallRegistry.markStalled(_local, _a, 0);
        assertFalse(StallRegistry.recentlyStalled(_local, _a, COOLDOWN, COOLDOWN));
        assertFalse(StallRegistry.recentlyStalled(_local, _a, COOLDOWN + 1, COOLDOWN));
    }

    /**
     * <p>The critical anti-starvation property: a mark must expire so a
     * single transient stall cannot sideline a destination indefinitely.
     */
    @Test
    public void testMarkExpiresRatherThanPersisting() {
        StallRegistry.markStalled(_local, _a, 0);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, 1, COOLDOWN));
        assertFalse("mark must expire, not persist forever",
                    StallRegistry.recentlyStalled(_local, _a, COOLDOWN * 100, COOLDOWN));
    }

    /** <p>Re-marking restarts the cooldown rather than being ignored. */
    @Test
    public void testRemarkRestartsCooldown() {
        StallRegistry.markStalled(_local, _a, 0);
        assertFalse(StallRegistry.recentlyStalled(_local, _a, COOLDOWN + 1, COOLDOWN));
        StallRegistry.markStalled(_local, _a, COOLDOWN + 1);
        assertTrue("a fresh mark must hold again",
                   StallRegistry.recentlyStalled(_local, _a, COOLDOWN + 2, COOLDOWN));
    }

    /** <p>A non-positive cooldown disables the hint entirely. */
    @Test
    public void testNonPositiveCooldownDisables() {
        StallRegistry.markStalled(_local, _a, 0);
        assertFalse(StallRegistry.recentlyStalled(_local, _a, 0, 0));
        assertFalse(StallRegistry.recentlyStalled(_local, _a, 0, -1));
    }

    /** <p>A null peer is ignored rather than throwing on the send path. */
    @Test
    public void testNullDestinationIsSafe() {
        StallRegistry.markStalled(_local, null, 0);
        assertFalse(StallRegistry.recentlyStalled(_local, null, 0, COOLDOWN));
        assertEquals(0, StallRegistry.size());
    }

    /** <p>A clock that steps backwards must not produce a negative age. */
    @Test
    public void testBackwardsClockIsTreatedAsNotStalled() {
        StallRegistry.markStalled(_local, _a, 10000);
        assertFalse("a backwards clock must not read as in-cooldown",
                    StallRegistry.recentlyStalled(_local, _a, 5000, COOLDOWN));
    }

    /**
     * <p>An expired mark must report exactly the cooldown, not a large age. A
     * caller ranking destinations by stallAge would otherwise see a very old
     * mark as the worst offender forever, and a long-idle destination would
     * outrank a freshly marked one.
     */
    @Test
    public void testExpiredAgeClampsToCooldown() {
        StallRegistry.markStalled(_local, _a, 0);
        assertEquals("an expired mark must clamp to the cooldown",
                     COOLDOWN, StallRegistry.stallAge(_local, _a, COOLDOWN * 100, COOLDOWN));
    }

    /** <p>A mark still in effect reports its true age, not the clamp. */
    @Test
    public void testLiveAgeIsExact() {
        StallRegistry.markStalled(_local, _a, 1000);
        assertEquals(500, StallRegistry.stallAge(_local, _a, 1500, COOLDOWN));
    }

    /** <p>StallAge is clamped to the cooldown and never negative. */
    @Test
    public void testStallAgeIsClamped() {
        assertEquals(COOLDOWN, StallRegistry.stallAge(_local, _a, 0, COOLDOWN));
        StallRegistry.markStalled(_local, _a, 1000);
        assertTrue(StallRegistry.stallAge(_local, _a, 1500, COOLDOWN) >= 0);
        assertTrue(StallRegistry.stallAge(_local, _a, 1500, COOLDOWN) <= COOLDOWN);
    }

    /** <p>The registry must stay bounded under many paths. */
    @Test
    public void testBoundedUnderManyDestinations() {
        for (int i = 0; i < 9000; i++) {
            StallRegistry.markStalled(hashOf(i / 2), hashOf(i), i * 10L);
        }
        assertTrue("registry must stay bounded, was " + StallRegistry.size(),
                   StallRegistry.size() <= 8192);
    }

    /** <p>Pruning must not discard a mark that is still in effect. */
    @Test
    public void testPruneKeepsLiveMarks() {
        StallRegistry.markStalled(_local, _a, 10_000);
        for (int i = 0; i < 9000; i++) {
            StallRegistry.markStalled(hashOf(i + 1), hashOf(i + 9001), 1000);
        }
        assertTrue("a fresh mark must survive pruning",
                   StallRegistry.recentlyStalled(_local, _a, 10_001, COOLDOWN));
    }

    /**
     * <p>When every mark is still young enough to be in effect, the excess that gets
     * dropped is the <b>oldest</b> one. An arbitrary drop can sideline the mark a
     * caller is acting on while keeping a stale one, which is the opposite of what
     * the cooldown is for.
     */
    @Test
    public void testOverflowDropsTheOldestMarkFirst() {
        for (int i = 0; i < 9000; i++) {
            StallRegistry.markStalled(hashOf(i / 2), hashOf(i), i);
        }
        assertTrue("the newest mark survives",
                   StallRegistry.recentlyStalled(hashOf(4499), hashOf(8999), 8999, COOLDOWN));
        assertFalse("the oldest mark is the one dropped",
                    StallRegistry.recentlyStalled(hashOf(0), hashOf(0), 8999, COOLDOWN));
    }

    /**
     * <p>A mark written inside the write window does not move the timestamp, so the
     * mark ages out on the schedule the first stall set. A path that a
     * dozen streams keep marking used to stay marked for as long as any stream was
     * stalling, which held every pair to it rotating off its tunnel.
     */
    @Test
    public void testRemarkInsideTheWindowKeepsTheOriginalAge() {
        long win = StallRegistry.DEFAULT_MARK_WINDOW_MS;
        long half = win / 2;
        assertTrue(StallRegistry.markStalled(_local, _a, 1000));
        assertFalse("inside the window the mark is not rewritten",
                    StallRegistry.markStalled(_local, _a, 1000 + half));
        assertEquals("age still runs from the first mark",
                     half, StallRegistry.stallAge(_local, _a, 1000 + half, COOLDOWN));
    }

    /**
     * <p>A suppressed mark is still a mark: the path reads as stalled for
     * the whole cooldown, so damping the write rate never loses the hint.
     */
    @Test
    public void testSuppressedMarkStillHoldsTheHint() {
        long win = StallRegistry.DEFAULT_MARK_WINDOW_MS;
        StallRegistry.markStalled(_local, _a, 0);
        StallRegistry.markStalled(_local, _a, win - 1);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, win - 1, COOLDOWN));
        assertTrue(StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
    }

    /**
     * <p>Past the window a fresh stall takes effect again, so a path that is
     * still bad keeps a mark in place instead of going unmarked for the rest of the
     * session.
     */
    @Test
    public void testRemarkAfterTheWindowTakesEffect() {
        long win = StallRegistry.DEFAULT_MARK_WINDOW_MS;
        StallRegistry.markStalled(_local, _a, 0);
        assertTrue("at the window boundary the mark is rewritten",
                   StallRegistry.markStalled(_local, _a, win));
        assertEquals(0, StallRegistry.stallAge(_local, _a, win, COOLDOWN));
    }

    /**
     * <p>A mark written with its own shorter lifetime stops being in effect inside the
     * reader's cooldown. The cooldown is a ceiling on how long any mark may stand, not
     * a floor on how long this one stands - otherwise a writer whose evidence is one
     * unacknowledged packet holds a healthy tunnel aside as long as a writer whose
     * evidence is 30s of no progress plus every retransmit pass after it.
     */
    @Test
    public void testShorterLifetimeExpiresInsideTheCooldown() {
        StallRegistry.markStalled(_local, _a, 1000, 0, 45_000L);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, 45_999, COOLDOWN));
        assertFalse(StallRegistry.recentlyStalled(_local, _a, 46_000, COOLDOWN));
        assertEquals("an expired mark clamps to the cooldown, not to the ttl",
                     COOLDOWN, StallRegistry.stallAge(_local, _a, 46_000, COOLDOWN));
    }

    /**
     * <p>A lifetime longer than the caller's cooldown is capped by the cooldown: the
     * writer cannot hold a path aside past the point the router stopped asking.
     */
    @Test
    public void testTheCooldownCapsALongLifetime() {
        StallRegistry.markStalled(_local, _a, 0, 0, COOLDOWN * 10);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
        assertFalse(StallRegistry.recentlyStalled(_local, _a, COOLDOWN, COOLDOWN));
    }

    /** <p>A non-positive lifetime is the uncapped form, standing for the whole cooldown. */
    @Test
    public void testNonPositiveTtlIsUncapped() {
        StallRegistry.markStalled(_local, _a, 0, 0, 0);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
        StallRegistry.clear();
        StallRegistry.markStalled(_local, _a, 0, 0, -1);
        assertTrue(StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
    }

    /**
     * <p>Suppression damps writes, it does not downgrade the verdict: a strong mark
     * arriving inside the window of a weak one keeps the weak one's timestamp but
     * takes the longer lifetime, and a weak mark never shortens a strong one.
     */
    @Test
    public void testSuppressedMarkTakesTheLongerLifetime() {
        long win = StallRegistry.DEFAULT_MARK_WINDOW_MS;
        StallRegistry.markStalled(_local, _a, 1000, win, 45_000L);
        assertFalse(StallRegistry.markStalled(_local, _a, 1001, win, 0));
        assertTrue("the strong verdict stands for the whole cooldown",
                   StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
        StallRegistry.clear();
        StallRegistry.markStalled(_local, _a, 1000, win, 0);
        assertFalse(StallRegistry.markStalled(_local, _a, 1001, win, 45_000L));
        assertTrue("the weak verdict cannot cut the strong one's life",
                   StallRegistry.recentlyStalled(_local, _a, COOLDOWN - 1, COOLDOWN));
    }

    /**
     * <p>The window is per path: streams to different peers each get their
     * own mark, which is the whole point of keying the registry by path.
     */
    @Test
    public void testWindowIsPerDestination() {
        StallRegistry.markStalled(_local, _a, 0);
        assertTrue("a different destination is not inside a's window",
                   StallRegistry.markStalled(_local, _b, 1));
    }

    /**
     * <p>A zero window restores the old behaviour of taking every mark, which is
     * what a caller that wants no damping asks for.
     */
    @Test
    public void testZeroWindowTakesEveryMark() {
        StallRegistry.markStalled(_local, _a, 1000, 0);
        assertTrue(StallRegistry.markStalled(_local, _a, 1001, 0));
        assertEquals(0, StallRegistry.stallAge(_local, _a, 1001, COOLDOWN));
    }

    /**
     * <p>The window has to sit between two known intervals to damp the churn
     * without losing the signal: longer than the 5s a pair is left on the tunnel a
     * rotation chose, shorter than the 90s a stalled stream spends on one path, and
     * shorter than the 3-minute rotation cooldown, so a destination that is still
     * bad re-marks inside every cooldown.
     */
    @Test
    public void testWindowSitsBetweenTheIntervalsItDamps() {
        long win = StallRegistry.DEFAULT_MARK_WINDOW_MS;
        assertTrue("window " + win, win > 5 * 1000L);
        assertTrue("window " + win, win < 90 * 1000L);
        assertTrue("window " + win, win < COOLDOWN);
    }
}
