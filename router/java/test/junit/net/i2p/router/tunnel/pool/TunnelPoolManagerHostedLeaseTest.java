package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.function.BiPredicate;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * <p>Pins how a connect walk is told whether a destination hosted on this router can
 * be reached at all: which copy of the advertisement is read, and what makes one of
 * its leases carry.
 * <p>
 * Measured on a live router on 2026-12-23: connects to a destination hosted here
 * died with an unanswered SYN, 22 of them after walking all eight configured legs,
 * because the walk was told "cannot tell" - our own netdb had no copy of the
 * LeaseSet we had published, and that is exactly the state in which a hosted
 * destination stops answering its own connects.
 *
 * @since 0.9.72+
 */
public class TunnelPoolManagerHostedLeaseTest {

    /** <p>JUnit fixture object; every test calls the static helpers directly. */
    public TunnelPoolManagerHostedLeaseTest() {
    }

    /** <p>A round "now" so the lease dates below read as offsets.</p> */
    private static final long NOW = 10L * 60 * 1000L;

    /** <p>One gateway.</p> */
    private static final Hash GW_A = hashOf("hosted-lease-gateway-a");

    /** <p>A second gateway.</p> */
    private static final Hash GW_B = hashOf("hosted-lease-gateway-b");

    /** <p>A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    /** <p>An advertised set with one lease per gateway/id pair, ending at endTime.</p>
     * @param gateways the gateway of each lease
     * @param tunnelIds the tunnel id of each lease
     * @param endTime the lease end date, in absolute ms
     * @return the set, in the order given
     */
    private static LeaseSet set(Hash[] gateways, long[] tunnelIds, long endTime) {
        LeaseSet ls = new LeaseSet();
        for (int i = 0; i < gateways.length; i++) {
            Lease lease = new Lease();
            lease.setGateway(gateways[i]);
            lease.setTunnelId(new TunnelId(tunnelIds[i]));
            lease.setEndDate(endTime);
            ls.addLease(lease);
        }
        return ls;
    }

    /** <p>Nothing held back, every tunnel held - the trivial answers for most tests.</p> */
    private static int[] count(LeaseSet ls) {
        return TunnelPoolManager.leaseCarryCounts(ls, NOW, gw -> false, (gw, id) -> true);
    }

    // ---- which copy of the advertisement is read ----

    /** <p>The netdb copy wins while it exists - it is what the network is routing on.</p>
     * @since 0.9.72+
     */
    @Test
    public void theNetDbCopyWins() {
        LeaseSet netDb = set(new Hash[] {GW_A}, new long[] {1}, NOW);
        LeaseSet pool = set(new Hash[] {GW_B}, new long[] {2}, NOW);
        assertSame(netDb, TunnelPoolManager.advertisedSetFor(netDb, pool));
    }

    /** <p>With no netdb copy, the pool's own published set is read instead of
     * answering "cannot tell".</p>
     * @since 0.9.72+
     */
    @Test
    public void thePoolCopyIsUsedWhenNetDbHasNone() {
        LeaseSet pool = set(new Hash[] {GW_B}, new long[] {2}, NOW);
        assertSame(pool, TunnelPoolManager.advertisedSetFor(null, pool));
    }

    /** <p>A pool that has never published and a netdb with nothing is still "cannot
     * tell", not zero leases.</p>
     * @since 0.9.72+
     */
    @Test
    public void noCopyAtAllIsNoAnswer() {
        assertNull(TunnelPoolManager.advertisedSetFor(null, null));
    }

    // ---- what makes a lease carry ----

    /** <p>A live lease whose tunnel we hold, at a gateway we can reach, carries.</p>
     * @since 0.9.72+
     */
    @Test
    public void aLeaseWeHoldCarries() {
        LeaseSet ls = set(new Hash[] {GW_A, GW_B}, new long[] {1, 2}, NOW + 5L * 60 * 1000L);
        int[] counts = count(ls);
        assertEquals(2, counts[0]);
        assertEquals(2, counts[1]);
    }

    /**
     * <p>A lease past its end date, by more than the clock-skew allowance the send path
     * allows, is not live and is not counted at all.
     *
     * @since 0.9.72+
     */
    @Test
    public void anExpiredLeaseIsNotLive() {
        LeaseSet ls = set(new Hash[] {GW_A}, new long[] {1},
                          NOW - TunnelPoolManager.LEASE_LIVE_FUDGE_MS - 1);
        int[] counts = count(ls);
        assertEquals(0, counts[0]);
        assertEquals(0, counts[1]);
    }

    /**
     * <p>The skew allowance is inclusive at its boundary, and it is the same quarter of
     * the lease fudge the send path uses, so the walk and the send cannot disagree about
     * which leases count.
     *
     * @since 0.9.72+
     */
    @Test
    public void theSkewAllowanceIsInclusive() {
        LeaseSet ls = set(new Hash[] {GW_A}, new long[] {1},
                          NOW - TunnelPoolManager.LEASE_LIVE_FUDGE_MS);
        assertEquals(1, count(ls)[0]);
    }

    /**
     * <p>A lease at a gateway that is one of our own hops with no transport session is
     * live but cannot carry: the walk should stop rather than spend a leg budget on it.
     *
     * @since 0.9.72+
     */
    @Test
    public void aLeaseAtAnUnreachableHopIsLiveButDoesNotCarry() {
        LeaseSet ls = set(new Hash[] {GW_A, GW_B}, new long[] {1, 2}, NOW + 5L * 60 * 1000L);
        int[] counts = TunnelPoolManager.leaseCarryCounts(ls, NOW, gw -> gw.equals(GW_A),
                                                          (gw, id) -> true);
        assertEquals(2, counts[0]);
        assertEquals(1, counts[1]);
    }

    /**
     * <p>A lease naming a tunnel this pool no longer holds is live but does not carry -
     * the advertisement is standing in for a tunnel that has been replaced.
     *
     * @since 0.9.72+
     */
    @Test
    public void aLeaseNamingADroppedTunnelDoesNotCarry() {
        LeaseSet ls = set(new Hash[] {GW_A, GW_B}, new long[] {1, 2}, NOW + 5L * 60 * 1000L);
        BiPredicate<Hash, TunnelId> holds = (gw, id) -> id.getTunnelId() == 1L;
        int[] counts = TunnelPoolManager.leaseCarryCounts(ls, NOW, gw -> false, holds);
        assertEquals(2, counts[0]);
        assertEquals(1, counts[1]);
    }

    /** <p>An advertised set with no leases answers two zeroes, not null - we host the
     * destination and it has published nothing.</p>
     * @since 0.9.72+
     */
    @Test
    public void anEmptySetAnswersZeroes() {
        int[] counts = count(set(new Hash[0], new long[0], NOW));
        assertEquals(0, counts[0]);
        assertEquals(0, counts[1]);
    }
}
