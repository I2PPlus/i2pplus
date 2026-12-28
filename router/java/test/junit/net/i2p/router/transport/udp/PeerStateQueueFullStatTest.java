package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

/**
 * <p>The stat that records a per-peer outbound queue being full.
 *
 * <p>A message dropped because the queue cap was reached was the one event in this
 * path that left no trace: the code logged at INFO and returned, so the Tuner rule
 * that owns that cap ({@code router.peerOutboundQueueSize}) grew on a concurrency
 * refusal instead - a different event the cap cannot affect - and the live router
 * carried the cap at its 2,000-message band ceiling against a shipped 50 with nothing
 * recorded either way. The name is one constant so the emitter in
 * {@link PeerState#add} and the registration in {@link UDPTransport} cannot drift: a
 * stat that is emitted but never registered reads as no events forever, which is how
 * several of the aggregate UDP stats left the Tuner blind before.
 *
 * @since 0.9.72+
 */
public class PeerStateQueueFullStatTest {

    /**
     * <p>Runs the naming cases; nothing here holds state, so the instance is empty.
     */
    public PeerStateQueueFullStatTest() {
    }

    /**
     * <p>The stat name is the one the Tuner cross-references and the console lists, so
     * it is pinned as written rather than left to follow a refactor.
     */
    @Test
    public void theStatNameIsTheOneTheTunerReads() {
        assertEquals("udp.outboundQueueFull", PeerState.STAT_OUTBOUND_QUEUE_FULL);
    }

    /**
     * <p>The stat sits beside the queue-depth stat it is read with, and the two measure
     * different things: one is how many messages are waiting, the other is how many
     * were dropped for waiting behind a full queue.
     */
    @Test
    public void theDropStatIsNotTheDepthStat() {
        assertEquals("udp.outboundQueueDepth", PeerState.STAT_OUTBOUND_QUEUE_DEPTH);
        assertFalse("a drop is not a depth",
                    PeerState.STAT_OUTBOUND_QUEUE_FULL.equals(PeerState.STAT_OUTBOUND_QUEUE_DEPTH));
    }
}
