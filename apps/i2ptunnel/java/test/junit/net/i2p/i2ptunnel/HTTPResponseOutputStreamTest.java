package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.i2ptunnel.util.LimitOutputStream.DoneCallback;

/**
 * <p>Tests the header parsing, keepalive, and compression decisions of
 * HTTPResponseOutputStream, exercising the writeHeader() helpers.
 *
 * @since 0.9.70+
 */
public class HTTPResponseOutputStreamTest {

    private static final String RESPONSE_LINE = "HTTP/1.1 200 OK\r\n";
    private static final String CONNECTION_CLOSE = "Connection: close\r\n";

    /**
     * <p>Plain stream, no keepalive.
     *
     * @param baos the buffer the filtered response is written to
     * @return a stream with keepalive disallowed in both directions and no done callback
     */
    private static HTTPResponseOutputStream newPlain(ByteArrayOutputStream baos) {
        return new HTTPResponseOutputStream(baos);
    }

    /**
     * <p>Keepalive-enabled stream with a counting callback.
     *
     * @param baos the buffer the filtered response is written to
     * @param done incremented by the done callback when the response stream completes
     * @return a stream allowing keepalive in and out, for a response that carries a body
     */
    private static HTTPResponseOutputStream newKeepAlive(ByteArrayOutputStream baos, AtomicInteger done) {
        return new HTTPResponseOutputStream(baos, true, true, false, new DoneCallback() {
            public void streamDone() {
                done.incrementAndGet();
            }
        });
    }

