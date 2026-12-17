package i2p.susi.webmail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import i2p.susi.util.ReadBuffer;
import i2p.susi.util.StringBuilderWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>A draft with no body is sent and shown with an empty one.
 *
 * <p>The drafts cache reads a draft file that has the body suffix but no body, and
 * parses it anyway so the draft is still listed - the reader says so itself. Both
 * the send path and the compose form then called {@code draft.getPart()} and
 * dereferenced the result, and a draft with no part threw a NullPointerException
 * the {@code IOException} handler around it could not take: the send died on the
 * compose page, and the page that opens a saved draft failed to draw at all.
 *
 * @since 0.9.72+
 */
public class DraftWithoutABodyTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the drafts under test are built inside each method.
     */
    public DraftWithoutABodyTest() {
    }

    /**
     * <p>The body of a saved draft: the given header lines, a blank line, then the
     * message text.
     *
     * @param headers the header lines, in the order a draft writes them
     * @return a buffer a Draft can be given
     */
    private static ReadBuffer draftBody(String... headers) {
        StringBuilder sb = new StringBuilder();
        for (String header : headers) {
            sb.append(header).append("\r\n");
        }
        sb.append("\r\n").append("the message text");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        return new ReadBuffer(bytes, 0, bytes.length);
    }

    /**
     * <p>A draft that was given a body, the way the cache reader gives one to
     * every draft file it opens.
     *
     * @return a draft with a part
     */
    private static Draft draftWithBody() {
        Draft draft = new Draft("uidl-with-body", null);
        draft.setBody(draftBody("Date: Thu, 17 Dec 2026 12:00:00 +0000",
                                "From: me@post.i2p",
                                "To: you@post.i2p",
                                "Subject: a draft"));
        return draft;
    }

    /** <p>The mechanism, kept honest: a draft with no body has no part.</p> */
    @Test
    public void aDraftWithNoBodyHasNoPart() {
        Draft draft = new Draft("uidl-no-body", null);
        assertFalse(draft.hasPart());
    }

    /**
     * <p>The body of a draft with no part writes nothing and throws nothing - the
     * send goes on with an empty body instead of dying on the compose page.
     *
     * @throws IOException if the body cannot be written out
     */
    @Test
    public void aDraftWithNoPartWritesNoBytes() throws IOException {
        Draft draft = new Draft("uidl-no-body", null);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        WebMail.writeDraftBody(draft, baos);
        assertEquals(0, baos.size());
    }

    /**
     * <p>The same draft decodes to an empty box, not a failed page.
     *
     * @throws IOException if the body cannot be decoded
     */
    @Test
    public void aDraftWithNoPartDecodesToNothing() throws IOException {
        Draft draft = new Draft("uidl-no-body", null);
        StringBuilderWriter body = new StringBuilderWriter(64);
        WebMail.decodeDraftBody(draft, body);
        assertEquals("", body.toString());
    }

    /**
     * <p>A draft that does have a body is unaffected: its bytes are written raw,
     * and its text decodes.
     *
     * @throws IOException if the body cannot be written out or decoded
     */
    @Test
    public void aDraftWithABodyIsUnaffected() throws IOException {
        Draft draft = draftWithBody();
        assertTrue(draft.hasPart());

        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        WebMail.writeDraftBody(draft, baos);
        String raw = baos.toString("ISO-8859-1");
        assertTrue("the raw body carries the text: " + raw, raw.contains("the message text"));

        StringBuilderWriter body = new StringBuilderWriter(1024);
        WebMail.decodeDraftBody(draft, body);
        assertTrue("the decoded body carries the text: " + body,
                   body.toString().contains("the message text"));
    }
}
