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
 * @since 0.9.72+
 */
public class I2PTunnelHTTPServerRequestLineTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * tunnel or socket is needed.
     */
    public I2PTunnelHTTPServerRequestLineTest() {
    }

    /** <p>The tunnel label, as the server builds it: nickname then bracketed address. */
    private static final String TUNNEL = "ZzzOT [by7luzwh]";

    /**
     * <p>One line, naming the request and the tunnel it arrived on.
     */
    @Test
    public void oneLineNamesTheRequestAndTheTunnel() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /index.html HTTP/1.1");
        assertEquals("[HTTPServer] Forwarding the request -> Handing it to the backend" +
                     " * Request: GET /index.html HTTP/1.1 * Tunnel: ZzzOT [by7luzwh]", line);
        assertEquals(1, line.split("\n").length);
    }

    /**
     * <p>The header block is not part of the info line - it is debug detail, and
     * duplicating it at info is what made every request cost several lines.
     */
    @Test
    public void theHeadersAreNotPartOfTheLine() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1");
        assertFalse(line, line.contains("User-Agent"));
        assertFalse(line, line.contains("X-I2P-DestB32"));
        assertFalse(line, line.contains("Accept-Encoding"));
    }

    /**
     * <p>The tunnel is named once. The old line put the label in the head and then
     * again after the arrow.
     */
    @Test
    public void theTunnelIsNamedOnce() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "POST /p HTTP/1.1");
        assertEquals(1, line.split("ZzzOT", -1).length - 1);
        assertTrue(line, line.endsWith("* Tunnel: " + TUNNEL));
    }

    /**
     * <p>A HEAD request is reported like any other - the old info arm skipped
     * anything whose command contained "head", so a HEAD left no record at all.
     */
    @Test
    public void aHeadRequestIsReportedLikeAnyOther() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "HEAD /health HTTP/1.1");
        assertTrue(line, line.contains("* Request: HEAD /health HTTP/1.1"));
    }

    /**
     * <p>The brackets on the line are only the ones around the destination prefix -
     * the form the console linkifier turns into a link.
     */
    @Test
    public void onlyTheAddressIsBracketed() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET / HTTP/1.1");
        // the only brackets are the leading [HTTPServer] tag and the address
        assertEquals(2, line.length() - line.replace("[", "").length());
        assertEquals(8, TUNNEL.length() - TUNNEL.indexOf('[') - 2);
        assertFalse(line, line.contains("[HTTPServer] ["));
    }

    /**
     * <p>The arrow points at words, not at a value: the outcome of the request is
     * stated before the measurements follow it.
     */
    @Test
    public void theArrowPointsAtWords() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET / HTTP/1.1");
        assertTrue(line, line.contains("-> Handing it to the backend * Request:"));
        assertFalse(line, line.endsWith("->"));
    }
}
