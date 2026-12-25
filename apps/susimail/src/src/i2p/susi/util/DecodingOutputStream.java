package i2p.susi.util;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import net.i2p.util.Log;

/**
 * <p>Buffering decoder that outputs to a Writer.
 * Adapted from SAM UTF8Reader.
 *
 * @since 0.9.34
 */
public class DecodingOutputStream extends OutputStream {

    /** <p>Logger for this class. */
    private static final Log _log = new Log(DecodingOutputStream.class);
    /** <p>Where decoded characters are written. */
    private final Writer _out;
    /** <p>Bytes waiting to be decoded. */
    private final ByteBuffer _bb;
    /** <p>Characters waiting to be written. */
    private final CharBuffer _cb;
    /** <p>The decoder doing the work. */
    private final CharsetDecoder _dc;

    /** <p>Character substituted for undecodable bytes, the Unicode replacement character. */
    private static final int REPLACEMENT = 0xfffd;

    /**
     * <p>
     * Create a DecodingOutputStream that decodes bytes and writes characters to the given Writer.
     *
     * @param out the Writer to write decoded characters to
     * @param charset the charset to decode (e.g. "UTF-8")
     * @throws UnsupportedEncodingException on unknown charset
     */
    public DecodingOutputStream(Writer out, String charset) throws UnsupportedEncodingException {
        super();
        _out = out;
        try {
            _dc = Charset.forName(charset).newDecoder();
        } catch (IllegalArgumentException iae) {
            UnsupportedEncodingException uee = new UnsupportedEncodingException("Unsupported charset \"" + charset + '"');
            uee.initCause(iae);
            throw uee;
        }
        _bb = ByteBuffer.allocate(1024);
        _cb = CharBuffer.allocate(1024);
    }

    /**
     * <p>Write a single byte to be decoded.
     *
     * @param b the byte to write
     * @throws IOException on I/O error
     */
    @Override
    public void write(int b) throws IOException {
        if (!_bb.hasRemaining())
            flush();
        _bb.put((byte) b);
    }

    /**
     * <p>Write bytes to be decoded.
     *
     * @param buf the buffer of bytes to write
     * @param off the start offset in the buffer
     * @param len the number of bytes to write
     * @throws IOException on I/O error
     */
    @Override
    public void write(byte[] buf, int off, int len) throws IOException {
    while (len > 0) {
            if (_bb.hasRemaining()) {
            int toWrite = Math.min(len, _bb.remaining());
                _bb.put(buf, off, toWrite);
                len -= toWrite;
                off += toWrite;
            }
            flush();
        }
    }

    /**
     * <p>Decodes the buffered bytes and writes the result.
     *
     * @param endOfInput true if no more bytes will follow
     * @throws IOException if the output cannot be written
     */
    private void decodeAndWrite(boolean endOfInput) throws IOException {
        // not ByteBuffer to avoid Java 8/9 issues with flip()
        (_bb).flip();
    if (!_bb.hasRemaining())
            return;
        CoderResult result;
        try {
            result = _dc.decode(_bb, _cb, endOfInput);
        } catch (IllegalStateException ise) {
            _log.error("Decoding the message failed -> End of input: " + (endOfInput ? "Yes" : "No"), ise);
            result = null;
        }
        _bb.compact();
        // Overflow and underflow are not errors.
        // It seems to return underflow every time.
        // So just check if we got a character back in the buffer.
        if (result == null || (result.isError() && !_cb.hasRemaining())) {
            _out.write(REPLACEMENT);
            // need to do this or we will infinite loop
            (_bb).clear();
        } else {
            (_cb).flip();
            _out.append(_cb);
            (_cb).clear();
            if (result.isError()) {
                _out.write(REPLACEMENT);
                // need to do this or we will infinite loop
                (_bb).clear();
            }
        }
    }

    /**
     * <p>Flush any buffered bytes through the decoder.
     *
     * @throws IOException on I/O error
     */
    @Override
    public void flush() throws IOException {
        decodeAndWrite(false);
    }

    /** <p>Only flushes. Does NOT close the writer. */
    @Override
    public void close() throws IOException {
        decodeAndWrite(true);
    }
}
