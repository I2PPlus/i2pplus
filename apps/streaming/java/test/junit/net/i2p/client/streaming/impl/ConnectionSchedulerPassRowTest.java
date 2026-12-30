package net.i2p.client.streaming.impl;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a scheduler pass that ran long enough to be worth reporting.
 * <p>The scheduler name used to be a third value on the sentence:
 * {@code Connection [sks2y6u3] to [by7luzwh] -> Scheduler pass took 2322ms * Pumped through
 * SchedulerConnectedBulk}. The connection label is 35 characters and the scheduler name 37,
 * so the row ran to 105 characters on one live router - past the log page - and the scheduler
 * name, which is the part that identifies the stuck path, was what fell off the end.
 *
 * @since 0.9.72+
 */
public class ConnectionSchedulerPassRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>A connection label as {@link Connection#shortLabel()} renders it. */
    private static final String LABEL = "Connection [sks2y6u3] to [by7luzwh]";

    /** <p>The scheduler from the live row - the longest name in the set. */
    private static final String SCHEDULER = "SchedulerConnectedBulk";

    /**
     * <p>Runs the cases. The row is a static of {@link Connection}, so no connection,
     * scheduler or chooser is needed.
     */
    public ConnectionSchedulerPassRowTest() {
    }

    /**
     * <p>The connection and the duration it waited stay on the head line; the scheduler moves
     * to a continuation line rather than pushing the row past the page.
     */
    @Test
    public void theSchedulerMovesDownNotTheFinding() {
        String row = Connection.schedulerPassRow(LABEL, 2322L, SCHEDULER);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.equals(LABEL + " -> Scheduler pass took 2322ms"));
        assertTrue("the scheduler is still named: " + row,
                   row.contains("* Pumped through " + SCHEDULER));
    }

    /**
     * <p>The live row - a 35-character label, a four-digit duration and a 22-character
     * scheduler - fits the page once the scheduler is a segment of its own.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = Connection.schedulerPassRow(LABEL, 2322L, SCHEDULER);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The duration carries its unit - a bare number reads as a count, not as a wait - and
     * the row keeps its arrow between the connection and the finding.
     */
    @Test
    public void theDurationCarriesItsUnit() {
        String row = Connection.schedulerPassRow(LABEL, 260L, "SchedulerNeverConnected");
        assertTrue(row, row.contains("Scheduler pass took 260ms"));
        assertFalse("a unit-less duration: " + row, row.contains("took 260 "));
        assertTrue(row, row.contains(" -> "));
    }

    /**
     * <p>A short scheduler name stays on the head line - a row that needs two lines when one
     * would do spends a row of the log ring on nothing.
     */
    @Test
    public void aShortSchedulerStaysOnTheHeadLine() {
        String row = Connection.schedulerPassRow(LABEL, 260L, "Bulk");
        assertFalse("wrapped for no reason: " + row, row.contains("\n"));
        assertTrue(row, row.endsWith(" * Pumped through Bulk"));
    }
}
