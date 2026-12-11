package net.i2p.util;

import java.io.IOException;
import java.io.PipedOutputStream;

/**
 * <p>Helper for TimeoutPipedInputStream.
 * There isn't any timeout implemented here.
 * <p>
 * To support {@link net.i2p.util.InternalSocket#setSoTimeout}.
 * Package private, not a part of the public API, not for general use.
 *
 * @see TimeoutPipedInputStream
 * @since 0.9.34
 */
class TimeoutPipedOutputStream extends PipedOutputStream {

    /** <p>The stream that receives the bytes written here. */
    private final TimeoutPipedInputStream sink;

    /**
     * <p>Connects this stream to the timeout-aware pipe that will read it.
     * @param snk the pipe to feed, which also gets notified when this stream closes
     * @throws IOException if the sink is already connected to another output stream
     */
    public TimeoutPipedOutputStream(TimeoutPipedInputStream snk) throws IOException {
        super(snk);
        sink = snk;
    }

    /**
     * <p>Overridden only so we can tell snk.
     * We have to do this because TPIS can't get to pkg private receivedLast() in super.
     */
    @Override
    public void close() throws IOException {
        sink.x_receivedLast();
        super.close();
    }
}
