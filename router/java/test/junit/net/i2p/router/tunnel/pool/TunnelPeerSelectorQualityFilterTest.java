package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Banlist;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.util.Clock;
import net.i2p.util.Log;
import net.i2p.util.RandomSource;

/**
 * <p>The quality pre-filter both selectors share: swap hops with no fresh build
 * proof for proven responders, then drop the hops still failing the reliability
 * gate while surplus hops remain.
 * <p>
 * The exploratory selector ran none of this while the client pools ran all of
 * it, and measured live on 2026-12-03 the exploratory pools built at 37% against
 * the client pools' 59%. Sharing one implementation is what keeps the two from
 * drifting apart again; these tests pin the shared behaviour, including the slot
 * protection each caller asks for and the correlation guard that only fires on
 * the entry/exit pairing that actually matters.
 *
 * @since 0.9.72+
 */
public class TunnelPeerSelectorQualityFilterTest {

    private static final long NOW = 50_000_000L;
    private static final long WINDOW = TunnelPeerSelector.PROVEN_RESPONDER_WINDOW_MS;

    private RouterContext _ctx;
    private Log _log;
    private ProfileOrganizer _organizer;
    private CommSystemFacade _commSystem;
    private NetworkDatabaseFacade _netdb;
    private Banlist _banlist;
    private TunnelManagerFacade _tunnelManager;
    private Hash _us;

    /** <p>Runs the shared filter; it holds no state of its own. */
    public TunnelPeerSelectorQualityFilterTest() {}

    @Before
    public void setUp() {
        _us = h("us");
        _ctx = mock(RouterContext.class);
        _log = mock(Log.class);
        _organizer = mock(ProfileOrganizer.class);
        _commSystem = mock(CommSystemFacade.class);
        _netdb = mock(NetworkDatabaseFacade.class);
        _banlist = mock(Banlist.class);
        _tunnelManager = mock(TunnelManagerFacade.class);
        when(_ctx.routerHash()).thenReturn(_us);
        Clock clock = mock(Clock.class);
        when(clock.now()).thenReturn(NOW);
        when(_ctx.clock()).thenReturn(clock);
        when(_ctx.profileOrganizer()).thenReturn(_organizer);
        when(_ctx.commSystem()).thenReturn(_commSystem);
        when(_ctx.netDb()).thenReturn(_netdb);
        when(_ctx.banlist()).thenReturn(_banlist);
        when(_ctx.tunnelManager()).thenReturn(_tunnelManager);
        // The row is only written when the level is on, and the log-once test
        // asserts the row, so the mock has to report the level as on.
        when(_log.shouldInfo()).thenReturn(true);
        // Fixed answers: the candidate list is shuffled within its freshest few,
        // and a random order would make the expected swap a coin flip.
        RandomSource random = mock(RandomSource.class);
        when(random.nextInt(anyInt())).thenReturn(0);
        when(_ctx.random()).thenReturn(random);
        RouterInfo ri = mock(RouterInfo.class);
        when(_netdb.lookupLocallyWithoutValidation(any(Hash.class))).thenReturn(ri);
        // No profile means unknown, and an unknown peer is never unreliable.
        when(_organizer.getProfile(any(Hash.class))).thenReturn(null);
        TunnelPeerSelector._provenResponders.clear();
        TunnelPeerSelector._peerCooldowns.clear();
    }

    @After
    public void clearSharedState() {
        TunnelPeerSelector._provenResponders.clear();
        TunnelPeerSelector._peerCooldowns.clear();
    }

    /**
     * <p>Deterministic 32-byte hash seeded from the given string, built without an
     * I2PAppContext: {@link Hash#create} routes through SDSCache, which needs a
     * live context and fails standalone.
     *
     * @param s text whose bytes are repeated across the 32 hash bytes, so equal
     *          strings give equal hashes
     * @return a Hash usable as a peer key with no running context
     */
    private static Hash h(String s) {
        byte[] seed = s.getBytes();
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {
            data[i] = seed[i % seed.length];
        }
        Hash rv = new Hash();
        rv.setData(data);
        return rv;
    }

