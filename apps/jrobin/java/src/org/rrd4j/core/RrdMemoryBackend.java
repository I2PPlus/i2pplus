package org.rrd4j.core;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** <p>Backend to be used to store all RRD bytes in memory. */
public class RrdMemoryBackend extends ByteBufferBackend {

    /** <p>The buffer, replaced atomically when the file grows. */
    private final AtomicReference<ByteBuffer> refbb;

    /**
     * <p>Path to the RRD file.
     * @param path path to the RRD file
     * @param refbb atomic reference holding the byte buffer
     */
    protected RrdMemoryBackend(String path, AtomicReference<ByteBuffer> refbb) {
        super(path);
        this.refbb = refbb;
        Optional.ofNullable(refbb).map(AtomicReference::get).ifPresent(this::setByteBuffer);
    }

    @Override
    protected void setLength(long length) {
        if (length < 0 || length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Illegal length: " + length);
        }
        refbb.set(ByteBuffer.allocate((int) length));
        setByteBuffer(refbb.get());
    }

    @Override
    public long getLength() {
        return Optional.ofNullable(refbb.get()).map(ByteBuffer::capacity).orElse(0);
    }

    /**
     * <p>This method is required by the base class definition, but it does not releases any memory
     * resources at all.
     */
    @Override
    protected void close() {
        // Don't release ressources, as backend are cached by the factory and reused
    }
}
