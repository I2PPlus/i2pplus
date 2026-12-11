package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.crypto.KeyGenerator;
import net.i2p.data.Certificate;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;

/**
 * <p>What the dispatcher records when a transport wins the bid for a message.
 *
 * <p>The path counted four ways to fail - banlisted, self, no transports, all
 * transports - and had no counter for the case that works, so the only record of
 * a successful dispatch was one INFO line per message. That made the line the
 * second loudest in the router, 62,282 records in a 14-minute ring and 11 % of
 * everything at INFO or above, while the failures it was meant to be read
 * against stayed quiet, and it left the success and failure halves of the path
 * impossible to compare. The counter is the replacement for the line, so these
 * pin that the counter actually fires.
 *
 * @since 0.9.72+
 */
public class GetBidsJobAcceptedBidTest {

    /** <p>Context the stats, banlist and profile manager come from. */
    private static RouterContext _ctx;

    /**
     * <p>A peer with real keys, so the identity hash the dispatcher looks up can be
     * computed. Built once: a key pair per case would cost more than the case.
     */
    private static RouterInfo _peer;

    /** <p>Builds a context with the bid counters registered, as the router does. */
    @BeforeClass
    public static void globalSetUp() {
        _ctx = RouterTestHelper.newContext();
        assumeTrue("No RouterContext available", _ctx != null);
        TransportManager.registerStats(_ctx.statManager());
        RouterIdentity ident = new RouterIdentity();
        ident.setCertificate(new Certificate(Certificate.CERTIFICATE_TYPE_NULL, null));
        ident.setPublicKey((PublicKey) KeyGenerator.getInstance().generatePKIKeypair()[0]);
        ident.setSigningPublicKey((SigningPublicKey) KeyGenerator.getInstance().generateSigningKeypair()[0]);
        _peer = new RouterInfo();
        _peer.setIdentity(ident);
    }

    /** <p>The helper's context owns threads this package cannot stop. */
    @AfterClass
    public static void globalTearDown() {
        _ctx = null;
    }

    /** <p>Runs the cases; the path under test is a static call on a mock transport. */
    public GetBidsJobAcceptedBidTest() {
    }

    /**
     * <p>A message queued for that peer, with no transports tried yet.
     *
     * @return the message to dispatch
     */
    private static OutNetMessage message() {
        return new OutNetMessage(_ctx, null, _ctx.clock().now() + 60 * 1000, 500, _peer);
    }

    /**
     * <p>Accepted-bid events counted so far.
     *
     * @return the counter's lifetime event count
     */
    private static long accepted() {
        return _ctx.statManager().getRate(GetBidsJob.STAT_BID_ACCEPTED).getLifetimeEventCount();
    }

    /**
     * <p>A bid that was accepted counts once, carries the bid's latency, and the
     * message reaches the transport that made the bid.
     */
    @Test
    public void anAcceptedBidIsCountedAndHandedToTheTransport() {
        OutNetMessage msg = message();
        Transport transport = mock(Transport.class);
        when(transport.getStyle()).thenReturn("Test");
        TransportBid bid = mock(TransportBid.class);
        when(bid.getTransport()).thenReturn(transport);
        when(bid.getLatencyMs()).thenReturn(25);
        TransportManager tmgr = mock(TransportManager.class);
        when(tmgr.getNextBid(msg)).thenReturn(bid);

        long before = accepted();
        GetBidsJob.getBids(_ctx, tmgr, msg);
        assertEquals("one event for the accepted bid", before + 1, accepted());
        verify(transport).send(msg);
    }

    /**
     * <p>The latency the bid was ranked on is the value carried, not a bare 1 - a
     * counter of successes alone would not say how far the winning transport was.
     */
    @Test
    public void theCounterCarriesTheBidLatency() {
        OutNetMessage msg = message();
        Transport transport = mock(Transport.class);
        when(transport.getStyle()).thenReturn("Test");
        TransportBid bid = mock(TransportBid.class);
        when(bid.getTransport()).thenReturn(transport);
        when(bid.getLatencyMs()).thenReturn(1234);
        TransportManager tmgr = mock(TransportManager.class);
        when(tmgr.getNextBid(msg)).thenReturn(bid);

        RateStat stat = _ctx.statManager().getRate(GetBidsJob.STAT_BID_ACCEPTED);
        Rate minute = stat.getRate(RateConstants.ONE_MINUTE);
        double before = minute.getCurrentTotalValue();
        GetBidsJob.getBids(_ctx, tmgr, msg);
        assertEquals("the bid latency is what the counter holds", 1234d,
                     minute.getCurrentTotalValue() - before, 0.01d);
    }

    /**
     * <p>A message the transports refused is not counted as accepted - otherwise
     * the counter would rise with the failures it exists to be compared with.
     */
    @Test
    public void aRefusedBidIsNotCountedAsAccepted() {
        OutNetMessage msg = message();
        TransportManager tmgr = mock(TransportManager.class);
        when(tmgr.getNextBid(msg)).thenReturn(null);

        long before = accepted();
        GetBidsJob.getBids(_ctx, tmgr, msg);
        assertEquals("no accepted-bid event for a refused bid", before, accepted());
    }
}
