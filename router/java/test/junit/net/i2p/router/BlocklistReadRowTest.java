package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for one blocklist file the router read at startup.
 * <p>A live router on 2026-12-31 read four lists and wrote three lines for each of
 * them, one of those lines spent entirely on {@code * File: /home/i2p/i2p/blocklist.txt}
 * - the install directory and the account that owns it, in a log the reader pastes
 * for help. Two of the four files are called {@code blocklist.txt}, one installed
 * with the router and one the reader's own, so shortening the paths without naming
 * the list would have made two rows read identically.
 *
 * @since 0.9.72+
 */
public class BlocklistReadRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>The system list as a shortened path names it. */
    private static final String INSTALLED = "blocklist.txt";

    /** <p>The reader's own list, the same word under a different directory. */
    private static final String OWN = "blocklist.txt";

    /**
     * <p>Builds nothing - the row under test is a static of {@link Blocklist} and its
     * inputs are arguments.
     */
    public BlocklistReadRowTest() {
    }

    /**
     * <p>The row a live router wrote at three lines: the finding, then its measurements,
     * and nothing over the column.
     */
    @Test
    public void theMeasuredRowHoldsTwoLinesInsideTheColumn() {
        String row = Blocklist.blocklistReadRow(81, 575960375L, 58, "system", INSTALLED, 75, 4L);
        String[] lines = row.split("\n");
        assertEquals("the finding with what fits beside it, then the rest: " + row, 2, lines.length);
        assertEquals(lines[0], "Read 81 valid entries -> Blocking 575960375 IPs and 58 router" +
                               " hashes * List: system", lines[0]);
        assertEquals(lines[1], "* File: blocklist.txt * Comments or bad lines: 75 * Elapsed: 4ms",
                     lines[1]);
        assertInsideTheColumn(row, lines);
    }

    /**
     * <p>The installed list and the reader's own list are both {@code blocklist.txt}
     * once the path is shortened, so the row has to say which list it means - without
     * that, two rows written four milliseconds apart read the same.
     */
    @Test
    public void twoListsOfTheSameNameStayDistinguishable() {
        String installed = Blocklist.blocklistReadRow(81, 575960375L, 58, "system", INSTALLED, 75, 4L);
        String own = Blocklist.blocklistReadRow(55, 575931945L, 0, "local", OWN, 59, 0L);
        assertTrue(installed, installed.contains("List: system"));
        assertTrue(own, own.contains("List: local"));
        assertFalse("the rows cannot be told apart: " + installed + '\n' + own,
                    installed.equals(own));
    }

    /**
     * <p>The elapsed time used to be the raw millisecond count with a unit glued on, so
     * a slow read printed {@code 4500ms}. The formatter picks the unit and supplies it.
     */
    @Test
    public void theElapsedCarriesTheFormattersUnit() {
        String row = Blocklist.blocklistReadRow(716, 1305L, 0, "tor", "blocklist_tor.txt", 3, 4500L);
        assertFalse("a raw millisecond count: " + row, row.contains("4500"));
        assertTrue(row, row.contains(" * Elapsed: "));
        assertTrue(row, row.matches("(?s).* \\* Elapsed: [0-9]+(\\.[0-9])?(ms|s|sec|min|h).*"));
    }

    /**
     * <p>A read that discarded nothing still says so - the count is what tells a reader
     * whether the file they edited was understood.
     */
    @Test
    public void nothingDiscardedIsStillReported() {
        String row = Blocklist.blocklistReadRow(130, 41L, 87, "feed", "feed/blocklist.txt", 0, 2L);
        assertTrue(row, row.contains("Comments or bad lines: 0"));
        assertTrue(row, row.contains("87 router hashes"));
        assertInsideTheColumn(row, row.split("\n"));
    }

    /**
     * <p>The widest row the code can write - a list name and a path from a user-supplied
     * file, and counts wide enough for a list of a few million addresses - is packed by
     * {@code Log.packRow}, not by a break counted by hand.
     */
    @Test
    public void theWidestRowStillFitsTheColumn() {
        String row = Blocklist.blocklistReadRow(123456, 4294967295L, 987654, "user",
                                                "lists/acme-corp-bogons-and-tor-exits.txt", 12345, 120000L);
        String[] lines = row.split("\n");
        assertTrue(row, lines.length >= 2);
        assertInsideTheColumn(row, lines);
        for (String seg : new String[] {"List: user", "File: lists/acme-corp-bogons-and-tor-exits.txt",
                                        "Comments or bad lines: 12345"}) {
            assertTrue("segment dropped: " + seg + " in " + row, row.contains(seg));
        }
    }

    /**
     * <p>Every rendered line of the row sits inside the column - the defect being fixed
     * was a line spent entirely on an absolute path.
     *
     * @param row the row under test, for the failure message
     * @param lines its rendered lines
     */
    private static void assertInsideTheColumn(String row, String[] lines) {
        for (String line : lines) {
            assertTrue(row + "\nline runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
