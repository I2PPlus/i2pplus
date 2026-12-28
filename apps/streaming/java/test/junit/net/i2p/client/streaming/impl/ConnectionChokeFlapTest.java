package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.DataHelper;

/**
 * <p>Unit tests for the choke-toggle reporting rules in Connection: when one
 * change of the remote's choke state opens a fresh counting window, when the
 * toggles in a window are enough to call the connection flapping, and what each
 * row says.
 *
 * <p>The throttle is the point. A choke toggle is flow control the peer sends
 * whenever its receive buffer fills, and one row per toggle at WARN put 476 rows
 * from a single connection into 37 minutes of the default log - 10% of every WARN
 * row the router wrote in that window. The sequence tests below pin that a
 * flapping connection now costs one WARN per eight toggles instead of two per
 * round trip, and that an old episode cannot make a later one look like flapping.
 *
 * @since 0.9.72+
 */
public class ConnectionChokeFlapTest {

    /**
     * <p>Builds nothing - the rules are static decisions over the values a
     * connection keeps.
     */
    public ConnectionChokeFlapTest() {
    }

    /**
     * <p>The first toggle of an episode opens the window, and a toggle inside an
     * open window adds to it.
     */
    @Test
    public void testTheFirstToggleOpensAWindow() {
        assertTrue(Connection.startsChokeWindow(0, 1000));
        assertFalse(Connection.startsChokeWindow(1000, 1000));
        assertFalse(Connection.startsChokeWindow(1000, 1000 + Connection.FLAP_WINDOW_MS - 1));
    }

    /**
     * <p>A window that has run its length is spent: the next toggle opens a new
     * one, so toggles from an earlier episode cannot make this one look like
     * flapping.
     */
    @Test
    public void testASpentWindowReopens() {
        assertTrue(Connection.startsChokeWindow(1000, 1000 + Connection.FLAP_WINDOW_MS));
        assertTrue(Connection.startsChokeWindow(1000, 1000 + Connection.FLAP_WINDOW_MS + 1));
        // a clock that went backwards also starts over rather than counting forever
        assertTrue(Connection.startsChokeWindow(5000, 4000));
    }

    /**
     * <p>Eight toggles in a window is the threshold, on both sides of it.
     */
    @Test
    public void testFlappingIsCalledAtTheThreshold() {
        assertFalse(Connection.isChokedFlapping(0));
        assertFalse(Connection.isChokedFlapping(1));
        assertFalse(Connection.isChokedFlapping(Connection.FLAP_TOGGLES - 1));
        assertTrue(Connection.isChokedFlapping(Connection.FLAP_TOGGLES));
        assertTrue(Connection.isChokedFlapping(Connection.FLAP_TOGGLES + 1));
    }

    /**
     * <p>A connection that toggles 20 times inside one window is charged two WARN
     * rows, not 20: the counter resets when the row is written, so a long flap
     * reports once per FLAP_TOGGLES toggles.
     */
    @Test
    public void testAFlappingConnectionReportsOncePerThreshold() {
        int toggles = 0;
        int flaps = 0;
        long start = 0;
        long now = 0;
        for (int i = 0; i < 20; i++) {
            now += 1000;
            if (Connection.startsChokeWindow(start, now)) {
                start = now;
                toggles = 1;
            } else {
                toggles++;
            }
            if (Connection.isChokedFlapping(toggles)) {
                toggles = 0;
                flaps++;
            }
        }
        assertEquals(2, flaps);
    }

    /**
     * <p>Twenty toggles spread over more than one window never reach the
     * threshold, because each window starts its own count.
     */
    @Test
    public void testTogglesAcrossWindowsDoNotAccumulate() {
        int toggles = 0;
        int flaps = 0;
        long start = 0;
        long step = Connection.FLAP_WINDOW_MS / 4;
        for (int i = 0; i < 20; i++) {
            long now = i * step;
            if (Connection.startsChokeWindow(start, now)) {
                start = now;
                toggles = 1;
            } else {
                toggles++;
            }
            if (Connection.isChokedFlapping(toggles)) {
                toggles = 0;
                flaps++;
            }
        }
        assertEquals(0, flaps);
    }

    /**
     * <p>The toggle row names both ends, points the arrow at what happened, and
     * says which way the state went.
     */
    @Test
    public void testTheToggleRowNamesTheConnectionAndTheState() {
        assertEquals("From: [abcd2345] * To: [ab12cd] -> Choked state enabled",
                     Connection.chokedToggleLine("From: [abcd2345] * To: [ab12cd]", true));
        assertEquals("From: [abcd2345] * To: [ab12cd] -> Choked state disabled",
                     Connection.chokedToggleLine("From: [abcd2345] * To: [ab12cd]", false));
    }

    /**
     * <p>The flap row carries the count and the span, the span through the house
     * duration formatter so it brings its own unit.
     */
    @Test
    public void testTheFlapRowCarriesTheCountAndTheSpan() {
        String row = Connection.chokedFlapLine("From: [abcd2345] * To: [ab12cd]", 8, 120000);
        assertTrue(row, row.contains("Choked state flapping"));
        assertTrue(row, row.contains("Toggles: 8"));
        assertTrue(row, row.contains("Window: " + DataHelper.formatDuration(120000)));
    }

    /**
     * <p>A flap row with a real label stays inside the house maximum for one
     * emitted line - the row is written to be read on one line at 3am.
     */
    @Test
    public void testTheFlapRowFitsOneLine() {
        String row = Connection.chokedFlapLine("From: [abcd2345] * To: [xy6ev374]", 8, 300000);
        assertTrue(row, row.length() <= 100);
    }
}
