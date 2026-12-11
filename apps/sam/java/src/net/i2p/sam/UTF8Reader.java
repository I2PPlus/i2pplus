package net.i2p.sam;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;

/**
 * <p>An unbuffered version of InputStreamReader.
 * <p>
 * Does not read any extra characters, as long as input is well-formed.
 * This permits the partial reading of an InputStream as UTF-8
 * and then passing the remainder of the input stream elsewhere.
 * This isn't the most robust for malformed input, so it
 * may not be appropriate for e.g. HTTP headers.
 * <p>
 * A code point above the BMP is returned as a surrogate pair, one char
 * per read() call, with the low half held between calls rather than read
 * ahead from the stream.
 * <p>
 * Not thread-safe, obviously.
 * <p>
 * May be moved to net.i2p.util if anybody else needs it.
 *
 * @since 0.9.24 somewhat adapted from net.i2p.util.TranslateReader
 */
public class UTF8Reader extends Reader {

    /** <p>The bytes being decoded. */
    private final InputStream _in;
    /** <p>Bytes buffered while decoding, initialized lazily when needed. */
    private ByteBuffer _bb;
    /** <p>Characters decoded ahead of the reader, initialized lazily. */
    private CharBuffer _cb;
    /** <p>The UTF-8 decoder, initialized lazily. */
    private CharsetDecoder _dc;
    /**
     * <p>The low half of a surrogate pair, kept between calls because its
     * bytes are already consumed. -1 when nothing is pending.
     */
    private int _pendingChar = -1;

    /** <p>Character substituted for an undecodable byte. */
    private static final int REPLACEMENT = 0xfffd;

    /**
     * <p>Creates a reader that decodes the stream as UTF-8.
     * @param in UTF-8
     */
    public UTF8Reader(InputStream in) {
        super();
        _in = in;
    }

    /**
     * <p>Read one decoded character.
     *
     * @return replacement character on decoding error
     */
    @Override
    public int read() throws IOException {
        // Hand back the second half of a surrogate pair first: its bytes
        // are already consumed, and reading one here would consume a
        // byte we never return.
        if (_pendingChar >= 0) {
            int pending = _pendingChar;
            _pendingChar = -1;
            return pending;
        }
        int b = _in.read();
        if (b < 0)
            return b;
        // https://en.wikipedia.org/wiki/Utf-8
        if ((b & 0x80) == 0)
            return b;
        if (_bb == null) {
            _bb = ByteBuffer.allocate(6);
            // Two chars - a code point above the BMP needs both halves.
            _cb = CharBuffer.allocate(2);
            _dc = StandardCharsets.UTF_8.newDecoder();
        } else {
            (_bb).clear();
            (_cb).clear();
        }
        _bb.put((byte) b);
        int end;  // how many more
        if ((b & 0xe0) == 0xc0)
            end = 1;
        else if ((b & 0xf0) == 0xe0)
            end = 2;
        else if ((b & 0xf8) == 0xf0)
            end = 3;
        else if ((b & 0xfc) == 0xf8)
            end = 4;
        else if ((b & 0xfe) == 0xfc)
            end = 5;
        else  //  error, 10xxxxxx
            return REPLACEMENT;
        for (int i = 0; i < end; i++) {
            b = _in.read();
            if (b < 0)
                return REPLACEMENT;  // next read will return EOF
            // we aren't going to check for all errors,
            // but let's fail fast on this one
            if ((b & 0x80) == 0)
                return REPLACEMENT;
            _bb.put((byte) b);
        }
        _dc.reset();
        // not ByteBuffer to avoid Java 8/9 issues with flip()
        (_bb).flip();
        CoderResult result = _dc.decode(_bb, _cb, true);
        // Overflow and underflow are not errors.
        // It seems to return underflow every time.
        // So just check if we got a character back in the buffer.
        (_cb).flip();
        if (result.isError() || !_cb.hasRemaining())
            return REPLACEMENT;
        // let underflow and overflow go, return first
        int c = _cb.get() & 0xffff;
        // A code point above the BMP decodes to a surrogate pair, and
        // its bytes are all off the stream already, so the second half
        // has to be kept here for the next read(). Dropping it leaves an
        // unpaired high surrogate where the client sent an emoji.
        if (_cb.hasRemaining())
            _pendingChar = _cb.get() & 0xffff;
        return c;
    }

    /**
     * <p>{@inheritDoc}
     */
    @Override
    public int read(char[] cbuf) throws IOException {
        return read(cbuf, 0, cbuf.length);
    }

    /**
     * <p>{@inheritDoc}
     */
    public int read(char[] cbuf, int off, int len) throws IOException {
        for (int i = 0; i < len; i++) {
            int c = read();
            if (c < 0) {
                if (i == 0)
                    return -1;
                return i;
            }
            cbuf[off + i] = (char) c;
        }
        return len;
    }

    /**
     * <p>{@inheritDoc}
     */
    public void close() throws IOException {
        _in.close();
    }
}
