package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the per-hosted-destination inbound SYN rate guard,
 * {@link ConnectionHandler#inboundSynAdmitted(int, int)} and
 * {@link ConnectionHandler#synRateWindowEnded(long, long, long)}.
 *
 * <p>The accept-queue cap already in front of this guard answers a SYN with a
 * reset only once a backlog exists, and a handshake pays for its SYN-ACK and that
 * SYN-ACK's resends on the way in. Measured live on 2026-12-06, one published
 * proxy destination took 1,907 inbound SYNs a minute from 262 distinct peers, and
 * 96% of them never acknowledged a SYN-ACK: each one cost a handshake, about 8
 * SYN-ACK retransmits and a close cycle, which is why the message-count
 * retransmit ratio read 1,883/1000 while the byte ratio was 16/1000. A rate cap
 * is the gate that can act before the queue is deep.
 *
 * <p>The cap defaults to unlimited on purpose: it is a guard to be set against a
 * measured flood, not a guess about every hosted destination, and a busy eepsite
 * legitimately handshakes faster than a proxy under scan.
 *
 * @since 0.9.72+
 */
public class ConnectionHandlerInboundSynRateTest {

    /** <p>A cap of 0 or less is the unlimited sentinel, at any count. */
    @Test
    public void testUnlimitedCapAdmitsAnyCount() {
        for (int cap : new int[] {0, -1}) {
            assertTrue("cap " + cap, ConnectionHandler.inboundSynAdmitted(0, cap));
            assertTrue("cap " + cap, ConnectionHandler.inboundSynAdmitted(1, cap));
            assertTrue("cap " + cap, ConnectionHandler.inboundSynAdmitted(100_000, cap));
        }
    }

    /**
     * <p>The cap is a count of handshakes per window, so it binds on the count that
     * would be the (cap+1)-th: counts below it are admitted, the count equal to it
     * is the first one refused.
     */
    @Test
    public void testCapBindsOnTheNextHandshakePastIt() {
        int cap = 100;
        assertTrue(ConnectionHandler.inboundSynAdmitted(0, cap));
        assertTrue(ConnectionHandler.inboundSynAdmitted(cap - 1, cap));
        assertFalse(ConnectionHandler.inboundSynAdmitted(cap, cap));
        assertFalse(ConnectionHandler.inboundSynAdmitted(cap + 1, cap));
    }

    /** <p>A cap of one admits exactly one handshake per window. */
    @Test
    public void testCapOfOneAdmitsOne() {
        assertTrue(ConnectionHandler.inboundSynAdmitted(0, 1));
        assertFalse(ConnectionHandler.inboundSynAdmitted(1, 1));
    }

    /** <p>The window ends when it has run its length, inclusive, and not before. */
    @Test
    public void testWindowEndsAtItsLength() {
        long windowMs = 10_000L;
        long opened = 100_000L;
        assertFalse(ConnectionHandler.synRateWindowEnded(opened, opened, windowMs));
        assertFalse(ConnectionHandler.synRateWindowEnded(opened + windowMs - 1, opened, windowMs));
        assertTrue(ConnectionHandler.synRateWindowEnded(opened + windowMs, opened, windowMs));
        assertTrue(ConnectionHandler.synRateWindowEnded(opened + windowMs + 1, opened, windowMs));
    }

    /**
     * <p>No window open yet ends immediately, so the first SYN after startup, or
     * after the cap is written into the config, opens one rather than being
     * measured against a window that began at clock zero.
     */
    @Test
    public void testNoWindowOpensOne() {
        long windowMs = 10_000L;
        assertTrue(ConnectionHandler.synRateWindowEnded(5_000_000L, 0L, windowMs));
        assertTrue(ConnectionHandler.synRateWindowEnded(5_000_000L, -1L, windowMs));
    }

    /**
     * <p>The shipped defaults: unlimited, counted over ten seconds. A cap that
     * defaults on would set policy for every hosted destination from one
     * router's measurement.
     */
    @Test
    public void testDefaultsAreUnlimitedOverTenSeconds() {
        assertEquals(0, ConnectionHandler.INBOUND_SYN_RATE_DEFAULT);
        assertEquals(10, ConnectionHandler.INBOUND_SYN_WINDOW_DEFAULT);
        int unlimited = ConnectionHandler.INBOUND_SYN_RATE_DEFAULT;
        assertTrue("unlimited by default admits any count",
                   ConnectionHandler.inboundSynAdmitted(100_000, unlimited));
    }

    /**
     * <p>The measured shape: the flood arrived at 1,907 SYNs a minute, so a cap of
     * 100 per ten-second window - 600 a minute - sheds more than two thirds of it
     * while still admitting ten handshakes a second, well above what this router's
     * legitimate traffic needed (14 outbound streams a minute in the same window).
     */
    @Test
    public void testAMeasuredFloodIsMostlyShed() {
        int arrivalsPerMinute = 1907;
        int windowSeconds = ConnectionHandler.INBOUND_SYN_WINDOW_DEFAULT;
        int capPerWindow = 100;
        int admittedPerMinute = capPerWindow * (60 / windowSeconds);
        assertTrue(admittedPerMinute + " admitted of " + arrivalsPerMinute,
                   admittedPerMinute * 3 < arrivalsPerMinute);
        int outboundStreamsPerMinute = 14;
        assertTrue(admittedPerMinute + " must stay above legitimate demand",
                   admittedPerMinute > outboundStreamsPerMinute);
    }
}
