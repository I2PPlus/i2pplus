package i2p.susi.util;

import java.io.Writer;

/**
 * <p>Writer implementation backed by StringBuilder.
 *
 * @since 0.9.35
 */
public class StringBuilderWriter extends Writer {

    /** <p>The builder this writer appends to. */
    private final StringBuilder buf;

    /**
     * <p>Create a StringBuilderWriter with default capacity.
     */
    public StringBuilderWriter() { this(128); }

    /**
     * <p>Create a StringBuilderWriter with specified capacity.
     *
     * @param capacity the initial capacity
     */
    public StringBuilderWriter(int capacity) {
        super();
        buf = new StringBuilder(capacity);
    }

    /**
     * <p>Append a character.
     *
     * @param c the character to append
     * @return this writer, for chaining
     */
    @Override
    public Writer append(char c) {
        buf.append(c);
        return this;
    }

    /**
     * <p>Append a character sequence.
     *
     * @param str the character sequence to append
     * @return this writer, for chaining
     */
    @Override
    public Writer append(CharSequence str) {
        buf.append(str);
        return this;
    }

    /**
     * <p>Append a portion of a character sequence.
     *
     * @param str the character sequence
     * @param off the start offset
     * @param len the number of characters
     * @return this writer, for chaining
     */
    @Override
    public Writer append(CharSequence str, int off, int len) {
        buf.append(str, off, len);
        return this;
    }

    /**
     * <p>Write a character array.
     *
     * @param cbuf the characters to write
     */
    @Override
    public void write(char[] cbuf) {
        buf.append(cbuf);
    }

    /**
     * <p>Write a portion of a character array.
     *
     * @param cbuf the characters to write
     * @param off the start offset
     * @param len the number of characters
     */
    public void write(char[] cbuf, int off, int len) {
        buf.append(cbuf, off, len);
    }

    /**
     * <p>Write a single character.
     *
     * @param c the character to write
     */
    @Override
    public void write(int c) {
        buf.append((char) c);
    }

    /**
     * <p>Write a string.
     *
     * @param str the string to write
     */
    @Override
    public void write(String str) {
        buf.append(str);
    }

    /**
     * <p>Write a portion of a string.
     *
     * @param str the string
     * @param off the start offset
     * @param len the number of characters
     */
    @Override
    public void write(String str, int off, int len) {
        buf.append(str, off, off + len);
    }

    /**
     * <p>Does nothing.
     */
    public void close() { /* no-op */ }

    /**
     * <p>Does nothing.
     */
    public void flush() { /* no-op */ }

    /**
     * <p>Get the underlying StringBuilder.
     *
     * @return the builder holding everything written so far, never null
     */
    public StringBuilder getBuilder() { return buf; }

    @Override
    public String toString() { return buf.toString(); }
}
