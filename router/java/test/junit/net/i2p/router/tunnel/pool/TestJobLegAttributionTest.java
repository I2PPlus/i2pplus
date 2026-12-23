package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;

import org.junit.Test;

/**
 * <p>Pins which leg of a test round is blamed when the round goes silent.
 * <p>A round trip is a composite of the tunnel it was sent through and the tunnel
 * its reply was to come back on, and until now only the far endpoint of the
 * sending leg was ever probed. Read live on a router on 2026-12-23, that probe
 * named the endpoint as established for all 643 failed outbound rounds and
 * unreachable for none, so the failure population sat entirely outside what the
 * counters could see - and the pools behind it were holding 1-4 GOOD tunnels of 8
 * with the rest stuck untested. These tests hold the two new verdicts and the
 * precedence between them, so one fault cannot be reported as two.
 *
 * @since 0.9.72+
 */
public class TestJobLegAttributionTest {

    /** <p>JUnit fixture object; every test calls the static helpers directly. */
    public TestJobLegAttributionTest() {
    }

    /** <p>A gateway hash for the hop helpers. */
    private static final Hash GW = hashOf("leg-attribution-gateway");

    /** <p>A second hop hash. */
    private static final Hash HOP1 = hashOf("leg-attribution-second-hop");

    /** <p>A wall-clock instant to measure a leg's lifetime against. */
    private static final long NOW = 1_767_000_000_000L;

    /** <p>A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    // ---- the sending leg ----

    /**
     * <p>A round whose sending tunnel died inside its own window explains itself,
     * and nothing else about that round is worth reporting.
     * @since 0.9.72+
     */
    @Test
    public void expiredSendingLegOutranksEveryOtherFault() {
        assertEquals("LegDispatchExpired", TestJob.dispatchLegVerdict(true, true, true));
    }

    /**
     * <p>A partner taken from outside the pool is the test's own compromise, and
     * it outranks a session question: the borrowed tunnel is the thing to name.
     * @since 0.9.72+
     */
    @Test
    public void borrowedSendingLegOutranksNoSession() {
        assertEquals("LegDispatchBorrowed", TestJob.dispatchLegVerdict(false, true, true));
    }

    /**
     * <p>A live tunnel with no transport session to the hop it was handed to
     * cannot carry the round at all.
     * @since 0.9.72+
     */
    @Test
    public void sendingLegWithNoSessionToItsHopIsNamed() {
        assertEquals("LegDispatchNoSession", TestJob.dispatchLegVerdict(false, false, true));
    }

    /** <p>Nothing observable explains the silence. */
    @Test
    public void soundSendingLegIsReportedAsSound() {
        assertEquals("LegDispatchSound", TestJob.dispatchLegVerdict(false, false, false));
    }

    // ---- the reply leg ----

    /**
     * <p>A reply tunnel that expired before the deadline cannot answer, whatever
     * else was true of it.
     * @since 0.9.72+
     */
    @Test
    public void expiredReplyLegOutranksEveryOtherFault() {
        assertEquals("LegReplyExpired", TestJob.replyLegVerdict(true, true, true));
    }

    /**
     * <p>A borrowed reply tunnel outranks being unmeasured - the borrow is why an
     * unmeasured tunnel was in that position at all.
     * @since 0.9.72+
     */
    @Test
    public void borrowedReplyLegOutranksUnmeasured() {
        assertEquals("LegReplyBorrowed", TestJob.replyLegVerdict(false, true, true));
    }

    /**
     * <p>A reply leg that has never completed a round of its own is a fault of the
     * test's partner choice, not of the tunnel under test.
     * @since 0.9.72+
     */
    @Test
    public void unmeasuredReplyLegIsItsOwnBucket() {
        assertEquals("LegReplyUntested", TestJob.replyLegVerdict(false, false, true));
    }

    /** <p>Both legs sound is the honest answer, and it stays a counter. */
    @Test
    public void soundReplyLegIsReportedAsSound() {
        assertEquals("LegReplySound", TestJob.replyLegVerdict(false, false, false));
    }

    // ---- the row ----

    /**
     * <p>Two sound legs write no row: the counters already carry the rate, and a
     * row per unexplained failure would be a second copy of the failure rate.
     * @since 0.9.72+
     */
    @Test
    public void twoSoundLegsWriteNothing() {
        assertNull(TestJob.legFaultWords("LegDispatchSound", "LegReplySound"));
        assertNull(TestJob.legFaultWords(null, null));
    }