    @Test
    public void testPlainConnectionClose() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 5\r\n\r\nhello").getBytes());
        assertEquals(RESPONSE_LINE + "Content-Length: 5\r\n" + CONNECTION_CLOSE + "\r\nhello", baos.toString());
        assertFalse(out.getKeepAliveIn());
        assertFalse(out.getKeepAliveOut());
    }

    @Test
    public void testKeepAliveWithContentLength() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Content-Length: 5\r\n\r\n").getBytes());
        assertEquals(0, done.get());
        out.write("ab".getBytes());
        out.write("cde".getBytes());
        assertEquals(RESPONSE_LINE + "Content-Length: 5\r\n\r\nabcde", baos.toString());
        assertEquals(1, done.get());
        assertTrue(out.getKeepAliveIn());
        assertTrue(out.getKeepAliveOut());
    }

    @Test
    public void testNoLengthDisablesKeepAlive() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "\r\n").getBytes());
        assertEquals(RESPONSE_LINE + CONNECTION_CLOSE + "\r\n", baos.toString());
        assertFalse(out.getKeepAliveIn());
        assertFalse(out.getKeepAliveOut());
        assertEquals(0, done.get());
    }

    @Test
    public void testBodyReceivedTracksAfterHeaders() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        assertFalse(out.getHeaderWritten());
        assertEquals(0, out.getBodyReceived());
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\n").getBytes());
        assertTrue(out.getHeaderWritten());
        assertEquals(10, out.getDataExpected());
        assertEquals(0, out.getBodyReceived());
        out.write("hello".getBytes());
        out.write("world!".getBytes(), 0, 5);
        assertEquals(10, out.getBodyReceived());
        assertFalse(out.canRangeResume()); // complete
    }

    @Test
    public void testCanRangeResumeWhenPartial() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        assertTrue(out.getHeaderWritten());
        assertEquals(10, out.getDataExpected());
        assertEquals(3, out.getBodyReceived());
        assertTrue(out.canRangeResume());
    }

    @Test
    public void testNoRangeResumeWithoutContentLength() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "\r\nxy").getBytes());
        assertFalse(out.canRangeResume());
    }

    @Test
    public void testPrepareBodyResumeSwallowsSecondHeaders() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        assertEquals(3, out.getBodyReceived());
        // Plain stream inserts Connection: close after the first response headers.
        String first = RESPONSE_LINE + "Content-Length: 10\r\n" + CONNECTION_CLOSE + "\r\nabc";
        out.prepareBodyResume();
        assertFalse(out.getHeaderWritten());
        // Second response: 206 with remaining length — must not hit the browser.
        out.write("HTTP/1.1 206 Partial Content\r\nContent-Length: 7\r\n\r\ndefghij".getBytes());
        String s = baos.toString();
        assertTrue(s.startsWith(first));
        assertFalse(s.contains("206 Partial"));
        assertFalse(s.contains("Content-Length: 7"));
        assertEquals(first + "defghij", s);
        // Original content-length preserved; body counts first + second.
        assertEquals(10, out.getDataExpected());
        assertEquals(10, out.getBodyReceived());
        assertFalse(out.canRangeResume());
    }

    @Test
    public void testPrepareBodyResumeSkipsDuplicatedPrefixOn200() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        out.prepareBodyResume();
        // Server ignored Range and re-sent the full body (10 bytes, CL matches).
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabcdefghij".getBytes());
        String s = baos.toString();
        // Second status/headers suppressed; only the first response line remains,
        // and the re-send's already-delivered prefix "abc" is dropped.
        String first = RESPONSE_LINE + "Content-Length: 10\r\n" + CONNECTION_CLOSE + "\r\nabc";
        assertTrue(s.startsWith(first));
        assertEquals(first + "defghij", s);
        assertEquals(1, countOccurrences(s, "HTTP/1.1"));
        assertEquals(10, out.getBodyReceived());
        assertFalse(out.canRangeResume());
    }

    /**
     * <p>Counts how many times a needle occurs in a haystack.
     *
     * @param haystack the response text to search
     * @param needle the substring to count; occurrences never overlap
     * @return the number of occurrences, 0 when the needle is absent
     */
    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + needle.length());
        }
        return n;
    }

    @Test
    public void testPrepareBodyResumeRejectsUnexpectedStatus() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        out.prepareBodyResume();
        try {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes());
            fail("Expected IOException on non-200/206 resume status");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("404"));
        }
    }

    /**
     * <p>A transient status on the Range attempt latches the fallback flag and
     * resets header-written state without disturbing delivered progress —
     * the preconditions for the non-Range re-request.
     *
     * @throws IOException if the initial response write or the resume preparation fails;
     *                     the 503 status error is caught and asserted in the body
     */
    @Test
    public void testTransientStatusLatchesResumeFailure() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        out.prepareBodyResume();
        try {
            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n".getBytes());
            fail("Expected IOException on transient resume status");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("503"));
        }
        assertTrue(out.isTransientResumeFailure());
        assertFalse(out.getHeaderWritten());
        assertFalse(out.canRangeResume());
        assertEquals(10, out.getDataExpected());
        assertEquals(3, out.getBodyReceived());
        // Nothing of the 503 response reached the browser.
        assertEquals(1, countOccurrences(baos.toString(), "HTTP/1.1"));
        // The loop observes-and-clears, then the next attempt re-prepares.
        assertTrue(out.isTransientResumeFailure());
        out.clearTransientResumeFailure();
        assertFalse(out.isTransientResumeFailure());
    }

    /**
     * <p>Full recovery after a transient failure: the loop re-prepares and
     * re-requests without Range; the fresh 200's already-delivered prefix is
     * dropped so the browser sees one contiguous body and one status line.
     *
     * @throws IOException if the initial response write or the resume preparation fails;
     *                     the 502 status error is caught and discarded in the body
     */
    @Test
    public void testNonRangeFallback200SkipsDeliveredPrefix() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Length: 10\r\n\r\nabc").getBytes());
        String first = RESPONSE_LINE + "Content-Length: 10\r\n" + CONNECTION_CLOSE + "\r\nabc";
        out.prepareBodyResume();
        try {
            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".getBytes());
            fail("Expected IOException on transient resume status");
        } catch (IOException expected) {
            // loop observes, refunds, switches to non-Range fallback
        }
        out.clearTransientResumeFailure();
        out.prepareBodyResume();
        assertFalse(out.getHeaderWritten());
        // Fresh full-entity response (no Range was sent): skip prefix "abc".
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabcdefghij".getBytes());
        String s = baos.toString();
        assertEquals(first + "defghij", s);
        assertEquals(1, countOccurrences(s, "HTTP/1.1"));
        assertFalse(s.contains("502"));
        assertEquals(10, out.getBodyReceived());
        assertEquals(10, out.getDataExpected());
        // Delivered everything: nothing left to resume.
        assertFalse(out.canRangeResume());
        assertTrue(out.getHeaderWritten());
    }

    @Test
    public void testChunkedKeepAlive() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Transfer-Encoding: chunked\r\n\r\n").getBytes());
        assertTrue(out.getKeepAliveIn());
        out.write("5\r\nhello\r\n0\r\n\r\n".getBytes());
        assertEquals(RESPONSE_LINE + "Transfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n", baos.toString());
        assertEquals(1, done.get());
    }

    @Test
    public void testHeadResponseCallbackImmediate() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = new HTTPResponseOutputStream(baos, true, true, true, new DoneCallback() {
            public void streamDone() {
                done.incrementAndGet();
            }
        });
        out.write((RESPONSE_LINE + "\r\n").getBytes());
        assertEquals(RESPONSE_LINE + "\r\n", baos.toString());
        assertEquals(1, done.get());
        assertTrue(out.getKeepAliveIn());
    }

    @Test
    public void testStatus204NoData() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write(("HTTP/1.1 204 No Content\r\n\r\n").getBytes());
        assertEquals(1, done.get());
        assertTrue(out.getKeepAliveIn());
    }

    @Test
    public void testHttp10DisablesKeepAlive() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write(("HTTP/1.0 200 OK\r\nContent-Length: 3\r\n\r\nabc").getBytes());
        assertEquals("HTTP/1.0 200 OK\r\nContent-Length: 3\r\n" + CONNECTION_CLOSE + "\r\nabc", baos.toString());
        assertFalse(out.getKeepAliveIn());
        assertFalse(out.getKeepAliveOut());
        assertEquals(0, done.get());
    }

    @Test
    public void testConnectionKeepAliveHeaderDropped() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Connection: keep-alive\r\nContent-Length: 3\r\n\r\nabc").getBytes());
        assertEquals(RESPONSE_LINE + "Content-Length: 3\r\n\r\nabc", baos.toString());
        // The header is stripped from what the browser sees, but it never described
        // the I2P stream, so that stream stays open for the next request - and with
        // it stays armed the byte count that tells the runner this response ended,
        // which is the only way the next one can be recognised on the same stream.
        assertTrue(out.getKeepAliveIn());
        assertTrue(out.getKeepAliveOut());
        assertEquals(1, done.get());
    }

    /**
     * <p>An origin Connection: close is that origin's verdict on its own hop. With
     * the body's end marked by a Content-Length the I2P stream is still offered for
     * the next request, and the browser is not told to close either - the close
     * that used to follow this header is what made a page of small assets cost one
     * eight-hop stream per asset.
     */
    @Test
    public void testOriginCloseKeepsTheI2PStream() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Connection: close\r\nContent-Length: 3\r\n\r\nabc").getBytes());
        assertEquals(RESPONSE_LINE + "Content-Length: 3\r\n\r\nabc", baos.toString());
        assertTrue(out.getKeepAliveIn());
        assertTrue(out.getKeepAliveOut());
        assertEquals(1, done.get());
    }

    @Test
    public void testConnectionUpgradePassedThrough() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write(("HTTP/1.1 101 Switching Protocols\r\nConnection: upgrade\r\n\r\n").getBytes());
        assertEquals("HTTP/1.1 101 Switching Protocols\r\nConnection: upgrade\r\n\r\n", baos.toString());
        assertFalse(out.getKeepAliveOut());
    }

    @Test
    public void testConnectionCloseHeaderNotDuplicated() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Connection: close\r\n\r\n").getBytes());
        assertEquals(RESPONSE_LINE + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test
    public void testGzipContentEncodingStripped() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Content-Encoding: x-i2p-gzip\r\n\r\n").getBytes());
        assertEquals(RESPONSE_LINE + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test
    public void testProxyConnectionStripped() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Proxy-Connection: keep-alive\r\n\r\n").getBytes());
        assertEquals(RESPONSE_LINE + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test
    public void testProxyAuthenticateStripped() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write(("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                   "Proxy-Authenticate: Basic realm=\"x\"\r\n\r\n").getBytes());
        assertEquals("HTTP/1.1 407 Proxy Authentication Required\r\n" + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test
    public void testI2PDomainCookieStripped() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Set-Cookie: a=b; domain=.b32.i2p\r\n\r\n").getBytes());
        assertEquals(RESPONSE_LINE + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test
    public void testOtherCookiePassedThrough() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + "Set-Cookie: a=b; domain=example.com\r\n\r\n").getBytes());
        assertEquals(RESPONSE_LINE + "Set-Cookie: a=b; domain=example.com\r\n" + CONNECTION_CLOSE + "\r\n",
                     baos.toString());
    }

    @Test(expected = IOException.class)
    public void testInvalidHeaderThrows() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write((RESPONSE_LINE + ": bad\r\n\r\n").getBytes());
    }

    @Test
    public void testBadResponseLineThrows() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        try {
            out.write("blah\r\n\r\n".getBytes());
            fail("expected IOException");
        } catch (IOException ioe) {
            assertTrue(ioe.getMessage().startsWith("Bad HTTP Response"));
        }
    }

    @Test
    public void testLfOnlyTerminator() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        out.write("HTTP/1.1 200 OK\n\n".getBytes());
        assertEquals("HTTP/1.1 200 OK\r\n" + CONNECTION_CLOSE + "\r\n", baos.toString());
    }

    @Test(expected = IOException.class)
    public void testMaxHeaderSizeThrows() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newPlain(baos);
        byte[] big = new byte[70000];
        java.util.Arrays.fill(big, (byte) 'a');
        out.write(big);
    }

    @Test
    public void testCompactHeaderNoSpaceAfterColon() throws IOException {
        // RFC 7230 allows zero spaces after the colon; the old code assumed
        // exactly one and read the value shifted by a byte ("5" -> "").
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        HTTPResponseOutputStream out = newKeepAlive(baos, new AtomicInteger());
        out.write((RESPONSE_LINE + "Content-Length:5\r\n\r\nhello").getBytes());
        assertEquals(5, out.getDataExpected());
    }

    @Test
    public void testHeadContentLengthDoesNotRearm() throws IOException {
        // A HEAD response carries the GET's Content-Length but sends no body;
        // the size must stay 0 so keepalive accounting and the compression
        // decision do not wait on a body that will never come.
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = new HTTPResponseOutputStream(baos, true, true, true, new DoneCallback() {
            public void streamDone() {
                done.incrementAndGet();
            }
        });
        out.write((RESPONSE_LINE + "Content-Length: 12345\r\n\r\n").getBytes());
        assertEquals(0, out.getDataExpected());
        assertEquals(1, done.get());
    }

    /**
     * <p>An HTTP/1.0 answer ends both persistent connections, and the client's row
     * has to say why: the two booleans the old row carried named neither the reason
     * nor the destination, so 6,228 of them in one log ring could not tell one
     * site from another.
     */
    @Test
    public void testHttp10NamesItsReason() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write(("HTTP/1.0 200 OK\r\nContent-Length: 3\r\n\r\nabc").getBytes());
        assertEquals(HTTPResponseOutputStream.KEEPALIVE_NOT_HTTP_11, out.getKeepAliveDropReason());
        assertTrue(out.keepAliveDropWords().contains("HTTP/1.1"));
    }

    /** <p>No framing at all is reported as the two framing facts that are missing. */
    @Test
    public void testUnframedBodyNamesItsReason() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "\r\n").getBytes());
        assertEquals(HTTPResponseOutputStream.KEEPALIVE_AMBIGUOUS_FRAMING, out.getKeepAliveDropReason());
        assertTrue(out.keepAliveDropWords().contains("Chunked: false * Content-Length: absent"));
    }

    /** <p>Both framings at once are ambiguous the other way, and say so with both values. */
    @Test
    public void testBothFramingsNameTheirReason() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Transfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n").getBytes());
        assertEquals(HTTPResponseOutputStream.KEEPALIVE_AMBIGUOUS_FRAMING, out.getKeepAliveDropReason());
        assertTrue(out.keepAliveDropWords().contains("Chunked: true * Content-Length: 5"));
    }

    /**
     * <p>A response that leaves the reuse intact reports nothing given up, so the
     * client stays silent rather than writing a row per response.
     *
     * @throws IOException never, the fixture writes to a buffer
     */
    @Test
    public void testKeptKeepAliveReportsNothing() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AtomicInteger done = new AtomicInteger();
        HTTPResponseOutputStream out = newKeepAlive(baos, done);
        out.write((RESPONSE_LINE + "Content-Length: 3\r\n\r\nabc").getBytes());
        assertEquals(HTTPResponseOutputStream.KEEPALIVE_KEPT, out.getKeepAliveDropReason());
    }
}
