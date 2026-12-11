package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.Arrays;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.StatManager;

/**
 * <p>The outbound-pressure figure the Tuner's dispatch-age and pump rules read.
 *
 * <p>{@code udp.outboundQueueDepth} was registered and read by four rules as the
 * cross-reference for outbound pressure, and nothing ever emitted it: the stats
 * page reported "No lifetime events" while the rules ran, so every one of them
 * read NaN and treated the transport as having no backlog. The aggregate round
 * that already walks the peer set for the window and RTO averages can total the
 * per-peer outbound queues in the same pass - the messages waiting for window
 * and concurrency to come free, which is what those rules size against.
 *
 * @since 0.9.72+
 */
public class PeerStateQueueDepthTest {

    /**
     * <p>JUnit creates one instance per test method; the peers are built per case
     * because each carries its own queue.
     */
    public PeerStateQueueDepthTest() {
    }

    /** <p>The context the peers and their message states read their clock from. */
    private static RouterContext _ctx;

    /**
     * <p>Grabs the context the cases assume, so a run with no router context
     * skips rather than fails.
     */
    @BeforeClass
    public static void checkContext() {
        _ctx = RouterTestHelper.getContext();
    }

    /**
     * <p>Index 6 totals the queued messages across the peer set - a total, not an
     * average, because the pressure a cap is sized against is how many messages
     * are waiting, not how many sit on one peer on average.
     */
    @Test
    public void aggregateTotalsTheQueuedMessages() {
        assumeTrue("No RouterContext available", _ctx != null);
        PeerState busy = peer(500);
        PeerState half = peer(500);
        PeerState idle = peer(500);
        busy.add(state(busy));
        busy.add(state(busy));
        half.add(state(half));
        long[] agg = PeerState.getAggregateStats(Arrays.asList(busy, half, idle));
        assertEquals("three messages waiting, across two of the three peers", 3, agg[6]);
    }

    /**
     * <p>A peer with nothing queued contributes zero and does not pull the total
     * down by division - the figure is a sum.
     */
    @Test
    public void emptyQueuesMeanZeroNotNoData() {
        assumeTrue("No RouterContext available", _ctx != null);
        long[] agg = PeerState.getAggregateStats(Arrays.asList(peer(500), peer(500)));
        assertEquals("peers with empty queues are a real zero backlog", 0, agg[6]);
    }

    /**
     * <p>The name the aggregate emitter writes is registered, and a write to it is
     * counted - the pair the silent drop breaks.
     */
    @Test
    public void depthStatIsRegisteredAndCounted() {
        StatManager stats = new StatManager(_ctx);
        UDPTransport.registerStats(stats);
        String name = PeerState.STAT_OUTBOUND_QUEUE_DEPTH;
        assertNotNull(name + " must be registered, or addRateData() drops it silently",
                      stats.getRate(name));
        stats.addRateData(name, 7);
        assertEquals("the counter must hold the depth written to it", 1,
                     stats.getRate(name).getLifetimeEventCount());
    }

    /**
     * <p>One queued message state, the shape a send takes on its way into the
     * peer's outbound queue.
     *
     * @param peer the peer the state belongs to, which {@link PeerState#add}
     *             requires to match the peer it is added to
     * @return a state holding a mocked message of one MTU
     */
    private static OutboundMessageState state(PeerState peer) {
        return new OutboundMessageState(_ctx, message(889), peer);
    }

    /**
     * <p>A mocked payload of the given size, the form the neighbouring state tests
     * use.
     *
     * @param size the reported message size, in bytes
     * @return a mocked message with an id, a type and that size
     */
    private static I2NPMessage message(int size) {
        I2NPMessage msg = mock(I2NPMessage.class);
        when(msg.getUniqueId()).thenReturn(1852045368L);
        when(msg.getType()).thenReturn(25);
        when(msg.getMessageSize()).thenReturn(size);
        return msg;
    }

    /**
     * <p>Builds one outbound peer carrying a single RTT sample.
     *
     * @param rtt the RTT to seed the peer with, in ms
     * @return a fresh peer with that smoothed RTT
     */
    private static PeerState peer(int rtt) {
        UDPTransport transport = mock(UDPTransport.class);
        Hash hash = mock(Hash.class);
        return new PeerState(_ctx, transport, new InetSocketAddress("127.0.0.1", 11111),
                             hash, false, rtt);
    }
}
