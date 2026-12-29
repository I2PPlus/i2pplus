package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a parameter that moved again without a full report row.
 *
 * <p>The row-throttle writes the first step of a run in full and stays quiet for the
 * steps that follow, so this row is the only trace of a run still walking - and the
 * value it was last reported at is what makes "continuing" mean anything: which way the
 * parameter is going and how far it has come. The live router wrote 419 of these in 21
 * minutes, each one putting that single number on a continuation line 20 characters
 * wide, under a head that named no value at all.
 *
 * @since 0.9.72+
 */
public class TunerWalkRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A parameter name as long as any the Tuner ships. */
    private static final String LONG_NAME = "tunnel.peerSelection.activityWindowMultiplier";

    /** <p>Holds no state; the row is a static that takes its inputs as arguments. */
    public TunerWalkRowTest() {
    }

    /**
     * <p>The row names where the run started, on the same line as the step. The measured
     * live row - "Walked udp.peer.minRTO to 700" with "Last reported: 850" below it -
     * fits one line with that value folded in.
     */
    @Test
    public void theRowNamesTheValueTheRunStartedFrom() {
        String row = Tuner.walkRunRow("udp.peer.minRTO", 700, 850);
        assertEquals("Walked udp.peer.minRTO to 700 from 850 -> " +
                     "Continuing a run already reported", row);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /**
     * <p>The direction of the run is readable from the two values: 700 from 850 is
     * coming down, 26,000 from 28,000 likewise. The old row made the reader find the
     * previous row to learn it.
     */
    @Test
    public void theTwoValuesShowWhichWayTheRunIsGoing() {
        String down = Tuner.walkRunRow("DATA_MESSAGE_TIMEOUT", 26000, 28000);
        String up = Tuner.walkRunRow("DATA_MESSAGE_TIMEOUT", 28000, 26000);
        assertTrue(down, down.contains("to 26000 from 28000"));
        assertTrue(up, up.contains("to 28000 from 26000"));
    }

    /**
     * <p>The Tuner's longest parameter names cannot carry the value on the head line.
     * The row then breaks between segments, never inside a value, and every line stays
     * inside the column.
     */
    @Test
    public void theLongestNamesStillFitTheColumn() {
        String row = Tuner.walkRunRow(LONG_NAME, 5634583, 5087611);
        String[] lines = row.split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue(row, lines[0].contains("to 5634583"));
        assertTrue(row, lines[1].startsWith("* From 5087611"));
    }
}
