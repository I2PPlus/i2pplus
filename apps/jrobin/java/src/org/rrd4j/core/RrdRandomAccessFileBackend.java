package org.rrd4j.core;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Paths;

/**
 * <p>Backend which is used to store RRD data to ordinary files on the disk. This was the default
 * factory before 1.4.0 version. This backend is based on the RandomAccessFile class (java.io.*
 * package).
 */
public class RrdRandomAccessFileBackend extends RrdBackend implements RrdFileBackend {
    /** <p>Random access file handle. */
    protected final RandomAccessFile rafile;

    /**
     * <p>
     * Creates RrdFileBackend object for the given file path, backed by {@link RandomAccessFile} object.
     *
     * @param path Path to a file
     * @param readOnly True, if file should be open in a read-only mode. False otherwise
     * @throws java.io.IOException Thrown in case of I/O error
     */
    protected RrdRandomAccessFileBackend(String path, boolean readOnly) throws IOException {
        super(path);
        this.rafile = new RandomAccessFile(path, readOnly ? "r" : "rw");
    }

    /**
     * <p>Closes the underlying RRD file.
     *
     * @throws java.io.IOException Thrown in case of I/O error
     */
    protected void close() throws IOException {
        rafile.close();
    }

    /**
     * <p>Writes bytes to the underlying RRD file on the disk
     *
     * @param offset Starting file offset
     * @param b Bytes to be written.
     * @throws java.io.IOException Thrown in case of I/O error
     */
    protected void write(long offset, byte[] b) throws IOException {
        rafile.seek(offset);
        rafile.write(b);
    }

    /**
     * <p>Reads a number of bytes from the RRD file on the disk
     *
     * @param offset Starting file offset
     * @param b Buffer which receives bytes read from the file.
     * @throws java.io.IOException Thrown in case of I/O error.
     */
    public void read(long offset, byte[] b) throws IOException {
        rafile.seek(offset);
        if (rafile.read(b) != b.length) {
            throw new RrdBackendException("Not enough bytes available in file " + getPath());
        }
    }

    @Override
    public String getCanonicalPath() {
        return Paths.get(getPath()).toAbsolutePath().normalize().toString();
    }

    /** <p>{@inheritDoc} */
    @Override
    public long getLength() throws IOException {
        return rafile.length();
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Sets length of the underlying RRD file. This method is called only once, immediately after
     * a new RRD file gets created.
     */
    @Override
    protected void setLength(long length) throws IOException {
        rafile.setLength(length);
    }
}
