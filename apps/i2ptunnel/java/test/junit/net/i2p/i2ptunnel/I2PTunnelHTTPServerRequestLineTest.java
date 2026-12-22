package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the HTTP server log carries about a request it forwards.
 *
 * <p>At info the server dumped the whole request header block for every request
 * - three or four lines each, 2,132 records in an 18-minute ring - the same text
 * debug already carried. The tunnel was named twice in the head line, and the
 * request itself sat below it inside the dump, so the one thing an operator
 * wants was the hardest thing to find.
 *
 * <p>The request line is cut to the row's budget because the traffic that makes
 * this row the busiest one in the log is a BitTorrent tracker announce: 11,198 of
 * them in one 20-minute ring on a live router, each carrying a query of 700 to
 * 1,100 characters, because the {@code ip=} parameter repeats a 350-character
 * encoded address three times over.
 *
 * @since 0.9.72+
 */
public class I2PTunnelHTTPServerRequestLineTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * tunnel or socket is needed.
     */
    public I2PTunnelHTTPServerRequestLineTest() {
    }

    /** <p>The tunnel label, as the server builds it: nickname then bracketed address. */
    private static final String TUNNEL = "ZzzOT [by7luzwh]";

    /** <p>A client's full base32 address, as the socket hands it over. */
    private static final String CLIENT = "abcdefghijklmnopqrstuvwxyz234567abcdefghi";

    /** <p>An announce query long enough to run the row over the house limit. */
    private static final String ANNOUNCE_QUERY =
            "compact=1&downloaded=35184587040&info_hash=%7c%10%57%41%4d%6d%15%98%61%66" +
            "%84%68%5c%af%19%c5%a1%65%83%d1&ip=" +
            repeat("EsoB44B~sGSriLX8k-i14pf6MMEyen-8eT~6xp85", 12) +
            ".i2p&left=0&numwant=0&peer_id=-I2PD-kfLUAsDpG1hCjd&port=6881" +
            "&uploaded=1091911680";

    /**
     * <p>Repeats a fragment, so a fixture can carry a query as long as the one the
     * live router logged without the file carrying it three times over.
     *
     * @param fragment the text to repeat
     * @param times how many times to repeat it
     * @return the fragment joined, {@code fragment.length() * times} characters
     */
    private static String repeat(String fragment, int times) {
        StringBuilder buf = new StringBuilder(fragment.length() * times);
        for (int i = 0; i < times; i++) {
            buf.append(fragment);
        }
        return buf.toString();
    }

    /**
     * <p>Two lines: the head names the client and the tunnel the request is handed
     * to, the second line what was asked for.
     */
    @Test
    public void oneRowNamesTheRequestTheTunnelAndTheClient() {
        String request = "GET /index.html HTTP/1.1";
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        assertEquals("[HTTPServer] Forwarding the request from [abcdefgh] to " + TUNNEL +
                     "\n* Request: " + request, row);
        assertEquals(2, row.split("\n").length);
    }

    /**
     * <p>The tunnel is not the client: a server tunnel carries every visitor, so a
     * row naming only the tunnel cannot say who asked. The sender is the eight
     * characters of base32 the console linkifier turns into a link.
     */
    @Test
    public void theClientIsNamedInTheLinkifierForm() {
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", CLIENT);
        assertTrue(row, row.contains(" from [abcdefgh] to "));
        String from = I2PTunnelHTTPServer.clientFrom(CLIENT);
        String prefix = from.substring(" from [".length(), from.length() - 1);
        assertEquals("client prefix is 8 characters", 8, prefix.length());
    }

    /** <p>No client known: the row says nothing about the sender rather than a blank.</p> */
    @Test
    public void anUnknownClientIsNotNamed() {
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", null);
        assertFalse(row, row.contains("from ["));
        assertEquals("", I2PTunnelHTTPServer.clientFrom(""));
    }

    /**
     * <p>The header block is not part of the info row - it is debug detail, and
     * duplicating it at info is what made every request cost several lines.
     */
    @Test
    public void theHeadersAreNotPartOfTheRow() {
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", CLIENT);
        assertFalse(row, row.contains("User-Agent"));
        assertFalse(row, row.contains("X-I2P-DestB32"));
        assertFalse(row, row.contains("Accept-Encoding"));
    }

    /** <p>The tunnel is named once, as the destination of the forwarding.</p> */
    @Test
    public void theTunnelIsNamedOnce() {
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, "POST /p HTTP/1.1", CLIENT);
        assertEquals(1, row.split("ZzzOT", -1).length - 1);
        assertTrue(row, row.split("\n")[0].endsWith("to " + TUNNEL));
    }

    /**
     * <p>A HEAD request is reported like any other - the old info arm skipped
     * anything whose command contained "head", so a HEAD left no record at all.
     */
    @Test
    public void aHeadRequestIsReportedLikeAnyOther() {
        String request = "HEAD /health HTTP/1.1";
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        assertTrue(row, row.contains("* Request: " + request));
    }

    /**
     * <p>The brackets on the row are only the ones around the destination prefixes -
     * the form the console linkifier turns into a link.
     */
    @Test
    public void onlyTheAddressesAreBracketed() {
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET / HTTP/1.1", CLIENT);
        // the leading [HTTPServer] tag, the client, and the tunnel's own address
        assertEquals(3, row.length() - row.replace("[", "").length());
        assertEquals(8, TUNNEL.length() - TUNNEL.indexOf('[') - 2);
        assertFalse(row, row.contains("[HTTPServer] ["));
    }

    /**
     * <p>A request that fits the budget is written whole, protocol version and all:
     * the cut is only for the requests that would not fit the row.
     */
    @Test
    public void aRequestThatFitsIsNotCut() {
        String request = "GET /index.html HTTP/1.1";
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        assertEquals(request, row.substring(row.indexOf("* Request: ") + 11));
        assertFalse(row, row.contains("..."));
    }

    /**
     * <p>The measured case: an announce whose query runs to 700 characters made the
     * row 1,116 characters long, three times the house limit for one emitted line.
     * Every line of the row stays inside the limit.
     */
    @Test
    public void anAnnounceIsCutToTheRowLimit() {
        String request = "GET /a?" + ANNOUNCE_QUERY + " HTTP/1.1";
        assertTrue("fixture is shorter than the live announce", request.length() > 600);
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        for (String line : row.split("\n")) {
            assertTrue("line over the limit (" + line.length() + "): " + line,
                       line.length() <= I2PTunnelHTTPServer.REQUEST_ROW_CHARS);
        }
        assertTrue(row, row.endsWith("..."));
    }

    /**
     * <p>What survives the cut is the parameter that names the transfer, not the
     * first few parameters the client happened to send. The announce above puts
     * {@code compact=} and {@code downloaded=} first and the hash third; the row
     * leads with the hash.
     */
    @Test
    public void theCutKeepsTheTransferIdentity() {
        String request = "GET /a?" + ANNOUNCE_QUERY + " HTTP/1.1";
        String row = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        String preview = row.substring(row.indexOf("* Request: ") + 11);
        assertTrue(preview, preview.startsWith("GET /a?info_hash=%7c%10%57%41"));
        assertFalse("the encoded ip= address survives the cut: " + preview,
                    preview.contains("EsoB44B"));
    }

    /** <p>The identity parameter is moved to the front of a cut query.</p> */
    @Test
    public void theIdentityParamIsMovedToFront() {
        assertEquals("info_hash=%ab%cd",
                     I2PTunnelHTTPServer.identityFirst(
                             "compact=1&info_hash=%ab%cd&numwant=20"));
    }

    /**
     * <p>A query with no identity parameter is left in the client's own order for
     * the caller to cut, rather than reordered on a guess about which parameter
     * matters.
     */
    @Test
    public void aQueryWithoutAnIdentityParamIsLeftAlone() {
        assertEquals("q=i2p&start=20",
                     I2PTunnelHTTPServer.identityFirst("q=i2p&start=20"));
    }

    /**
     * <p>A request with no query at all is cut after the path, and the ellipsis
     * says so: the row never drops text silently.
     */
    @Test
    public void aLongPathIsCutWithTheEllipsis() {
        StringBuilder path = new StringBuilder("GET /");
        while (path.length() < 120) {
            path.append("segment/");
        }
        String preview = I2PTunnelHTTPServer.requestPreview(path + " HTTP/1.1", 40);
        assertEquals(40, preview.length());
        assertTrue(preview, preview.startsWith("GET /segment/segment/"));
        assertTrue(preview, preview.endsWith("..."));
    }

    /**
     * <p>The protocol version is the one part of a short request line that carries
     * no information, so a cut line drops it whole rather than cutting the target
     * to pay for it.
     */
    @Test
    public void aCutLineDropsTheProtocolVersion() {
        String preview = I2PTunnelHTTPServer.requestPreview(
                "GET /a?x=" + repeat("y", 60) + " HTTP/1.1", 30);
        assertEquals(30, preview.length());
        assertFalse(preview, preview.contains("HTTP"));
    }
}
