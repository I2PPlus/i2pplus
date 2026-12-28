/*
 * CyberUtil for Java
 * Copyright (C) Satoshi Konno 2002
 */

package org.cybergarage.util;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * <p>An input stream bounded in both bytes and wall-clock time.
 *
 * <p>A UPnP peer decides how much it will send and how fast it dribbles it out, while
 * the parser on this end allocates as it reads. Putting both limits on the stream
 * itself makes a huge Content-Length or a slow-loris trickle fail with an
 * IOException at the read that crosses the line, instead of by taking the router's
 * heap or holding a connection thread open indefinitely.
 *
 * @since 0.9.72+
 */
public final class LimitedInputStream extends FilterInputStream {

    /** <p>Bytes still allowed, counted down by every read that returns data. */
    private long remaining;

    /** <p>Nano-time the reads must be finished by, checked before and after each read. */
    private final long deadline;

    /**
     * <p>Wraps a stream with a byte budget and a wall-clock deadline.
     *
     * @param in the stream to read through, non-null
     * @param maxBytes the most bytes this wrapper will hand out, negative not allowed
     * @param timeoutMillis the wall-clock budget for the whole read, must be positive
     * @throws IllegalArgumentException if maxBytes is negative or timeoutMillis is not
     */
    public LimitedInputStream(InputStream in, long maxBytes, long timeoutMillis) {
        super(in);
        if (maxBytes < 0 || timeoutMillis <= 0) {
            throw new IllegalArgumentException();
        }
        remaining = maxBytes;
        deadline = System.nanoTime() + timeoutMillis * 1000000L;
    }

    /**
     * <p>Fails the next read once the wall-clock budget is spent.
     *
     * @throws IOException when the deadline has passed
     */
    private void checkDeadline() throws IOException {
        if (System.nanoTime() - deadline >= 0) {
            throw new IOException("Message deadline exceeded");
        }
    }

    /**
     * <p>Reads one byte within the budget.
     *
     * @return the byte, or -1 at the end of the stream
     * @throws IOException if the deadline has passed or the byte budget is spent
     */
    @Override
    public int read() throws IOException {
        checkDeadline();
        int value = in.read();
        checkDeadline();
        if (value >= 0 && remaining-- <= 0) {
            throw new IOException("Message size exceeded");
        }
        return value;
    }

    /**
     * <p>Reads up to length bytes into buffer at offset, never past the budget. A read
     * that would cross the budget is shortened to what is left of it, so the caller
     * sees progress and the next read is the one that fails.
     *
     * @param buffer the array to fill
     * @param offset the first index in buffer to write at
     * @param length the most bytes to read
     * @return the number of bytes read, or -1 at the end of the stream
     * @throws IOException if the deadline has passed or the budget is already spent
     */
    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset + length > buffer.length) {
            throw new IndexOutOfBoundsException();
        }
        if (length == 0) {
            return 0;
        }
        if (remaining <= 0) {
            return read() < 0 ? -1 : 0;
        }
        checkDeadline();
        int count = in.read(buffer, offset, (int) Math.min(length, remaining));
        checkDeadline();
        if (count > 0) {
            remaining -= count;
        }
        return count;
    }

    /**
     * <p>Skips bytes within the budget.
     *
     * @param count the bytes to skip
     * @return the number actually skipped, never more than the budget allowed
     * @throws IOException if the deadline has passed
     */
    @Override
    public long skip(long count) throws IOException {
        if (count <= 0) {
            return 0;
        }
        checkDeadline();
        long skipped = in.skip(Math.min(count, remaining));
        checkDeadline();
        remaining -= skipped;
        return skipped;
    }

    /**
     * <p>Mark is not supported, since a mark could be rewound past the budget and read
     * the same bytes twice.
     *
     * @return false always
     */
    @Override
    public boolean markSupported() {
        return false;
    }

    /**
     * <p>Reset is unsupported for the same reason mark is.
     *
     * @throws IOException always
     */
    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("Mark/reset not supported");
    }
}
