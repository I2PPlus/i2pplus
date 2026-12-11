package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.router.Router;

/**
 * <p>Whether a LeaseSet we hold can still carry a message.
 *
 * <p>The rule these pin is that a send must not go out on a lease whose tunnel
 * has ended. The code used to try twice: first with a quarter of
 * {@link Router#LEASE_FUDGE_FACTOR}, and when that found nothing, again with the
 * whole 30 seconds - so a LeaseSet whose leases had all been dead for up to half
 * a minute was sent on. On a live router that was 301 sends in 79 minutes to two
 * destinations, and every one of them was followed by streaming resends
 * (3,226 of them for one destination) with never an acknowledged SYN-ACK: the
 * send could not land, and it delayed the failure the client needed.
 *
 * @since 0.9.72+
 */
public class StaleLeaseSetDecisionTest {

    /** <p>Base time for the fixtures, far from 0 so a zero default cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>Runs the cases. Each builds its own LeaseSet, so the fixture holds nothing.
     */
    public StaleLeaseSetDecisionTest() {
    }

    /**
     * <p>A lease a few seconds past its end still counts, because our clock and the
     * destination's clock disagree.
     */
    @Test
    public void leaseJustPastItsEndIsStillLive() {
        LeaseSet ls = leaseSet(NOW - 5_000L);
        assertEquals("inside the skew allowance the lease is usable", 1,
                     liveLeases(ls).size());
    }

    /**
     * <p>A lease past the skew allowance is not live - even though the widened
     * second pass this replaces accepted it for up to 30 seconds.
     */
    @Test
    public void leasePastTheSkewAllowanceIsNotLive() {
        LeaseSet ls = leaseSet(NOW - 10_000L);
        assertTrue("10s past the end is outside the 7.5s allowance", liveLeases(ls).isEmpty());
        assertTrue("and the old 30s fudge would have sent it anyway",
                   ls.getLease(0).getEndTime() + Router.LEASE_FUDGE_FACTOR >= NOW);
    }

    /**
     * <p>Only the live leases come back, and in the order the LeaseSet lists them,
     * so the caller's shuffle of a multi-lease set stays a shuffle of the usable
     * ones.
     */
    @Test
    public void onlyLiveLeasesAreReturnedInOrder() {
        LeaseSet ls = new LeaseSet();
        ls.addLease(lease(NOW - 60_000L, 1));
        ls.addLease(lease(NOW + 120_000L, 2));
        ls.addLease(lease(NOW + 30_000L, 3));
        List<Lease> live = liveLeases(ls);
        assertEquals(2, live.size());
        assertEquals(2, live.get(0).getTunnelId().getTunnelId());
        assertEquals(3, live.get(1).getTunnelId().getTunnelId());
    }

    /**
     * <p>A LeaseSet with no leases at all has no live lease, so the caller fails the
     * send rather than selecting from an empty list.
     */
    @Test
    public void emptyLeaseSetHasNoLiveLease() {
        LeaseSet ls = new LeaseSet();
        assertTrue(liveLeases(ls).isEmpty());
    }

    /**
     * <p>Staleness is measured against the newest lease: it is the only one that
     * could still be usable, so a set is stale only once that one has ended.
     */
    @Test
    public void stalenessIsMeasuredAgainstTheNewestLease() {
        LeaseSet ls = new LeaseSet();
        ls.addLease(lease(NOW - 60_000L, 1));
        ls.addLease(lease(NOW + 120_000L, 2));
        assertEquals("still live is not stale", 0,
                     OutboundClientMessageOneShotJob.staleLeaseAgeMs(ls, NOW));

        LeaseSet dead = leaseSet(NOW - 12_000L);
        assertEquals(12_000L, OutboundClientMessageOneShotJob.staleLeaseAgeMs(dead, NOW));
    }

    /**
     * <p>The allowance is a clock-skew allowance, not a licence to use a dead
     * tunnel: it stays a quarter of the router's 30 second LeaseSet fudge, which
     * is what the lease cache and the LeaseSet currency test both use.
     */
    @Test
    public void skewAllowanceIsAQuarterOfTheRouterFudge() {
        assertEquals(Router.LEASE_FUDGE_FACTOR / 4,
                     OutboundClientMessageOneShotJob.LEASE_LIVE_FUDGE_MS);
        assertEquals("7.5s", 7_500L, OutboundClientMessageOneShotJob.LEASE_LIVE_FUDGE_MS);
    }

    /**
     * <p>Runs the decision under test with the shipped allowance.
     *
     * @param ls the LeaseSet held for the destination
     * @return the leases that can still carry a message
     */
    private static List<Lease> liveLeases(LeaseSet ls) {
        return OutboundClientMessageOneShotJob.liveLeases(ls, NOW,
                                                         OutboundClientMessageOneShotJob.LEASE_LIVE_FUDGE_MS);
    }

    /**
     * <p>A one-lease LeaseSet whose only lease ends at endDate.
     *
     * @param endDate the lease's end date in ms
     * @return a LeaseSet holding that lease
     */
    private static LeaseSet leaseSet(long endDate) {
        LeaseSet ls = new LeaseSet();
        ls.addLease(lease(endDate, 1));
        return ls;
    }

    /**
     * <p>One lease.
     *
     * @param endDate the lease's end date in ms
     * @param id the tunnel id the lease names
     * @return a lease naming tunnel {@code id} and ending at {@code endDate}
     */
    private static Lease lease(long endDate, long id) {
        Lease lease = new Lease();
        // A hash the netdb does not hold, padded to length so no context is
        // needed for the digest cache.
        Hash gw = new Hash();
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) id;
        gw.setData(data);
        lease.setGateway(gw);
        lease.setTunnelId(new TunnelId(id));
        lease.setEndDate(endDate);
        return lease;
    }
}
