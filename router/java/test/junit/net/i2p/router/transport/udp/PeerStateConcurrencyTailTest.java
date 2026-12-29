package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.util.Arrays;

import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.StatManager;

/**
 * <p>The per-peer concurrency tail the aggregate round now reports beside its mean.
 *
 * <p>Every concurrency rule reads {@code udp.avgConcurrentMsgs}, a mean over the peer
 * set, and the per-peer cap it tunes is enforced one peer at a time: a router that
 * recorded 167,737 concurrency refusals in 21 minutes was refusing roughly 8,000 a
 * minute while the same stat reported a healthy mean of 330 messages. A mean cannot
 * tell a peer set with half its peers pinned at the cap from one evenly spread across
 * it, so the shrink side of those rules could not be judged at all. Index 7 of
 * {@link PeerState#getAggregateStats(java.util.Collection)} is the busiest peer's
 * in-flight count, which is what a refusal is made of.
 *
 * @since 0.9.72+
 */
public class PeerStateConcurrencyTailTest {

    /**
     * <p>JUnit creates one instance per test method; the peers are built per case
     * because each carries its own limit.
     */
    public PeerStateConcurrencyTailTest() {
    }

    /** <p>The context the peers read their clock from. */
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
     * <p>Index 7 is the maximum, not another average: the peer that got refused is the
     * one a cap has to be sized against.
     */
    @Test
    public void aggregateReportsTheBusiestPeer() {
        assumeTrue("No RouterContext available", _ctx != null);
        PeerState idle = peer(500);
        PeerState busy = peer(500);
        PeerState mid = peer(500);
        idle.setConcurrentLimit(16);
        busy.setConcurrentLimit(256);
        mid.setConcurrentLimit(64);
        long[] agg = PeerState.getAggregateStats(Arrays.asList(idle, busy, mid));
        assertEquals("the busiest peer's in-flight count", 256, agg[7]);
        assertEquals("the mean beside it, for the comparison the rules already make",
                     112, agg[2]);
    }

    /**
     * <p>A peer set where nobody is sending is a real zero, not missing data - the
     * same distinction the queue-depth total has to keep, since a rule that reads
     * missing data holds the cap where it is.
     */
    @Test
    public void idlePeerSetIsARealZero() {
        assumeTrue("No RouterContext available", _ctx != null);
        PeerState one = peer(500);
        PeerState two = peer(500);
        one.setConcurrentLimit(0);
        two.setConcurrentLimit(0);
        long[] agg = PeerState.getAggregateStats(Arrays.asList(one, two));
        assertEquals("no peer holding anything is a measured zero", 0, agg[7]);
    }

    /**
     * <p>The tail is the peer set's worst case, so a single busy peer among idle ones
     * has to show - the shape the refusals actually arrive in.
     */
    @Test
    public void oneBusyPeerAmongIdleOnesShowsUp() {
        assumeTrue("No RouterContext available", _ctx != null);
        PeerState busy = peer(500);
        busy.setConcurrentLimit(200);
        long[] agg = PeerState.getAggregateStats(Arrays.asList(busy, peer(500), peer(500),
                                                               peer(500)));
        assertEquals("one pinned peer out of four", 200, agg[7]);
    }

    /**
     * <p>The name the aggregate emitter writes is registered, and a write to it is
     * counted - the pair the silent drop breaks.
     */
    @Test
    public void tailStatIsRegisteredAndCounted() {
        StatManager stats = new StatManager(_ctx);
        UDPTransport.registerStats(stats);
        String name = PeerState.STAT_WORST_CONCURRENT_MSGS;
        assertNotNull(name + " must be registered, or addRateData() drops it silently",
                      stats.getRate(name));
        stats.addRateData(name, 256);
        assertEquals("the counter must hold the tail written to it", 1,
                     stats.getRate(name).getLifetimeEventCount());
    }

    /**
     * <p>Builds one outbound peer carrying a single RTT sample, with whatever
     * in-flight limit it starts at.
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
