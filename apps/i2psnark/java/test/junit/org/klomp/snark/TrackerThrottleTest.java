package org.klomp.snark;

import static org.junit.Assert.*;

import java.util.ArrayDeque;
import java.util.Deque;

import org.junit.Test;

/**
 * <p>Tests the per-tracker-host request throttle: {@link
 * TrackerClient#hasThrottleCapacity(Deque, long)} and {@link
 * TrackerClient#throttleGiveUpAt(long)}.
 *
 * <p>The throttle caps every torrent at 20 requests a minute to one tracker
 * host, and it used to do that by putting the announce to sleep until a slot
 * aged out. Announce rounds run on a pool shared by every torrent, so a host
 * with more than 20 torrents due at once parked the whole pool for up to a
 * minute at a time. It now waits a bounded time and then skips the tracker for
 * the round, which makes the wait bound and the window rule both load-bearing.
 *
 * @since 0.9.72+
 */
public class TrackerThrottleTest {

    /** <p>Runs the cases; every rule under test is a static function. */
    public TrackerThrottleTest() {}

    /**
     * <p>A host's queue holding {@code count} requests all made at {@code at}.
     *
     * @param at the request time, in millis
     * @param count how many requests to record
     * @return the queue, oldest first
     */
    private static Deque<Long> queue(long at, int count) {
        Deque<Long> q = new ArrayDeque<>();
        for (int i = 0; i < count; i++) {
            q.addLast(at);
        }
        return q;
    }

    /**
     * <p>A host is good for exactly the cap's worth of requests in a window, and
     * the request after that has to wait.
     */
    @Test
    public void hostGetsExactlyTheCapInsideOneWindow() {
        Deque<Long> q = new ArrayDeque<>();
        long now = 1_000_000L;
        for (int i = 0; i < TrackerClient.MAX_PER_TRACKER_PER_MINUTE; i++) {
            assertTrue("request " + i + " of the window", TrackerClient.hasThrottleCapacity(q, now));
            q.addLast(now);
        }
        assertFalse(TrackerClient.hasThrottleCapacity(q, now));
    }

    /**
     * <p>A request exactly one window old has aged out and is dropped from the
     * queue, so the boundary is inclusive and the queue does not keep growing.
     */
    @Test
    public void aRequestOneWindowOldIsDropped() {
        long window = TrackerClient.TRACKER_THROTTLE_WINDOW_MS;
        Deque<Long> q = queue(0L, TrackerClient.MAX_PER_TRACKER_PER_MINUTE);
        assertTrue(TrackerClient.hasThrottleCapacity(q, window));
        assertEquals(0, q.size());
    }

    /**
     * <p>One millisecond inside the window is still inside it: the cap still
     * bites, and nothing is discarded early.
     */
    @Test
    public void aRequestJustInsideTheWindowStillCounts() {
        long window = TrackerClient.TRACKER_THROTTLE_WINDOW_MS;
        Deque<Long> q = queue(0L, TrackerClient.MAX_PER_TRACKER_PER_MINUTE);
        assertFalse(TrackerClient.hasThrottleCapacity(q, window - 1));
        assertEquals(TrackerClient.MAX_PER_TRACKER_PER_MINUTE, q.size());
    }

    /**
     * <p>Only the aged requests are dropped - the ones still inside the window
     * keep occupying the host, so a partially-aged queue is still throttled.
     */
    @Test
    public void onlyAgedRequestsAreDropped() {
        long window = TrackerClient.TRACKER_THROTTLE_WINDOW_MS;
        Deque<Long> q = new ArrayDeque<>();
        int half = TrackerClient.MAX_PER_TRACKER_PER_MINUTE / 2;
        for (int i = 0; i < half; i++) {
            q.addLast(0L);
        }
        for (int i = 0; i < half; i++) {
            q.addLast(window);
        }
        // the first half has aged out, the second half has not
        assertTrue(TrackerClient.hasThrottleCapacity(q, window + 1));
        assertEquals(half, q.size());
        assertEquals(Long.valueOf(window), q.peekFirst());
    }

    /**
     * <p>An empty host always has capacity - the queue is created before the
     * first request, so the very first announce must not be throttled.
     */
    @Test
    public void anEmptyHostAlwaysHasCapacity() {
        assertTrue(TrackerClient.hasThrottleCapacity(new ArrayDeque<Long>(), 0L));
    }

    /**
     * <p>The wait for a slot is a bounded fraction of the window, not the window
     * itself. This is the whole point of skipping instead of sleeping: a pool
     * worker can be parked for the wait, and the pool is shared by every
     * torrent, so waiting out the window would stall unrelated torrents too.
     */
    @Test
    public void theWaitIsABoundedFractionOfTheWindow() {
        long window = TrackerClient.TRACKER_THROTTLE_WINDOW_MS;
        assertTrue(TrackerClient.TRACKER_THROTTLE_WAIT_MS > 0);
        assertTrue("wait " + TrackerClient.TRACKER_THROTTLE_WAIT_MS
                   + " must stay well under the " + window + "ms window",
                   TrackerClient.TRACKER_THROTTLE_WAIT_MS * 4 <= window);
    }

    /**
     * <p>The give-up instant is the start plus the wait budget, in millis - the
     * same unit the request times use.
     */
    @Test
    public void giveUpIsTheStartPlusTheWaitBudget() {
        assertEquals(TrackerClient.TRACKER_THROTTLE_WAIT_MS, TrackerClient.throttleGiveUpAt(0L));
        assertEquals(500_000L + TrackerClient.TRACKER_THROTTLE_WAIT_MS,
                     TrackerClient.throttleGiveUpAt(500_000L));
    }
}
