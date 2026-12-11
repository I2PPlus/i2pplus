// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.util;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import net.i2p.data.DataHelper;

/**
 * <p>Read-only Buffer for constant data initialized from a byte array.
 * See MemoryBuffer for read/write support.
 *
 */
public class ReadBuffer implements Buffer {

    /**
     * <p>The backing byte array the window is read from.
     */
    public final byte[] content;
    /**
     * <p>The number of readable bytes in the window.
     */
    public final int length;
    /**
     * <p>The index within the backing array where the window starts.
     */
    public final int offset;

    /**
     * <p>Create a ReadBuffer for a portion of a byte array.
     *
     * @param content the byte array containing the data
     * @param offset the start offset within the array
     * @param length the number of bytes from offset
     */
    public ReadBuffer(byte[] content, int offset, int length) {
        this.content = content;
        this.offset = offset;
        this.length = length;
    }

    /**
     * <p>Stream for reading the buffered data.
     *
     * @return new ByteArrayInputStream over the content
     * @since 0.9.34
     */
    @Override
    public InputStream getInputStream() {
        return new ByteArrayInputStream(content, offset, length);
    }

    /**
     * <p>Stream for writing data to be buffered.
     *
     * @return the output stream
     * @throws IllegalStateException always; this buffer is read-only and wraps a
     * fixed byte array, so it has nowhere to write
     * @since 0.9.34
     */
    @Override
    public OutputStream getOutputStream() {
        throw new IllegalStateException();
    }

    /**
     * <p>Does nothing.
     * @since 0.9.34
     */
    @Override
    public void readComplete(boolean success) { /* no-op */ }

    /**
     * <p>Does nothing.
     * @since 0.9.34
     */
    public void writeComplete(boolean success) { /* no-op */ }

    /**
     * <p>Always valid.
     * @return the number of bytes in the window, as given to the constructor
     */
    public int getLength() {
        return length;
    }

    /**
     * <p>Always valid.
     * @return the index in the backing array where the window starts, as given
     * to the constructor
     */
    public int getOffset() {
        return offset;
    }

    /**
     * <p>Decodes the window as UTF-8, or returns an empty string when there is no backing array.
     */
    @Override
    public String toString()
    {
        return content != null ? DataHelper.getUTF8(content, offset, length) : "";
    }
}