    /**
     * <p>Records fresh build proof for a peer.
     *
     * @param peer the peer that answered a build reply
     * @param age how long ago it answered, ms
     */
    private void prove(Hash peer, long age) {
        TunnelPeerSelector._provenResponders.put(peer, NOW - age);
    }

    /**
     * <p>A profile that fails the reliability gate: an acceptance ratio under the
     * floor is enough, whatever its activity looks like.
     *
     * @param peer the peer the profile belongs to
     * @return a profile the gate rejects
     */
    private PeerProfile poorProfile(Hash peer) {
        PeerProfile profile = mock(PeerProfile.class);
        when(profile.getTunnelAcceptanceRatio()).thenReturn(0.0);
        when(profile.getPeer()).thenReturn(peer);
        return profile;
    }

    /**
     * <p>A pool holding one tunnel whose hop list is gateway-first, the order
     * {@link TunnelInfo#getPeer(int)} uses.
     *
     * @param peers hops, gateway first
     * @return a pool mock listing that one tunnel
     */
    private TunnelPool poolWith(Hash... peers) {
        TunnelInfo ti = mock(TunnelInfo.class);
        when(ti.getLength()).thenReturn(peers.length);
        for (int i = 0; i < peers.length; i++) {
            when(ti.getPeer(i)).thenReturn(peers[i]);
        }
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.listTunnels()).thenReturn(Collections.singletonList(ti));
        return pool;
    }

    // ---- hasUnprovenHop ------------------------------------------------------

    /**
     * <p>Every replaceable slot carrying fresh proof means the swap can change
     * nothing, and collecting candidates is a proof-map scan plus a netdb lookup
     * per candidate.
     */
    @Test
    public void noUnprovenHopWhenEverySlotIsProven() {
        Hash a = h("aaaaaa");
        Hash b = h("bbbbbb");
        prove(a, 1000L);
        prove(b, WINDOW);
        assertFalse(TunnelPeerSelector.hasUnprovenHop(Arrays.asList(a, b), 0, 2, NOW));
    }

    /** <p>Proof past the window is no proof: the hop is replaceable. */
    @Test
    public void staleProofCountsAsUnproven() {
        Hash a = h("aaaaaa");
        prove(a, WINDOW + 1);
        assertTrue(TunnelPeerSelector.hasUnprovenHop(Arrays.asList(a), 0, 1, NOW));
    }

    /** <p>A peer with no entry at all has never answered a build for us. */
    @Test
    public void unknownPeerCountsAsUnproven() {
        assertTrue(TunnelPeerSelector.hasUnprovenHop(Arrays.asList(h("zzzzzz")), 0, 1, NOW));
    }

    /**
     * <p>A protected slot is not the caller's to swap, so an unproven peer sitting in
     * one must not pull in candidates the swap cannot use.
     */
    @Test
    public void protectedSlotsDoNotCount() {
        Hash unproven = h("zzzzzz");
        Hash proven = h("aaaaaa");
        prove(proven, 1000L);
        List<Hash> hops = Arrays.asList(proven, unproven);
        assertFalse("only slot 0 is replaceable",
                    TunnelPeerSelector.hasUnprovenHop(hops, 0, 1, NOW));
        assertTrue("slot 1 is in range here",
                   TunnelPeerSelector.hasUnprovenHop(hops, 1, 2, NOW));
    }

    /** <p>An empty or out-of-range window asks about no hops, and cannot throw. */
    @Test
    public void emptyRangeHasNoUnprovenHop() {
        Hash a = h("aaaaaa");
        prove(a, 1000L);
        assertFalse(TunnelPeerSelector.hasUnprovenHop(Collections.<Hash> emptyList(), 0, 0, NOW));
        assertFalse(TunnelPeerSelector.hasUnprovenHop(Collections.<Hash> emptyList(), 0, 4, NOW));
        assertFalse(TunnelPeerSelector.hasUnprovenHop(Arrays.asList(a), 3, 9, NOW));
    }

    // ---- positionalConflicts ------------------------------------------------

    /**
     * <p>An inbound selection's gateway is the LAST hop (the list is endpoint-first),
     * and a peer already exiting one of our outbound tunnels beside it gives one
     * peer both ends of our traffic.
     */
    @Test
    public void inboundGatewayAlreadyExitingOutboundTunnelIsAConflict() {
        Hash dest = h("dest");
        Hash gateway = h("gate");
        Hash obep = h("obep");
        // Built before stubbing: Mockito will not tolerate a mock being created
        // and configured inside an unfinished when()/thenReturn() pair.
        TunnelPool ib = poolWith(gateway, h("mid1"));
        TunnelPool ob = poolWith(_us, h("mid2"), gateway);
        when(_tunnelManager.getInboundPool(dest)).thenReturn(ib);
        when(_tunnelManager.getOutboundPool(dest)).thenReturn(ob);
        List<Hash> nonSelf = Arrays.asList(obep, h("mid3"), gateway);
        Set<Hash> conflicts = TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, true, dest);
        assertEquals(Collections.singleton(gateway), conflicts);
    }

    /** <p>An outbound selection's endpoint is the FIRST hop, and the mirror rule applies. */
    @Test
    public void outboundEndpointAlreadyEnteringInboundTunnelIsAConflict() {
        Hash dest = h("dest");
        Hash obep = h("obep");
        Hash closest = h("clos");
        TunnelPool ib = poolWith(obep, h("mid1"));
        TunnelPool ob = poolWith(_us, h("mid2"), h("other"));
        when(_tunnelManager.getInboundPool(dest)).thenReturn(ib);
        when(_tunnelManager.getOutboundPool(dest)).thenReturn(ob);
        List<Hash> nonSelf = Arrays.asList(obep, h("mid3"), closest);
        Set<Hash> conflicts = TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, false, dest);
        assertEquals(Collections.singleton(obep), conflicts);
    }

    /**
     * <p>Holding the same role in two tunnels is not correlation. Reading the wrong
     * end of the selection - the case before this was shared - compared a peer's
     * gateway against the gateways and never found the pairing that matters.
     */
    @Test
    public void sameRoleOnBothTunnelsIsNotAConflict() {
        Hash dest = h("dest");
        Hash obep = h("obep");
        Hash gateway = h("gate");
        TunnelPool ib = poolWith(gateway, h("mid1"));
        TunnelPool ob = poolWith(_us, h("mid2"), obep);
        when(_tunnelManager.getInboundPool(dest)).thenReturn(ib);
        when(_tunnelManager.getOutboundPool(dest)).thenReturn(ob);
        // The selection's OBEP (first hop) is also an outbound OBEP: same role.
        List<Hash> nonSelf = Arrays.asList(obep, h("mid3"), h("other"));
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, true, dest).isEmpty());
        // And its gateway (last hop) is also an inbound gateway: same role.
        List<Hash> outbound = Arrays.asList(h("other"), h("mid3"), gateway);
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, outbound, false, dest).isEmpty());
    }

    /** <p>Our own gateway and endpoint hops are never conflicts with ourselves. */
    @Test
    public void ourOwnHopsAreNotCollected() {
        Hash dest = h("dest");
        // An inbound tunnel we created has us at its far end, an outbound one at
        // its gateway; neither side of that pairing is a peer to compare.
        TunnelPool ib = poolWith(_us);
        TunnelPool ob = poolWith(_us);
        when(_tunnelManager.getInboundPool(dest)).thenReturn(ib);
        when(_tunnelManager.getOutboundPool(dest)).thenReturn(ob);
        List<Hash> nonSelf = Arrays.asList(h("aaaaaa"), h("bbbbbb"));
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, true, dest).isEmpty());
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, false, dest).isEmpty());
    }

    /** <p>No destination means no pools to correlate against - an exploratory draw. */
    @Test
    public void noDestinationHasNoConflicts() {
        List<Hash> nonSelf = Arrays.asList(h("aaaaaa"), h("bbbbbb"));
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, nonSelf, true, null).isEmpty());
        verify(_tunnelManager, never()).getInboundPool(any(Hash.class));
    }

    /** <p>Nothing selected, nothing to conflict. */
    @Test
    public void emptySelectionHasNoConflicts() {
        assertTrue(TunnelPeerSelector.positionalConflicts(_ctx, Collections.<Hash> emptyList(),
                                                          false, h("dest")).isEmpty());
    }

    // ---- qualityPreFilter ---------------------------------------------------

    /**
     * <p>The measured case: a hop that has never answered a build request is
     * replaced in place by a peer that has, so the build is not spent on a peer
     * already known to stay silent.
     */
    @Test
    public void unprovenHopIsSwappedForAProvenResponder() {
        Hash silent = h("silenc");
        Hash proven = h("proven");
        Hash candidate = h("candid");
        prove(proven, 1000L);
        prove(candidate, 2000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, proven));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                       Collections.<Hash> emptySet(),
                                                       "Exploratory", true));
        assertEquals(2, hops.size());
        assertEquals(candidate, hops.get(0));
        assertEquals("a hop with fresh proof is kept", proven, hops.get(1));
    }

    /**
     * <p>A client pool protects the slot its own role checks filled. A proven
     * candidate never went through them, so it must not land there.
     */
    @Test
    public void protectedSlotIsNeverSwapped() {
        Hash vetted = h("vetted");
        Hash candidate = h("candid");
        prove(candidate, 1000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(h("obepxxx"), h("midxxx"), vetted));
        // The client's inbound window: everything but the last slot, the vetted
        // gateway the selection filled through its own role checks.
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, hops.size() - 1,
                                                       null, Collections.<Hash> emptySet(),
                                                       "Inbound Client", true));
        assertEquals(vetted, hops.get(2));
    }

    /**
     * <p>Nothing to swap and nothing unreliable: the list is untouched, the answer is
     * no, and no candidate is looked up - the pools are warm most of the time and
     * the scan is not free.
     */
    @Test
    public void warmSelectionChangesNothingAndAsksNothing() {
        Hash a = h("aaaaaa");
        Hash b = h("bbbbbb");
        prove(a, 1000L);
        prove(b, 2000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(a, b));
        assertFalse(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                        Collections.<Hash> emptySet(),
                                                        "Exploratory", true));
        assertEquals(Arrays.asList(a, b), hops);
        verify(_netdb, never()).lookupLocallyWithoutValidation(any(Hash.class));
        verify(_log, never()).info(any(String.class));
    }

    /**
     * <p>A hop the reliability gate rejects is dropped while a surplus remains, and
     * kept when it would leave the tunnel too short to build.
     */
    @Test
    public void unreliableHopDroppedOnlyWhileSurplusRemains() {
        Hash a = h("aaaaaa");
        Hash b = h("bbbbbb");
        Hash poor = h("poorxx");
        prove(a, 1000L);
        prove(b, 2000L);
        prove(poor, 3000L);
        PeerProfile poorProfile = poorProfile(poor);
        when(_organizer.getProfile(poor)).thenReturn(poorProfile);

        List<Hash> three = new ArrayList<>(Arrays.asList(a, b, poor));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, three, 0, 3, null,
                                                       Collections.<Hash> emptySet(),
                                                       "Exploratory", true));
        assertEquals(Arrays.asList(a, b), three);

        List<Hash> two = new ArrayList<>(Arrays.asList(a, poor));
        assertFalse(TunnelPeerSelector.qualityPreFilter(_log, _ctx, two, 0, 2, null,
                                                        Collections.<Hash> emptySet(),
                                                        "Exploratory", true));
        assertEquals(Arrays.asList(a, poor), two);
    }

    /**
     * <p>A peer with no profile is unknown, not poor, and is never dropped: the
     * exploratory pools would otherwise starve before the network is known.
     */
    @Test
    public void unknownPeerIsNeverDropped() {
        Hash a = h("aaaaaa");
        Hash b = h("bbbbbb");
        Hash c = h("cccccc");
        prove(a, 1000L);
        prove(b, 2000L);
        prove(c, 3000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(a, b, c));
        assertFalse(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 3, null,
                                                        Collections.<Hash> emptySet(),
                                                        "Exploratory", true));
        assertEquals(3, hops.size());
    }

    /**
     * <p>A candidate already active in this pool's tunnels is not a swap candidate:
     * a tunnel must not hold the same peer twice.
     */
    @Test
    public void poolActivePeerIsNotASwapCandidate() {
        Hash silent = h("silenc");
        Hash active = h("active");
        Hash fresh = h("freshh");
        prove(active, 1000L);
        prove(fresh, 2000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, h("midxxx")));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                       Collections.singleton(active),
                                                       "Exploratory", true));
        assertEquals(fresh, hops.get(0));
    }

    /** <p>A peer on selection cooldown is not a swap candidate either. */
    @Test
    public void cooldownPeerIsNotASwapCandidate() {
        Hash silent = h("silenc");
        Hash cooling = h("coolin");
        Hash fresh = h("freshh");
        prove(cooling, 1000L);
        prove(fresh, 2000L);
        TunnelPeerSelector._peerCooldowns.put(cooling, NOW - 1000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, h("midxxx")));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                       Collections.<Hash> emptySet(),
                                                       "Exploratory", true));
        assertEquals(fresh, hops.get(0));
    }

    /** <p>A banlisted peer would only have its build refused downstream. */
    @Test
    public void banlistedPeerIsNotASwapCandidate() {
        Hash silent = h("silenc");
        Hash banned = h("banned");
        Hash fresh = h("freshh");
        prove(banned, 1000L);
        prove(fresh, 2000L);
        when(_banlist.isBanlisted(banned)).thenReturn(true);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, h("midxxx")));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                       Collections.<Hash> emptySet(),
                                                       "Exploratory", true));
        assertEquals(fresh, hops.get(0));
    }

    /**
     * <p>Proof older than the window does not qualify a candidate: a peer that
     * answered months ago says nothing about answering now.
     */
    @Test
    public void staleCandidateIsNotASwapCandidate() {
        Hash silent = h("silenc");
        Hash stale = h("stalee");
        prove(silent, WINDOW + 60_000L);
        prove(stale, WINDOW + 1000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, h("midxxx")));
        assertFalse(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                        Collections.<Hash> emptySet(),
                                                        "Exploratory", true));
        assertEquals(silent, hops.get(0));
    }

    /** <p>Nothing selected: nothing to filter, and no exception from an empty list. */
    @Test
    public void emptySelectionChangesNothing() {
        assertFalse(TunnelPeerSelector.qualityPreFilter(_log, _ctx, new ArrayList<Hash>(), 0, 0,
                                                        null, Collections.<Hash> emptySet(),
                                                        "Exploratory", true));
    }

    /**
     * <p>The row names the pool that ran the filter and what it did, so the swap
     * count can be read per selector from the log.
     */
    @Test
    public void changedSelectionIsLoggedOnce() {
        Hash silent = h("silenc");
        Hash fresh = h("freshh");
        prove(fresh, 1000L);
        List<Hash> hops = new ArrayList<>(Arrays.asList(silent, h("midxxx")));
        assertTrue(TunnelPeerSelector.qualityPreFilter(_log, _ctx, hops, 0, 2, null,
                                                       Collections.<Hash> emptySet(),
                                                       "Exploratory", true));
        verify(_log).info("Quality pre-filter for Exploratory (in): 1 proven swap(s), 0 drop(s)");
    }
}
