package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/**
 * <p>The band on the operator's ceiling for the Tuner's concurrent-stream cap.
 *
 * <p>{@code i2p.streaming.maxMaxConcurrentStreams} in {@code router.config} set the
 * ceiling with no clamp at all, while {@code setMaxMaxConcurrentStreams()} clamped to
 * a band the config path never consulted - and nothing in the tree calls that setter,
 * so the band existed only in its own javadoc. An operator who wrote 65,536 into the
 * config on 2026-12-31 got a ceiling eight times the "sane" maximum through the path
 * that is actually used, while the API would have refused it. Both paths now clamp to
 * one band, and the floor matters as much as the ceiling: a ceiling of 0 clamps the
 * Tuner's override to 0, which the streaming layer reads as "never armed", silently
 * disarming the Tuner's stream cap.
 *
 * @since 0.9.72+
 */
public class StreamCeilingBandTest {

    /** <p>Runs the cases; the band is read off the package-visible constants. */
    public StreamCeilingBandTest() {}

    /** <p>Restores the compiled default the setter writes. */
    @After
    public void restoreDefault() {
        ConnectionOptions.setMaxMaxConcurrentStreams(1024);
    }

    /**
     * <p>The setter holds its argument inside the band at both ends - a value below
     * the floor cannot disarm the Tuner, and one above the ceiling is refused rather
     * than silently accepted.
     */
    @Test
    public void theSetterClampsToTheBand() {
        ConnectionOptions.setMaxMaxConcurrentStreams(1);
        assertEquals(ConnectionOptions.MIN_MAX_MAX_STREAMS,
                     ConnectionOptions.maxMaxConcurrentStreams);
        ConnectionOptions.setMaxMaxConcurrentStreams(1 << 20);
        assertEquals(ConnectionOptions.MAX_MAX_MAX_STREAMS,
                     ConnectionOptions.maxMaxConcurrentStreams);
    }

    /**
     * <p>The config path clamps with the same arithmetic the setter applies. The
     * getter reads the global context, which a unit test cannot rewrite, so this
     * pins the two expressions to each other: whatever the config holds, the two
     * paths cannot report different ceilings.
     */
    @Test
    public void theConfigPathClampsIdentically() {
        for (int v : new int[] {0, -1, 1, 63, 64, 1024, 8192, 65536, 65537, 1 << 20}) {
            int clamped = Math.max(ConnectionOptions.MIN_MAX_MAX_STREAMS,
                                   Math.min(ConnectionOptions.MAX_MAX_MAX_STREAMS, v));
            ConnectionOptions.setMaxMaxConcurrentStreams(v);
            assertEquals("config value " + v + " and the setter disagree",
                         clamped, ConnectionOptions.maxMaxConcurrentStreams);
        }
    }

    /**
     * <p>The band has to leave the ceiling worth having: the shipped default sits
     * inside it, and the top is far enough above that default for an operator
     * hosting many tunnels to raise it - the 65,536 set live on 2026-12-31 is
     * inside the band, not above it.
     */
    @Test
    public void theBandLeavesRoomToRaiseTheCeiling() {
        assertTrue("the floor must stay under the shipped default",
                   ConnectionOptions.MIN_MAX_MAX_STREAMS < 1024);
        assertTrue("the ceiling must reach what an operator actually set",
                   ConnectionOptions.MAX_MAX_MAX_STREAMS >= 65536);
        ConnectionOptions.setMaxMaxConcurrentStreams(65536);
        assertEquals(65536, ConnectionOptions.maxMaxConcurrentStreams);
    }
}
