package net.i2p.i2ptunnel.util;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * <p>Abstract output stream that limits writes and provides completion callback.
 * <p>This class extends FilterOutputStream to provide a framework for
 * implementing output streams with write limitations or size restrictions.
 * It tracks completion state and calls a callback when the stream
 * is finished, preventing multiple completion attempts.</p>
 * <p>Subclasses implement specific limiting behavior while inheriting
 * callback functionality and completion state management. Useful for
 * implementing streams that need to enforce size limits or provide
 * notification when writing is complete.</p>
 * @since 0.9.62
 */
public abstract class LimitOutputStream extends FilterOutputStream {

    /** <p>Single-byte buffer for the write(int) method. */
    private final byte[] _buf1;
    /** <p>Invoked once by {@link #setDone()} when the subclass has finished writing. */
    protected final DoneCallback _callback;
    /** <p>True once setDone() has run, so the callback cannot fire twice. */
    protected boolean _isDone;

    /** <p>Callback interface for notification when a limited output stream completes. */
    public interface DoneCallback {
        /** <p>Called when the stream operation completes. */
        public void streamDone();
    }

    /**
     * <p>Creates a limiting stream wrapping the given target stream.
     * @param out the stream writes are forwarded to
     * @param done non-null
     */
    public LimitOutputStream(OutputStream out, DoneCallback done) {
        super(out);
        _callback = done;
        _buf1 = new byte[1];
    }

    /**
     * <p>Buffers the single byte and writes it through the bulk method.
     */
    @Override
    public void write(int c) throws IOException {
        _buf1[0] = (byte)c;
        write(_buf1, 0, 1);
    }

    /**
     * <p>Subclasses MUST override the following method
     * such that it calls done() when finished
     * and throws EOFException if called again.
     */
    @Override
    public void write(byte[] buf, int off, int len) throws IOException {
        out.write(buf, off, len);
    }

    /**
     * <p>Whether setDone() has already run, so the done callback cannot fire twice.
     * @return true if setDone() has already run
     */
    protected boolean isDone() { return _isDone; }

    /**
     * <p>flush(), call the callback, and set _isDone.
     *
     * @throws IOException if the wrapped stream cannot be flushed
     */
    protected void setDone() throws IOException {
        if (_isDone)
            throw new IllegalStateException("already done");
        flush();
        _callback.streamDone();
        _isDone = true;
    }
}
