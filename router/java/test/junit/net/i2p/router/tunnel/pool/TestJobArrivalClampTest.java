package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The arrival time a tunnel test carries when it goes out in the clear.
 *
 * <p>An unencrypted test is cover traffic for the NetDB replies that share its tunnels,
 * and its arrival field is this router's wall clock to the millisecond - a value every
 * hop of both tunnels reads. Left that way it is a fingerprint: a hop that also carried
 * any other message of ours can match the two by the millisecond, and the same value
 * dates our clock. The arrival is now truncated to whole seconds, which costs the
 * round-trip measurement at most 999ms against a test period of tens of seconds.
 *
 * @since 0.9.72+
 */
public class TestJobArrivalClampTest {

    /** <p>One second, the granularity the arrival is truncated to. */
    private static final long SECOND = 1000L;

    /** <p>A wall-clock time in ms, of the size a running router stamps. */
    private static final long NOW = 1767000000000L;

    /**
     * <p>Builds nothing - the clamp is a static taking the stamped time.
     */
    public TestJobArrivalClampTest() {
    }

    /**
     * <p>The sub-second part is what goes; the second it sits in does not move.
     */
    @Test
    public void onlyTheSubSecondPartIsRemoved() {
        assertEquals(NOW, TestJob.clampTestArrival(NOW + 1));
        assertEquals(NOW, TestJob.clampTestArrival(NOW + SECOND - 1));
        assertEquals(NOW + SECOND, TestJob.clampTestArrival(NOW + SECOND));
    }

    /**
     * <p>An arrival already on a second boundary is returned untouched, so the clamp
     * never shifts a test that happens to start on one.
     */
    @Test
    public void anExactSecondIsUnchanged() {
        for (int i = 0; i < 60; i++) {
            long onSecond = NOW + i * SECOND;
            assertEquals(onSecond, TestJob.clampTestArrival(onSecond));
        }
    }

    /**
     * <p>The clamp only ever moves the time backwards, and never by a whole second, so
     * the measured round trip it feeds stays a real measurement of the same test.
     */
    @Test
    public void theShiftIsNeverNegativeAndNeverAWholeSecond() {
        for (long offset = 0; offset < SECOND; offset++) {
            long arrival = NOW + offset;
            long clamped = TestJob.clampTestArrival(arrival);
            assertTrue("moved backwards by " + (arrival - clamped), clamped <= arrival);
            assertTrue("moved by " + (arrival - clamped) + "ms", arrival - clamped < SECOND);
        }
    }

    /**
     * <p>Zero stays zero. It is not a time a running router stamps, but it is the value
     * an unset field holds, and the clamp must not turn it into something else.
     */
    @Test
    public void zeroStaysZero() {
        assertEquals(0, TestJob.clampTestArrival(0));
    }
}
