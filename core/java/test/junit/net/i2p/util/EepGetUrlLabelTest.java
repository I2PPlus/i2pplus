package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests how EepGet turns a request URL into the parts of a log row: the host that
 * leads the row, and the path that follows it.
 *
 * <p>A Snark tracker announce is the worst case the class sees. Its {@code ip}
 * parameter carries the peer's whole base64 destination - 656 characters in the row
 * measured on 2026-12-27 - and the URL ran to 811 characters, so the reason for the
 * failure ("No LeaseSet for destination") sat past the end of the log page, after a
 * destination the reader cannot check in any case. The host is what an operator acts
 * on, so it leads; the path says what was being fetched, and it is shortened to one
 * line by dropping whole parameters, never the middle of a value.
 *
 * <p>Two values are replaced where they stand rather than shortened: an
 * {@code info_hash} names the torrent, and an {@code ip} holding an {@code .i2p}
 * destination is our own, a permanent identifier of it that appears on every announce
 * one of our clients makes.
 *
 * @since 0.9.72+
 */
public class EepGetUrlLabelTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>A base64 destination of the length a tracker announce sends, the bulk of the
     * measured URL.
     *
     * @return 656 characters of base64-ish text
     */
    private static String destination() {
        StringBuilder buf = new StringBuilder(656);
        while (buf.length() < 648) {
            buf.append("bY8MEl7bwLggv7mFputruUkBAEKQyzq9htUDJdzjARJtjwwSXtvAuCC~uYWm62u5SQEAQpDLOr2G1QMl3OMB");
        }
        return buf.append("Em2PDBJe28C4IL.i2p").toString();
    }

    /**
     * <p>The announce as Snark sends it, with the peer's destination in the {@code ip}
     * parameter.
     *
     * @return the full request URL
     */
    private static String announce() {
        return "http://sigmatracker.i2p/a?info_hash=%06%fd%ca%8e&peer_id=%2dKT2604%2d3PehR3OUXxlh" +
               "&port=6881&ip=" + destination() + "&uploaded=118263204&downloaded=0&left=0" +
               "&compact=1&event=started&numwant=0";
    }

    /**
     * <p>Builds nothing - every label under test is a static of {@link EepGet} and its
     * URL is passed in as an argument.
     */
    public EepGetUrlLabelTest() {}

    /** <p>The host leads the row: no scheme, no path, and a port kept when named. */
    @Test
    public void hostLabelIsTheHostAlone() {
        assertEquals("sigmatracker.i2p", EepGet.hostLabel(announce()));
        assertEquals("127.0.0.1:7657", EepGet.hostLabel("http://127.0.0.1:7657/config"));
        assertEquals("plain.example", EepGet.hostLabel("https://plain.example/path"));
        assertEquals("plain.example", EepGet.hostLabel("plain.example/path"));
    }

    /**
     * <p>A base64 destination in the query never reaches the host, and a base32 host
     * keeps only the ends of its hash - the same form every other label in the router
     * uses for one destination.
     */
    @Test
    public void hostLabelShortensABase32HostAndDropsCredentials() {
        String b32 = "tc73n4kiblgqb7pb73twqvd355b333k5j3d3d3d3d3d3d3d3d3dq.b32.i2p";
        assertEquals("tc73n4ki...peyzrqwv5guq.b32.i2p".replace("peyzrqwv5guq",
                                                              b32.substring(40, 52)),
                     EepGet.hostLabel("http://" + b32 + "/news.su3"));
        assertEquals("proxy.example", EepGet.hostLabel("http://user:password@proxy.example/path"));
        assertFalse("a password in a host label: " + EepGet.hostLabel("http://u:pw@proxy.example/x"),
                    EepGet.hostLabel("http://user:password@proxy.example/path").contains("password"));
    }

    /** <p>The path segment is the path alone - the host is already on the first line. */
    @Test
    public void pathLabelIsThePathAlone() {
        assertEquals("/graphs/cats.txt", EepGet.pathLabel("http://notbob.i2p/graphs/cats.txt"));
        assertEquals("/", EepGet.pathLabel("http://plain.example"));
        assertEquals("/", EepGet.pathLabel("http://plain.example/"));
    }

    /**
     * <p>The measured announce: the path segment fits one log line, the destination
     * keeps its ends so one announce can be told from another, and every parameter
     * name that fits is still there.
     */
    @Test
    public void announcePathFitsOneLine() {
        String path = EepGet.pathLabel(announce());
        assertTrue("line runs " + path.length() + " chars: " + path, path.length() <= MAX_LINE);
        assertTrue(path, path.startsWith("/a?info_hash=hidden&"));
        assertTrue("our own destination is replaced where it stands: " + path,
                   path.contains("ip=hidden"));
        assertFalse("the whole destination is on the row: " + path, path.contains(destination()));
        assertTrue("a dropped query says so: " + path, path.endsWith("&..."));
        // the parameters that fit are kept whole, in the order they were sent
        assertTrue(path, path.contains("port=6881"));
        assertTrue(path, path.contains("peer_id=%2dKT260...R3OUXxlh"));
    }

    /**
     * <p>A short query is left alone - the shortening is for text too long to read,
     * not for every parameter.
     */
    @Test
    public void aShortQueryIsLeftAlone() {
        assertEquals("/scrape?action=download&x=1",
                     EepGet.pathLabel("http://proxy.example/scrape?action=download&x=1"));
        assertEquals("/path", EepGet.pathLabel("http://plain.example/path"));
    }

    /**
     * <p>A parameter is dropped whole: no line ends in the middle of a value, so a
     * reader never sees a figure that is neither the real value nor marked as cut.
     */
    @Test
    public void parametersAreDroppedAtTheirBoundaries() {
        StringBuilder url = new StringBuilder("http://x.example/a?");
        for (int i = 0; i < 40; i++) {
            url.append("p").append(i).append("=1&");
        }
        String path = EepGet.pathLabel(url.toString());
        assertTrue("line runs " + path.length() + " chars: " + path, path.length() <= MAX_LINE);
        assertTrue(path, path.endsWith("&..."));
        // whatever the last kept parameter is, it is complete - the label does not
        // stop halfway through a name or a value
        String kept = path.substring(0, path.length() - "&...".length());
        String last = kept.substring(kept.lastIndexOf('&') + 1);
        assertTrue("cut mid-parameter: " + path, last.matches("p\\d+=1"));
    }

    /**
     * <p>The whole label - host and path together, the form the rows that name no host
     * of their own print - stays inside the log page for the same announce.
     */
    @Test
    public void wholeLabelFitsTheLogPage() {
        String label = EepGet.urlLabel(announce());
        assertTrue("line runs " + label.length() + " chars: " + label, label.length() <= MAX_LINE);
        assertTrue(label, label.startsWith("sigmatracker.i2p/a?"));
        assertFalse(label, label.contains("http://"));
    }

    /**
     * <p>The host and the query share one line in the whole-label form, so the query gets
     * what is left of the page after the host. The budget was the whole page whatever stood
     * in front of it: a 16-character host and a 96-character query came to 106 characters
     * on a live router's announce, and a base32 host is longer still.
     */
    @Test
    public void aLongHostDoesNotPushTheLabelOffThePage() {
        StringBuilder host = new StringBuilder();
        while (host.length() < 52) {
            host.append("abcdefghijklmnopqrstuvwxyz234567");
        }
        String query = announce().substring(announce().indexOf('?') + 1);
        String label = EepGet.urlLabel("http://" + host + ".b32.i2p/a?" + query);
        assertTrue("line runs " + label.length() + " chars: " + label, label.length() <= MAX_LINE);
        assertTrue("the query is still named: " + label, label.contains("info_hash=hidden"));
    }

    /**
     * <p>A URL with no query and no path still produces both halves, so a row never
     * prints an empty segment.
     */
    @Test
    public void noSegmentIsEverEmpty() {
        assertEquals("plain.example", EepGet.hostLabel("plain.example"));
        assertEquals("/", EepGet.pathLabel("plain.example"));
        assertEquals("plain.example", EepGet.urlLabel("plain.example"));
    }

    /**
     * <p>The path label is measured as it is emitted, not as the text alone. The row writes
     * it under a five-character {@code URL: } label, and when the segment does not fit the
     * head's line it starts a continuation line that carries a {@code * } prefix of its own.
     * The budget counted the label and not the prefix, so a tracker announce that filled the
     * budget landed at 102 columns. 16 of the 33 over-long continuation lines in one 78-minute
     * window read exactly that way, every one of them a tracker announce.
     */
    @Test
    public void theUrlSegmentFitsTheColumnWithItsLabel() {
        String[] urls = {"http://tracker.i2p" + announce(),
                         "http://opentracker.bt.i2p/a?" + announce().substring(announce().indexOf('?') + 1),
                         "http://sigmatracker.i2p/announce?" + announce().substring(announce().indexOf('?') + 1)};
        for (String url : urls) {
            // what the row actually writes: the continuation prefix, then the label
            String line = "* URL: " + EepGet.pathLabel(url);
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        // Parameters are dropped whole, so where the label stops depends on the width of
        // the values. One announce lands exactly on the budget and renders at 102; the
        // next one up lands short of it and looks fine, so a single fixture proves
        // nothing. Every width has to fit.
        for (int width = 1; width <= 20; width++) {
            StringBuilder value = new StringBuilder();
            for (int i = 0; i < width; i++) {
                value.append('7');
            }
            String url = "http://sigmatracker.i2p/a?info_hash=hidden&peer_id=" +
                         "%2dKT2604%2d3PehR3OUXxlh&port=6881&ip=" + destination() +
                         "&uploaded=" + value + "&downloaded=0&left=0&compact=1";
            String line = "* URL: " + EepGet.pathLabel(url);
            assertTrue("width " + width + " line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The whole-label form rides a {@code Request: } line the same way, so its budget is
     * that label's, not the shorter {@code URL: } one - the host and the query share the line
     * and the prefix is nine characters, not five.
     */
    @Test
    public void theWholeRequestLineFitsTheColumnWithItsLabel() {
        String line = "* Request: " + EepGet.urlLabel(announce());
        assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        StringBuilder host = new StringBuilder();
        while (host.length() < 52) {
            host.append("abcdefghijklmnopqrstuvwxyz234567");
        }
        String b32 = "* Request: " +
                     EepGet.urlLabel("http://" + host + ".b32.i2p/a?" +
                                     announce().substring(announce().indexOf('?') + 1));
        assertTrue("line runs " + b32.length() + " chars: " + b32, b32.length() <= MAX_LINE);
    }

    /**
     * <p>The whole row, not just the URL segment. The live failure was a tracker announce -
     * a reason of 45 characters, a base32 host and a path whose query carries our own
     * destination - and its URL line ran to 105 characters, one of 150 such rows among the
     * 1,047 over-long rows in one 592-minute window. Every line of the packed row stays
     * inside the column whatever the host and the path do.
     */
    @Test
    public void theWholeFailureRowStaysInsideTheColumn() {
        String row = EepGet.failureRow("Connection failed: No LeaseSet for destination",
                                       announce(), 5, 5, 0);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue(row, row.startsWith("[Eepget] Fetch failed for sigmatracker.i2p -> " +
                                       "Connection failed: No LeaseSet"));
        assertFalse("the host is a segment of its own: " + row, row.contains("Host:"));
        assertTrue(row, row.contains("Attempts: 5 * Without data: 5"));
        assertEquals("the finding, then the URL with its counts on one line: " + row,
                     2, row.split("\n").length);
    }

    /**
     * <p>The measured tracker failure the packing was rebuilt for: a public tracker
     * timing out after three attempts, its announce query carrying the peer id. The row
     * used to spend a third line on "Without data: 3", because the URL segment was cut to
     * a whole-line budget that left no columns for the counts; the URL now gives up what
     * the breakdown needs and the row is the finding and one line of numbers.
     */
    @Test
    public void theTrackerRowKeepsItsCountsOnTheUrlLine() {
        String url = "http://opentracker-public.i2p/announce?info_hash=%01%02%03&peer_id=" +
                     "%2dDE2200%2d0123456789abcdef&port=6881&ip=hidden&numwant=20&key=abcd";
        String row = EepGet.failureRow("Connection timed out", url, 3, 3, 0);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the URL and the counts: " + row, 2, lines.length);
        assertTrue(row, lines[1].contains("Attempts: 3 * Without data: 3"));
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The host leads the finding, not a segment beside it. The measured rows spent a
     * {@code Host: } label pointing at the subject of the row: 63 of them in one 78-minute
     * window named sigmatracker.i2p twice over, once after "Fetch failed for" would have
     * said it and once under its own key.
     */
    @Test
    public void theHostLeadsTheFailureRow() {
        String row = EepGet.failureRow("Not Found", "http://sigmatracker.i2p/a?info_hash=hidden",
                                       2, 2, 404);
        assertTrue(row, row.startsWith("[Eepget] Fetch failed for sigmatracker.i2p -> Not Found"));
        assertFalse("a Host: segment repeating the head: " + row, row.contains("Host:"));
    }

    /**
     * <p>A host too long to fit in front of the reason goes back to being a segment rather
     * than pushing the finding off the row, and an HTTP status is a segment of its own -
     * never a bare number glued to the reason. A base32 eepsite host and a long streaming
     * reason is the pair that does it: 60 characters of host in front of 44 of reason.
     */
    @Test
    public void aLongHostMovesDownTheRowNotOffIt() {
        String b32 = "tc73n4kiblgqb7pb73twqvd355b333k5j3d3d3d3d3d3d3d3d3dq.b32.i2p";
        String url = "http://" + b32 + "/news.su3";
        String row = EepGet.failureRow("Connection failed: No LeaseSet for destination",
                                       url, 1, 1, 503);
        assertTrue(row, row.startsWith("[Eepget] Fetch failed -> Connection failed: No LeaseSet"));
        assertTrue("the long host is nowhere: " + row,
                   row.contains("Host: " + EepGet.hostLabel(url)));
        assertTrue(row, row.contains("Status: 503"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A fetch that never completed an attempt says so in words - the row must not read
     * as a failure reason the router never had.
     */
    @Test
    public void noCompletedAttemptSaysSo() {
        String row = EepGet.failureRow(null, announce(), 0, 0, 0);
        assertTrue(row, row.contains("-> No attempt completed"));
        assertFalse(row, row.contains("Status:"));
    }
}
