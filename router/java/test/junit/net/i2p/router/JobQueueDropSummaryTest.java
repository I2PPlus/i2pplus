package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests how the job queue reports jobs it drops under backlog
 * ({@link JobQueue#dropSummaryLine(Map, int, long, int)}) and how often that row may
 * go out ({@link JobQueue#dropRowDue(long, long)}).
 *
 * <p>The queue used to write one row per dropped job. Measured over one boot it
 * dropped 2,574 jobs and wrote a row for each: 1,135 rows in the single minute the
 * backlog peaked, at 2,362 jobs queued. The finding in those rows - which classes went
 * and how many of each - was spread across all 1,135 of them, so the minute that
 * needed reading could not be read, and the log rotation that swallowed the rest of
 * the ring was busy carrying the same sentence.
 *
 * <p>Pure and static, so no router is needed.
 *
 * @since 0.9.72+
 */
public class JobQueueDropSummaryTest {

    /**
     * <p>Runs the cases; the summary line and the row pacing are both statics of the
     * tallies and timestamps they are handed, so the instance carries no state.
     */
    public JobQueueDropSummaryTest() {}

    /** <p>The measured peak: one minute of a 2,362-job backlog. */
    private static final int MEASURED_READY_JOBS = 2362;

    /** <p>A backlog peak as the queue saw it: two classes, thousands of drops. */
    private static Map<String, Integer> measured() {
        Map<String, Integer> byClass = new HashMap<>();
        byClass.put("DropLookupFailedJob", 568);
        byClass.put("IterativeSearchJob", 567);
        return byClass;
    }

    /**
     * <p>One row carries the whole minute: the total, and every class that made it up.
     */
    @Test
    public void oneRowCarriesEveryClass() {
        String row = JobQueue.dropSummaryLine(measured(), MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.contains("-> 1135 jobs"));
        assertTrue(row, row.contains("Class DropLookupFailedJob: 568"));
        assertTrue(row, row.contains("Class IterativeSearchJob: 567"));
    }

    /**
     * <p>Every tally key is prose. A camelCase class name in the key position -
     * {@code * DropLookupFailedJob: 568} - is a code identifier standing where the house
     * puts a sentence, and two of them in a row name two classes and no relationship. The
     * class name stays whole in the value, where it is what a reader greps for.
     */
    @Test
    public void noTallyKeyIsACamelCaseIdentifier() {
        String row = JobQueue.dropSummaryLine(measured(), MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        for (String line : row.split("\n")) {
            String body = line.startsWith("* ") ? line.substring(2) : line;
            for (String segment : body.split(" \\* ")) {
                String key = segment.split(": ", 2)[0];
                String firstWord = key.split(" ")[0];
                assertTrue("a key that is not prose: " + segment,
                           Character.isUpperCase(firstWord.charAt(0)));
                assertTrue("a key led by a code identifier: " + segment,
                           !firstWord.matches(".*[a-z][A-Z].*"));
            }
        }
    }

    /**
     * <p>The busiest class leads the breakdown - the row is read at 3am, and the class
     * worth acting on is the one going most often.
     */
    @Test
    public void theBusiestClassComesFirst() {
        String row = JobQueue.dropSummaryLine(measured(), MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.indexOf("DropLookupFailedJob") < row.indexOf("IterativeSearchJob"));
    }

    /**
     * <p>A backlog that drops many classes still fits on a readable row: the named
     * classes, then the rest folded into one count that adds up.
     */
    @Test
    public void classesBeyondTheLimitAreFolded() {
        Map<String, Integer> byClass = new HashMap<>();
        int expected = 0;
        for (int i = 0; i < JobQueue.DROP_LOG_CLASSES + 3; i++) {
            byClass.put("Class" + i, i + 1);
            expected += i + 1;
        }
        String row = JobQueue.dropSummaryLine(byClass, MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.contains("-> " + expected + " jobs"));
        // The three quietest classes are 1, 2 and 3 drops.
        assertTrue(row, row.contains("Other classes: 6"));
        int named = 0;
        for (int i = 0; i < JobQueue.DROP_LOG_CLASSES + 3; i++) {
            if (row.contains("Class" + i + ": ")) {
                named++;
            }
        }
        assertEquals("named classes", JobQueue.DROP_LOG_CLASSES, named);
    }

    /**
     * <p>The queue state that caused the drops rides with them, as a duration rather
     * than a raw count of ms - a reader has no clock to divide by.
     */
    @Test
    public void theRowCarriesTheQueueState() {
        String row = JobQueue.dropSummaryLine(measured(), MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.contains("Ready jobs: 2362"));
        // the formatter supplies the unit, so the lag reads as a duration
        assertTrue(row, row.contains("Max lag: 3.4s"));
    }

    /**
     * <p>One arrow per row, on the first line - the house spine, and the checker's
     * double-arrow rule.
     */
    @Test
    public void theRowPointsOnce() {
        String row = JobQueue.dropSummaryLine(measured(), MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        assertEquals("arrows", 1, row.split("->").length - 1);
        assertTrue(row, row.startsWith("Dropped jobs due to backlog ->"));
    }

    /**
     * <p>A single class is still a total, not a bare count of one job: the row says
     * what the queue threw away, not which job happened to be noticed.
     */
    @Test
    public void aSingleClassStillReadsAsATotal() {
        Map<String, Integer> byClass = new HashMap<>();
        byClass.put("RemoveSlowTunnelsJob", 1);
        String row = JobQueue.dropSummaryLine(byClass, 40, 0, JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.contains("-> 1 job"));
        assertFalse("no plural on one: " + row, row.contains("-> 1 jobs"));
        assertTrue(row, row.contains("RemoveSlowTunnelsJob: 1"));
        assertFalse("nothing to fold: " + row, row.contains("Other classes"));
    }

    /**
     * <p>The first drop after a quiet queue gets a row at once - a router that starts
     * dropping jobs is worth telling somebody about immediately, which is what the
     * old per-job row did and an interval-only rule would lose.
     */
    @Test
    public void theFirstDropLogsAtOnce() {
        assertTrue(JobQueue.dropRowDue(10_000, 0));
        assertTrue(JobQueue.dropRowDue(JobQueue.DROP_LOG_INTERVAL_MS, 0));
    }

    /**
     * <p>After that, one row per interval: the drops between two rows are counted, not
     * logged, and the next row reports them.
     */
    @Test
    public void rowsAreSpacedByTheInterval() {
        long last = 60_000;
        assertFalse(JobQueue.dropRowDue(last, last));
        assertFalse(JobQueue.dropRowDue(last + JobQueue.DROP_LOG_INTERVAL_MS - 1, last));
        assertTrue(JobQueue.dropRowDue(last + JobQueue.DROP_LOG_INTERVAL_MS, last));
    }

    /**
     * <p>The interval is a minute: long enough that a peak is one row, short enough
     * that a sustained backlog is not a single row buried in an hour of logs.
     */
    @Test
    public void theIntervalIsAMinute() {
        assertEquals(60 * 1000L, JobQueue.DROP_LOG_INTERVAL_MS);
        assertTrue("a row must name more than one class", JobQueue.DROP_LOG_CLASSES > 1);
    }

    /**
     * <p>Job class names are long, so a row that names six of them is wrapped rather
     * than run out to one line - and the wrap never splits a segment, because a class
     * name broken across two lines cannot be grepped for.
     */
    @Test
    public void theRowStaysWithinTheLineWidth() {
        Map<String, Integer> byClass = new HashMap<>();
        for (int i = 0; i < JobQueue.DROP_LOG_CLASSES; i++) {
            byClass.put("HandleFloodfillDatabaseLookupMessageJob" + i, 100 - i);
        }
        String row = JobQueue.dropSummaryLine(byClass, MEASURED_READY_JOBS, 3400,
                                              JobQueue.DROP_LOG_CLASSES);
        for (String line : row.split("\n")) {
            assertTrue("line " + line.length() + ": " + line,
                       line.length() <= JobQueue.DROP_LOG_LINE_CHARS);
        }
        for (int i = 0; i < JobQueue.DROP_LOG_CLASSES; i++) {
            assertTrue("class " + i + " must survive whole: " + row,
                       row.contains("HandleFloodfillDatabaseLookupMessageJob" + i + ": " + (100 - i)));
        }
    }

    /**
     * <p>Short segments share a line: the row is one finding, not a column of bullets -
     * a wall of single-segment lines is the old per-job spam with the words changed.
     */
    @Test
    public void shortSegmentsShareALine() {
        Map<String, Integer> byClass = new HashMap<>();
        byClass.put("Explore Job", 96);
        byClass.put("Peer Test Job", 84);
        String row = JobQueue.dropSummaryLine(byClass, 40, 1200, JobQueue.DROP_LOG_CLASSES);
        String[] lines = row.split("\n");
        assertTrue("both classes on one line: " + row,
                   lines[0].contains("Explore Job") && lines[0].contains("Peer Test Job"));
    }

    /**
     * <p>A class name longer than the line width is still one segment on a line of its
     * own - the width is a target, not a licence to cut a value in half.
     */
    @Test
    public void anOverLongClassNameIsNotSplit() {
        Map<String, Integer> byClass = new HashMap<>();
        String name = new String(new char[JobQueue.DROP_LOG_LINE_CHARS]).replace('\0', 'A');
        byClass.put(name, 7);
        String row = JobQueue.dropSummaryLine(byClass, 40, 0, JobQueue.DROP_LOG_CLASSES);
        assertTrue(row, row.contains(name + ": 7"));
    }
}
