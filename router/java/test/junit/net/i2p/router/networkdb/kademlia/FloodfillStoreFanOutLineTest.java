package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The single row a floodfill store fan-out writes.
 * <p>A publish that stores to ten floodfills used to write ten rows, each
 * repeating the entry's name and differing only in the peer hash - 20,890 of
 * those rows in 54 minutes on a live router. One row now names the path once and
 * lists every floodfill, wrapped so ten of them still fit the line limit.
 *
 * @since 0.9.72+
 */
public class FloodfillStoreFanOutLineTest {

    /** <p>The name half of the row, as the call site builds it for a hosted tunnel. */
    private static final String NAME = "LeaseSet for 'wall.i2p'";

    /** <p>The path the store job takes for a LeaseSet of a destination we host. */
    private static final String ROUTE = "via its own outbound tunnels";

    /** <p>The house width limit for one emitted log line. */
    private static final int LINE_LIMIT = 100;

    /**
     * @param n how many floodfills the fan-out aims at
     * @return n distinct hashes, each with the data a real hash has
     */
    private static List<Hash> targets(int n) {
        List<Hash> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            byte[] data = new byte[32];
            data[0] = (byte) i;
            data[31] = (byte) (i + 1);
            rv.add(new Hash(data));
        }
        return rv;
    }

    /** <p>One row for the whole fan-out, not one per floodfill. */
    @Test
    public void oneRowPerFanOut() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(10));
        assertEquals("the subject appears once", 1, line.split("Storing ", -1).length - 1);
        assertEquals("and every floodfill is named", 10, line.split("\\[", -1).length - 1);
    }

    /** <p>The path is stated once, right after the arrow. */
    @Test
    public void thePathIsStatedOnceAfterTheArrow() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(10));
        assertTrue(line, line.startsWith("Storing " + NAME + " -> " + ROUTE));
    }

    /**
     * <p>With no path to claim - our own RouterInfo goes direct or exploratory,
     * decided per send - the row reports how many jobs it queued instead.
     */
    @Test
    public void noRouteReportsTheJobCount() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine("RouterInfo for [abcdef]",
                                                                     null, targets(3));
        assertTrue(line, line.startsWith("Storing RouterInfo for [abcdef] -> Queued 3 store jobs"));
    }

    /** <p>The floodfill list is labelled, on the first continuation line. */
    @Test
    public void theFloodfillsAreLabelled() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(2));
        assertTrue(line, line.contains("\n* Floodfills: "));
    }

    /**
     * <p>Five hashes to a line: ten of them fit the limit, and a hash is never
     * split across lines.
     */
    @Test
    public void fiveHashesPerLine() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(10));
        String[] parts = line.split("\n\\* ");
        assertEquals("subject line, then two hash lines", 3, parts.length);
        assertEquals(5, countTags(parts[1]));
        assertEquals(5, countTags(parts[2]));
    }

    /** <p>A fan-out of one still gets the label and one hash. */
    @Test
    public void aSingleFloodfillStillGetsTheLabel() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(1));
        String[] parts = line.split("\n\\* ");
        assertEquals(2, parts.length);
        assertEquals(1, countTags(parts[1]));
    }

    /**
     * <p>Every hash is the 6-character base64 form the console linkifier parses for
     * a router, bracketed, one pair per value.
     */
    @Test
    public void everyHashIsABracketedSixCharacterRouterTag() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(NAME, ROUTE, targets(10));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([A-Za-z0-9+/_-]{6})\\]")
                                                       .matcher(line);
        int found = 0;
        while (m.find()) {found++;}
        assertEquals(10, found);
        assertEquals("every bracket is matched, one pair per hash",
                     10, line.chars().filter(c -> c == '[').count());
        assertEquals(10, line.chars().filter(c -> c == ']').count());
        assertTrue("no doubled or nested brackets",
                   !java.util.regex.Pattern.compile("\\[\\[|\\]\\]").matcher(line).find());
    }

    /** <p>No emitted line is over the house width, even at the widest fan-out. */
    @Test
    public void noLineIsOverTheLimit() {
        String line = FloodfillNetworkDatabaseFacade.storeFanOutLine(
                "LeaseSet for 'a-tunnel-name-of-a-typical-length'",
                "garlic-wrapped, via exploratory tunnels", targets(10));
        for (String part : line.split("\n")) {
            assertTrue(part + " (" + part.length() + ")", part.length() <= LINE_LIMIT);
        }
    }

    /**
     * @param line one continuation line
     * @return how many bracketed hashes it carries
     */
    private static int countTags(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[[A-Za-z0-9+/_-]{6}\\]")
                                                       .matcher(line);
        int n = 0;
        while (m.find()) {n++;}
        return n;
    }
}
