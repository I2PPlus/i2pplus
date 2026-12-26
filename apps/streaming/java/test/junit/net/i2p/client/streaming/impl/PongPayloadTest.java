package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;

import org.junit.Test;

import net.i2p.data.ByteArray;

/**
 * Copies a pong payload out of the pooled buffer it arrived in, including the
 * offset case a received packet actually uses.
 */
public class PongPayloadTest {

    /**
     * Runs the pong-payload cases; JUnit instantiates one of these per test.
     */
    public PongPayloadTest() {}

    /**
     * A pong with no payload yields an empty array, never null, so callers that
     * hand the result to a client do not have to check.
     */
    @Test
    public void testNullPayloadIsEmpty() {
        assertEquals(0, ConnectionManager.pongPayload(null).length);
    }

    /**
     * A payload starting at offset zero is copied whole.
     */
    @Test
    public void testCopyFromOffsetZero() {
        byte[] data = {1, 2, 3, 4};
        ByteArray ba = new ByteArray(data);
        assertArrayEquals(data, ConnectionManager.pongPayload(ba));
    }

    /**
     * A received packet's payload starts at an offset inside a larger buffer,
     * so only the valid bytes past the offset are the pong's payload.
     */
    @Test
    public void testCopyHonoursOffset() {
        byte[] data = {0, 0, 7, 8, 9, 0};
        ByteArray ba = new ByteArray(data, 2, 3);
        byte[] expect = {7, 8, 9};
        assertArrayEquals(expect, ConnectionManager.pongPayload(ba));
    }

    /**
     * The result is a private copy: the pooled buffer is reused once the packet
     * is released, so the caller's bytes must not alias it.
     */
    @Test
    public void testResultIsACopy() {
        byte[] data = {5, 6};
        ByteArray ba = new ByteArray(data);
        byte[] rv = ConnectionManager.pongPayload(ba);
        assertNotSame(data, rv);
        data[0] = 0;
        assertEquals(5, rv[0]);
    }
}
