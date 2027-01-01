package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link ConnThrottler} writes the row for a throttle taking effect.
 *
 * <p>Both call sites spelled the same sentence by hand - one of them with {@code ***}
 * bolted on the front - and the per-client row spent a whole second line on the client
 * hash, which fits beside the finding. The helper puts the finding first, the reason after
 * the arrow, and the lift time as a segment the packer places; the tunnel's display name,
 * which is user text of no fixed length and sits in the subject where it cannot move down,
 * is cut to a computed budget instead of pushing the row off the page.
 *
 * @since 0.9.72+
 */
public class ConnThrottlerRowTest {

    /**
     * <p>Runs the cases. The row builder is a static taking plain values, so no tunnel,
     * peer record or clock is needed.
     */
    public ConnThrottlerRowTest() {
    }

    /** <p>A client destination tag, eight base32 characters as the log viewer links it. */
    private static final String CLIENT = "Client [abcdefgh]";

    /** <p>A lift time as {@code DataHelper.formatTime()} renders it. */
    private static final String UNTIL = "2027-01-01 12:34:56";

    /**
     * <p>The per-client row fills one line - the finding, the client, the limit and the
     * lift time are 94 characters together, where the hand-placed marker spent two lines
     * on them and put the client hash on a line of its own.
     */
    @Test
    public void theClientRowFillsOneLine() {
        String row = ConnThrottler.throttleRow("POP3", CLIENT, 5, "1m", UNTIL);
        assertEquals(row, 1, row.split("\n").length);
        assertEquals("Throttling POP3 -> " + CLIENT + " exceeded 5 connections in 1m" +
                     " * Until: " + UNTIL, row);
    }

    /**
     * <p>The all-peers row says whose limit was exceeded, in words - the {@code ***} the
     * old row shouted was the only thing telling a reader this was every peer and not one,
     * and a decoration is not a finding.
     */
    @Test
    public void theAllPeersRowNamesTheScopeInWords() {
        String row = ConnThrottler.throttleRow("POP3", "All peers", 20, "1m", UNTIL);
        assertTrue(row, row.startsWith("Throttling POP3 -> All peers exceeded 20 connections in 1m"));
        assertFalse("no shouty prefix: " + row, row.contains("***"));
        assertEquals(row, 1, row.split("->", -1).length - 1);
    }

    /**
     * <p>A tunnel display name longer than the budget is cut with an ellipsis rather than
     * pushing the offender and the limit off the first line - the row keeps what it can say
     * about the throttle, and the name is the part that can be shortened by rewording.
     */
    @Test
    public void aLongTunnelNameIsCutNotPushedAround() {
        StringBuilder name = new StringBuilder();
        while (name.length() < ConnThrottler.NAME_LIMIT * 2) {
            name.append("tunnel");
        }
        String row = ConnThrottler.throttleRow(name.toString(), CLIENT, 999999, "1h", UNTIL);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(lines[0], lines[0].startsWith("Throttling tunnel"));
        assertTrue(lines[0], lines[0].contains("... -> " + CLIENT));
        assertEquals("* Until: " + UNTIL, lines[1]);
    }

    /**
     * <p>The budget is what it claims: a name at the cap, with the widest offender, limit
     * and window the row can carry, still leaves the finding's line inside the page.
     */
    @Test
    public void theNameBudgetHoldsTheWidestRow() {
        StringBuilder name = new StringBuilder(ConnThrottler.NAME_LIMIT);
        for (int i = 0; i < ConnThrottler.NAME_LIMIT; i++) {
            name.append('n');
        }
        String row = ConnThrottler.throttleRow(name.toString(), CLIENT, 999999, "1h", UNTIL);
        String first = row.split("\n")[0];
        assertEquals(ConnThrottler.NAME_LIMIT, name.length());
        assertTrue(first + " (" + first.length() + ')', first.length() <= 100);
        assertTrue(first, first.endsWith("exceeded 999999 connections in 1h"));
    }

    /**
     * <p>Every rendered line stays inside the page and no line ends with a dangling arrow,
     * for both offenders and tunnel names from short to longer than the page.
     */
    @Test
    public void everyLineKeepsThePage() {
        String[] who = {CLIENT, "All peers"};
        String[] action = {"POP3", "Standard Client",
                           "A tunnel display name longer than the log page can hold at all"};
        for (String w : who) {
            for (String a : action) {
                String row = ConnThrottler.throttleRow(a, w, 999999, "1h", UNTIL);
                for (String line : row.split("\n")) {
                    assertTrue(line + " (" + line.length() + ')', line.length() <= 100);
                    assertFalse("dangling arrow: " + line, line.endsWith("->"));
                }
            }
        }
    }
}
