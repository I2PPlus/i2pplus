package org.cybergarage.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>The two bounds a stream wrapper puts on an untrusted message: how many bytes it
 * will hand over, and how long it may take getting them.
 *
 * <p>Both matter because the peer decides them. A peer that names a huge length in a
 * header decides how much the parser allocates, and a peer that dribbles one byte a
 * second decides how long a connection thread stays busy, so a limit that only counts
 * bytes still lets a connection be held open for the whole read. What these tests pin
 * down is that crossing either bound fails the read that crosses it, and that a read
 * which would cross the byte bound is shortened rather than failed, so the caller sees
 * progress and the next read is the one that reports the problem.
 *
 * @since 0.9.72+
 */
public class LimitedInputStreamTest {

    /** <p>Runs the bound cases; it holds no state. */
    public LimitedInputStreamTest() {}

    /** <p>A stream that never delivers anything, to stand in for a stalled peer.</p> */
    private static final InputStream EMPTY = new InputStream() {
        /** <p>Reports the end of the stream at once. */
        @Override
        public int read() {
            return -1;
        }

        /** <p>Reports the end of the stream at once. */
        @Override
        public int read(byte[] buf, int off, int len) {
            return -1;
        }
    };

    /**
     * <p>Reading one byte past the budget fails on that read, and the bytes up to the
     * budget arrive unchanged.
     *
     * @throws IOException if a read that should succeed fails
     */
    @Test
    public void readingPastTheByteBudgetFails() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("abcd"), 3, 30000);
        assertEquals('a', in.read());
        assertEquals('b', in.read());
        assertEquals('c', in.read());
        try {
            in.read();
            fail("expected the fourth byte to be refused");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("size"));
        }
    }

    /**
     * <p>A stream that ends at the budget is not a failure: the budget is a ceiling,
     * not a promised size.
     *
     * @throws IOException if a read that should succeed fails
     */
    @Test
    public void aStreamEndingAtTheBudgetIsFine() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("abc"), 3, 30000);
        byte[] buf = new byte[16];
        assertEquals(3, in.read(buf, 0, buf.length));
        assertEquals(-1, in.read(buf, 0, buf.length));
    }

    /**
     * <p>A bulk read that would cross the budget is cut to what is left of it, so the
     * caller makes progress and the read after it is the one that reports the overrun.
     *
     * @throws IOException if a read that should succeed fails
     */
    @Test
    public void aBulkReadIsCutToWhatIsLeftOfTheBudget() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("abcdefghij"), 4, 30000);
        byte[] buf = new byte[10];
        assertEquals(4, in.read(buf, 0, buf.length));
        assertEquals("abcd", new String(buf, 0, 4, StandardCharsets.UTF_8));
        try {
            in.read(buf, 0, buf.length);
            fail("expected the next read to be refused");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("size"));
        }
    }

    /**
     * <p>A stalled peer is stopped by the wall-clock bound even though it never sends a
     * byte: the deadline is checked around every read, so a read that blocks past it
     * still fails.
     *
     * @throws IOException if the deadline is not reported
     */
    @Test
    public void aStalledStreamHitsTheDeadline() throws IOException {
        LimitedInputStream in = new LimitedInputStream(EMPTY, 1024, 10);
        try {
            Thread.sleep(30);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            in.read();
            fail("expected the deadline to be reported");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("deadline"));
        }
    }

    /**
     * <p>A bulk read from a stalled peer fails the same way, and a read of zero length
     * is not a read at all.
     *
     * @throws IOException if the deadline is not reported
     */
    @Test
    public void aBulkReadFromAStalledStreamFails() throws IOException {
        LimitedInputStream in = new LimitedInputStream(EMPTY, 1024, 10);
        byte[] buf = new byte[8];
        assertEquals(0, in.read(buf, 0, 0));
        try {
            Thread.sleep(30);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            in.read(buf, 0, buf.length);
            fail("expected the deadline to be reported");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("deadline"));
        }
    }

    /**
     * <p>Skip is bounded by the same budget, so skipping cannot spend the read.
     *
     * @throws IOException if a read that should succeed fails
     */
    @Test
    public void skipIsBoundedByTheBudget() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("abcdefghij"), 4, 30000);
        assertEquals(4, in.skip(100));
        try {
            in.read();
            fail("expected the budget to be spent");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("size"));
        }
    }

    /**
     * <p>Mark and reset are off: a reset could rewind past bytes already counted, and a
     * peer that gets the parser to mark and reread gets more reads out of the same
     * budget.
     *
     * @throws IOException if reset is not refused
     */
    @Test
    public void markAndResetAreNotSupported() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("abc"), 8, 30000);
        assertFalse(in.markSupported());
        try {
            in.reset();
            fail("expected reset to be refused");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Mark"));
        }
    }

    /** <p>A negative budget or a non-positive timeout is a bug in the caller.</p> */
    @Test
    public void theConstructorRejectsAnUnusableBound() {
        try {
            new LimitedInputStream(EMPTY, -1, 1000);
            fail("expected a negative byte budget to be refused");
        } catch (IllegalArgumentException e) {
            // expected
        }
        try {
            new LimitedInputStream(EMPTY, 10, 0);
            fail("expected a zero timeout to be refused");
        } catch (IllegalArgumentException e) {
            // expected
        }
    }

    /**
     * <p>A zero byte budget refuses even the first byte.
     *
     * @throws IOException if the first byte is not refused
     */
    @Test
    public void aZeroByteBudgetRefusesTheFirstByte() throws IOException {
        LimitedInputStream in = new LimitedInputStream(source("a"), 0, 30000);
        try {
            in.read();
            fail("expected the first byte to be refused");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("size"));
        }
    }

    /** <p>A stream over some text, in UTF-8.</p> */
    private static InputStream source(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}
