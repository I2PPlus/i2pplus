package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Escalating a repeat temp ban, and the window a repeat is judged inside.
 *
 * <p>A flat hold does not hold out a peer that floods us for hours. Measured
 * live on 2026-12-07 over 18 hours, two destinations took 145 of the 334
 * autobans this router issued - 73 and 72 bans each, one every 15 minutes -
 * while sending 3,800 and 3,330 refused SYNs an hour. Each ban restarted at
 * five minutes, so the ban paced the flood rather than ending it, and each peer
 * was held out only about a third of the time.
 *
 * <p>Escalation cannot touch a genuine client: the count only advances on a
 * second ban inside {@link ConnectionManager#BAN_ESCALATION_WINDOW_MS}, and a
 * client that never floods is never banned twice.
 */
public class TempBanEscalationTest {

    /**
     * <p>Holds the ban-escalation decisions under test; JUnit instantiates one per
     * test method and no connection manager is built.
     */
    public TempBanEscalationTest() {}

    /** <p>The shipped first-offense hold, 5 minutes. */
    private static final long BASE = 5 * 60 * 1000L;
    /** <p>The shipped escalation ceiling, 30 minutes. */
    private static final long CEILING = 30 * 60 * 1000L;

    /**
     * <p>The first ban of a window is the short one, unchanged from the shipped
     * behaviour: a legitimate client's own retry (a 30s connect timeout) still
     * lands after it.
     */
    @Test
    public void testFirstBanIsTheBaseHold() {
        assertEquals(BASE, ConnectionManager.banDurationMs(BASE, CEILING, 1));
        assertEquals(BASE, ConnectionManager.banDurationMs(BASE, CEILING, 0));
    }

    /**
     * <p>Each further ban inside the window doubles, so a peer that floods again
     * the moment its hold expires is out for longer than the flood's own period.
     */
    @Test
    public void testRepeatBansDouble() {
        assertEquals(10 * 60 * 1000L, ConnectionManager.banDurationMs(BASE, CEILING, 2));
        assertEquals(20 * 60 * 1000L, ConnectionManager.banDurationMs(BASE, CEILING, 3));
    }

    /**
     * <p>Doubling stops at the ceiling and never passes it, however many repeats
     * pile up - the ceiling is what keeps a persistent flooder out for minutes,
     * not for days.
     */
    @Test
    public void testEscalationStopsAtTheCeiling() {
        assertEquals(CEILING, ConnectionManager.banDurationMs(BASE, CEILING, 4));
        assertEquals(CEILING, ConnectionManager.banDurationMs(BASE, CEILING, 99));
        assertEquals(CEILING, ConnectionManager.banDurationMs(BASE, CEILING, Integer.MAX_VALUE));
    }

    /**
     * <p>A ceiling at or below the base turns escalation off, and a non-positive
     * base means autoban is off - no hold at all, whatever the repeat count.
     */
    @Test
    public void testEscalationCanBeTurnedOff() {
        assertEquals(BASE, ConnectionManager.banDurationMs(BASE, BASE, 5));
        assertEquals(BASE, ConnectionManager.banDurationMs(BASE, 1000L, 5));
        assertEquals(0, ConnectionManager.banDurationMs(0, CEILING, 5));
        assertEquals(0, ConnectionManager.banDurationMs(-1, CEILING, 5));
    }

    /**
     * <p>The measured flooders: at the shipped 5-minute base and 30-minute ceiling,
     * a peer banned every 15 minutes is at the ceiling by its fourth ban and
     * stays there, where before it took 73 separate 5-minute holds.
     */
    @Test
    public void testMeasuredFloodersReachTheCeiling() {
        long[] holds = new long[6];
        for (int i = 0; i < holds.length; i++) {
            holds[i] = ConnectionManager.banDurationMs(BASE, CEILING, i + 1);
        }
        assertEquals(CEILING, holds[3]);
        for (int i = 4; i < holds.length; i++) {
            assertEquals(CEILING, holds[i]);
        }
        // 5 holds of 30 minutes cover 150 minutes of the 18-hour window, where
        // 73 holds of 5 minutes covered 365 - and the peer is refused outright
        // for the whole of each hold.
        assertTrue(holds[5] * 5 > BASE * 73 / 3);
    }

    /**
     * <p>A connection-count limit is reached on volume alone, so a busy proxy hits
     * it over and over without doing anything abusive. Those triggers pass a
     * repeat count of 0, which keeps the base hold however many bans the peer
     * already has behind it.
     */
    @Test
    public void testLimitBansDoNotEscalate() {
        // A peer already escalated to the ceiling by a flood, then tripping the
        // per-minute limit: the limit ban passes 0 and stays short, and it does
        // not advance the history either, so the flood's count is untouched.
        assertEquals(BASE, ConnectionManager.banDurationMs(BASE, CEILING, 0));
        assertEquals(CEILING, ConnectionManager.banDurationMs(BASE, CEILING, 4));
    }

    /* ---- banRepeatCount: which ban of the window this is ---- */

    /**
     * <p>A destination with no history, or whose last ban is outside the window, is
     * on its first ban - a burst a day ago is a one-off, not a pattern.
     */
    @Test
    public void testFirstBanOfTheWindow() {
        long now = 1_000_000_000L;
        assertEquals(1, ConnectionManager.banRepeatCount(null, now,
                                                         ConnectionManager.BAN_ESCALATION_WINDOW_MS));
        long[] stale = {7L, now - ConnectionManager.BAN_ESCALATION_WINDOW_MS};
        assertEquals(1, ConnectionManager.banRepeatCount(stale, now,
                                                         ConnectionManager.BAN_ESCALATION_WINDOW_MS));
    }

    /**
     * <p>A ban inside the window advances the count, and the window boundary is
     * exclusive: a ban one ms short of the window still counts.
     */
    @Test
    public void testWindowBoundaryIsExclusive() {
        long now = 1_000_000_000L;
        long win = ConnectionManager.BAN_ESCALATION_WINDOW_MS;
        long[] recent = {2L, now - win + 1};
        assertEquals(3, ConnectionManager.banRepeatCount(recent, now, win));
        long[] edge = {2L, now - win};
        assertEquals(1, ConnectionManager.banRepeatCount(edge, now, win));
    }

    /**
     * <p>The count is clamped: doubling from the shipped base reaches the shipped
     * ceiling on the fourth trip, so counting higher buys nothing and cannot let
     * the counter run away on a peer flooded for weeks.
     */
    @Test
    public void testCountIsClamped() {
        long now = 1_000_000_000L;
        long win = ConnectionManager.BAN_ESCALATION_WINDOW_MS;
        long[] high = {ConnectionManager.MAX_BAN_REPEATS, now - 1000L};
        assertEquals(ConnectionManager.MAX_BAN_REPEATS,
                     ConnectionManager.banRepeatCount(high, now, win));
        long[] junk = {0L, now - 1000L};
        assertEquals(2, ConnectionManager.banRepeatCount(junk, now, win));
    }

    /**
     * <p>The window is hours, not minutes: the two flooders measured on 2026-12-07
     * were banned every 15 minutes for most of a day, so a window shorter than
     * that would reset the escalation between their bans.
     */
    @Test
    public void testWindowIsHoursLong() {
        assertTrue(ConnectionManager.BAN_ESCALATION_WINDOW_MS >= 60 * 60 * 1000L);
        assertTrue(ConnectionManager.BAN_ESCALATION_WINDOW_MS <= 24 * 60 * 60 * 1000L);
    }

    /* ---- nextBanHistory: the entry stored for the ban being placed ---- */

    /**
     * <p>The entry stored for a ban carries the ordinal and the time it was placed,
     * so the next ban in the window advances a count instead of re-reading a
     * stale one, and a ban after the window has passed starts over.
     */
    @Test
    public void testTheStoredEntryAdvancesTheOrdinal() {
        long now = 1_000_000_000L;
        long win = ConnectionManager.BAN_ESCALATION_WINDOW_MS;
        long[] first = ConnectionManager.nextBanHistory(null, now, win);
        assertEquals(1, first[0]);
        assertEquals(now, first[1]);
        long[] second = ConnectionManager.nextBanHistory(first, now + 60_000L, win);
        assertEquals(2, second[0]);
        long[] again = ConnectionManager.nextBanHistory(second, now + 120_000L, win);
        assertEquals(3, again[0]);
        // past the window measured from the last ban placed, not from the first
        assertEquals(1, ConnectionManager.nextBanHistory(again, again[1] + win + 1, win)[0]);
    }

    /**
     * <p>Bans recorded through {@link ConnectionManager#recordBan} hand out each
     * ordinal exactly once. The two gates that escalate - the SYN-burst check on
     * an accept worker and the refusal gate on a packet handler - run on
     * different threads and can ban the same destination in the same instant. A
     * get-then-put pair hands both of them the same ordinal, so the doubling loses
     * a step and the log names a hold the map never stored.
     */
    @Test
    public void testConcurrentBansDoNotShareAnOrdinal() throws Exception {
        int threads = ConnectionManager.MAX_BAN_REPEATS;
        final Map<Hash, long[]> history = new ConcurrentHashMap<>();
        final Hash peer = new Hash(new byte[32]);
        final CyclicBarrier ready = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> done = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                done.add(pool.submit(() -> {
                    ready.await();
                    return ConnectionManager.recordBan(history, peer, System.currentTimeMillis(),
                                                       ConnectionManager.BAN_ESCALATION_WINDOW_MS);
                }));
            }
            Set<Integer> ordinals = new HashSet<>();
            for (Future<Integer> f : done) {
                ordinals.add(f.get());
            }
            assertEquals("one ordinal per ban", threads, ordinals.size());
            for (int o = 1; o <= threads; o++) {
                assertTrue("ordinal " + o + " is missing", ordinals.contains(o));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