    /**
     * <p>The sending leg is named first - a round that never left cannot be
     * blamed on the leg its reply was to arrive on.
     * @since 0.9.72+
     */
    @Test
    public void sendingLegFaultWinsOverReplyLegFault() {
        assertEquals("No transport session to the hop it was handed to",
                     TestJob.legFaultWords("LegDispatchNoSession", "LegReplyUntested"));
    }

    /** <p>With the sending leg sound, the reply leg's fault is the finding. */
    @Test
    public void replyLegFaultIsNamedWhenTheSendingLegIsSound() {
        assertEquals("The reply tunnel expired before the deadline",
                     TestJob.legFaultWords("LegDispatchSound", "LegReplyExpired"));
    }

    // ---- which hop a leg was handed to ----

    /**
     * <p>An inbound tunnel is entered at its gateway.
     * @since 0.9.72+
     */
    @Test
    public void inboundLegIsHandedToItsGateway() {
        TunnelInfo in = mock(TunnelInfo.class);
        when(in.isInbound()).thenReturn(Boolean.TRUE);
        when(in.getPeer(0)).thenReturn(GW);
        assertEquals(GW, TestJob.buildRequestHop(in));
    }

    /**
     * <p>An outbound tunnel is entered by us, so the hop we contact is its second.
     * @since 0.9.72+
     */
    @Test
    public void outboundLegIsHandedToItsSecondHop() {
        TunnelInfo out = mock(TunnelInfo.class);
        when(out.isInbound()).thenReturn(Boolean.FALSE);
        when(out.getLength()).thenReturn(3);
        when(out.getPeer(1)).thenReturn(HOP1);
        assertEquals(HOP1, TestJob.buildRequestHop(out));
    }

    /**
     * <p>A single-hop outbound tunnel has no remote hop to hand anything to, so
     * the session question cannot be asked of it.
     * @since 0.9.72+
     */
    @Test
    public void singleHopOutboundLegHasNoHopToName() {
        TunnelInfo out = mock(TunnelInfo.class);
        when(out.isInbound()).thenReturn(Boolean.FALSE);
        when(out.getLength()).thenReturn(1);
        assertNull(TestJob.buildRequestHop(out));
    }

    // ---- naming a leg in the row ----

    /**
     * <p>An unknown leg says so rather than printing nothing in the middle of a
     * sentence.
     * @since 0.9.72+
     */
    @Test
    public void unknownLegIsNamedNone() {
        assertEquals("none", TestJob.tunnelLabel(null));
    }

    /**
     * <p>A client tunnel is named by direction and destination, with no hop list:
     * this row is written once per explained failure, and the full form would
     * spend the whole line on hops.
     * @since 0.9.72+
     */
    @Test
    public void clientLegIsNamedByDirectionAndDestination() {
        TunnelInfo out = mock(TunnelInfo.class);
        when(out.isInbound()).thenReturn(Boolean.FALSE);
        when(out.getDestination()).thenReturn(GW);
        when(out.toShortName()).thenReturn(" [skank.i2p / qiii4iqr]");
        assertEquals("Outbound Client tunnel [skank.i2p / qiii4iqr]", TestJob.tunnelLabel(out));
    }

    /** <p>An exploratory tunnel has no destination to name. */
    @Test
    public void exploratoryLegIsNamedByDirectionAlone() {
        TunnelInfo in = mock(TunnelInfo.class);
        when(in.isInbound()).thenReturn(Boolean.TRUE);
        when(in.toShortName()).thenReturn("");
        assertEquals("Inbound Exploratory tunnel", TestJob.tunnelLabel(in));
    }

    // ---- the lifetime the row prints beside each leg ----

    /**
     * <p>A leg that is still live reports what it had left, so a verdict of
     * "expired first" can be checked against the number rather than taken on
     * trust.
     * @since 0.9.72+
     */
    @Test
    public void liveLegReportsWhatItHadLeft() {
        assertEquals("had 9m left", TestJob.lifetimeWords(NOW + 9 * 60 * 1000L, NOW));
    }

    /**
     * <p>A leg whose lifetime ended before the deadline reports how long ago, not
     * an epoch timestamp.
     * @since 0.9.72+
     */
    @Test
    public void deadLegReportsHowLongAgo() {
        assertEquals("expired 12s ago", TestJob.lifetimeWords(NOW - 12 * 1000L, NOW));
    }

    /**
     * <p>Expiring exactly at the deadline is the same case the verdict treats as
     * expired - the two must not disagree about the boundary.
     * @since 0.9.72+
     */
    @Test
    public void expiringAtTheDeadlineCountsAsExpired() {
        assertEquals("expired 0ms ago", TestJob.lifetimeWords(NOW, NOW));
    }
}
