package i2p.susi.webmail;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests what a content type is allowed to contain.
 *
 * <p>The value arrives from a mail server's Content-Type header, from a browser's
 * multipart part header, or from a draft record in a Drafts folder the server owns,
 * and it goes back out again: into a response header of our own when an attachment is
 * downloaded, into the comma-separated attachment record of a draft, and into the
 * Content-Type of a message we send. A value that is not a type - a space, a comma,
 * markup, a whole second header line - is meaningless in the first place and breaks
 * the structure of the other two.
 *
 * @since 0.9.72+
 */
public class MailPartContentTypeTest {

    /** <p>What anything that is not a type is treated as. */
    private static final String DEFAULT = "application/octet-stream";

    /**
     * <p>Builds nothing - the value under test is a string.
     */
    public MailPartContentTypeTest() {}

    /**
     * <p>An ordinary type is returned as it came, so nothing about how a normal message
     * or attachment is described changes.
     */
    @Test
    public void anOrdinaryTypeIsKept() {
        String[] types = {"text/plain", "text/html", "application/octet-stream", "image/svg+xml",
                          "application/vnd.ms-excel", "multipart/mixed", "multipart/alternative",
                          "message/rfc822", "application/x-msdownload", "audio/aac",
                          "application/vnd.openxmlformats-officedocument.wordprocessingml.document"};
        for (String type : types)
            assertEquals(type, MailPart.sanitizeContentType(type));
    }

    /**
     * <p>A value that is not a type becomes the default binary type: an empty value, a
     * missing one, a bare word with no slash, an empty half of a pair, and a value with
     * a space in it.
     */
    @Test
    public void aValueThatIsNotATypeBecomesTheDefault() {
        String[] junk = {"", null, "plaintext", "text", "/plain", "text/", "text plain", "text/pl ain"};
        for (String type : junk)
            assertEquals(DEFAULT, MailPart.sanitizeContentType(type));
    }

    /**
     * <p>Markup and a second header line are the two shapes that matter, because both
     * are what a sender would use to put something of its own into a header we
     * generate or into the page that lists the parts of a message.
     */
    @Test
    public void markupAndASecondHeaderLineAreRejected() {
        String[] hostile = {"text/html<img src=x onerror=alert(1)>", "text/plain\" onmouseover=x",
                            "text/plain\r\nX-Evil: 1", "text/plain; charset=utf-8", "text/plain;charset=utf-8",
                            "text/plain ", " text/plain"};
        for (String type : hostile)
            assertEquals(DEFAULT, MailPart.sanitizeContentType(type));
    }

    /**
     * <p>A comma is rejected for the draft record's sake: the record is
     * <code>name,type,encoding,path</code> split into four fields, so a type carrying a
     * comma moves the encoding into the path's place and the attachment is dropped.
     */
    @Test
    public void aCommaIsRejected() {
        assertEquals(DEFAULT, MailPart.sanitizeContentType("text/plain,x"));
        assertEquals(DEFAULT, MailPart.sanitizeContentType("text/plain,x,y"));
    }
}
