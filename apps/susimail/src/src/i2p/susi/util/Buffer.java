package i2p.susi.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * <p>Base interface for data buffers.
 * Data access is primarily through streams, with additional methods
 * available in subclasses.
 *
 * @since 0.9.34
 */
public interface Buffer {

    /**
     * <p>Get an InputStream for reading from this buffer.
     *
     * @return InputStream for reading
     * @throws IOException on I/O error
     */
    public InputStream getInputStream() throws IOException;

    /**
     * <p>Get an OutputStream for writing to this buffer.
     *
     * @return OutputStream for writing
     * @throws IOException on I/O error
     */
    public OutputStream getOutputStream() throws IOException;

    /**
     * <p>Top-level reader MUST call this to close the input stream.
     *
     * @param success if false, the read is considered failed
     */
    public void readComplete(boolean success);

    /**
     * <p>Writer MUST call this when done.
     *
     * @param success if false, deletes any resources
     */
    public void writeComplete(boolean success);

    /**
     * <p>Get the length of data in this buffer.
     *
     * @return length in bytes
     */
    public int getLength();

    /**
     * <p>Get the offset into the underlying data.
     *
     * @return offset in bytes
     */
    public int getOffset();
}
