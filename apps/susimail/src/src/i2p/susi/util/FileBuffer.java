package i2p.susi.util;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import net.i2p.data.DataHelper;
import net.i2p.util.SecureFileOutputStream;

/**
 * <p>Buffer implementation backed by a file.
 *
 * @since 0.9.34
 */
public class FileBuffer implements Buffer {

    /** <p>The file. */
    protected final File _file;
    /** <p>The offset. */
    protected final int _offset;
    /** <p>The sub-length. */
    protected final int _sublen;
    /** <p>Stream the bytes are read from. */
    private InputStream _is;
    /** <p>Stream the bytes are written to. */
    private OutputStream _os;

    /**
     * <p>Create a FileBuffer for the entire file.
     *
     * @param file the file to buffer
     */
    public FileBuffer(File file) {
        this(file, 0, 0);
    }

    /**
     * <p>Create a FileBuffer for a portion of the file.
     *
     * @param file the file to buffer
     * @param offset the byte offset to start reading from
     * @param sublen the number of bytes to read, or 0 for the entire file
     */
    public FileBuffer(File file, int offset, int sublen) {
        _file = file;
        _offset = offset;
        _sublen = sublen;
    }

    /**
     * <p>Get the file being buffered.
     *
     * @return the underlying file
     */
    public File getFile() {
        return _file;
    }

    /**
     * <p>Get an InputStream for the file, skipping to the offset if needed.
     * Caller must call {@link #readComplete}.
     * <p>An offset past the start reopens the file, and the stream that was
     * open is closed on the way, so reading one file at several offsets does
     * not leave a descriptor behind per read.
     *
     * @return a stream positioned at the offset, reusing the open one
     * @throws IOException on I/O error
     */
    public synchronized InputStream getInputStream() throws IOException {
        if (_is != null && _offset <= 0)
            return _is;
        if (_is != null)
            readComplete(false);
        _is = new FileInputStream(_file);
        if (_offset > 0)
            DataHelper.skip(_is, _offset);
        return _is;
    }

    /**
     * <p>Get an OutputStream for the file.
     * Caller must call {@link #writeComplete}.
     *
     * @return a file output stream, reusing the open one
     * @throws IOException on I/O error
     */
    public synchronized OutputStream getOutputStream() throws IOException {
        if (_os == null)
            _os = new SecureFileOutputStream(_file);
        return _os;
    }

    /**
     * <p>Close the input stream.
     *
     * @param success whether the read succeeded; the stream is closed either way
     */
    public synchronized void readComplete(boolean success) {
        if (_is != null) {
            try { _is.close(); } catch (IOException ioe) { /* ignored */ }
            _is = null;
        }
    }

    /**
     * <p>Close the output stream and delete the file if success is false.
     *
     * @param success if false, deletes the file
     */
    public synchronized void writeComplete(boolean success) {
        if (_os != null) {
            try { _os.close(); } catch (IOException ioe) { /* ignored */ }
            _os = null;
        }
        if (!success)
            _file.delete();
    }

    /**
     * <p>Get the length of data in this buffer.
     * Returns the sublen if set, otherwise the file length.
     *
     * @return length in bytes, up to Integer.MAX_VALUE
     */
    public int getLength() {
        if (_sublen > 0)
            return _sublen;
        return intLength(_file.length());
    }

    /**
     * <p>A length measured as a long, in the int this interface reports.
     * <p>A buffer past two gigabytes cannot be read whole by any caller of
     * {@link Buffer#getLength()} whatever this returns, so the largest length an int can
     * hold is reported instead of the low-order half of the real one. A 3GB mail file
     * reported a negative length before this and a 5GB one reported just over 1GB, so
     * every read built on the number threw on a negative count or lost most of the message.
     *
     * @param length the length in bytes, 0 or more
     * @return the length, or {@link Integer#MAX_VALUE} when it is larger than an int
     * @since 0.9.72+
     */
    static int intLength(long length) {
        return length > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) length;
    }

    /**
     * <p>Get the byte offset into the file.
     *
     * @return offset in bytes
     */
    public int getOffset() {
        return _offset;
    }

    @Override
    public String toString() {
        return "FB " + _file;
    }
}
