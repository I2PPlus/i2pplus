package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the handler-thread change row says about the decision behind it.
 * <p>
 * The rule reads the queue depth and the busy handler count summed across every
 * I2PTunnel server tunnel pool, while {@code /stats} records per-tunnel samples
 * taken one connection at a time. On a live router the console showed a queue of
 * 1.8 average against a growth branch that demands more than a thousand summed -
 * a gap of about fifty times the pool count - so no {@code Changing
 * i2ptunnel.serverHandler.threads} row could be checked against the console at
 * all. The row now carries the numbers the pass actually read.
 * <p>
 * It also names the branch. The policy has seven ways to move these caps and the
 * row named none of them, so a reader watching the summed cap walk 33 to 29 to 6
 * to 2 could not tell a reclaim from a growth step the next pass undid. The
 * branch comes out of the decision itself, not from a second reading of the
 * signals, so the two cannot drift apart.
 * <p>
 * These tests pin the wording, the units and the emitted line length, since the
 * row is the only place the summed readings are ever visible to a reader.
 *
 * @since 0.9.72+
 */
public class TunerHandlerLoadRowTest {

    /** <p>Builds strings; it holds nothing. */
    public TunerHandlerLoadRowTest() {}

    /**
     * <p>The row names the branch that fired, both readings and the number of pools
     * sharing the budget, so a reader can tell a backlog spread over many idle tunnels
     * from one tunnel genuinely saturated, and can tell which of the policy's branches
     * produced the move.
     */
    @Test
    public void theRowNamesTheBranchBothReadingsAndThePoolCount() {
        assertEquals("Reclaiming an idle pool\n* Queued: 1204 tasks * " +
                     "Busy handlers: 1002 * Pools: 15",
                     Tuner.handlerLoadReason("Reclaiming an idle pool", 1204, 1002, 15));
    }

    /**
     * <p>Every measured value carries its unit or names the object counted, per the
     * house log rules - a bare number is not a measurement.
     */
    @Test
    public void everyValueCarriesItsUnit() {
        String row = Tuner.handlerLoadReason("Handlers saturated", 7, 3, 2);
        assertTrue(row, row.contains("7 tasks"));
        assertTrue(row, row.contains("Busy handlers: 3"));
        assertTrue(row, row.contains("Pools: 2"));
    }

    /**
     * <p>The reason is appended after an arrow on the change row, so the first
     * segment rides on that row and must stay short; the rest is a continuation
     * line. Neither emitted line may pass 100 characters once the row's own prefix
     * is counted, and the longest prefix this parameter writes is measured here.
     */
    @Test
    public void noEmittedLinePassesTheHouseLimit() {
        String prefix = "Changing i2ptunnel.serverHandler.threads from 2048 to 1798 " +
                        "(default: 128) -> ";
        String row = prefix + Tuner.handlerLoadReason("Queue outruns the cap",
                                                      1_204_800, 1_002_000, 15);
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        for (String line : lines) {
            assertTrue(line + " (" + line.length() + ")", line.length() <= 100);
        }
    }

    /**
     * <p>A zero backlog is reported as zero, not hidden: a row that grew the budget
     * while every reading was zero is exactly the finding a reader needs to see.
     */
    @Test
    public void aQuietRouterStillReportsWhatItRead() {
        assertEquals("No load signal\n* Queued: 0 tasks * Busy handlers: 0 * Pools: 0",
                     Tuner.handlerLoadReason("No load signal", 0, 0, 0));
    }

    /**
     * <p>A pass that recorded no branch still gets a clause after the arrow. A row
     * ending on the arrow reports nothing, and the branch is only missing when the
     * reason is built before any decision has run.
     */
    @Test
    public void aMissingBranchStillLeavesAReason() {
        assertTrue(Tuner.handlerLoadReason(null, 1, 1, 1).startsWith("No branch recorded\n* "));
        assertTrue(Tuner.handlerLoadReason("", 1, 1, 1).startsWith("No branch recorded\n* "));
    }
}
