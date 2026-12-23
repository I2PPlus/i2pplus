package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * <p>Tests what a server tunnel tells its client about persistence. The backend's
 * Connection header describes the backend hop, which the tunnel closes after
 * every request on purpose; forwarded across the I2P hop it reads as the tunnel's
 * own verdict, and a client that believes it opens a fresh stream per asset.
 * These pin the strip, the framing rule that decides whether a second request can
 * follow the first answer, and the close that is written back when it cannot.
 *
 * @since 0.9.72+
 */
public class ServerResponseHopByHopTest {

    /**
     * <p>Runs the framing and hop-by-hop helpers; the fixtures are per test.
     */
    public ServerResponseHopByHopTest() {}

    /**
     * <p>Header multimap from alternating name and value strings.
     *
     * @param pairs name, value, name, value, ...
     * @return a mutable multimap holding them in order
     */
    private static Map<String, List<String>> headers(String... pairs) {
        Map<String, List<String>> map = new HashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.computeIfAbsent(pairs[i], k -> new ArrayList<>()).add(pairs[i + 1]);
        }
        return map;
    }

    /**
     * <p>The first value of a header, or null when the map carries none.
     *
     * @param headers the multimap to read
     * @param name the header name
     * @return the value, or null
     */
    private static String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    /**
     * <p>A backend that closes its own connection says nothing about the I2P hop,
     * so with a Content-Length marking the body the connection stays open and no
     * Connection header reaches the client at all.
     */
    @Test
    public void testBackendCloseIsNotForwardedWhenTheBodyIsMarked() {
        Map<String, List<String>> h = headers("Connection", "close", "Content-Length", "5");
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(h, true, 200, false));
        assertNull(first(h, "Connection"));
    }

    /** <p>A chunked body marks its own end, so the connection outlives it. */
    @Test
    public void testChunkedBodyKeepsTheConnection() {
        Map<String, List<String>> h = headers("Transfer-Encoding", "chunked");
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(h, true, 200, false));
        assertNull(first(h, "Connection"));
    }

    /**
     * <p>Neither a length nor a chunked transfer marks where the body stops, so a
     * second request would be indistinguishable from the first answer's tail: the
     * connection ends here and the client is told, not left to find the close.
     */
    @Test
    public void testUnmarkedBodyEndsTheConnection() {
        Map<String, List<String>> h = headers("Content-Type", "text/html");
        assertTrue(I2PTunnelHTTPServer.applyHopByHop(h, true, 200, false));
        assertEquals("close", first(h, "Connection"));
    }

    /**
     * <p>Both framings at once are as ambiguous as neither: the chunked decoder
     * stops at a different byte than the counter does, and the next request's
     * first line is where they disagree.
     */
    @Test
    public void testBothFramingsEndTheConnection() {
        Map<String, List<String>> h = headers("Transfer-Encoding", "chunked", "Content-Length", "12");
        assertTrue(I2PTunnelHTTPServer.applyHopByHop(h, true, 200, false));
        assertEquals("close", first(h, "Connection"));
    }

    /** <p>A client that asked to close is honoured even when the body is framed. */
    @Test
    public void testClientCloseIsHonoured() {
        Map<String, List<String>> h = headers("Content-Length", "5");
        assertTrue(I2PTunnelHTTPServer.applyHopByHop(h, false, 200, false));
        assertEquals("close", first(h, "Connection"));
    }

    /**
     * <p>A response with no body has nothing whose end needs marking, so 1xx, 204
     * and 304 keep the connection, and so does the empty answer to a HEAD even
     * though it carries the GET's Content-Length.
     */
    @Test
    public void testBodylessResponsesKeepTheConnection() {
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(headers("Content-Type", "text/html"), true, 204, false));
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(headers("Content-Type", "text/html"), true, 304, false));
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(headers("Content-Type", "text/html"), true, 100, false));
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(headers("Content-Length", "9192"), true, 200, true));
    }

    /** <p>The non-standard twin of the same hop-by-hop header goes too. */
    @Test
    public void testProxyConnectionIsDropped() {
        Map<String, List<String>> h = headers("Proxy-Connection", "keep-alive", "Content-Length", "5");
        assertFalse(I2PTunnelHTTPServer.applyHopByHop(h, true, 200, false));
        assertNull(first(h, "Proxy-Connection"));
        assertNull(first(h, "Connection"));
    }

    /**
     * <p>The header reader canonicalises the names it knows and passes the rest
     * through as written, so the strip has to catch a backend that wrote the name
     * in some other case.
     */
    @Test
    public void testRemoveHeaderIgnoresCase() {
        Map<String, List<String>> h = headers("connection", "close", "CONNECTION", "keep-alive");
        I2PTunnelHTTPServer.removeHeader(h, "Connection");
        assertTrue(h.isEmpty());
    }

    /** <p>A Content-Length that is not a number counts nothing, so it marks nothing. */
    @Test
    public void testUnparseableContentLengthMarksNothing() {
        assertFalse(I2PTunnelHTTPServer.bodyEndIsMarked(headers("Content-Length", "5, 12"), 200, false));
        assertTrue(I2PTunnelHTTPServer.bodyEndIsMarked(headers("Content-Length", "0"), 200, false));
    }

    /**
     * <p>The status code comes out of the response line, and a line without one
     * is 0 rather than an exception, so an unparseable status never keeps a
     * connection open on a false reading of 1xx.
     */
    @Test
    public void testStatusCodeParsesOrFallsBack() {
        assertEquals(200, I2PTunnelHTTPServer.statusCode("HTTP/1.1 200 OK"));
        assertEquals(404, I2PTunnelHTTPServer.statusCode("HTTP/1.1 404 Not Found"));
        assertEquals(0, I2PTunnelHTTPServer.statusCode("HTTP/1.1"));
        assertEquals(0, I2PTunnelHTTPServer.statusCode("HTTP/1.1 abc Bad"));
        assertEquals(0, I2PTunnelHTTPServer.statusCode(""));
    }

    /**
     * <p>An unparseable status is not a 1xx, so an unframed body still ends the
     * connection instead of being read as a bodyless response.
     */
    @Test
    public void testUnknownStatusDoesNotExcuseUnframedBody() {
        assertTrue(I2PTunnelHTTPServer.applyHopByHop(headers("Content-Type", "text/html"), true, 0, false));
    }

    /** <p>Chunked spelled with mixed case is still chunked. */
    @Test
    public void testChunkedIsMatchedCaseInsensitively() {
        Map<String, List<String>> h = headers("Transfer-Encoding", "Chunked");
        assertTrue(I2PTunnelHTTPServer.bodyEndIsMarked(h, 200, false));
    }
}
