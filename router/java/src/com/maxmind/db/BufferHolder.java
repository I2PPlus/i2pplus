package com.maxmind.db;

import com.maxmind.db.Reader.FileMode;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;

/**
 * <p>Holds a ByteBuffer for MaxMind database access.
 * Provides thread-safe access to database data either memory-mapped or loaded into memory.
 */
final class BufferHolder {
    /**
     * <p>The buffer backing the reads. Do not pass it outside this class - doing
     * so removes the thread safety.
     */
    private final ByteBuffer buffer;

    /**
     * <p>Create a BufferHolder from a database file.
     *
     * @param database the database file
     * @param mode the file mode
     * @throws IOException if the file cannot be read
     */
    BufferHolder(File database, FileMode mode) throws IOException {
        final RandomAccessFile file = new RandomAccessFile(database, "r");
        boolean threw = true;
        try {
            final FileChannel channel = file.getChannel();
            if (mode == FileMode.MEMORY) {
                this.buffer = ByteBuffer.wrap(new byte[(int) channel.size()]);
                if (channel.read(this.buffer) != this.buffer.capacity()) {
                    throw new IOException("Unable to read "
                            + database.getName()
                            + " into memory. Unexpected end of stream.");
                }
            } else {
                this.buffer = channel.map(MapMode.READ_ONLY, 0, channel.size());
            }
            threw = false;
        } finally {
            try {
                // Also closes the underlying channel.
                file.close();
            } catch (final IOException e) {
                // If an exception was underway when we entered the finally
                // block, don't stomp over it due to an error closing the file
                // and channel.
                if (!threw) {
                    throw e;
                }
            }
        }
    }

    /**
     * <p>Construct a ThreadBuffer from the provided URL.
     *
     * @param stream the source of my bytes.
     * @throws IOException          if unable to read from your source.
     * @throws NullPointerException if you provide a NULL InputStream
     */
    BufferHolder(InputStream stream) throws IOException {
        if (null == stream) {
            throw new NullPointerException("Unable to use a NULL InputStream");
        }
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        final byte[] bytes = new byte[16 * 1024];
        int br;
        while (-1 != (br = stream.read(bytes))) {
            baos.write(bytes, 0, br);
        }
        this.buffer = ByteBuffer.wrap(baos.toByteArray());
    }

    /**
     * <p>Create a BufferHolder from a ByteBuffer.
     * This is just to ease unit testing.
     *
     * @param buffer the byte buffer
     */
    BufferHolder(ByteBuffer buffer) {
        this.buffer = buffer;
    }

    /**
     * <p>Returns a duplicate of the underlying ByteBuffer. The returned ByteBuffer
     * should not be shared between threads.
     *
     * @return a duplicate of the underlying ByteBuffer
     */
    synchronized ByteBuffer get() {
        return this.buffer.duplicate();
    }
}
