package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

/**
 * <p>The one row that replaces the per-parameter rows for a run still walking.
 *
 * <p>The row throttle writes the first step of a run in full and stays quiet for the
 * steps that follow, and each of those quiet steps used to buy its own DEBUG row naming
 * one parameter and the one number it had reached: 298 of them in a 14-minute live
 * window, 18 % of everything the router logged, and the largest single family in the
 * log. The row they replace names the runs still walking and how far each has come
 * since the report row that named it, so the values that made the old rows worth
 * reading survive the volume.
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
     * <p>A parameter's walk record, the shape {@code Tuner.noteWalkRun()} builds.
     *
     * @param from the value the last full report row named
     * @param to the value the parameter holds now
     * @param steps steps taken in this window
     * @return the record, in the order {@code walkedChangesRow()} reads it
     */
    private static int[] run(int from, int to, int steps) {
        return new int[] {from, to, steps};
    }

    /**
     * <p>The head counts the steps and says what they are, and each parameter's segment
     * names the two values the old row carried - where the run was reported and where it
     * has got to - with the steps between them.
     */
    @Test
    public void theRowNamesEveryRunAndHowFarItHasCome() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put("udp.peer.minRTO", run(850, 700, 11));
        runs.put("netdb.searchLimit", run(200, 232, 4));
        String row = Tuner.walkedChangesRow(15, runs, 6);
        assertTrue(row, row.startsWith("Tuner walked 15 parameter steps -> " +
                                       "Continuing runs the log already reported"));
        assertTrue(row, row.contains("udp.peer.minRTO: 850 to 700 in 11 steps"));
        assertTrue(row, row.contains("netdb.searchLimit: 200 to 232 in 4 steps"));
    }

    /**
     * <p>The parameters named are the ones taking the most steps, and a tie is broken by
     * name so the row does not reorder itself between two cycles that did the same
     * amount of work.
     */
    @Test
    public void theBusiestRunsAreNamedFirst() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put("a.first", run(10, 11, 1));
        runs.put("b.second", run(10, 20, 7));
        runs.put("c.tie-low", run(10, 15, 3));
        runs.put("d.tie-high", run(10, 16, 3));
        String row = Tuner.walkedChangesRow(14, runs, 4);
        int low = row.indexOf("c.tie-low");
        int high = row.indexOf("d.tie-high");
        int second = row.indexOf("b.second");
        assertTrue("busiest first: " + row, second < low && second < high);
        assertTrue("ties by name: " + row, low < high);
    }

    /**
     * <p>Past the limit the row says how many it left out, so the reader can tell a row
     * that names everything from one that names three of forty - and the head's total
     * still counts them all.
     */
    @Test
    public void theRowSaysWhatItLeftOut() {
        Map<String, int[]> runs = new HashMap<>();
        for (int i = 0; i < 9; i++) {
            runs.put("param.number" + i, run(100, 110 + i, i + 1));
        }
        String row = Tuner.walkedChangesRow(45, runs, 3);
        assertTrue(row, row.contains("And 6 more parameters"));
        assertTrue(row, row.startsWith("Tuner walked 45 parameter steps"));
        int named = 0;
        for (String name : runs.keySet()) {
            if (row.contains(name)) {named++;}
        }
        assertEquals("only the limit is named: " + row, 3, named);
    }

    /**
     * <p>The count and its noun agree, at one and at more than one, in both the head and
     * the segments. A row that reads "1 parameter steps" is the defect this whole tree
     * has been fixing one row at a time.
     */
    @Test
    public void countsAgreeWithTheirNouns() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put("udp.peer.minRTO", run(850, 700, 1));
        String row = Tuner.walkedChangesRow(1, runs, 6);
        assertTrue(row, row.startsWith("Tuner walked 1 parameter step ->"));
        assertTrue(row, row.contains("in 1 step"));
        assertTrue(row, !row.contains("1 steps"));
        assertTrue(row, !row.contains("1 parameter steps"));
    }

    /**
     * <p>The Tuner's longest parameter names cannot carry their segment on the head line.
     * The row then breaks between segments, never inside a value, and every line stays
     * inside the column.
     */
    @Test
    public void theLongestNamesStillFitTheColumn() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put(LONG_NAME, run(5087611, 5634583, 12));
        runs.put("udp.peer.maxRTO", run(60000, 63248, 5));
        String row = Tuner.walkedChangesRow(17, runs, 6);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue(row, row.contains(LONG_NAME + ": 5087611 to 5634583 in 12 steps"));
    }

    /**
     * <p>A window with no unnamed parameters gets no trailing count - the row does not
     * apologize for nothing.
     */
    @Test
    public void noTrailingCountWhenEverythingIsNamed() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put("udp.peer.minRTO", run(850, 700, 2));
        String row = Tuner.walkedChangesRow(2, runs, 6);
        assertTrue(row, !row.contains("more parameters"));
    }

    /**
     * <p>The window tally keeps the first reported value for a parameter and moves only
     * the current value and the count, so a run that has walked three steps in this
     * window is still named from the value the last full report row left it at - not from
     * where the previous summary row ended.
     */
    @Test
    public void theWindowKeepsTheReportedStartAndCountsTheSteps() {
        Map<String, int[]> runs = new HashMap<>();
        assertEquals(1, Tuner.noteWalkRun(runs, "udp.peer.minRTO", 850, 800));
        assertEquals(2, Tuner.noteWalkRun(runs, "udp.peer.minRTO", 850, 750));
        assertEquals(3, Tuner.noteWalkRun(runs, "udp.peer.minRTO", 850, 700));
        assertEquals(4, Tuner.noteWalkRun(runs, "netdb.searchLimit", 200, 232));
        int[] per = runs.get("udp.peer.minRTO");
        assertEquals("the reported start, not the last window's end", 850, per[0]);
        assertEquals("the value it holds now", 700, per[1]);
        assertEquals("steps in this window", 3, per[2]);
        assertTrue(Tuner.walkedChangesRow(4, runs, 6)
                   .contains("udp.peer.minRTO: 850 to 700 in 3 steps"));
    }

    /**
     * <p>A step with no parameter name records nothing and leaves the total alone - the
     * cycle hands up what the last pass left, and a null name must not invent a segment.
     */
    @Test
    public void aNamelessStepRecordsNothing() {
        Map<String, int[]> runs = new HashMap<>();
        Tuner.noteWalkRun(runs, "a", 1, 2);
        assertEquals(1, Tuner.noteWalkRun(runs, null, 1, 2));
        assertEquals(1, runs.size());
    }

    /**
     * <p>The head's total is the sum of the per-parameter counts, so the row cannot
     * report a total its own segments do not add up to.
     */
    @Test
    public void theHeadTotalMatchesTheSegments() {
        Map<String, int[]> runs = new LinkedHashMap<>();
        runs.put("a", run(1, 2, 3));
        runs.put("b", run(1, 2, 5));
        runs.put("c", run(1, 2, 7));
        int total = 0;
        for (int[] per : runs.values()) {
            total += per[2];
        }
        String row = Tuner.walkedChangesRow(total, runs, 6);
        assertTrue(row, row.contains("Tuner walked 15 parameter steps"));
        assertTrue(row, row.contains("a: 1 to 2 in 3 steps"));
        assertTrue(row, row.contains("b: 1 to 2 in 5 steps"));
        assertTrue(row, row.contains("c: 1 to 2 in 7 steps"));
    }
}
