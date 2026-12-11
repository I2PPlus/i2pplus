package i2p.susi.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import net.i2p.data.DataHelper;

/**
 * <p>InputStream that returns EOF when input matches specified bytes.
 * The reader never sees bytes from a full match.
 *
 * Extends PushbackInputStream for convenience but uses its buffer
 * as a FIFO, not a stack. Do not call unread() methods externally.
 *
 * @since 0.9.34
 */
public class EOFOnMatchInputStream extends PushbackInputStream implements ReadCounter {
    /** <p>Bytes that end the stream when seen. */
    private final byte[] match;
    /** <p>Bytes kept while looking for the match. */
    private final int size;
    /** <p>Stream the bytes are read from. */
    private final ReadCounter cis;

    /**
     * <p>Non-counter mode. {@link #getRead()} will return 0.
     * @param in the underlying stream to read until the match is seen
     * @param match will be copied
     */
    public EOFOnMatchInputStream(InputStream in, byte[] match) {
        this(in, null, match);
    }

    /**
     * <p>Counter mode. getRead() will the ReadCounter's value, not including the match bytes.
     * @param in the underlying stream to read until the match is seen
     * @param ctr counts the bytes read from the underlying stream, or null for non-counter mode
     * @param match will be copied
     */
    public EOFOnMatchInputStream(InputStream in, ReadCounter ctr, byte[] match) {
        super(in, match.length);
        size = match.length;
        if (size <= 0)
            throw new IllegalArgumentException();
        // buf grows down, so flip for easy matching
        this.match = reverse(match);
        cis = ctr;
    }

    /**
     * <p>Reverses bytes, for the Boyer-Moore skip table.
     *
     * @param m the bytes to reverse
     * @return them in the other order
     */
    private static byte[] reverse(byte[] m) {
        int j = m.length;
        byte[] rv = new byte[j];
        for (int i = 0; i < m.length; i++) {
            rv[--j] = m[i];
        }
        return rv;
    }

    /**
     * <p>If constructed with a counter, returns the count
     * (not necessarily starting at 0) minus the buffered/matched count.
     * Otherwise returns 0.
     * @return the number of bytes read from the underlying stream that were not
     *         buffered here or matched against the search pattern, or 0 if this
     *         stream was not wrapped around a counting stream
     */
    @Override
    public long getRead() {
        if (cis != null)
        	return cis.getRead() - (size - pos);
        return 0;
    }

    /**
     * <p>Whether the stream stopped because the search pattern matched.
     *
     * @return true if we returned EOF because we hit the match
     */
    public boolean wasFound() {
        return pos <= 0;
    }

    @Override
    public int read() throws IOException {
        if (pos <= 0)
            return -1;
        while(true) {
            // read, pushback, compare
            int c = in.read();
            if (c < 0) {
                if (pos < size)
                    return pop();
                return -1;
            }
            if (pos >= size) {
                // common case, buf is empty, no match
                if (c != (match[size - 1] & 0xff))
                    return c;
                // push first byte into buf, go around again
                unread(c);
                continue;
            }
            unread(c);
            if (!DataHelper.eq(buf, pos, match, pos, size - pos)) {
                return pop();
            }
            // partial or full match
            if (pos <= 0)
                return -1;   // full match
            // partial match, go around again
        }
    }

    /**
     * <p>FIFO output. Pop the oldest (not the newest).
     * Only call if pos &lt; size.
     * We never call super.{@link #read()}, it returns the newest.
     *
     * @return the oldest byte in the buffer, unsigned 0-255
     */
    private int pop() {
        // return oldest, shift up
        int rv = buf[size - 1] & 0xff;
        for (int i = size - 1; i > pos; i--) {
            buf[i] = buf[i - 1];
        }
        pos++;
        return rv;
    }

    /**
     * <p>Read bytes into a buffer.
     *
     * @param buf the buffer to read into
     * @param off the start offset in the buffer
     * @param len the maximum number of bytes to read
     * @return the number of bytes read, or -1 on end of stream
     * @throws IOException on I/O error
     */
    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        for (int i = 0; i < len; i++) {
            int c = read();
            if (c == -1) {
                if (i == 0)
                    return -1;
                return i;
            }
            buf[off++] = (byte)c;
        }
        return len;
    }

    /**
     * <p>Skip bytes in the stream.
     *
     * @param n the number of bytes to skip
     * @return the actual number of bytes skipped
     * @throws IOException on I/O error
     */
    @Override
    public long skip(long n) throws IOException {
        long rv = 0;
        while (rv < n && read() >= 0) {
            rv++;
        }
        return rv;
    }
}
