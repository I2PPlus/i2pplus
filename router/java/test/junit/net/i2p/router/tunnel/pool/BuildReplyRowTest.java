package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>The rows for a build reply this router could not use.
 * <p>Both were joined by hand and both ran off the page: 128 columns for
 * {@code "Cannot decrypt a build reply -> Failing the build"} and 126 for
 * {@code "Tunnel reply could not be decrypted -> Bad response"}, against a finding of 48
 * and 51 columns. The reader lost the tail of every one - the message id, which is the
 * handle for the build it answers, and for the first row the exception's words too.
 *
 * @since 0.9.72+
 */
public class BuildReplyRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A client tunnel as {@code toShortString()} renders it, as a live router wrote. */
    private static final String CLIENT = "Outbound Client tunnel update.skank [nro2cwb7]";

    /** <p>The same tunnel under the longest nickname the console allows to be set. */
    private static final String LONG_NICK = "Outbound Client tunnel I2P IRC Network [blt6czay]";

    /** <p>An exploratory build, which has no destination to name. */
    private static final String EXPLORATORY = "Outbound Exploratory tunnel";

    /** <p>A reply id, at the width a real one reaches. */
    private static final long MSG_ID = 1234567890123456789L;

    /**
     * <p>Builds nothing - every row under test is a static of {@link BuildHandler} and
     * its inputs are arguments.
     */
    public BuildReplyRowTest() {
    }

    /**
     * <p>The row a live router wrote at 126 columns: the finding, the tunnel beside it,
     * and the message id on the line below, inside the column.
     */
    @Test
    public void badReplyRowKeepsTheTunnelBesideTheFinding() {
        String row = BuildHandler.buildReplyRow(
                "Tunnel reply could not be decrypted -> Bad response", CLIENT, MSG_ID, null);
        String[] lines = row.split("\n");
        assertEquals("the finding and the tunnel, then the id: " + row, 2, lines.length);
        assertTrue("the tunnel is on the finding's line: " + lines[0], lines[0].contains(CLIENT));
        assertTrue(lines[1], lines[1].equals("* MsgID: " + MSG_ID));
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The decrypt failure carries the exception's words, and they are the reason -
     * they were the part that fell off the page. Nothing is dropped to fit: the packer
     * moves segments down instead.
     */
    @Test
    public void decryptFailureRowKeepsItsReason() {
        String row = BuildHandler.buildReplyRow(
                "Cannot decrypt a build reply -> Failing the build", CLIENT, MSG_ID,
                Log.errorSegment(new NullPointerException("the reply was shorter than the record")));
        String[] lines = row.split("\n");
        assertTrue("the reason survives: " + row,
                   row.contains("Error: the reply was shorter than the record"));
        assertTrue("the id survives: " + row, row.contains("MsgID: " + MSG_ID));
        assertTrue("the tunnel survives: " + row, row.contains(CLIENT));
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>A nickname long enough that the tunnel cannot share the finding's line moves to
     * its own line whole - never split inside the name, and never leaving the id alone
     * under it.
     */
    @Test
    public void aLongTunnelNameMovesWholeToItsOwnLine() {
        String row = BuildHandler.buildReplyRow(
                "Tunnel reply could not be decrypted -> Bad response", LONG_NICK, MSG_ID, null);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the tunnel and the id: " + row, 2, lines.length);
        assertTrue("the whole name is on one line: " + lines[1], lines[1].contains(LONG_NICK));
        assertTrue(lines[1], lines[1].contains("MsgID: " + MSG_ID));
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>An exploratory build has no destination, so the kind of tunnel is all the
     * segment can say - and it says it without a {@code "Tunnel: "} label in front,
     * which repeats the word {@code toShortString()} already carries.
     */
    @Test
    public void anExploratoryBuildSaysWhatKindItIsWithoutALabel() {
        String row = BuildHandler.buildReplyRow(
                "Cannot decrypt a build reply -> Failing the build", EXPLORATORY, MSG_ID, null);
        assertTrue(row, row.contains(EXPLORATORY));
        assertFalse("the label repeats the word in the value: " + row, row.contains("Tunnel: "));
        assertInsideTheColumn(row, row.split("\n"));
    }

    /**
     * <p>No exception, no {@code Error:} segment - the reader is not told to wonder what
     * was left out.
     */
    @Test
    public void noErrorSegmentWithoutAnException() {
        String row = BuildHandler.buildReplyRow(
                "Tunnel reply could not be decrypted -> Bad response", CLIENT, MSG_ID, null);
        assertFalse(row, row.contains("Error:"));
    }

    /**
     * <p>The routine reply row names the build time, the reply id and the tunnel, with
     * no arrow - the build time beside the verb already says what happened, and dangling
     * an arrow at the id would point at a value that is the subject.
     */
    @Test
    public void theRoutineRowNamesTheBuildWithoutAnArrow() {
        String row = BuildHandler.handledReplyRow(1200L, MSG_ID, 0, EXPLORATORY);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("Handled reply in 1200ms"));
        assertTrue(row, row.contains(" * MsgID: " + MSG_ID + " * " + EXPLORATORY));
        assertEquals(row, 0, row.split("->", -1).length - 1);
    }

    /**
     * <p>A reply that waited for its config says so after the arrow, and keeps the id and
     * the tunnel. The tunnel moves down when it will not fit; it is never dropped.
     */
    @Test
    public void aLateConfigRowNamesTheWaitAndKeepsTheTunnel() {
        String row = BuildHandler.handledReplyRow(1200L, MSG_ID, 4500L, CLIENT);
        assertTrue(row, row.contains("-> Waited 4500ms for config"));
        assertTrue(row, row.contains("MsgID: " + MSG_ID));
        assertTrue(row, row.contains(CLIENT));
        assertInsideTheColumn(row, row.split("\n"));
    }

    /**
     * <p>Exactly one arrow, and the tunnel under the longest nickname the console allows
     * still keeps every line inside the column.
     */
    @Test
    public void theLateConfigRowKeepsTheColumnAtTheNicknameCap() {
        String row = BuildHandler.handledReplyRow(1200L, MSG_ID, 4500L, LONG_NICK);
        assertEquals(row, 1, row.split("->", -1).length - 1);
        for (String line : row.split("\n")) {
            assertFalse("dangling arrow: " + line, line.endsWith("->"));
        }
        assertInsideTheColumn(row, row.split("\n"));
    }


    /**
     * <p>Every rendered line of the row sits inside the column - the defect being fixed
     * was a single line of 126 and 128 characters.
     *
     * @param row the row under test, for the failure message
     * @param lines its rendered lines
     */
    private static void assertInsideTheColumn(String row, String[] lines) {
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
