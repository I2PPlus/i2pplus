package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import org.junit.Assume;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.TunnelId;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.stat.StatManager;

/**
 * <p>Unit tests for how a send chooses among the live leases of a LeaseSet when one
 * of their gateways cannot carry it:
 * {@link OutboundClientMessageOneShotJob#gatewayCarriesBytes(boolean, boolean)} and
 * {@link OutboundClientMessageOneShotJob#leaseGateFlags(List, Predicate, Predicate)}.
 * <p>A lease is an instruction to reach the destination through its gateway, and when
 * that gateway carries one of our own tunnels the transport knows whether it is
 * reachable: with no session, the bytes handed to it never arrive and the send comes
 * back as a reply timeout tens of seconds later. Measured on a live router on
 * 2026-12-22 over 35 minutes, 51 published leases named a gateway this router held no
 * session to, and the sends that rode them are the 16s floor of the self-connect
 * failures - the pool had lost those sessions and the LeaseSet the whole network was
 * holding still named them.
 * <p>A gateway that is not one of our hops is a peer we never talk to directly, so the
 * transport's answer says nothing about the lease and the draw is left alone - the
 * destination would otherwise learn which of its gateways we are connected to.
 *
 * @since 0.9.72+
 */
public class LeaseGatewayPreferenceTest {

    /** <p>End date shared by the fixtures, far from 0 so a zero default cannot pass. */
    private static final long END = 1_700_000_120_000L;

    /**
     * <p>Runs the cases. Each builds its own leases, so the fixture holds nothing.
     */
    public LeaseGatewayPreferenceTest() {
    }

    /**
     * <p>A gateway that carries none of our tunnels is a peer we never talk to, so a
     * missing session is not evidence about the lease and the lease stays in the draw.
     * This is the case that keeps the choice unbiased for a destination we do not host.
     */
    @Test
    public void aGatewayThatIsNotOursIsNotJudged() {
        assertTrue(OutboundClientMessageOneShotJob.gatewayCarriesBytes(false, false));
        assertTrue(OutboundClientMessageOneShotJob.gatewayCarriesBytes(false, true));
    }

    /** <p>A gateway of ours that we hold a session to can carry the message. */
    @Test
    public void ourHopWithASessionCarriesTheMessage() {
        assertTrue(OutboundClientMessageOneShotJob.gatewayCarriesBytes(true, true));
    }

    /**
     * <p>A gateway of ours with no session cannot: the tunnel it names ends at us, so
     * with the session gone nothing handed to it reaches us. This is the case that was
     * being chosen anyway.
     */
    @Test
    public void ourHopWithNoSessionCannotCarryTheMessage() {
        assertFalse(OutboundClientMessageOneShotJob.gatewayCarriesBytes(true, false));
    }

    /**
     * <p>The unusable lease is flagged out of the draw and the rest keep the order they
     * were given in, which is the caller's shuffled order - so the choice among what is
     * left stays random.
     */
    @Test
    public void aLeaseOnADeadHopIsHeldOutOfTheDraw() {
        Lease live = lease(1, 0, END);
        Lease dead = lease(2, 1, END);
        Lease other = lease(3, 2, END);
        int[] flags = OutboundClientMessageOneShotJob.leaseGateFlags(
                Arrays.asList(live, dead, other), carriesExcept(1), always());
        assertEquals(3, flags.length);
        assertTrue(carries(flags[0]));
        assertFalse(carries(flags[1]));
        assertTrue(carries(flags[2]));
    }

    /**
     * <p>A LeaseSet whose gateways are all strangers is untouched: nothing is held
     * back, so a send to a remote destination keeps the random draw it had before.
     */
    @Test
    public void aDrawOfStrangersIsLeftAlone() {
        List<Lease> leases = Arrays.asList(lease(1, 0, END), lease(2, 1, END));
        int[] flags = OutboundClientMessageOneShotJob.leaseGateFlags(leases, always(), always());
        for (int flag : flags) {
            assertTrue(carries(flag));
        }
    }

    /**
     * <p>When every gateway is dead nothing carries, which is how the caller is told
     * there is no better choice to make: it keeps the full draw rather than failing the
     * send. A destination with one lease is the common case for that answer, and failing
     * there would make an unreachable destination unsendable.
     */
    @Test
    public void nothingIsKeptWhenEveryGatewayIsDead() {
        List<Lease> leases = Arrays.asList(lease(1, 0, END), lease(2, 1, END));
        int[] flags = OutboundClientMessageOneShotJob.leaseGateFlags(leases, never(), never());
        for (int flag : flags) {
            assertFalse(carries(flag));
        }
    }

