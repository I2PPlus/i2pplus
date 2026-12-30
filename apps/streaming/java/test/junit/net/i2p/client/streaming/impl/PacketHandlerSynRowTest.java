package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>The row for a SYN that arrived with the wrong stream ID.
 *
 * <p>The row named the connection and the action and stopped there, so it carried neither of
 * the two IDs whose mismatch is the whole finding - a reader could not tell a peer reusing an
 * ID from a dead connection from one sending a SYN for a connection it never had. The missing
 * segment boundary had a second consequence: the collapsed-repeat tally is placed on the line
 * it fits on, and a row that is only a subject and an action has no boundary to re-wrap at,
 * so the tally ran it past the column - 103 columns on 23 rows of one 3h19m window.
 *
 * @since 0.9.72+
 */
public class PacketHandlerSynRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public PacketHandlerSynRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>The connection label as a live router wrote it on all 23 of these rows. */
    private static final String LABEL = "Connection [vimot363] to [trackfmu]";

    /**
     * <p>Both IDs are on the row and each says which side it came from. The mismatch is the
     * finding, and the old row reported the mismatch without printing either value.
     */
    @Test
    public void theRowCarriesBothIds() {
        String row = PacketHandler.synWrongIdsRow(LABEL, 1234567890L, 987654321L);
        assertTrue("our ID is labelled: " + row, row.contains("* Our send ID: 1234567890"));
        assertTrue("the packet's ID is labelled: " + row, row.contains("* Packet's ID: 987654321"));
    }

    /**
     * <p>The subject leads and the action follows the arrow. The IDs are segments after it,
     * so the row keeps the house spine at any label length.
     */
    @Test
    public void theSubjectLeadsAndTheActionFollowsTheArrow() {
        String row = PacketHandler.synWrongIdsRow(LABEL, 7L, 9L);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue("the subject is before the arrow: " + head, head.indexOf(LABEL) < head.indexOf("->"));
        assertTrue("the action follows the arrow: " + head, head.endsWith("-> Sending RESET"));
        assertEquals("Received SYN packet with wrong IDs for " + LABEL + " -> Sending RESET", head);
    }

    /**
     * <p>The measured row with its collapsed-repeat tally on it. The head alone is 90 columns,
     * so a 12-character tally appended there lands at 102 and the row is over the page; with
     * the ID segments to break at, the tally rides the line it fits on and nothing goes over.
     */
    @Test
    public void theRowWithItsTallyStaysInsideThePage() {
        String row = PacketHandler.synWrongIdsRow(LABEL, 1234567890L, 987654321L);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue("the head is already near the column: " + head.length(), head.length() > 85);
        String withTally = Log.placeTally(row, Log.suppressedTally(4));
        for (String line : withTally.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue("the tally is still there: " + withTally, withTally.contains("(1/5 shown)"));
        assertTrue("both IDs are still there: " + withTally,
                   withTally.contains("Our send ID: 1234567890") &&
                   withTally.contains("Packet's ID: 987654321"));
    }

    /**
     * <p>A zero ID is a real ID here, not a placeholder - a connection that has never seen a
     * SYN has a send ID of 0, and the row has to print it rather than drop the segment.
     */
    @Test
    public void aZeroIdIsPrintedNotDropped() {
        String row = PacketHandler.synWrongIdsRow(LABEL, 0L, 42L);
        assertTrue("the zero is printed: " + row, row.contains("* Our send ID: 0"));
    }
}
