package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>The failsafe pass reports its idle closes in two tiers, not one.
 *
 * <p>{@code ntcp.failsafeCloses} counted every idle connection the pumper closed
 * identically, so a pass that closed 40 connections read the same whether those closes
 * ended the sessions of 40 of our tunnels or of peers we hold no tunnels through. The
 * first case costs a replacement build per close and the pool cannot repair it - it can
 * only wait the tunnel out - and the second is housekeeping. Measured over 8h45m the
 * flat counter carried closes that the tunnel pools then blamed on their hops, with
 * nothing beside the close to say which side lost the session.
 *
 * @since 0.9.72+
 */
public class EventPumperFailsafeTierTest {

    /**
     * <p>Builds nothing; every case here calls a static.
     */
    public EventPumperFailsafeTierTest() {
    }

    /** <p>The tier split is recorded beside the total, not instead of it. */
    @Test
    public void bothTiersAreRecorded() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 40, 12);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES, 40);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP, 12);
    }

    /**
     * <p>Closes that hit no hop of ours still record the total and nothing else: the
     * hop counter staying absent means "none", and writing a zero every pass would
     * make a real zero indistinguishable from a pass that closed nothing.
     */
    @Test
    public void closesOutsideOurTunnelsRecordOnlyTheTotal() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 40, 0);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES, 40);
        verify(stats, never()).addRateData(eq(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP), anyLong());
    }

    /** <p>A pass that closed nothing records neither counter. */
    @Test
    public void aPassThatClosedNothingRecordsNothing() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 0, 0);
        verify(stats, never()).addRateData(anyString(), anyLong());
    }

    /** <p>Every close being one of ours is the state that starves the pools. */
    @Test
    public void everyCloseHittingOurHopsIsStillOneSamplePerCounter() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 7, 7);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES, 7);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP, 7);
    }

    /**
     * <p>The guard's own denominator. A pass that kept 30 hop connections open used to
     * report nothing at all, so a fall in {@code failsafeClosesOurHop} could not be
     * told apart from a router that stopped having hops to lose.
     */
    @Test
    public void heldHopConnectionsAreRecorded() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 10, 4, 30);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES, 10);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP, 4);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES_HELD, 30);
    }

    /**
     * <p>A pass that held nothing writes no hold counter, so a real zero stays
     * distinguishable from a pass that closed nothing - the same rule the two close
     * counters follow.
     */
    @Test
    public void aPassThatHeldNothingRecordsNoHoldCounter() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 10, 4, 0);
        verify(stats, never()).addRateData(eq(EventPumper.STAT_FAILSAFE_CLOSES_HELD), anyLong());
    }

    /**
     * <p>The three-argument form is the pre-guard call shape and must keep working
     * unchanged: it records the two close counters and no hold counter.
     */
    @Test
    public void theThreeArgumentFormRecordsNoHoldCounter() {
        StatManager stats = mock(StatManager.class);
        EventPumper.recordFailsafeCloses(stats, 3, 1);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES, 3);
        verify(stats).addRateData(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP, 1);
        verify(stats, never()).addRateData(eq(EventPumper.STAT_FAILSAFE_CLOSES_HELD), anyLong());
    }

    /**
     * <p>The names are what the tuning pages and the log rows quote, and both must be
     * created: {@code StatManager.addRateData()} drops an unknown name with only a
     * DEBUG line, so a counter that is written and never registered reports nothing
     * while looking like a working one.
     */
    @Test
    public void theStatNamesAreTheDocumentedOnes() {
        assertEquals("ntcp.failsafeCloses", EventPumper.STAT_FAILSAFE_CLOSES);
        assertEquals("ntcp.failsafeClosesOurHop", EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP);
        assertEquals("ntcp.failsafeClosesHeld", EventPumper.STAT_FAILSAFE_CLOSES_HELD);
    }

    /** <p>All three counters are registered, the total as a required stat. */
    @Test
    public void bothTierCountersAreRegistered() {
        StatManager stats = mock(StatManager.class);
        NTCPTransport.registerStats(stats);
        verify(stats).createRequiredRateStat(eq(EventPumper.STAT_FAILSAFE_CLOSES), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRateStat(eq(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP), anyString(),
                                     anyString(), any(long[].class));
        verify(stats).createRateStat(eq(EventPumper.STAT_FAILSAFE_CLOSES_HELD), anyString(),
                                     anyString(), any(long[].class));
    }
}
