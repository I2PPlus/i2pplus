package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.VariableTunnelBuildReplyMessage;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>Whether a build request this router dispatched ever reached a transport.
 *
 * <p>The build pools count what they hand to the outbound queue and count what they
 * never hear back about, and the transport's own {@code transport.bidAccepted} covers
 * every message in the router. Nothing joined the two for a build request, so 12,463
 * first-hop expirations blamed a hop for silence over 8h45m with no way to tell a peer
 * that received the request and did not answer from one that never received a byte -
 * the request may have aged out of the outbound queue or found no transport able to
 * bid on it. These two counters are that split.
 *
 * @since 0.9.72+
 */
public class GetBidsJobBuildDispatchTest {

    /** <p>The context under test, wired to a mocked stat manager. */
    private final RouterContext _ctx;

    /** <p>The stat manager the context hands out. */
    private final StatManager _stats;

    /**
     * <p>Builds the context and stat manager every case records into.
     */
    public GetBidsJobBuildDispatchTest() {
        _ctx = mock(RouterContext.class);
        _stats = mock(StatManager.class);
        when(_ctx.statManager()).thenReturn(_stats);
    }

    /**
     * <p>A build request a transport took is recorded with the accepted name and the age
     * it waited at - a request written at the very end of its budget explains a later
     * expiry without implicating the hop.
     */
    @Test
    public void acceptedBuildRequestIsRecordedWithItsAge() {
        OutNetMessage msg = message(TunnelBuildMessage.MESSAGE_TYPE, 1234L);
        GetBidsJob.noteBuildDispatch(_ctx, msg, true);
        verify(_stats).addRateData(GetBidsJob.STAT_BUILD_DISPATCH_ACCEPTED, 1234L);
    }

    /** <p>The short form is the request most client pools send, and counts the same. */
    @Test
    public void shortBuildRequestCountsAsABuildRequest() {
        assertTrue(GetBidsJob.isBuildRequest(ShortTunnelBuildMessage.MESSAGE_TYPE));
        OutNetMessage msg = message(ShortTunnelBuildMessage.MESSAGE_TYPE, 500L);
        GetBidsJob.noteBuildDispatch(_ctx, msg, false);
        verify(_stats).addRateData(GetBidsJob.STAT_BUILD_DISPATCH_REFUSED, 500L);
    }

    /**
     * <p>A request dropped before any transport wrote it lands in the other counter:
     * the hop it was addressed to never received it, so its silence is not the hop's.
     */
    @Test
    public void refusedBuildRequestIsRecordedSeparately() {
        OutNetMessage msg = message(TunnelBuildMessage.MESSAGE_TYPE, 9000L);
        GetBidsJob.noteBuildDispatch(_ctx, msg, false);
        verify(_stats).addRateData(GetBidsJob.STAT_BUILD_DISPATCH_REFUSED, 9000L);
        verify(_stats, never()).addRateData(eq(GetBidsJob.STAT_BUILD_DISPATCH_ACCEPTED), anyLong());
    }

    /**
     * <p>Only our own build requests are counted here. A build <i>reply</i> travels the
     * same path in the opposite direction and belongs to the peer's build, not to a
     * pool waiting for one of its own, and every other message in the router is
     * already covered by {@code transport.bidAccepted}.
     */
    @Test
    public void otherMessagesAreNotCounted() {
        assertFalse(GetBidsJob.isBuildRequest(DatabaseStoreMessage.MESSAGE_TYPE));
        assertFalse(GetBidsJob.isBuildRequest(VariableTunnelBuildReplyMessage.MESSAGE_TYPE));
        OutNetMessage store = message(DatabaseStoreMessage.MESSAGE_TYPE, 700L);
        GetBidsJob.noteBuildDispatch(_ctx, store, true);
        verify(_stats, never()).addRateData(anyString(), anyLong());
    }

    /** <p>Both build request forms are recognised, and nothing else is. */
    @Test
    public void onlyTheTwoBuildRequestFormsMatch() {
        assertTrue(GetBidsJob.isBuildRequest(TunnelBuildMessage.MESSAGE_TYPE));
        assertTrue(GetBidsJob.isBuildRequest(ShortTunnelBuildMessage.MESSAGE_TYPE));
        assertFalse(GetBidsJob.isBuildRequest(-1));
    }

    /**
     * <p>The names are the ones the stats page and the pool's dispatch counters sit
     * beside, and both must be created: an unregistered name is dropped in silence by
     * {@link StatManager#addRateData(String, long)}.
     */
    @Test
    public void theStatNamesAreTheDocumentedOnes() {
        assertEquals("tunnel.buildDispatchTransportAccepted",
                     GetBidsJob.STAT_BUILD_DISPATCH_ACCEPTED);
        assertEquals("tunnel.buildDispatchTransportRefused",
                     GetBidsJob.STAT_BUILD_DISPATCH_REFUSED);
    }

    /** <p>Both counters are registered by the class that owns this dispatch path. */
    @Test
    public void bothCountersAreRegistered() {
        StatManager stats = mock(StatManager.class);
        TransportManager.registerStats(stats);
        verify(stats).createRateStat(eq(GetBidsJob.STAT_BUILD_DISPATCH_ACCEPTED), anyString(),
                                     anyString(), any(long[].class));
        verify(stats).createRateStat(eq(GetBidsJob.STAT_BUILD_DISPATCH_REFUSED), anyString(),
                                     anyString(), any(long[].class));
    }

    /**
     * <p>An outbound message of one type id and one age.
     *
     * @param typeId the I2NP type id the message reports
     * @param lifetime how long it had been queued when the bid ran
     * @return the message to hand to the dispatch recorder
     */
    private static OutNetMessage message(int typeId, long lifetime) {
        OutNetMessage msg = mock(OutNetMessage.class);
        when(msg.getMessageTypeId()).thenReturn(typeId);
        when(msg.getLifetime()).thenReturn(lifetime);
        return msg;
    }
}
