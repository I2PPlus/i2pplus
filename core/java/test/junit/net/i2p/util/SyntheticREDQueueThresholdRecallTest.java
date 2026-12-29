package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.I2PAppContext;

import org.junit.Test;

/**
 * <p>The thresholds asked of every queue are readable back as the value that was asked.
 *
 * <p>A queue is built with thresholds derived from its own bandwidth, and the fan-out
 * leaves a queue whose ceiling is below the value alone, so the first live instance is
 * not a measurement of the update: it may be a queue the update skipped, or one built
 * after the update from its own pair. The tuner read it that way and reported
 * "Target 2352751 for RED_MIN_THRESHOLD did not take effect -&gt; Runtime still reports
 * 2270320" for an update that had landed on every queue able to take it, then tuned its
 * next step from a number it had never set.
 *
 * <p>These tests pin the pair: what an update asks for is what the read-back reports,
 * while a queue that cannot take the value keeps a valid min-max pair.
 *
 * @since 0.9.72+
 */
public class SyntheticREDQueueThresholdRecallTest {

    /**
     * <p>Runs the threshold recall cases; each test disposes the queues it builds.
     */
    public SyntheticREDQueueThresholdRecallTest() {
    }

    /** <p>Context for the queues under test. */
    private static final I2PAppContext _ctx = I2PAppContext.getGlobalContext();

    /** <p>Bandwidth of the queue with the small ceiling, in bytes per second. */
    private static final int SMALL_BW = 1_000_000;

    /** <p>Low threshold the small-ceiling queue is built with, in bytes. */
    private static final int SMALL_MIN = 10_000;

    /** <p>High threshold the small-ceiling queue is built with, in bytes. */
    private static final int SMALL_MAX = 20_000;

    /** <p>Bandwidth of the queue with the wide ceiling, in bytes per second. */
    private static final int WIDE_BW = 8_000_000;

    /** <p>Low threshold the wide-ceiling queue is built with, in bytes. */
    private static final int WIDE_MIN = 100_000;

    /** <p>High threshold the wide-ceiling queue is built with, in bytes. */
    private static final int WIDE_MAX = 4_000_000;

    /**
     * <p>A low-threshold update reads back as the value asked for, even though the queue
     * created first cannot take it.
     */
    @Test
    public void aLowThresholdUpdateReadsBackAsWhatWasAsked() {
        SyntheticREDQueue small = new SyntheticREDQueue(_ctx, SMALL_BW, SMALL_MIN, SMALL_MAX);
        SyntheticREDQueue wide = new SyntheticREDQueue(_ctx, WIDE_BW, WIDE_MIN, WIDE_MAX);
        try {
            // read the ceiling this queue was built with, before any other test can move it
            int ceiling = small.getMaxThreshold();
            int asked = ceiling * 2;
            SyntheticREDQueue.updateAllMinThresholds(asked);
            assertEquals("the read-back must report the value asked for", asked,
                         SyntheticREDQueue.getCurrentMinThreshold());
            assertEquals("a queue able to take it holds it", asked, wide.getMinThreshold());
            assertTrue("a queue that cannot take it keeps a valid pair",
                       small.getMinThreshold() < small.getMaxThreshold());
        } finally {
            small.dispose();
            wide.dispose();
        }
    }

    /**
     * <p>A high-threshold update reads back the same way.
     */
    @Test
    public void aHighThresholdUpdateReadsBackAsWhatWasAsked() {
        SyntheticREDQueue small = new SyntheticREDQueue(_ctx, SMALL_BW, SMALL_MIN, SMALL_MAX);
        try {
            int asked = small.getMaxThreshold() * 250;
            SyntheticREDQueue.updateAllMaxThresholds(asked);
            assertEquals("the read-back must report the value asked for", asked,
                         SyntheticREDQueue.getCurrentMaxThreshold());
            assertEquals("the queue holds what it took", asked, small.getMaxThreshold());
        } finally {
            small.dispose();
        }
    }

    /**
     * <p>The value an update asked for outlives the queues that held it.
     * <p>Tunnels come and go, so a read-back that only knows what some live queue happens
     * to hold reports nothing at all between them, and the tuner tunes from a -1.
     */
    @Test
    public void theAskedValueOutlivesTheQueueThatHeldIt() {
        SyntheticREDQueue wide = new SyntheticREDQueue(_ctx, WIDE_BW, WIDE_MIN, WIDE_MAX);
        int asked = WIDE_MIN * 3;
        try {
            SyntheticREDQueue.updateAllMinThresholds(asked);
        } finally {
            wide.dispose();
        }
        assertEquals("no live queue may erase what was asked for", asked,
                     SyntheticREDQueue.getCurrentMinThreshold());
    }
}
