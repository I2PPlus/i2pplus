package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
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
 * {@link OutboundClientMessageOneShotJob#leasesWithLivingGateways(List, Predicate)}.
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
     * <p>The unusable lease is held out of the draw and the rest keep the order they
     * were given in, which is the caller's shuffled order - so the choice among what is
     * left stays random.
     */
    @Test
    public void aLeaseOnADeadHopIsHeldOutOfTheDraw() {
        Lease live = lease(1, 0, END);
        Lease dead = lease(2, 1, END);
        Lease other = lease(3, 2, END);
        List<Lease> kept = OutboundClientMessageOneShotJob.leasesWithLivingGateways(
                Arrays.asList(live, dead, other), carriesExcept(1));
        assertEquals(2, kept.size());
        assertSame(live, kept.get(0));
        assertSame(other, kept.get(1));
    }

    /**
     * <p>A LeaseSet whose gateways are all strangers is untouched: nothing is held
     * back, so a send to a remote destination keeps the random draw it had before.
     */
    @Test
    public void aDrawOfStrangersIsLeftAlone() {
        List<Lease> leases = Arrays.asList(lease(1, 0, END), lease(2, 1, END));
        List<Lease> kept = OutboundClientMessageOneShotJob.leasesWithLivingGateways(leases,
                                                                                   l -> true);
        assertEquals(leases.size(), kept.size());
    }

    /**
     * <p>When every gateway is dead the helper answers with nothing, which is how the
     * caller is told there is no evidence for a better choice: it keeps the full draw
     * rather than failing the send. A destination with one lease is the common case for
     * that answer, and failing there would make an unreachable destination unsendable.
     */
    @Test
    public void nothingIsKeptWhenEveryGatewayIsDead() {
        List<Lease> leases = Arrays.asList(lease(1, 0, END), lease(2, 1, END));
        assertTrue(OutboundClientMessageOneShotJob.leasesWithLivingGateways(leases,
                                                                           l -> false).isEmpty());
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