    /**
     * <p>The two questions are answered apart, because the row for "nothing carries"
     * has to say which of the two made a lease unusable: a gateway we hold no session to
     * is a peer problem, a tunnel the pool replaced is our own churn, and the fixes are
     * different. A lease that fails both is attributed to the tunnel, the nearer cause.
     */
    @Test
    public void theTwoReasonsAreRecordedApart() {
        Lease noSession = lease(1, 0, END);
        Lease tunnelGone = lease(2, 1, END);
        List<Lease> leases = Arrays.asList(noSession, tunnelGone);
        int[] flags = OutboundClientMessageOneShotJob.leaseGateFlags(
                leases, carriesExcept(0), carriesExcept(1));
        // The first lease's gateway is the dead one, so it keeps only the tunnel answer;
        // the second names a tunnel we no longer hold, so it keeps only the gateway one.
        assertEquals(OutboundClientMessageOneShotJob.TUNNEL_HELD, flags[0]);
        assertEquals(OutboundClientMessageOneShotJob.GATEWAY_REACHABLE, flags[1]);
    }

    /** <p>A lease that fails both questions is counted once, as the tunnel being gone. */
    @Test
    public void aLeaseFailingBothQuestionsIsAttributedToTheTunnel() {
        int[] flags = OutboundClientMessageOneShotJob.leaseGateFlags(
                Arrays.asList(lease(1, 0, END)), never(), never());
        assertEquals(0, flags[0]);
    }

    /**
     * <p>The row names the destination, how many leases the send had, and the two
     * reasons split - the counts are the finding, and a reader at 3am has no source
     * open to work out which of the two failures this is.
     */
    @Test
    public void theRowSplitsTheReasons() {
        String line = OutboundClientMessageOneShotJob.nothingCarriesLine("[zcdqsi32]", 5, 3, 2);
        assertTrue(line, line.contains("[zcdqsi32]"));
        assertTrue(line, line.contains("Leases: 5"));
        assertTrue(line, line.contains("No session to gateway: 3"));
        assertTrue(line, line.contains("Tunnel no longer ours: 2"));
        assertTrue("an event with no outcome is not a finding", line.contains(" -> "));
    }

