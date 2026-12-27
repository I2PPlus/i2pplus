package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/**
 * <p>Unit tests for {@link SidebarRenderer#bandwidthRow}, the one row of the
 * sidebar's bandwidth table.
 * <p>The Transferred row used to be written out by hand and ended at its value,
 * running straight into the table's {@code </table>} - its {@code <tr>} and
 * {@code <td>} were never closed, so every console page carried one unbalanced
 * row into the browser's parser, and the crawl of the console reported it as an
 * unclosed table row on every page. All five rows now come from one builder, so
 * the shape cannot drift and a row cannot be written without its closing tags.
 */
public class SidebarBandwidthRowTest {

    /** <p>Opens of one tag, counted in rendered markup. */
    private static final Pattern OPEN = Pattern.compile("<tr\\b|<td\\b");

    /** <p>Closes of the same tags, counted in rendered markup. */
    private static final Pattern CLOSE = Pattern.compile("</tr>|</td>");

    /**
     * <p>Runs the row builder; it holds no state.
     */
    public SidebarBandwidthRowTest() {
    }

    /**
     * <p>A visible row is the label, the reading, and everything it opens closed
     * again, in that order.
     */
    @Test
    public void visibleRowIsClosed() {
        String row = SidebarRenderer.bandwidthRow("Current", "12.3 KB/s", false);
        assertEquals("<tr><td><b>Current</b></td><td class=digits>" +
                     "<span class=volatile>12.3 KB/s</span></td></tr>\n", row);
    }

    /**
     * <p>A period the router has been up too briefly to measure is still a row -
     * it reads as a dash and is hidden - and it is still closed.
     */
    @Test
    public void hiddenRowIsClosed() {
        String row = SidebarRenderer.bandwidthRow("5 Min Average", "---", true);
        assertTrue("no hidden attribute: " + row, row.startsWith("<tr hidden>"));
        assertTrue("no placeholder: " + row, row.contains(">---<"));
        assertTrue("row not closed: " + row, row.endsWith("</td></tr>\n"));
    }

    /**
     * <p>Every tag a row opens is closed by the same row. This is the invariant
     * the hand-written Transferred row broke.
     */
    @Test
    public void tagsBalance() {
        String[] rows = {SidebarRenderer.bandwidthRow("Current", "0 KB/s", false),
                         SidebarRenderer.bandwidthRow("Lifetime", "1.2 GB", false),
                         SidebarRenderer.bandwidthRow("Transferred", "6 / 4.6G", false),
                         SidebarRenderer.bandwidthRow("5 Min Average", "---", true)};
        for (String row : rows) {
            assertEquals("unbalanced in [" + row + ']', count(OPEN, row), count(CLOSE, row));
            assertFalse("opens left over: " + row, count(OPEN, row) == 0);
        }
    }

    /**
     * <p>The row ends before the next one starts, so a table of rows cannot nest
     * one row inside another the way the unclosed row nested Transferred inside
     * the table.
     */
    @Test
    public void rowsDoNotNest() {
        String table = SidebarRenderer.bandwidthRow("Current", "1 KB/s", false) +
                       SidebarRenderer.bandwidthRow("Transferred", "2 / 3G", false);
        assertEquals("rows lost or nested", 2, count(Pattern.compile("</tr>"), table));
        assertEquals("unbalanced across two rows", count(OPEN, table), count(CLOSE, table));
        assertTrue("rows run together: " + table, table.contains("</tr>\n<tr>"));
    }

    /**
     * <p>How many times a pattern occurs.
     *
     * @param p the pattern to count
     * @param s the markup to scan
     * @return the number of matches
     */
    private static int count(Pattern p, String s) {
        int n = 0;
        Matcher m = p.matcher(s);
        while (m.find()) {n++;}
        return n;
    }
}
