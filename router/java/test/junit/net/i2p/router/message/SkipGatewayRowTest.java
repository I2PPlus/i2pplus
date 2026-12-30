package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a lease passed over because its gateway is one this router believes is
 * unreachable.
 *
 * <p>The row used to name two identifiers and nothing else - "Skipping an unreachable
 * gateway [TjEG4t] for [e5s66ncj]" - 9 rows in a 30-minute live window, each one leaving
 * the reader to work out how many of the destination's leases were being passed over and
 * whether any lease was left to send on at all. The count is what separates a single bad
 * lease from a destination whose whole lease set is unreachable, and that distinction is
 * the difference between a note and the "No reachable lease" row that follows.
 *
 * <p>The row is a static taking its parts as arguments, so no job, lease set or router is
 * needed to run these cases.
 *
 * @since 0.9.72+
 */
public class SkipGatewayRowTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public SkipGatewayRowTest() {
        super();
    }

    /** <p>A gateway tag in the form the caller passes it. */
    private static final String GATEWAY = "TjEG4t";

    /** <p>A destination in the form this job renders it, brackets included. */
    private static final String DEST = "[e5s66ncj]";

    /**
     * <p>The event leads and the outcome follows the arrow, and the destination - the
     * subject of the send - is the first thing after the arrow rather than a second
     * identifier trailing the sentence.
     */
    @Test
    public void theEventLeadsAndTheDestinationFollowsTheArrow() {
        String row = OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 1, 3);
        assertTrue(row, row.startsWith("Skipping an unreachable gateway -> " + DEST));
    }

    /**
     * <p>The gateway keeps the bracketed six-character base64 form the console linkifier
     * resolves. An unbracketed hash is dead text in the log page.
     */
    @Test
    public void theGatewayKeepsTheLinkedForm() {
        String row = OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 1, 3);
        assertTrue(row, row.contains(" * Gateway: [" + GATEWAY + ']'));
        assertFalse("never an unbracketed hash: " + row, row.contains("Gateway: " + GATEWAY));
    }

    /**
     * <p>The count of leases passed over, against the destination's total, is the fact the
     * old row omitted: one lease skipped of three is a note, three of three is the send
     * about to fail.
     */
    @Test
    public void theRowCountsTheLeasesSkippedAgainstTheTotal() {
        assertEquals("Skipping an unreachable gateway -> [e5s66ncj]" +
                     " * Gateway: [TjEG4t] * Leases skipped: 1 of 3",
                     OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 1, 3));
        assertTrue(OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 3, 3)
                   .contains("Leases skipped: 3 of 3"));
    }

    /**
     * <p>The row says this router's own belief, not a measured property of the gateway.
     * The check reads this router's RouterInfo capabilities, so a gateway unreachable only
     * to us is skipped on our evidence - and the count beside it is what makes the row
     * readable that way, since it is our lease choice being described.
     */
    @Test
    public void theRowDescribesOurLeaseChoiceNotTheGateway() {
        String row = OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 1, 3);
        assertTrue(row, row.startsWith("Skipping "));
        assertTrue(row, row.contains(" * Leases skipped: "));
    }

    /**
     * <p>One row per skipped lease is the point of the count, so the row stays on a single
     * rendered line even with the longest tally it can carry.
     */
    @Test
    public void theRowFitsOneLine() {
        for (String row : new String[] {
                OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 1, 3),
                OutboundClientMessageOneShotJob.skipGatewayRow(GATEWAY, DEST, 9, 9) }) {
            assertEquals("one rendered line: " + row, 1, row.split("\n").length);
            assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= 100);
        }
    }
}
