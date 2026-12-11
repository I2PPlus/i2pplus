package i2p.susi.util;

import java.io.OutputStream;

/**
 * <p>OutputStream that discards all written data.
 *
 * @since 0.9.34
 */
public class DummyOutputStream extends OutputStream {

    /** <p>Create a stream that discards all output. */
    public DummyOutputStream() {
        super();
    }

    /**
     * <p>Discard a single byte.
     *
     * @param val the byte value (ignored)
     */
    public void write(int val) { /* no-op */ }

    /**
     * <p>Discard all bytes in the array.
     *
     * @param src the byte array (ignored)
     */
    @Override
    public void write(byte[] src) { /* no-op */ }

    /**
     * <p>Discard bytes from the array.
     *
     * @param src the byte array (ignored)
     * @param off the start offset (ignored)
     * @param len the number of bytes (ignored)
     */
    @Override
    public void write(byte[] src, int off, int len) { /* no-op */ }

    @Override
    public void flush() { /* no-op */ }

    @Override
    public void close() { /* no-op */ }
}
