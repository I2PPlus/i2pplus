package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.TunnelId;

/**
 * <p>Whether a send that was told to take a fresh path can actually leave the
 * leg it was using.
 *
 * <p>The delivery leg of a client message is the lease: the dispatch hands the
 * message to our outbound gateway tagged with the lease's tunnel id and gateway.
 * Every rotation signal the streaming layer raises - a stalled stream, a SYN
 * re-sent past {@code SYN_RESEND_ROTATION_SENDS} - replaced only the outbound
 * tunnel, so the leg that had broken was never changed. Measured on a live
 * router: 72,776 lease-cache hits for one destination in four minutes against
 * two lease changes, with 1,484 stall rotations running in the same period and
 * an established stream dying at its head-of-line deadline. These pin that a
 * rotation excludes the lease it left, and that it never leaves nothing to send
 * on.
 *
 * @since 0.9.72+
 */
public class LeaseRotationDecisionTest {

    /** <p>End date shared by the fixtures, far from 0 so a zero default cannot pass. */
    private static final long END = 1_700_000_120_000L;

    /**
     * <p>Runs the cases. Each builds its own leases, so the fixture holds nothing.
     */
    public LeaseRotationDecisionTest() {
    }

    /**
     * <p>A destination re-publishes the same tunnel with a later end date, so the
     * identity that matters is the tunnel at the gateway, and the clock is not
     * part of it. This is the comparison the lease-cache hit uses.
     */
    @Test
    public void sameTunnelAndGatewayIsTheSameLease() {
        Lease published = lease(1, 0, END);
        Lease republished = lease(1, 0, END + 10_000L);
        assertTrue("the same tunnel at the same gateway, later end date",
                   OutboundClientMessageOneShotJob.sameLease(published, republished));
        assertFalse("and Lease.equals() cannot see that, because it compares the end date",
                    published.equals(republished));
    }

    /**
     * <p>A different tunnel id or a different gateway is a different leg, so the
     * rotation has somewhere to go.
     */
    @Test
    public void differentTunnelOrGatewayIsADifferentLease() {
        assertFalse(OutboundClientMessageOneShotJob.sameLease(lease(1, 0, END),
                                                              lease(2, 0, END)));
        assertFalse(OutboundClientMessageOneShotJob.sameLease(lease(1, 0, END),
                                                              lease(1, 1, END)));
    }

    /**
     * <p>No lease is the same as no lease: a rotation with nothing to avoid must
     * not match a real lease, and a null pair is not a match either.
     */
    @Test
    public void nullIsNeverTheSameLease() {
        Lease l = lease(1, 0, END);
        assertFalse(OutboundClientMessageOneShotJob.sameLease(null, l));
        assertFalse(OutboundClientMessageOneShotJob.sameLease(l, null));
        assertFalse(OutboundClientMessageOneShotJob.sameLease(null, null));
    }

    /**
     * <p>The point of the change: a rotation draws a different lease, so the
     * client's request for a fresh path changes the leg that carries the message.
     */
    @Test
    public void rotationExcludesTheLeaseJustLeft() {
        Lease left = lease(1, 0, END);
        List<Lease> out = OutboundClientMessageOneShotJob.leasesExcluding(
                Arrays.asList(left, lease(2, 1, END)), left);
        assertEquals(1, out.size());
        assertEquals(2, out.get(0).getTunnelId().getTunnelId());
    }

    /**
     * <p>The exclusion matches across a re-publication, so a destination that
     * refreshed its LeaseSet cannot have the same tunnel drawn straight back.
     */
    @Test
    public void rotationMatchesTheLeaseAcrossAPublish() {
        Lease left = lease(1, 0, END);
        Lease republished = lease(1, 0, END + 30_000L);
        List<Lease> out = OutboundClientMessageOneShotJob.leasesExcluding(
                Arrays.asList(republished, lease(2, 1, END)), left);
        assertEquals(1, out.size());
        assertEquals(2, out.get(0).getTunnelId().getTunnelId());
    }

    /**
     * <p>A destination with one live lease has no alternative path, and riding it
     * beats failing the send - so the draw keeps the lease it was told to avoid.
     */
    @Test
    public void oneLiveLeaseIsKeptEvenWhenItWasJustLeft() {
        Lease only = lease(1, 0, END);
        List<Lease> in = Arrays.asList(only);
        assertSame("nothing to choose from, so the list is untouched",
                   in, OutboundClientMessageOneShotJob.leasesExcluding(in, only));
    }

    /**
     * <p>Two entries that are both the avoided lease leave an empty draw, and an
     * empty draw would fail a send the destination could still carry. The
     * original list comes back instead.
     */
    @Test
    public void drawIsNeverLeftEmpty() {
        Lease left = lease(1, 0, END);
        List<Lease> in = Arrays.asList(left, lease(1, 0, END + 5_000L));
        List<Lease> out = OutboundClientMessageOneShotJob.leasesExcluding(in, left);
        assertEquals("the only two entries are the same tunnel", 2, out.size());
    }

    /**
     * <p>No rotation, no exclusion: the ordinary send keeps reusing its cached
     * lease, which is what keeps a stream off per-packet flapping.
     */
    @Test
    public void noRotationKeepsTheWholeDraw() {
        List<Lease> in = Arrays.asList(lease(1, 0, END), lease(2, 1, END));
        assertSame(in, OutboundClientMessageOneShotJob.leasesExcluding(in, null));
        assertEquals(2, in.size());
    }

    /**
     * <p>A lease on one of the destination's inbound tunnels.
     *
     * @param tunnelId the destination's inbound tunnel id
     * @param gwSeed names the gateway; distinct seeds give distinct gateways
     * @param endDate the lease's end date in ms
     * @return a lease the caller can put in a LeaseSet
     */
    private static Lease lease(int tunnelId, int gwSeed, long endDate) {
        Lease l = new Lease();
        l.setTunnelId(new TunnelId(tunnelId));
        l.setGateway(gateway(gwSeed));
        l.setEndDate(endDate);
        return l;
    }

    /**
     * <p>A gateway hash the netdb does not hold, padded to length so no context
     * is needed for the digest cache.
     *
     * @param seed the position of the set byte, distinct seeds give distinct hashes
     * @return a hash naming that gateway
     */
    private static Hash gateway(int seed) {
        Hash gw = new Hash();
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[seed] = (byte) 0x7f;
        gw.setData(data);
        return gw;
    }
}
