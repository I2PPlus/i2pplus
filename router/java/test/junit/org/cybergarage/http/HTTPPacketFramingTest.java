package org.cybergarage.http;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>The limits one HTTP message has to fit inside, and the framing it has to state
 * unambiguously.
 *
 * <p>Every message parsed here comes from a UPnP peer that chose its own sizes: the
 * router allocates as it reads, so a peer that can name a Content-Length can name our
 * heap, and a peer that never sends a line feed can hold a connection thread open
 * forever. What these tests pin down is that a message outside the byte caps, a
 * message that ends before the body it promised, and a message whose framing leaves
 * the body's end open, all fail the parse instead of quietly producing a short body.
 * The chunked cases also pin the body of a multi-chunk message, which used to stop
 * after the first chunk because the second chunk-size line was re-read as if it still
 * carried its line ending.
 *
 * @since 0.9.72+
 */
public class HTTPPacketFramingTest {

    /** <p>Runs the parse cases; it holds no state. */
    public HTTPPacketFramingTest() {}

    /**
     * <p>Parses a whole response.
     *
     * @param msg the bytes of the message, in US-ASCII text form
     * @return the parse result, with the response's content and status left on it
     */
    private static Parse parse(String msg) {
        HTTPResponse res = new HTTPResponse();
        boolean ok = res.set(new ByteArrayInputStream(bytes(msg)));
        return new Parse(ok, res);
    }

    /** <p>Bytes of a message, as UTF-8. */
    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** <p>A parse outcome: whether it succeeded, and what the packet ended up holding. */
    private static final class Parse {
        private final boolean ok;
        private final HTTPResponse res;

        private Parse(boolean ok, HTTPResponse res) {
            this.ok = ok;
            this.res = res;
        }

        private String content() {
            return new String(res.getContent(), StandardCharsets.UTF_8);
        }
    }

