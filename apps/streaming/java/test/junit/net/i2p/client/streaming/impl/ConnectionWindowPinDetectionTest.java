package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests what counts as a congestion window pinned at the floor.
 *
 * <p>The detector compared the window against an absolute 8 messages, so the
 * failure mode it is named for was invisible: measured on a live router
 * 2026-12-21, a bulk stream held a window of 25-45 messages for minutes after
 * reaching a peak of 937, and {@code stream.con.windowPinned} recorded no events
 * in any window measured. A window that has lost most of what this connection was
 * achieving, and has not recovered it for two minutes, is the case path rotation
 * was written for.
 *
 * <p>The ceiling is therefore taken from the connection's own peak, with the
 * absolute 8 kept as the fallback for a connection that never had a bigger window
 * to lose. All helpers are static and stateless: testable without a running
 * router.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowPinDetectionTest {

    /** <p>Runs the pin-ceiling cases; it holds no state. */
    public ConnectionWindowPinDetectionTest() {}

    /** <p>A clock far from zero, so a tracker timestamp is never confused with 0. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>The measured miss: a stream that peaked at 937 messages and sits at 16.
     * The old absolute ceiling of 8 saw nothing; half the peak is 468, and 16 is
     * far under it.
     */
    @Test
    public void measuredCollapseIsNowPinned() {
        int ceiling = Connection.windowPinCeiling(937,
                                                 Connection.PINNED_WINDOW_CEILING_MSGS,
                                                 Connection.PINNED_WINDOW_PEAK_PCT);
        assertEquals(468, ceiling);
        assertEquals("the old ceiling saw nothing here", 0,
                     Connection.noteWindowPinned(NOW, 0, 16,
                                                 Connection.PINNED_WINDOW_CEILING_MSGS));
        assertEquals(NOW, Connection.noteWindowPinned(NOW, 0, 16, ceiling));
    }

    /**
     * <p>A connection that never grew has no peak to lose, so it is still judged
     * against the floor the loss cut enforces. A stream sitting at its 16-message
     * initial window is slow, not pinned.
     */
    @Test
    public void noPeakKeepsTheAbsoluteCeiling() {
        assertEquals(Connection.PINNED_WINDOW_CEILING_MSGS,
                     Connection.windowPinCeiling(0, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                 Connection.PINNED_WINDOW_PEAK_PCT));
        int ceiling = Connection.windowPinCeiling(16, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                  Connection.PINNED_WINDOW_PEAK_PCT);
        assertEquals(Connection.PINNED_WINDOW_CEILING_MSGS, ceiling);
        assertEquals(0, Connection.noteWindowPinned(NOW, 0, 16, ceiling));
    }

    /**
     * <p>The boundary is the ceiling itself: at it the window is pinned, one
     * message above it is not.
     */
    @Test
    public void ceilingIsInclusive() {
        int ceiling = Connection.windowPinCeiling(100, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                  Connection.PINNED_WINDOW_PEAK_PCT);
        assertEquals(50, ceiling);
        assertEquals(NOW, Connection.noteWindowPinned(NOW, 0, 50, ceiling));
        assertEquals(0, Connection.noteWindowPinned(NOW, 0, 51, ceiling));
    }

    /**
     * <p>The relative ceiling can only raise the bar, never lower it: a small peak
     * whose half is under the absolute floor is still judged at the floor, so the
     * change cannot make the detector less sensitive than it was.
     */
    @Test
    public void absoluteCeilingIsAFloorOnTheCeiling() {
        assertEquals(Connection.PINNED_WINDOW_CEILING_MSGS,
                     Connection.windowPinCeiling(12, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                 Connection.PINNED_WINDOW_PEAK_PCT));
        assertEquals(Connection.PINNED_WINDOW_CEILING_MSGS,
                     Connection.windowPinCeiling(1, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                 Connection.PINNED_WINDOW_PEAK_PCT));
    }

    /**
     * <p>The peak only moves up. A window that collapses and then recovers a little
     * must not drag the reference down with it, or a connection pinned for an hour
     * redefines its own baseline and stops being pinned.
     */
    @Test
    public void peakOnlyMovesUp() {
        assertEquals(16, Connection.noteWindowPeak(0, 16));
        assertEquals(937, Connection.noteWindowPeak(937, 16));
        assertEquals(937, Connection.noteWindowPeak(16, 937));
        assertEquals(938, Connection.noteWindowPeak(937, 938));
    }

    /**
     * <p>The tracker across a whole episode: the pin's age is measured from the
     * first sample that saw it, it survives the samples in between, and it clears
     * the moment the window is back above the ceiling - which also lets a later pin
     * be reported again.
     */
    @Test
    public void trackerRunsAcrossAnEpisode() {
        int ceiling = Connection.windowPinCeiling(937, Connection.PINNED_WINDOW_CEILING_MSGS,
                                                  Connection.PINNED_WINDOW_PEAK_PCT);
        long since = Connection.noteWindowPinned(NOW, 0, 16, ceiling);
        assertEquals(NOW, since);
        long tenMinLater = NOW + 10 * 60 * 1000;
        assertEquals("age runs from the first pinned sample", since,
                     Connection.noteWindowPinned(tenMinLater, since, 25, ceiling));
        assertTrue(Connection.windowPinnedLongEnough(since, tenMinLater,
                                                     Connection.PINNED_WINDOW_MS));
        assertEquals("recovered", 0,
                     Connection.noteWindowPinned(tenMinLater, since, 500, ceiling));
        assertFalse(Connection.windowPinnedLongEnough(0, tenMinLater,
                                                     Connection.PINNED_WINDOW_MS));
    }

    /**
     * <p>Two minutes is the requirement, and it is measured from the pin's start,
     * not from the sample that reports it. A window pinned for 110 seconds is not
     * reported yet: at eight messages that is room for several round trips of
     * growth, so a pin that survives the wait is not one transient cut.
     */
    @Test
    public void pinNeedsTheFullWait() {
        long wait = Connection.PINNED_WINDOW_MS;
        assertTrue(Connection.windowPinnedLongEnough(NOW, NOW + wait, wait));
        assertFalse(Connection.windowPinnedLongEnough(NOW, NOW + wait - 1, wait));
        assertFalse(Connection.windowPinnedLongEnough(NOW, NOW + 110_000, wait));
    }
}
