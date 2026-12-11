package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Whether the retransmit ceiling the Tuner picks sits above the latency of the
 * peers it governs.
 *
 * <p>The ceiling is one global number and peer latencies are a spread. Tuned
 * from the router-average confirm RTT, it walks down to its floor - 3s measured
 * on a live router whose average confirm time was 117ms - and every peer whose
 * own RTT is above the floor then has its retransmit timer expire before its ACK
 * can return. That reads as loss, collapses the send window to one MTU, and
 * makes a healthy slow peer useless for transit. The average cannot see that
 * tail; the per-peer estimate and the clamp count added to
 * {@link PeerState#getAggregateStats} can, and {@code Tuner#rtoCeilingFloorMs}
 * holds the ceiling at it.
 *
 * @since 0.9.72+
 */
public class PeerStateRtoCeilingTest {

    /**
     * <p>JUnit creates one instance per test method; the peers are built per case
     * because each carries its own latency sample.
     */
    public PeerStateRtoCeilingTest() {
    }

    /** <p>The context the peers read their clock and their MTU from. */
    private static RouterContext _ctx;

    /**
     * <p>Grabs the context the peer cases assume, so a run with no router context
     * skips rather than fails.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /**
     * <p>The RFC 2988 estimate: the smoothed RTT plus four deviations. A peer's
     * first sample seeds the deviation at half the RTT, so one sample of 1s
     * yields an estimate of 3s, and that is the number a 3s ceiling is level
     * with - not the 1s RTT the Tuner's average-based floor is built from.
     */
    @Test
    public void estimateIsRttPlusFourDeviations() {
        assertEquals(1000 + (500 << 2), PeerState.rtoEstimate(1000, 500));
        assertEquals(2000 + (100 << 2), PeerState.rtoEstimate(2000, 100));
    }

    /**
     * <p>A peer with no latency sample has no estimate, so it must not drag the
     * worst-peer figure up or count as clamped - a freshly built peer is not
     * evidence about the ceiling.
     */
    @Test
    public void noSampleMeansNoEstimate() {
        assertEquals(0, PeerState.rtoEstimate(0, 0));
        assertEquals(0, PeerState.rtoEstimate(-1, 5000));
    }

    /**
     * <p>A large deviation is shifted left, so the estimate is computed in long
     * arithmetic and saturates rather than wrapping negative - a wrapped value
     * would read as the lowest latency in the set.
     */
    @Test
    public void estimateSaturatesInsteadOfWrapping() {
        assertEquals(Integer.MAX_VALUE, PeerState.rtoEstimate(Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertTrue(PeerState.rtoEstimate(2_000_000_000, 1_000_000_000) > 0);
    }

    /**
     * <p>The aggregate reports where the slowest peer's own estimate sits and how
     * many peers the ceiling is holding under it. With the ceiling at the 3s the
     * ladder walks it to, a peer sampled at 2s RTT is clamped and a peer at 500ms
     * is not, and the two counts are what a tuner needs to move the ceiling.
     */
    @Test
    public void aggregateNamesTheTailAndCountsTheClamp() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        int saved = PeerState.getMaxRTO();
        try {
            PeerState.setMaxRTO(3000);
            long[] agg = PeerState.getAggregateStats(Arrays.asList(peer(500), peer(2000)));
            assertTrue("the raw average cannot see the tail: " + agg[1] + " vs " + agg[4],
                       agg[4] > agg[1]);
            assertEquals("the slowest peer's estimate is 3x its first RTT sample",
                         6000, agg[4]);
            assertEquals("one of the two peers is held under the ceiling", 1, agg[5]);
        } finally {
            PeerState.setMaxRTO(saved);
        }
    }

    /**
     * <p>Raise the ceiling to the tail and the clamp count goes to zero while the
     * fast peer's own timer is untouched - which is why raising the ceiling is
     * nearly free: a peer retransmits on its own estimate, and the ceiling only
     * ever binds the slow ones.
     */
    @Test
    public void ceilingAtTheTailClampsNobody() {
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        int saved = PeerState.getMaxRTO();
        try {
            PeerState.setMaxRTO(6000);
            long[] agg = PeerState.getAggregateStats(Arrays.asList(peer(500), peer(2000)));
            assertEquals(0, agg[5]);
            assertEquals(6000, agg[4]);
            // the fast peer schedules on its own estimate, not on the ceiling
            assertTrue("the fast peer's timer stays well under the ceiling",
                       agg[3] < 6000);
        } finally {
            PeerState.setMaxRTO(saved);
        }
    }

    /**
     * <p>No peers means no aggregate, and the caller reads that as "no data" rather
     * than as zeros - a zero would look like a healthy transport with no tail.
     */
    @Test
    public void noPeersMeansNoAggregate() {
        assertNull(PeerState.getAggregateStats(null));
        assertNull(PeerState.getAggregateStats(Collections.<PeerState>emptyList()));
    }

    /**
     * <p>Builds one outbound peer carrying a single RTT sample, the state a peer
     * reaches the first time an ACK comes back.
     *
     * @param rtt the RTT to seed the peer with, in ms
     * @return an outbound peer whose smoothed RTT, deviation and RTO all come
     *         from that one sample
     */
    private PeerState peer(int rtt) {
        UDPTransport transport = mock(UDPTransport.class);
        Hash hash = mock(Hash.class);
        return new PeerState(_ctx, transport, new InetSocketAddress("127.0.0.1", 11111),
                             hash, false, rtt);
    }
}
