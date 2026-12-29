package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The pair of rows the Tuner writes once per parameter on the first pass after a
 * restart, saying whether the value it left in its store was applied.
 * <p>A boot wrote 72 of them, each on two lines: the row named the store's file -
 * {@code autotune.config}, one name for every parameter - and the two values it
 * reports did not fit the log page beside it. The file name is what the
 * {@code Persisted} segment already states, so the row spends its columns on the
 * policy that chose, which is the only thing in the line an operator can act on.
 *
 * @since 0.9.72+
 */
public class TunerRestoreRowTest {

    /** <p>A parameter whose persisted value is not restored, as the live router named it. */
    private static final String NAME = "udp.peer.initRTO";

    /**
     * <p>Runs the cases. The row builder is a static taking the two values as
     * arguments, so no Tuner, parameter or context is needed.
     */
    public TunerRestoreRowTest() {
    }

    /**
     * <p>The two rows are twins: the verb carries the decision and the arrow carries the
     * policy behind it, so a reader can see which parameters describe this machine and
     * which describe the traffic it carried.
     */
    @Test
    public void theTwoRowsDifferOnlyInDecisionAndReason() {
        String restored = Tuner.BaseParam.persistedRestoreRow(true, NAME,
                                                              "This router's own load drives it",
                                                              500, 1000);
        String skipped = Tuner.BaseParam.persistedRestoreRow(false, NAME,
                                                             "Remote peers drive it", 500, 1000);
        assertTrue(restored, restored.startsWith("Restoring " + NAME + " -> "));
        assertTrue(skipped, skipped.startsWith("Not restoring " + NAME + " -> "));
        assertTrue(skipped, skipped.contains("Remote peers drive it"));
        assertEquals("same shape, same segments: " + skipped,
                     restored.split("\n").length, skipped.split("\n").length);
    }

    /**
     * <p>The measured row - 500 persisted, 1000 running - is one line of the log page.
     * It used to be two, and the second carried the two values under a row that named
     * the store's file.
     */
    @Test
    public void theMeasuredRowIsOneLine() {
        String row = Tuner.BaseParam.persistedRestoreRow(false, NAME, "Remote peers drive it",
                                                         500, 1000);
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertTrue(row, row.contains("* Persisted: 500 * Runtime: 1000"));
        assertFalse("the store is named by its value, not its file: " + row,
                    row.contains("autotune.config"));
    }

    /**
     * <p>A parameter whose name and values together pass the page breaks between
     * segments, never inside a value, and every line stays inside the column.
     */
    @Test
    public void aLongRowBreaksBetweenSegments() {
        String row = Tuner.BaseParam.persistedRestoreRow(
                true, "i2p.tunnel.requestThrottle.sustainedModerateLoadMs",
                "This router's own load drives it", 1200000, 900000);
        String[] lines = row.split("\n");
        assertTrue("the values move down: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue(line.length() + " chars: " + line, line.length() <= 100);
        }
        for (int i = 1; i < lines.length; i++) {
            assertTrue("a continuation is a key: value segment: " + lines[i],
                       lines[i].startsWith("* ") && lines[i].contains(": "));
        }
    }
}
