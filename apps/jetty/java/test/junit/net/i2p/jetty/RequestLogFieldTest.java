package net.i2p.jetty;

import java.io.IOException;
import java.io.StringWriter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The referrer and user-agent fields of the eepsite request log.
 *
 * <p>Both are written in double quotes, and both are text the peer chose. Written
 * straight out, a Referer containing a quote closed its own field and left the rest of
 * the line for the reader to guess at, and one containing a newline wrote a second log
 * row whose status and byte count were whatever the peer had typed - a request that
 * never happened, attributed to whatever came before it.
 *
 * @since 0.9.72+
 */
public class RequestLogFieldTest {

    /**
     * <p>Builds nothing - the field writer is a static taking a writer and the text.
     */
    public RequestLogFieldTest() {
    }

    /**
     * <p>Text with nothing to escape comes back unchanged, so an ordinary referrer is
     * still readable in the log.
     */
    @Test
    public void plainTextIsWrittenAsIs() throws IOException {
        assertEquals("https://zzz.i2p/", field("https://zzz.i2p/"));
        assertEquals("Mozilla/5.0 (X11; Linux x86_64)",
                     field("Mozilla/5.0 (X11; Linux x86_64)"));
    }

    /**
     * <p>A quote is escaped, so it cannot close the field it sits in.
     */
    @Test
    public void aQuoteIsEscaped() throws IOException {
        assertEquals("a\\\"b", field("a\"b"));
    }

    /**
     * <p>A backslash is escaped too - otherwise the escape itself would be ambiguous,
     * and a reader could not tell a literal quote from an escaped one.
     */
    @Test
    public void aBackslashIsEscaped() throws IOException {
        assertEquals("a\\\\b", field("a\\b"));
        assertEquals("\\\\\\\"", field("\\\""));
    }

    /**
     * <p>A newline, a carriage return, a tab, a NUL, DEL and the two Unicode line
     * separators all become an underscore: they cannot be escaped into the log without
     * either ending the line or becoming invisible to whoever reads it.
     */
    @Test
    public void aLineBreakingCharacterIsReplaced() throws IOException {
        assertEquals("a_b", field("a\nb"));
        assertEquals("a_b", field("a\rb"));
        assertEquals("a_b", field("a\tb"));
        assertEquals("a_b", field("a\0b"));
        assertEquals("a_b", field("a\u007fb"));
        assertEquals("a_b", field("a\u2028b"));
        assertEquals("a_b", field("a\u2029b"));
    }

    /**
     * <p>The whole point: a peer cannot use either field to write a row of its own
     * choosing. What comes out holds no newline and no unescaped quote.
     */
    @Test
    public void aPeerCannotForgeALogRow() throws IOException {
        String forged = "\n127.0.0.1 - - [01/Jan/1970:00:00:00 +0000] \"GET / HTTP/1.1\" 200 0";
        String injected = field("http://x/" + forged);
        assertEquals(-1, injected.indexOf('\n'));
        assertEquals(-1, injected.indexOf('\r'));
        // every quote in the result is preceded by a backslash
        for (int i = injected.indexOf('"'); i >= 0; i = injected.indexOf('"', i + 1)) {
            assertTrue("unescaped quote at the start of the field", i > 0);
            assertEquals("unescaped quote at " + i, '\\', injected.charAt(i - 1));
        }
    }

    /**
     * <p>An empty value writes an empty field - the caller supplies the quotes, and the
     * dashes for an absent header are the caller's business.
     */
    @Test
    public void anEmptyValueWritesNothing() throws IOException {
        assertEquals("", field(""));
    }

    /**
     * <p>Runs one value through the field writer.
     *
     * @param value the peer-supplied text
     * @return exactly what the writer received
     * @throws IOException if the in-memory writer fails, which it does not
     */
    private static String field(String value) throws IOException {
        StringWriter out = new StringWriter();
        I2PRequestLog.writeQuotedField(out, value);
        return out.toString();
    }
}
