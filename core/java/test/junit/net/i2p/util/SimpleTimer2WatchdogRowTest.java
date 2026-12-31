package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The watchdog rows a timer pool writes when it stops running tasks.
 * <p>The stall row was a single line of 202 characters - the episode, the completion counts, the
 * longest previous gap and the cause running on behind each other with a parenthetical in the
 * middle. The saturation row spent five lines, two of them standing advice that says the same
 * thing on every occurrence. The pool summary opened with a newline, so the row that printed it
 * wrote an empty head line and joined its counts with semicolons.
 *
 * @since 0.9.72+
 */
public class SimpleTimer2WatchdogRowTest {

    /**
     * <p>A fixture group for the timer watchdog rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public SimpleTimer2WatchdogRowTest() {}

    /**
     * <p>The stall row puts the cause after the arrow and the measurements under keys, on two
     * lines the log page shows whole.
     */
    @Test
    public void theStallRowFitsThePageAndPointsAtTheCause() {
        String row = SimpleTimer2.stallRow("SimTimer", 180_000L, SimpleTimer2.STALL_CAUSE_WORK_DUE,
                                           0, 1234, 300_000L);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, lines[0].startsWith("No timer event completed on SimTimer for at least 3m -> "));
        assertTrue(row, lines[0].endsWith(SimpleTimer2.STALL_CAUSE_WORK_DUE));
        assertTrue(row, lines[1].contains("Completed: 0 of 1234 tasks"));
        assertTrue(row, lines[1].contains("Longest previous gap: 5m"));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
    }

    /**
     * <p>A quiet timer is told apart from a stalled one by the words after the arrow, not by a
     * trailing clause the reader has to reach the end of the line to find.
     */
    @Test
    public void aQuietTimerSaysSoOnTheArrow() {
        String row = SimpleTimer2.stallRow("SimTimer", 180_000L, SimpleTimer2.STALL_CAUSE_NO_WORK,
                                           0, 1234, 300_000L);
        assertTrue(row, row.contains("-> " + SimpleTimer2.STALL_CAUSE_NO_WORK));
        assertFalse(row, row.contains(" - "));
    }

    /**
     * <p>The episode is printed once. The head says how long nothing ran, and a second copy of
     * the same duration on the segment line spends columns on nothing.
     */
    @Test
    public void theStallRowPrintsTheEpisodeOnce() {
        String row = SimpleTimer2.stallRow("SimTimer", 180_000L, SimpleTimer2.STALL_CAUSE_WORK_DUE,
                                           7, 1234, 300_000L);
        assertEquals(row, 1, row.split("3m").length - 1);
    }

    /**
     * <p>The saturation row keeps the occupancy, the backlog, the episode's completions and the
     * immediate-reschedule count, and spends two lines doing it instead of five.
     */
    @Test
    public void theSaturationRowKeepsEveryCountOnTwoLines() {
        String row = SimpleTimer2.saturationRow("SimTimer", 180_000L, 4, 4, 3, 12, 5);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, lines[0].startsWith("Timer pool SimTimer saturated for at least 3m -> "));
        assertTrue(row, lines[1].contains("Active: 4/4"));
        assertTrue(row, lines[1].contains("Queued: 3"));
        assertTrue(row, lines[1].contains("Completed during the episode: 12"));
        assertTrue(row, lines[1].contains("Immediate reschedules: 5"));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
    }

    /**
     * <p>The pool summary has a head - it used to open with a newline, which wrote an empty line
     * above every one of them - and its counts are separated the way every other row separates
     * them, not with semicolons.
     */
    @Test
    public void thePoolSummaryOpensWithAHeadNotANewline() {
        String row = SimpleTimer2.poolSummaryRow("SimTimer", 4, 4, 12345, 3);
        assertEquals("Timer pool summary -> SimTimer * Active: 4/4 * Completed: 12345 * Queued: 3",
                     row);
        assertFalse(row, row.startsWith("\n"));
        assertFalse(row, row.contains("; "));
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }
}
