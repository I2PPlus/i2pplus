package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

/**
 * <p>The Westwood+ estimate is computed from the bytes acknowledged since it was
 * last read, and reading it clears that count and decays the estimate for the idle
 * interval. The peers page reads one rate per peer row and the rate sorter twice
 * per comparison, so a display read was spending a sample the congestion window
 * never got - and moving the window it was only meant to show.
 */
public class BandwidthDisplayReadTest {

    private static RouterContext ctx;

    /**
     * <p>Builds the context the estimator reads its clock from.
     */
    @BeforeClass
    public static void setUp() {
        ctx = RouterTestHelper.newContext();
    }

    /**
     * <p>Holds the sample cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public BandwidthDisplayReadTest() {
    }

    /**
     * <p>A peek leaves the acknowledged bytes where they are, and the next
     * congestion read still finds them: the estimate it returns is built from the
     * sample, not from an interval that had already been emptied.
     *
     * @throws Exception if the accumulator field is not reachable
     */
    @Test
    public void testAPeekLeavesTheSampleForTheWindow() throws Exception {
        PeerState state = mock(PeerState.class);
        when(state.getRTT()).thenReturn(1000);
        SimpleBandwidthEstimator est = new SimpleBandwidthEstimator(ctx, state);
        // the first sample arms the estimator, the second is accumulated for the
        // next window - it is the one a display read used to throw away
        est.addSample(4000);
        est.addSample(8000);
        assertEquals(8000, acked(est));
        est.peekBandwidthEstimate();
        assertEquals(8000, acked(est));
        float sampled = est.getBandwidthEstimate(ctx.clock().now() + 5000L);
        assertEquals(0, acked(est));
        assertTrue(sampled > 0f);
        // and a peek afterwards reports the estimate the window just took
        assertEquals(sampled, est.peekBandwidthEstimate(), 0.0001f);
    }

    /**
     * <p>Two peeks in a row report the same number - a display read neither
     * decays the estimate nor ages it.
     *
     * @throws Exception if the accumulator field is not reachable
     */
    @Test
    public void testRepeatedPeeksAreStable() throws Exception {
        PeerState state = mock(PeerState.class);
        when(state.getRTT()).thenReturn(1000);
        SimpleBandwidthEstimator est = new SimpleBandwidthEstimator(ctx, state);
        est.addSample(4000);
        float first = est.peekBandwidthEstimate();
        for (int i = 0; i < 5; i++)
            assertEquals(first, est.peekBandwidthEstimate(), 0f);
        assertEquals(0, acked(est));
    }

    /**
     * <p>The bytes accumulated but not yet turned into an estimate.
     *
     * @param est the estimator to read
     * @return the accumulated acknowledged bytes, -1 before the first sample
     * @throws Exception if the field is not reachable
     */
    private static int acked(SimpleBandwidthEstimator est) throws Exception {
        Field field = SimpleBandwidthEstimator.class.getDeclaredField("_acked");
        field.setAccessible(true);
        return field.getInt(est);
    }
}
