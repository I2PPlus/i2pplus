package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;

import org.junit.Test;

/**
 * <p>Contract tests for {@link TunnelPool#partnerPreferenceTier(TunnelInfo)} and
 * the adjacency overload, plus {@link TestJob#adjacentHopPeers(TunnelInfo)}.
 *
 * <p>A test round is a composite of the tunnel under test and the partner its
 * reply arrives through, and one pass/fail bit cannot separate them.  Choosing
 * partners uniformly at random therefore injects noise that looks exactly like
 * a failing tunnel: a partner whose gateway has gone quiet since the tunnel was
 * built still passes every status gate, because those gates inspect the tunnel
 * and never its peers.
 *
 * <p>The adjacency half pins a different claim: an outbound round's reply is
 * injected by a router that is not ours, so naming a partner whose gateway that
 * router already reaches removes a hop the reply can be lost on - while never
 * promoting a partner we have not measured over one we have.
 *
 * <p>These pin the ranking only.  The full selection needs a live pool, and
 * the behavioural question — whether preferring proven partners improves the
 * round trip — is answered on a running router, not here.
 *
 * @since 0.9.71+
 */
public class TestJobPartnerPreferenceTest {

    private static TunnelInfo tunnel(TunnelTestStatus status, long lastRealTraffic, long verified) {
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getTestStatus()).thenReturn(status);
        when(t.getLastRealTraffic()).thenReturn(lastRealTraffic);
        when(t.getVerifiedBytesTransferred()).thenReturn(verified);
        return t;
    }

    /** <p>GOOD plus real traffic is the only tier that proves the tunnel works. */
    @Test
    public void goodAndLiveIsTheBestTier() {
        assertEquals(0, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.GOOD, 1_000L, 4096L)));
    }

    @Test
    public void goodWithoutTrafficIsNext() {
        assertEquals(1, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.GOOD, 0L, 0L)));
    }

    @Test
    public void liveButUntestedIsNextAgain() {
        assertEquals(2, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.UNTESTED, 1_000L, 0L)));
    }

    /**
     * <p>The floor must be the previous behaviour: anything passing the scan
     * gates is still selectable.  If a candidate can score no worse than the
     * old uniform-random choice, this preference cannot reject a working
     * partner and therefore cannot make the round trip worse.
     */
    @Test
    public void anythingElseIsTheFloorNotDisqualified() {
        assertEquals(3, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.UNTESTED, 0L, 0L)));
        assertEquals(3, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.TESTING, 0L, 0L)));
    }

    /**
     * <p>Receiving traffic is the strongest available proof, so a tunnel that has
     * received some outranks one that has only sent.  Both count as live: for
     * an inbound partner, receiving data means its gateway is delivering, which
     * is precisely the property the status gates cannot see.
     */
    @Test
    public void eitherDirectionOfTrafficCountsAsLive() {
        assertEquals("receiving only", 2, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.UNTESTED, 5_000L, 0L)));
        assertEquals("sending only", 2, TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.UNTESTED, 0L, 5_000L)));
    }

    /** <p>A FAILING tunnel should not outrank an untested one purely on traffic. */
    @Test
    public void failingIsNotPromotedToTheTopTier() {
        assertTrue(TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.FAILING, 5_000L, 5_000L)) > 0);
        assertTrue(TunnelPool.partnerPreferenceTier(
                tunnel(TunnelTestStatus.FAILED, 5_000L, 5_000L)) > 0);
    }

    @Test
    public void tiersAreStrictlyOrdered() {
        int best = TunnelPool.partnerPreferenceTier(tunnel(TunnelTestStatus.GOOD, 1L, 1L));
        int worst = TunnelPool.partnerPreferenceTier(tunnel(TunnelTestStatus.TESTING, 0L, 0L));
        assertTrue("the best candidate must score strictly better than the floor",
                   best < worst);
    }

    /**
     * <p>A candidate tunnel whose gateway (hop 0) is a known router, for the
     * adjacency preference, which reads nothing else about the candidate.
     */
    private static TunnelInfo gatewayTunnel(TunnelTestStatus status, Hash gateway) {
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getTestStatus()).thenReturn(status);
        when(t.getLastRealTraffic()).thenReturn(0L);
        when(t.getVerifiedBytesTransferred()).thenReturn(0L);
        when(t.getPeer(0)).thenReturn(gateway);
        return t;
    }

    /** <p>A hash built from a name short enough to read in a failure message. */
    private static Hash hash(String name) {
        byte[] bytes = new byte[Hash.HASH_LENGTH];
        byte[] src = name.getBytes();
        System.arraycopy(src, 0, bytes, 0, Math.min(src.length, bytes.length));
        return new Hash(bytes);
    }

    /** <p>A router the round's far end already holds a session with. */
    private static final Hash FAR = hash("far-end-of-the-tunnel-under-test-xx");

    /** <p>A router the round's far end has never met. */
    private static final Hash STRANGER = hash("stranger-xxxxxxxxxxxxxxxxxxxxxxxxxxx");

    /**
     * <p>An outbound round's reply is injected into the partner tunnel by the far
     * end of the tunnel under test, at the partner's gateway. When that gateway is
     * a router the far end already holds a session with, the reply has one less
     * hop to be lost on, so that partner must win the choice against an otherwise
     * identical one.
     * @since 0.9.72+
     */
    @Test
    public void adjacentGatewayBeatsAnIdenticalPartner() {
        TunnelInfo adjacent = gatewayTunnel(TunnelTestStatus.GOOD, FAR);
        TunnelInfo stranger = gatewayTunnel(TunnelTestStatus.GOOD, STRANGER);
        int adj = TunnelPool.partnerPreferenceTier(adjacent, Collections.singleton(FAR));
        int plain = TunnelPool.partnerPreferenceTier(stranger, Collections.singleton(FAR));
        assertTrue(adj + " !< " + plain, adj < plain);
    }

    /**
     * <p>Adjacency is a tie-breaker between partners we already measured, not a
     * reason to hand a round to one we have not. An untested partner the far end
     * can reach must still lose to a GOOD one it cannot, or this preference would
     * trade a known-good reply leg for a hoped-for one.
     * @since 0.9.72+
     */
    @Test
    public void adjacencyNeverPromotesAnUntestedPartnerAboveAGoodOne() {
        int adjacentUntested = TunnelPool.partnerPreferenceTier(
                gatewayTunnel(TunnelTestStatus.UNTESTED, FAR), Collections.singleton(FAR));
        int goodStranger = TunnelPool.partnerPreferenceTier(
                gatewayTunnel(TunnelTestStatus.GOOD, STRANGER), Collections.singleton(FAR));
        assertTrue(adjacentUntested + " !< " + goodStranger, adjacentUntested > goodStranger);
    }

    /**
     * <p>Only the gateway can receive the reply, so a hash that matches some other
     * hop of the partner tunnel earns nothing.
     * @since 0.9.72+
     */
    @Test
    public void onlyTheGatewayHopEarnsThePreference() {
        TunnelInfo t = gatewayTunnel(TunnelTestStatus.GOOD, STRANGER);
        assertEquals(TunnelPool.partnerPreferenceTier(t),
                     TunnelPool.partnerPreferenceTier(t, Collections.singleton(FAR)));
    }

    /**
     * <p>No preference means the old ranking, byte for byte: the single-argument
     * form and an empty set must agree with it, so every caller that does not know
     * the round's far end is unaffected.
     * @since 0.9.72+
     */
    @Test
    public void noPreferenceKeepsTheOldTiers() {
        for (TunnelTestStatus s : TunnelTestStatus.values()) {
            TunnelInfo t = gatewayTunnel(s, STRANGER);
            assertEquals(s.name(), TunnelPool.partnerPreferenceTier(t),
                         TunnelPool.partnerPreferenceTier(t, Collections.<Hash>emptySet()));
            assertEquals(s.name(), TunnelPool.partnerPreferenceTier(t),
                         TunnelPool.partnerPreferenceTier(t, null));
        }
    }

    /**
     * <p>The far end of the tunnel under test, and the hop that delivered the
     * request to it, are the two routers holding a session the reply can travel on
     * without a handshake.
     * @since 0.9.72+
     */
    @Test
    public void adjacentPeersAreTheFarEndAndItsPredecessor() {
        Hash[] hops = {hash("gateway-0-xxxxxxxxxxxxxxxxxxxxxx"),
                       hash("middle-1-xxxxxxxxxxxxxxxxxxxxxxx"),
                       hash("middle-2-xxxxxxxxxxxxxxxxxxxxxxx"),
                       hash("far-end-3-xxxxxxxxxxxxxxxxxxxxxx")};
        assertEquals(new HashSet<>(Arrays.asList(hops[3], hops[2])),
                     TestJob.adjacentHopPeers(tunnelWithHops(hops)));
    }

    /**
     * <p>A two-hop tunnel's gateway is also the hop before the far end, so it is
     * named too - the far end reached it while receiving the request.
     * @since 0.9.72+
     */
    @Test
    public void twoHopTunnelNamesItsGatewayAndFarEnd() {
        Hash[] hops = {hash("gateway-0-xxxxxxxxxxxxxxxxxxxxxx"),
                       hash("far-end-1-xxxxxxxxxxxxxxxxxxxxxx")};
        assertEquals(new HashSet<>(Arrays.asList(hops[0], hops[1])),
                     TestJob.adjacentHopPeers(tunnelWithHops(hops)));
    }

    /**
     * <p>A tunnel with no far end to name, and no tunnel at all, both mean "no
     * preference" rather than an empty choice that rejects every partner.
     * @since 0.9.72+
     */
    @Test
    public void noFarEndMeansNoPreference() {
        assertEquals(Collections.emptySet(), TestJob.adjacentHopPeers(null));
        assertEquals(Collections.emptySet(), TestJob.adjacentHopPeers(tunnelWithHops(
                new Hash[] {hash("only-hop-0-xxxxxxxxxxxxxxxxxxxxx")})));
    }

    /**
     * <p>A hop with no hash yet is skipped, not added as null, so the set stays
     * usable as a lookup key.
     * @since 0.9.72+
     */
    @Test
    public void missingHopHashesAreSkipped() {
        Hash far = hash("far-end-3-xxxxxxxxxxxxxxxxxxxxxx");
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getLength()).thenReturn(4);
        when(t.getPeer(3)).thenReturn(far);
        when(t.getPeer(2)).thenReturn((Hash) null);
        assertEquals(Collections.singleton(far), TestJob.adjacentHopPeers(t));
    }

    /** <p>A tunnel whose hops are the given hashes, index 0 being our gateway. */
    private static TunnelInfo tunnelWithHops(Hash... hops) {
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getLength()).thenReturn(hops.length);
        for (int i = 0; i < hops.length; i++) {
            when(t.getPeer(i)).thenReturn(hops[i]);
        }
        return t;
    }
}