    /**
     * <p>Both counters are required, not plain: the plain form registers nothing unless
     * {@code stat.full} is set, and these are the only measurement of the narrowing and
     * of the sends that had nothing to draw - the rows beside them are throttled, and a
     * send that rides a dead gateway reports itself only as a reply timeout.
     */
    @Test
    public void theCountersAreRegisteredWithoutStatFull() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        assertFalse("a router context hides plain stats unless stat.full is set",
                    ctx.getBooleanProperty(StatManager.PROP_STAT_FULL));
        OutboundClientMessageOneShotJob.registerRateStats(ctx.statManager());
        String name = OutboundClientMessageOneShotJob.STAT_LEASE_GATEWAY_HELD_BACK;
        assertNotNull("registered on a stock router", ctx.statManager().getRate(name));
        String nothing = OutboundClientMessageOneShotJob.STAT_LEASE_NOTHING_CARRIES;
        assertNotNull("registered on a stock router", ctx.statManager().getRate(nothing));
    }

    /**
     * <p>A lease that passed the carrying questions is cached for the pair, which is the
     * normal path and the reason the cache exists: a bulk transfer re-draws once and
     * rides the same lease for thousands of sends.
     */
    @Test
    public void aCarryingLeaseIsCachedForThePair() {
        Lease chosen = lease(1, 0, END);
        assertTrue(OutboundClientMessageOneShotJob.cacheChosenLease(chosen,
                                                                    Arrays.asList(chosen)));
    }

    /**
     * <p>When nothing carries, the send still rides some lease - but caching it pins that
     * dead choice to the pair, because the next send reads the cache before it re-draws.
     * The pool republishes on its own cadence and the cache is the only place the stale
     * choice outlives the send that proved it dead.
     */
    @Test
    public void aLeaseKnownNotToCarryIsNotCached() {
        Lease chosen = lease(1, 0, END);
        List<Lease> none = Collections.emptyList();
        assertFalse(OutboundClientMessageOneShotJob.cacheChosenLease(chosen, none));
    }

    /**
     * <p>A lease outside the carrying set is not cached even when the set is not empty -
     * the draw is narrowed to that set, so a lease outside it is one this router has
     * already judged unusable for this send.
     */
    @Test
    public void aLeaseOutsideTheCarryingSetIsNotCached() {
        Lease chosen = lease(1, 0, END);
        Lease other = lease(2, 1, END);
        List<Lease> carrying = Arrays.asList(other);
        assertFalse(OutboundClientMessageOneShotJob.cacheChosenLease(chosen, carrying));
    }

    /** <p>No lease, nothing to cache. */
    @Test
    public void noLeaseIsNeverCached() {
        List<Lease> carrying = Arrays.asList(lease(1, 0, END));
        assertFalse(OutboundClientMessageOneShotJob.cacheChosenLease(null, carrying));
    }

    /** <p>A predicate that answers yes for every lease. */
    private static Predicate<Lease> always() {
        return l -> true;
    }

    /** <p>A predicate that answers no for every lease. */
    private static Predicate<Lease> never() {
        return l -> false;
    }

    /**
     * <p>Whether one {@link OutboundClientMessageOneShotJob#leaseGateFlags} answer means
     * the lease can carry the message - both questions yes.
     *
     * @param flags the flags for one lease
     * @return true if the lease passed both carrying questions
     */
    private static boolean carries(int flags) {
        return (flags & (OutboundClientMessageOneShotJob.GATEWAY_REACHABLE |
                         OutboundClientMessageOneShotJob.TUNNEL_HELD)) ==
               (OutboundClientMessageOneShotJob.GATEWAY_REACHABLE |
                OutboundClientMessageOneShotJob.TUNNEL_HELD);
    }

    /**
     * <p>A lease for a destination we host is only usable if its tunnel is still ours.
     * The LeaseSet a sender works from is a copy, so it can name a tunnel the pool
     * replaced seconds ago, and the reply to whatever leaves on it then has nowhere to
     * land - the eight failed legs and ten re-sent SYNs of the measured self-connect.
     */
    @Test
    public void aHostedLeaseNamingAGoneTunnelIsHeldAside() {
        assertFalse(OutboundClientMessageOneShotJob.leaseReturnsToUs(true, false));
        assertTrue(OutboundClientMessageOneShotJob.leaseReturnsToUs(true, true));
    }

    /**
     * <p>The same question is not asked of a destination we do not host: we never hold
     * the far side's inbound tunnels, so holding back a lease we cannot verify would
     * bias the draw on no evidence at all.
     */
    @Test
    public void aForeignLeaseIsNotJudgedOnTunnelsWeCannotSee() {
        assertTrue(OutboundClientMessageOneShotJob.leaseReturnsToUs(false, false));
        assertTrue(OutboundClientMessageOneShotJob.leaseReturnsToUs(false, true));
    }

    /**
     * <p>The counter is required, not plain: the plain form registers nothing unless
     * {@code stat.full} is set, and this is the only measurement of the narrowing - the
     * row beside it is throttled debug, and a send that rides a dead gateway reports
     * itself only as a reply timeout.
     */
    @Test
    public void theCounterIsRegisteredWithoutStatFull() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        assertFalse("a router context hides plain stats unless stat.full is set",
                    ctx.getBooleanProperty(StatManager.PROP_STAT_FULL));
        OutboundClientMessageOneShotJob.registerRateStats(ctx.statManager());
        String name = OutboundClientMessageOneShotJob.STAT_LEASE_GATEWAY_HELD_BACK;
        assertNotNull("registered on a stock router", ctx.statManager().getRate(name));
    }

    /**
     * <p>A reachability predicate that reports the gateway seeded with {@code deadSeed}
     * as one of our hops with no session, and every other gateway as a stranger.
     *
     * @param deadSeed the position of the set byte naming the unusable gateway
     * @return the predicate to hand to the helper
     */
    private static Predicate<Lease> carriesExcept(int deadSeed) {
        Set<Hash> dead = new HashSet<>(4);
        dead.add(gateway(deadSeed));
        return l -> !dead.contains(l.getGateway());
    }

    /**
     * <p>A lease at one gateway with one tunnel id.
     *
     * @param tunnelId the tunnel the lease names
     * @param gwSeed the position of the set byte naming the gateway
     * @param endDate the lease's end date in ms
     * @return a lease naming that tunnel id at that gateway, ending at {@code endDate}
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