    /**
     * <p>A body sent in several chunks arrives whole. It used to stop after the first
     * chunk: the next chunk-size line was parsed with its line ending subtracted twice,
     * so the size went negative, the exception was swallowed, and the rest of the body
     * was dropped with no sign of the loss.
     */
    @Test
    public void aMultiChunkBodyArrivesWhole() {
        Parse p = parse("HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n"
                        + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
        assertTrue(p.ok);
        assertEquals("hello world", p.content());
    }

    /**
     * <p>A chunk-size line may carry a chunk extension after the semicolon, which is
     * not part of the size.
     */
    @Test
    public void aChunkExtensionIsNotPartOfTheSize() {
        Parse p = parse("HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n"
                        + "5;name=x\r\nhello\r\n0\r\n\r\n");
        assertTrue(p.ok);
        assertEquals("hello", p.content());
    }

    /** <p>Trailers after the last chunk are read and discarded, not left in the body.</p> */
    @Test
    public void trailersAfterTheLastChunkAreNotBody() {
        Parse p = parse("HTTP/1.1 200 OK\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n"
                        + "5\r\nhello\r\n0\r\n"
                        + "X-Trail: value\r\n\r\n");
        assertTrue(p.ok);
        assertEquals("hello", p.content());
    }

    /**
     * <p>A chunk size that is not hexadecimal is a broken message, not an empty body:
     * the parse used to swallow the number-format failure and return a successful
     * packet with nothing in it.
     */
    @Test
    public void aNonHexChunkSizeFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                          + "ZZ\r\nhello\r\n0\r\n\r\n").ok);
    }

    /** <p>A chunk body not followed by CRLF is a broken message.</p> */
    @Test
    public void aChunkWithoutItsLineEndingFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                          + "3\r\nabcXY").ok);
    }

    /**
     * <p>A body shorter than the Content-Length the peer announced is truncated, and a
     * truncated document parsed as a complete one is worse than a failure: the caller
     * sees well-formed XML that is missing its end.
     */
    @Test
    public void aBodyShorterThanItsContentLengthFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nshort").ok);
    }

    /**
     * <p>A Content-Length bigger than the body cap is refused without reading, let
     * alone allocating, what it names: the cap is what stops one device description
     * from taking the router's heap.
     */
    @Test
    public void aContentLengthPastTheCapFailsTheParse() {
        Parse p = parse("HTTP/1.1 200 OK\r\nContent-Length: 999999999\r\n\r\ntiny");
        assertFalse(p.ok);
    }

    /** <p>A Content-Length that is not a plain decimal number is not framing.</p> */
    @Test
    public void aNonNumericContentLengthFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nContent-Length: 12x\r\n\r\nabc").ok);
    }

    /**
     * <p>Two Content-Length headers mean two readers can disagree about where the body
     * ends, which is how request smuggling gets in, so the message is refused rather
     * than one of them being picked.
     */
    @Test
    public void duplicateContentLengthFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n"
                          + "Content-Length: 5\r\n\r\nabcde").ok);
    }

    /** <p>Two Transfer-Encoding headers are the same ambiguity.</p> */
    @Test
    public void duplicateTransferEncodingFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"
                          + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n").ok);
    }

    /**
     * <p>Chunked and Content-Length together say two different things about where the
     * body ends, so neither is trusted.
     */
    @Test
    public void chunkedWithContentLengthFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"
                          + "Content-Length: 5\r\n\r\n5\r\nhello\r\n0\r\n\r\n").ok);
    }

    /**
     * <p>A Transfer-Encoding this parser does not implement cannot be trusted to bound
     * the body either - reading it as a plain body would put the encoding's bytes in
     * the content.
     */
    @Test
    public void aTransferEncodingThatIsNotChunkedFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n"
                          + "Content-Length: 5\r\n\r\nhello").ok);
    }

    /**
     * <p>A header line with no colon is not a header. It used to be dropped silently,
     * so a peer could push an arbitrary amount of junk through as headers.
     */
    @Test
    public void aHeaderLineWithNoNameFailsTheParse() {
        assertFalse(parse("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                          + "junk without a colon\r\n\r\nhi").ok);
    }

    /** <p>More header lines than the cap is a refusal, not a truncated header set.</p> */
    @Test
    public void tooManyHeaderLinesFailTheParse() {
        StringBuilder msg = new StringBuilder("HTTP/1.1 200 OK\r\n");
        for (int i = 0; i <= HTTPPacket.MAX_HEADERS; i++) {
            msg.append("X-N").append(i).append(": v\r\n");
        }
        msg.append("\r\n");
        assertFalse(parse(msg.toString()).ok);
    }

    /**
     * <p>Header lines under the count cap but over the byte cap are refused too - the
     * count cap alone still lets a peer name 100 lines of any length.
     */
    @Test
    public void tooManyHeaderBytesFailTheParse() {
        StringBuilder msg = new StringBuilder("HTTP/1.1 200 OK\r\n");
        for (int i = 0; i < HTTPPacket.MAX_HEADERS; i++) {
            msg.append("X-N").append(i).append(": ");
            for (int n = 0; n < 700; n++) {
                msg.append('v');
            }
            msg.append("\r\n");
        }
        msg.append("\r\n");
        assertFalse(parse(msg.toString()).ok);
    }

    /**
     * <p>A line with no line feed in it is refused at the cap instead of being read
     * until the peer stops, which is how a slow-loris connection holds a thread.
     */
    @Test
    public void anOverlongLineFailsTheParse() {
        StringBuilder msg = new StringBuilder("GET /");
        for (int i = 0; i < HTTPPacket.MAX_LINE_BYTES; i++) {
            msg.append('/');
        }
        msg.append(" HTTP/1.1\r\n\r\n");
        assertFalse(new HTTPRequest().set(new ByteArrayInputStream(bytes(msg.toString()))));
    }

    /**
     * <p>A 100 Continue ahead of the real response is skipped and the real response
     * parsed, the IIS behaviour this path has always had to support.
     */
    @Test
    public void aContinueIsSkippedAndTheRealResponseParsed() {
        Parse p = parse("HTTP/1.1 100 Continue\r\nX-Interim: y\r\n\r\n"
                        + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi");
        assertTrue(p.ok);
        assertEquals(200, p.res.getStatusCode());
        assertEquals("hi", p.content());
    }

    /** <p>An endless run of interim responses is refused rather than followed.</p> */
    @Test
    public void tooManyInterimResponsesFailTheParse() {
        StringBuilder msg = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            msg.append("HTTP/1.1 100 Continue\r\n\r\n");
        }
        msg.append("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi");
        assertFalse(parse(msg.toString()).ok);
    }

    /**
     * <p>A response with no Content-Length and no chunked encoding is delimited by the
     * connection closing, so its body is whatever arrives before that - capped, since
     * the peer decides when that is.
     */
    @Test
    public void aResponseWithNoContentLengthIsReadToTheEndOfTheStream() {
        Parse p = parse("HTTP/1.1 200 OK\r\n\r\nthe body");
        assertTrue(p.ok);
        assertEquals("the body", p.content());
    }

    /** <p>A 204 has no body even when bytes follow, so nothing is read for it.</p> */
    @Test
    public void noContentHasNoBody() {
        Parse p = parse("HTTP/1.1 204 No Content\r\n\r\n");
        assertTrue(p.ok);
        assertEquals("", p.content());
    }

    /**
     * <p>A HEAD response announces a body it never sends, so the caller asks for
     * headers only and no body read is attempted - reading one would wait for bytes
     * that never come.
     */
    @Test
    public void headersOnlyDoesNotReadABody() {
        HTTPResponse res = new HTTPResponse();
        boolean ok = res.set(new ByteArrayInputStream(bytes(
                "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n")), true);
        assertTrue(ok);
        assertEquals(100, res.getContentLength());
        assertEquals(0, res.getContent().length);
    }

    /**
     * <p>A request with no Content-Length has an empty body, not a body read to the end
     * of the connection: a server that waited for the client to close would never
     * answer.
     */
    @Test
    public void aRequestWithNoContentLengthHasNoBody() {
        HTTPRequest req = new HTTPRequest();
        assertTrue(req.set(new ByteArrayInputStream(bytes("GET / HTTP/1.1\r\n\r\n"))));
        assertEquals(0, req.getContent().length);
    }

    /** <p>A request that does announce a body gets exactly that body.</p> */
    @Test
    public void aRequestBodyIsReadInFull() {
        HTTPRequest req = new HTTPRequest();
        boolean ok = req.set(new ByteArrayInputStream(bytes(
                "NOTIFY /ctl HTTP/1.1\r\nContent-Length: 5\r\n\r\nhello")));
        assertTrue(ok);
        assertArrayEquals(bytes("hello"), req.getContent());
    }

    /**
     * <p>The body cap is shared across chunks, so a message of many small chunks cannot
     * add up past it.
     */
    @Test
    public void chunkedBodyStopsAtTheCap() {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        byte[] head = bytes("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
        msg.write(head, 0, head.length);
        byte[] chunk = bytes("2000\r\n");
        byte[] body = new byte[0x2000];
        java.util.Arrays.fill(body, (byte) 'x');
        for (int i = 0; i < HTTPPacket.MAX_CONTENT_BYTES / body.length + 2; i++) {
            msg.write(chunk, 0, chunk.length);
            msg.write(body, 0, body.length);
            msg.write(bytes("\r\n"), 0, 2);
        }
        assertFalse(new HTTPResponse().set(new ByteArrayInputStream(msg.toByteArray())));
    }
}
