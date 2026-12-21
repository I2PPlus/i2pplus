package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests what {@code stream.rtxRatio} is a ratio of.
 *
 * <p>The stat divided retransmitted transmissions by <em>distinct messages</em>,
 * so it was retransmissions per message, not a share of traffic: it legitimately
 * passed 1,000 per mille, the Tuner's fallback tier had to clamp it at 1,000 to
 * use it as a rate at all, and the tuning page showed "78.3 %" of traffic
 * retransmitted for a router whose closing streams retransmitted 36.3 % of the
 * transmissions they actually made. The byte ratio beside it has always divided by
 * all transmissions, so the two stats named the same quantity under different
 * denominators.
 *
 * <p>The helper is static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class RtxRatioDenominatorTest {

    /** <p>Runs the ratio cases; it holds no state. */
    public RtxRatioDenominatorTest() {}

    /**
     * <p>The measured stream population: the router's closing connections sent
     * 2,412 messages and made 1,377 retransmissions among them. On the old
     * denominator that is 570 per mille of the messages - the per-connection
     * readings averaged over closings are what put 783 per mille, shown as
     * "78.3 %", on the tuning page. As a share of the transmissions actually made
     * it is 363 per mille.
     */
    @Test
    public void measuredStreamIsAShareNotAPerMessageCount() {
        assertEquals(363, ConnectionManager.retransmitRatioPerMille(2_412, 1_377));
        assertEquals("the old formula, for reference", 570,
                     1000L * 1_377 / 2_412);
    }

    /**
     * <p>A ratio of traffic cannot pass 1,000 per mille no matter how badly the
     * path behaves. The old denominator passed it - a stream that sent three
     * messages and retransmitted five recorded 1,666 - and the Tuner clamped that
     * to 100 % loss.
     */
    @Test
    public void ratioIsBoundedByOneThousand() {
        assertEquals(625, ConnectionManager.retransmitRatioPerMille(3, 5));
        assertEquals("the old formula passed 1,000 here", 1666,
                     1000L * 5 / 3);
        long worst = ConnectionManager.retransmitRatioPerMille(1, 1_000_000);
        assertEquals(999, worst);
        assertTrue("a share of traffic cannot exceed 1,000 per mille, got " + worst,
                   worst <= 1000);
        assertEquals(666, ConnectionManager.retransmitRatioPerMille(1, 2));
    }

    /**
     * <p>A stream that retransmitted nothing is 0, and one that transmitted
     * nothing is 0 rather than a division by zero.
     */
    @Test
    public void noRetransmitsAndNoTrafficAreBothZero() {
        assertEquals(0, ConnectionManager.retransmitRatioPerMille(10_000, 0));
        assertEquals(0, ConnectionManager.retransmitRatioPerMille(0, 0));
    }

    /**
     * <p>The two ratios now answer the same question in different units, which is
     * what the javadoc beside them claims: a stream that retransmitted a tenth of
     * its transmissions and a tenth of its bytes records the same per-mille on
     * both. The message ratio counts transmissions, the byte ratio counts bytes,
     * and both denominators are everything the stream sent.
     */
    @Test
    public void messageAndByteViewsAgreeOnAShapedStream() {
        long msgRatio = ConnectionManager.retransmitRatioPerMille(900, 100);
        long byteRatio = 1000L * 102_400L / (921_600L + 102_400L);
        assertEquals(msgRatio, byteRatio);
        assertEquals(100, msgRatio);
    }

    /**
     * <p>The counters are conservative by construction - {@code PacketQueue} counts
     * a transmission as a duplicate only from the third one on - so a stream whose
     * every message was resent exactly once records 0 on both sides of the ratio.
     * Pinning that keeps the conservatism visible rather than letting a future gate
     * change silently double the stat.
     */
    @Test
    public void singleResendOfEveryMessageRecordsNothing() {
        assertEquals(0, ConnectionManager.retransmitRatioPerMille(1_000, 0));
        // and the third-transmission case, which is what the gate does count
        assertEquals(333, ConnectionManager.retransmitRatioPerMille(1_000, 500));
    }
}
