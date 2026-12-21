package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What a window of messages is worth in bytes, and keeping the high water mark.
 *
 * <p>Every window figure in streaming counts messages - the Tuner's
 * {@code i2p.streaming.maxWindowSize}, the per-stream ceiling, the pin detector -
 * while the network carries bytes. The two only agree at one message size, and the
 * size is negotiated per stream: 1730 B by default, a 512 B floor, and it moves
 * mid-connection when the two ends renegotiate. A 512-message ceiling is therefore
 * 885 KB in flight on one stream and 256 KB on another, and a decision that shrinks
 * "the window" on a loss signal is shrinking two different byte budgets at once.
 *
 * <p>The helpers are static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowByteViewTest {

    /** <p>Runs the byte-view cases; it holds no state. */
    public ConnectionWindowByteViewTest() {}

    /** <p>The message size streaming negotiates by default, two tunnel messages. */
    private static final int DEFAULT_MTU = 1730;

    /** <p>The floor a renegotiation may take the message size down to. */
    private static final int MIN_MTU = 512;

    /** <p>The recovery floor the Tuner parks its ceiling at, messages. */
    private static final int TUNER_FLOOR = 512;

    /**
     * <p>The two byte budgets one message-count ceiling stands for. At the default
     * message size the Tuner's 512-message floor is 885,760 B in flight; at the
     * negotiated floor it is 262,144 B. The same number is 3.3x of a different
     * budget, which is why the count alone cannot be compared with a bandwidth.
     */
    @Test
    public void theSameWindowIsADifferentBudgetAtEachMessageSize() {
        assertEquals(885_760L, Connection.bytesInFlight(TUNER_FLOOR, DEFAULT_MTU));
        assertEquals(262_144L, Connection.bytesInFlight(TUNER_FLOOR, MIN_MTU));
        assertTrue("the default-size budget should dwarf the floor-size one: " +
                   Connection.bytesInFlight(TUNER_FLOOR, DEFAULT_MTU),
                   Connection.bytesInFlight(TUNER_FLOOR, DEFAULT_MTU) >
                   3 * Connection.bytesInFlight(TUNER_FLOOR, MIN_MTU));
    }

    /** <p>A window or a message size that was never measured is not a budget. */
    @Test
    public void anUnmeasuredWindowOrMessageSizeIsNoBytes() {
        assertEquals(0L, Connection.bytesInFlight(0, DEFAULT_MTU));
        assertEquals(0L, Connection.bytesInFlight(-1, DEFAULT_MTU));
        assertEquals(0L, Connection.bytesInFlight(TUNER_FLOOR, 0));
        assertEquals(0L, Connection.bytesInFlight(TUNER_FLOOR, -1));
    }

    /**
     * <p>The product is a byte count, not a message count, and it does not fit in
     * an int at the sizes a wide window reaches: the 8,192-message absolute ceiling
     * at the default message size is 14 MB, and a window of two million messages is
     * 8 GB. The arithmetic is done in long so the published figure is the budget
     * rather than a wrapped remainder of it.
     */
    @Test
    public void theByteProductDoesNotOverflow() {
        assertEquals(14_172_160L, Connection.bytesInFlight(8192, DEFAULT_MTU));
        assertEquals(8_192_000_000L, Connection.bytesInFlight(2_000_000, 4096));
    }

    /**
     * <p>The high water mark keeps the largest window, not the last one. A loss
     * event cuts a window back inside one round trip, so a peak read on a timer
     * misses the window that grew and fell between two samples - and the pin
     * ceiling and the bytes-in-flight figure are both taken from this number.
     */
    @Test
    public void theHighWaterMarkSurvivesACutBackWindow() {
        int peak = Connection.noteWindowPeak(0, 20);
        assertEquals(20, peak);
        peak = Connection.noteWindowPeak(peak, 900);
        peak = Connection.noteWindowPeak(peak, 30);
        assertEquals("a window cut back by loss must not lower the peak", 900, peak);
        peak = Connection.noteWindowPeak(peak, 901);
        assertEquals(901, peak);
    }
}
