package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.util.Clock;
import net.i2p.util.LogManager;

/**
 * <p>Tests for the checkTunnel-failure path in ClientPeerSelector.finalizeSelection:
 * the selection must fail as an empty list (never null), and only the peer
 * adjacent to us (IBGW for inbound, OBEP for outbound) may be cooled down.
 * The peers of the failing edge are blamed via profileManager().tunnelTimedOut(),
 * but innocent middle hops must not pay a blanket cooldown.
 */
public class ClientPeerSelectorCooldownTest {

    private static final long NOW = 1_000_000_000L;

    private RouterContext _ctx;
    private CommSystemFacade _commSystem;
    private ClientPeerSelector _selector;
    private File _tmpDir;
    private Hash _self;

    /**
     * <p>JUnit creates one instance per test method; the fixture is rebuilt in
     * {@link #setUp()} so nothing is carried between tests.
     */
    public ClientPeerSelectorCooldownTest() {
    }

    /**
     * <p>Builds a context with a fixed clock, a throwaway config dir and empty
     * shared cooldowns, so each test starts from a known selection state.
     */
    @Before
    public void setUp() {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"), "i2p-cpscool-test-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());

        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getProperty(anyString(), anyString())).thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        LogManager lm = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(lm);

        _self = hash(9);
        Router router = mock(Router.class);
        when(router.getRouterHash()).thenReturn(_self);
        when(_ctx.router()).thenReturn(router);
        when(_ctx.routerHash()).thenReturn(_self);

        Clock clock = mock(Clock.class);
        when(clock.now()).thenReturn(NOW);
        when(_ctx.clock()).thenReturn(clock);

        when(_ctx.profileManager()).thenReturn(mock(net.i2p.router.ProfileManager.class));
        when(_ctx.profileOrganizer()).thenReturn(mock(net.i2p.router.peermanager.ProfileOrganizer.class));
        TunnelManagerFacade tmf = mock(TunnelManagerFacade.class);
        when(tmf.getGhostPeerManager()).thenReturn(null);
        when(_ctx.tunnelManager()).thenReturn(tmf);

        // ConnectChecker.canConnect resolves RIs via netDb; an unknown pair
        // (null lookup) is treated as "can't connect", which fails checkTunnel.
        when(_ctx.netDb()).thenReturn(mock(NetworkDatabaseFacade.class));

        _commSystem = mock(CommSystemFacade.class);
        when(_ctx.commSystem()).thenReturn(_commSystem);

        TunnelPeerSelector._peerCooldowns.clear();
        _selector = new ClientPeerSelector(_ctx);
    }

    /**
     * <p>Drops the shared cooldown map the selector writes into a static field, and
     * removes the throwaway config dir.
     */
    @After
    public void tearDown() {
        TunnelPeerSelector._peerCooldowns.clear();
        File[] children = _tmpDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        _tmpDir.delete();
    }

    /**
     * <p>A distinct peer hash for test fixtures, differing in the first two bytes.
     *
     * @param b the first byte of the hash
     * @return a hash no other fixture in the same test shares
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        data[1] = (byte) (5 - b);
        return Hash.create(data);
    }

    /**
     * <p>An inbound build that cannot connect cools the IBGW only - the middle hop
     * is innocent and the selection fails as an empty list.
     */
    @Test
    public void testInboundFailureCooldownsOnlyAdjacentPeer() {
        Hash ibgw = hash(1), middle = hash(2);
        TunnelPoolSettings settings = new TunnelPoolSettings(true);
        List<Hash> rv = _selector.finalizeSelection(settings,
                                                    new ArrayList<>(Arrays.asList(ibgw, middle)), true);
        assertNotNull(rv);
        assertTrue(rv.isEmpty());
        assertEquals(Collections.singleton(ibgw), TunnelPeerSelector._peerCooldowns.keySet());
    }

    /**
     * <p>An outbound build that cannot connect cools the OBEP only, the mirror of
     * the inbound case.
     */
    @Test
    public void testOutboundFailureCooldownsOnlyAdjacentPeer() {
        Hash obep = hash(1), middle = hash(2);
        TunnelPoolSettings settings = new TunnelPoolSettings(false);
        List<Hash> rv = _selector.finalizeSelection(settings,
                                                    new ArrayList<>(Arrays.asList(middle, obep)), false);
        assertNotNull(rv);
        assertTrue(rv.isEmpty());
        assertEquals(Collections.singleton(obep), TunnelPeerSelector._peerCooldowns.keySet());
    }

    // ---------- shouldRelaxCooldownToFirstHop ----------

    /**
     * <p>A pool with one usable tunnel or none relaxes on a multi-hop build.
     */
    @Test
    public void testRelaxWhenNearCollapsedMultiHop() {
        assertTrue(ClientPeerSelector.shouldRelaxCooldownToFirstHop(0, 3, 3));
        assertTrue(ClientPeerSelector.shouldRelaxCooldownToFirstHop(1, 3, 3));
    }

    /**
     * <p>A pool below half its target relaxes as well. Measured on a live router:
     * a client pool held 2 usable tunnels of a target of 8 while 183 shared
     * cooldowns and 29 first-hop failures left one selectable peer for a 2-hop
     * build, 320 times in four minutes.
     */
    @Test
    public void testRelaxWhenBelowHalfTarget() {
        assertTrue(ClientPeerSelector.shouldRelaxCooldownToFirstHop(2, 8, 2));
        assertTrue(ClientPeerSelector.shouldRelaxCooldownToFirstHop(3, 8, 3));
    }

    /**
     * <p>A pool at or above half its target keeps cooldowns on every hop.
     */
    @Test
    public void testNoRelaxWithUsableCapacity() {
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(2, 3, 3));
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(4, 3, 3));
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(4, 8, 2));
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(5, 8, 2));
    }

    /**
     * <p>A single-hop tunnel has no middle or last hop to relax onto, so it never
     * relaxes however thin the pool is.
     */
    @Test
    public void testNoRelaxForSingleHopTunnels() {
        // single-hop has no multi-hop quality loop: cooldowns stay in the base exclude set
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(0, 3, 1));
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(1, 8, 1));
    }

    /**
     * <p>A pool the selector could not resolve reports -1 usable tunnels, and an
     * unknown pool never relaxes.
     */
    @Test
    public void testNoRelaxWhenPoolUnknown() {
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(-1, 3, 3));
    }

    /**
     * <p>An unknown target leaves only the near-collapse test in force, so a
     * partially-known pool cannot relax on a target that was never read.
     */
    @Test
    public void testNoRelaxWhenTargetUnknown() {
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(2, -1, 3));
        assertFalse(ClientPeerSelector.shouldRelaxCooldownToFirstHop(2, 0, 3));
        assertTrue(ClientPeerSelector.shouldRelaxCooldownToFirstHop(1, 0, 3));
    }

    // ---------- exclusionConsumesTier ----------

    /**
     * <p>A cooldown set below half the fast tier is a normal result of tunnel tests
     * failing across several pools, and the ladder still has half a tier to
     * choose from.
     */
    @Test
    public void testSmallCooldownSetMayExcludeEveryHop() {
        assertFalse(ClientPeerSelector.exclusionConsumesTier(0, 955));
        assertFalse(ClientPeerSelector.exclusionConsumesTier(100, 955));
        assertFalse(ClientPeerSelector.exclusionConsumesTier(477, 955));
    }

    /**
     * <p>Half the tier is the budget the cross-pool diversity guard already
     * enforces, and the boundary is inclusive: at half, the exclusions are what
     * is left of the tier, and a first hop drawn from the remainder is where
     * selection starts failing outright.
     */
    @Test
    public void testHalfTheTierIsTheBudget() {
        assertTrue(ClientPeerSelector.exclusionConsumesTier(478, 955));
        assertTrue(ClientPeerSelector.exclusionConsumesTier(955, 955));
        assertTrue(ClientPeerSelector.exclusionConsumesTier(2000, 955));
    }

    /**
     * <p>A tier the profile organizer has not populated yet cannot be consumed, and
     * the rule must not divide by it - an empty tier is not a reason to drop the
     * exclusions.
     */
    @Test
    public void testEmptyTierIsNeverConsumed() {
        assertFalse(ClientPeerSelector.exclusionConsumesTier(0, 0));
        assertFalse(ClientPeerSelector.exclusionConsumesTier(12, 0));
    }

    /**
     * <p>A one-peer tier is consumed by that peer - the budget is a fraction of the
     * tier, and rounding must not let the only candidate survive an exclusion
     * that names it.
     */
    @Test
    public void testTinyTierIsConsumedByOnePeer() {
        assertTrue(ClientPeerSelector.exclusionConsumesTier(1, 1));
        assertTrue(ClientPeerSelector.exclusionConsumesTier(1, 2));
        assertFalse(ClientPeerSelector.exclusionConsumesTier(1, 3));
    }
}
