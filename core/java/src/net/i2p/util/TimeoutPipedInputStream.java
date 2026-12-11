package net.i2p.util;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PipedInputStream;
import java.net.SocketTimeoutException;

/**
 * <p>Adds {@link #setReadTimeout}.
 * Must be used with a TimeoutPipedOutputStream.
 * <p>
 * To support {@link net.i2p.util.InternalSocket#setSoTimeout}.
 * Package private, not a part of the public API, not for general use.
 *
 * @since 0.9.34
 */
class TimeoutPipedInputStream extends PipedInputStream {

    /** <p>Milliseconds a read waits for data. */
    private int timeout;
    /** <p>True once the writing end has closed. */
    private boolean _closedByWriter;
    /** <p>True once the reading end has closed. */
    private volatile boolean _closedByReader;

    /**
     * <p>Creates the pipe with the requested buffer size.
     *
     * @param pipeSize the pipe buffer size in bytes, as passed to the superclass
     */
    public TimeoutPipedInputStream(int pipeSize) {
        super(pipeSize);
    }

    /**
     * <p>Read the next byte, blocking until available or the timeout is reached.
     *
     * @throws SocketTimeoutException if timeout is reached
     */
    @Override
    public synchronized int read() throws IOException {
        // This is similar to what is done in super, but with a timeout.
        // We use local copies of closedByReader and closedByWriter as
        // those are package private in super.
        // This doesn't add any substantial runtime overhead,
        // as we are just doing the 1-second wait and loop here
        // instead of in super.
        // If a timeout is set, we will always wait here instead of in super.
        if (in < 0 && timeout > 0 && !_closedByReader) {
            long now = System.currentTimeMillis();
            long end = now + timeout;
            while (true) {
                if (_closedByWriter) return -1;
                try {
                    wait(Math.max(1L, Math.min(1000L, end - now)));
                } catch (InterruptedException ex) {
                    throw new InterruptedIOException();
                }
                if (in >= 0 || _closedByReader) break;
                now = System.currentTimeMillis();
                if (now >= end) throw new SocketTimeoutException();
            }
        }
        return super.read();
    }

    /**
     * <p>Must be called before blocking read call.
     *
     * @param ms less than or equal to zero means forever
     */
    public void setReadTimeout(int ms) {
        timeout = Math.max(0, ms);
    }

    /**
     * <p>To save state.
     * We have to do this because can't get to closedByWriter in super.
     */
    synchronized void x_receivedLast() {
        _closedByWriter = true;
        notifyAll();
    }

    /**
     * <p>Overridden to save state.
     * We have to do this because can't get to closedByReader in super.
     */
    @Override
    public void close() throws IOException {
        _closedByReader = true;
        super.close();
    }

}
