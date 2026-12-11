package i2p.susi.util;

import java.io.FilterWriter;
import java.io.IOException;
import java.io.Writer;

/**
 * <p>Writer that escapes HTML characters during streaming.
 * Streaming version of {@code DataHelper.escapeHTML()}, also escapes '--' for
 * comment safety since '--' is disallowed inside HTML comments.
 *
 * @since 0.9.34
 */
public class EscapeHTMLWriter extends FilterWriter {

    /** <p>Entity for an ampersand. */
    private static final String AMP = "&amp;";
    /** <p>Entity for a double quote. */
    private static final String QUOT = "&quot;";
    /** <p>Entity for a less-than sign. */
    private static final String LT = "&lt;";
    /** <p>Entity for a greater-than sign. */
    private static final String GT = "&gt;";
    /** <p>Entity for an apostrophe. */
    private static final String APOS = "&apos;";
    /** <p>Entity for a dash, escaped to avoid mojibake. */
    private static final String MDASH = "&#45;";
    /** <p>Markup for a line break. */
    private static final String BR = "<br>\n";

    /** <p>Track state: 0=normal, 1=saw '&lt;', 2=saw '&lt;-', 3=prev was '-'. */
    private int _commentState;

    /**
     * <p>Create an EscapeHTMLWriter wrapping the given writer.
     *
     * @param out the underlying writer
     */
    public EscapeHTMLWriter(Writer out) {super(out); _commentState = 0;}

    /**
     * <p>Write a single character, escaping HTML special characters.
     *
     * @param c the character value
     * @throws IOException on I/O error
     */
    @Override
    public void write(int c) throws IOException {
        switch (c) {
            case '&':
                out.write(AMP);
                _commentState = 0;
                break;
            case '"':
                out.write(QUOT);
                _commentState = 0;
                break;
            case '<':
                out.write(LT);
                _commentState = 1;
                break;
            case '>':
                if (_commentState == 3) {
                    // ->  - escape the previous hyphen
                    out.write(MDASH);
                    out.write('>');
                } else {
                    out.write(GT);
                }
                _commentState = 0;
                break;
            case '\'':
                out.write(APOS);
                _commentState = 0;
                break;
            case '-':
                if (_commentState == 2) {
                    // <--  - escape this hyphen
                    out.write(MDASH);
                    _commentState = 0;
                } else if (_commentState == 1) {
                    // <- - first hyphen after '<'
                    out.write('-');
                    _commentState = 2;
                } else if (_commentState == 3) {
                    // --  - keep both, next char will determine if we escape
                    out.write('-');
                    out.write('-');
                    _commentState = 3;
                } else {
                    // normal -
                    out.write('-');
                    _commentState = 3;
                }
                break;
            case '\t':
                out.write(' ');
                _commentState = 0;
                break;
            case '\r':
                _commentState = 0;
                break;
            case '\n':
                out.write(BR);
                _commentState = 0;
                break;
            default:
                out.write(c);
                _commentState = 0;
        }
    }

    /**
     * <p>Write characters from a buffer, escaping HTML special characters.
     *
     * @param cbuf the character buffer
     * @param off the start offset in the buffer
     * @param len the number of characters to write
     * @throws IOException on I/O error
     */
    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        for (int i = off; i < off + len; i++) {write(cbuf[i]);}
    }

    /**
     * <p>Write characters from a string, escaping HTML special characters.
     *
     * @param str the string to write
     * @param off the start offset in the string
     * @param len the number of characters to write
     * @throws IOException on I/O error
     */
    @Override
    public void write(String str, int off, int len) throws IOException {
        for (int i = off; i < off + len; i++) {write(str.charAt(i));}
    }

    /**
     * <p>Does nothing. Does not close the underlying writer.
     */
    @Override
    public void close() { /* no-op */ }
}
