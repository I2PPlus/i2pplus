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

    /** <p>A client's full base32 address, as the socket hands it over. */
    private static final String CLIENT = "abcdefghijklmnopqrstuvwxyz234567abcdefghi";

    /**
     * <p>One line, naming the request, the tunnel it arrived on and the client that
     * asked for it.
     */
    @Test
    public void oneLineNamesTheRequestTheTunnelAndTheClient() {
        String request = "GET /index.html HTTP/1.1";
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        assertEquals("[HTTPServer] Forwarding the request from [abcdefgh] ->" +
                     " Handing it to the backend" +
                     "\n* Request: " + request + " * Tunnel: " + TUNNEL, line);
        assertEquals(2, line.split("\n").length);
    }

    /**
     * <p>The tunnel is not the client: a server tunnel carries every visitor, so a
     * row naming only the tunnel cannot say who asked. The sender is the eight
     * characters of base32 the console linkifier turns into a link.
     */
    @Test
    public void theClientIsNamedInTheLinkifierForm() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", CLIENT);
        assertTrue(line, line.contains(" from [abcdefgh] ->"));
        String from = I2PTunnelHTTPServer.clientFrom(CLIENT);
        String prefix = from.substring(" from [".length(), from.length() - 1);
        assertEquals("client prefix is 8 characters", 8, prefix.length());
    }

    /** <p>No client known: the row says nothing about the sender rather than a blank.</p> */
    @Test
    public void anUnknownClientIsNotNamed() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", null);
        assertFalse(line, line.contains("from ["));
        assertEquals("", I2PTunnelHTTPServer.clientFrom(""));
    }

    /**
     * <p>The header block is not part of the info line - it is debug detail, and
     * duplicating it at info is what made every request cost several lines.
     */
    @Test
    public void theHeadersAreNotPartOfTheLine() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET /a HTTP/1.1", CLIENT);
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
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "POST /p HTTP/1.1", CLIENT);
        assertEquals(1, line.split("ZzzOT", -1).length - 1);
        assertTrue(line, line.endsWith("* Tunnel: " + TUNNEL));
    }

    /**
     * <p>A HEAD request is reported like any other - the old info arm skipped
     * anything whose command contained "head", so a HEAD left no record at all.
     */
    @Test
    public void aHeadRequestIsReportedLikeAnyOther() {
        String request = "HEAD /health HTTP/1.1";
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, request, CLIENT);
        assertTrue(line, line.contains("* Request: " + request));
    }

    /**
     * <p>The brackets on the line are only the ones around the destination prefixes -
     * the form the console linkifier turns into a link.
     */
    @Test
    public void onlyTheAddressesAreBracketed() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET / HTTP/1.1", CLIENT);
        // the leading [HTTPServer] tag, the client, and the tunnel's own address
        assertEquals(3, line.length() - line.replace("[", "").length());
        assertEquals(8, TUNNEL.length() - TUNNEL.indexOf('[') - 2);
        assertFalse(line, line.contains("[HTTPServer] ["));
    }

    /**
     * <p>The arrow points at words, not at a value: the outcome of the request is
     * stated before the measurements follow it.
     */
    @Test
    public void theArrowPointsAtWords() {
        String line = I2PTunnelHTTPServer.requestLine(TUNNEL, "GET / HTTP/1.1", CLIENT);
        assertTrue(line, line.contains("-> Handing it to the backend\n* Request:"));
        assertFalse(line, line.endsWith("->"));
    }
}
