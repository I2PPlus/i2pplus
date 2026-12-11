package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Hash;

/**
 * <p>Unit tests for the severe-send-latency report -
 * {@link TransportImpl#severeLatencyHead(long, Hash, Hash, String, int, long, long)}
 * and {@link TransportImpl#severeLatencyKey(Hash)}.
 * <p>A live router logged 476 of these in 5h 17m and not one of them named the
 * peer the send had gone to: the reader could see that sends were stalling for a
 * minute or more and had nothing to act on, and the router-wide
 * {@code transport.expiredOnQueue*} stats carry no peer either. The line now names
 * the peer and is throttled per peer, so the suppression count the log viewer
 * prints is that peer's own.
 *
 * @since 0.9.72+
 */
public class TransportSevereLatencyTest {

    /** <p>The peer a stalled send went to. */
    private static final Hash PEER =
        SHA256Generator.getInstance().calculateHash("the slow peer".getBytes());

    /** <p>This router's own ident hash. */
    private static final Hash US =
        SHA256Generator.getInstance().calculateHash("our own router".getBytes());

    /**
     * <p>Tests the severe-latency line and its per-peer throttle key.
     */
    public TransportSevereLatencyTest() {}

    /**
     * <p>The line names the peer in the house form for a router: six characters of
     * Base 64, bracketed, so the console links it to that peer's netdb page.
     */
    @Test
    public void theLineNamesThePeer() {
        String head = TransportImpl.severeLatencyHead(62_000L, PEER, US, "TunnelDataMessage",
                                                      1143239149, -1, 60_000L);
        assertTrue(head, head.contains("To: [" + PEER.toShortBase64() + ']'));
    }

    /**
     * <p>A stall against ourselves is named as {@code [Us]}, the same stand-in the
     * tunnel and transport logs use, so a shared log carries no permanent
     * identifier for this router.
     */
    @Test
    public void ourOwnStallIsNotNamedByOurHash() {
        String head = TransportImpl.severeLatencyHead(62_000L, US, US, "TunnelDataMessage",
                                                      1143239149, -1, 60_000L);
        assertTrue(head, head.contains("To: [Us]"));
        assertFalse(head, head.contains(US.toShortBase64()));
    }

    /**
     * <p>The throttle key is one per peer, so the collapsed count the suppressor
     * prints attributes the stall to that peer - the per-peer visibility the
     * router-wide queue stats do not give.
     */
    @Test
    public void theThrottleKeyIsOnePerPeer() {
        Hash other = SHA256Generator.getInstance().calculateHash("another peer".getBytes());
        assertEquals(TransportImpl.severeLatencyKey(PEER), TransportImpl.severeLatencyKey(PEER));
        assertFalse(TransportImpl.severeLatencyKey(PEER).equals(TransportImpl.severeLatencyKey(other)));
        assertTrue(TransportImpl.severeLatencyKey(PEER),
                   TransportImpl.severeLatencyKey(PEER).contains(PEER.toShortBase64()));
    }

    /**
     * <p>Every emitted line stays inside the log width, and the peer rides the same
     * row as the type and message id rather than earning a continuation of its own.
     */
    @Test
    public void everyLineFitsTheLogWidth() {
        String head = TransportImpl.severeLatencyHead(127_000L, PEER, US, "TunnelGatewayMessage",
                                                      2147483647, 4_999L, 120_000L);
        for (String line : head.split("\n"))
            assertTrue("line is " + line.length() + " chars: " + line,
                       line.length() <= TransportImpl.LOG_LINE_LIMIT);
    }

    /**
     * <p>The type, the message id and the durations all stay on the line, so naming
     * the peer did not displace what the report already carried.
     */
    @Test
    public void theLineStillCarriesTypeMessageIdAndDurations() {
        String head = TransportImpl.severeLatencyHead(75_000L, PEER, US, "VariableTunnelBuildMessage",
                                                      42, 1_500L, 40_000L);
        assertTrue(head, head.startsWith("Severe send latency -> 75s from creation to completion"));
        assertTrue(head, head.contains("Type: VariableTunnelBuildMessage"));
        assertTrue(head, head.contains("MsgID: 42"));
        assertTrue(head, head.contains("Send: 1500ms"));
        assertTrue(head, head.contains("Queued: 40s"));
    }
}
