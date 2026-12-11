package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.peermanager.ProfileOrganizer;
import net.i2p.util.Clock;
import net.i2p.util.LogManager;
import net.i2p.util.OrderedProperties;

/**
 * <p>Peers that recently failed to carry a build request, as the exploratory
 * selector sees them.
 * <p>
 * The executor already records that a peer did not carry a build - a timeout, a
 * bad response, or a build message that never reached it - and the client
 * selector consults that record before putting a peer in its first hop. The
 * exploratory selector never looked at it, so the pool that carries every build
 * request and RouterInfo lookup we send kept choosing the peers that had just
 * ignored us. Measured on a live router over 62 minutes: 53% of the build
 * requests sent to a peer asked once went unanswered, against 26% for peers
 * asked five to nine times.
 *
 * @since 0.9.72+
 */
public class ExploratoryPeerSelectorSilentFirstHopTest {

    private static final long NOW = 1_000_000_000L;

    /**
     * <p>Runs the checks on the silent-first-hop exclusion in exploratory
     * selection; it holds no state.
     */
    public ExploratoryPeerSelectorSilentFirstHopTest() {
    }

    private RouterContext _ctx;
    private ProfileOrganizer _po;
    private ExploratoryPeerSelector _selector;
    private File _tmpDir;

    /**
     * <p>The exclusion set each select call was given, snapshotted at the call, in
     * call order.
     */
    private final List<Set<Hash>> _excludeSeen = new ArrayList<>();

    /**
     * <p>A context with a router that publishes a dialable address, a comm system
     * with spare capacity in both directions, a profile organizer holding enough
     * peers to afford the penalty, and two not-failing peers to select; and the
     * shared first-hop failure map emptied so each test starts from a clean pool.
     *
     * @throws Exception if the scratch config directory the logger writes into
     *                   cannot be created
     */
    @Before
    public void setUp() throws Exception {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"),
                           "i2p-eps-silent-test-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());

        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getProperty(anyString(), anyString()))
            .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // Built before the stub: the LogManager reads properties off the
        // context in its constructor, and doing that inside when() leaves
        // Mockito with an unfinished stubbing.
        LogManager lm = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(lm);

        Hash self = hash(9);
        Router router = mock(Router.class);
        when(router.getRouterHash()).thenReturn(self);
        RouterInfo ri = mock(RouterInfo.class);
        when(ri.getAddressCount()).thenReturn(2);
        // A dialable route, so the router is not read as unreachable from
        // outside and the selection stays off the hidden-router path.
        OrderedProperties props = new OrderedProperties();
        props.setProperty(RouterAddress.PROP_HOST, "1.2.3.4");
        props.setProperty(RouterAddress.PROP_PORT, "37772");
        when(ri.getAddresses()).thenReturn(Collections.singletonList(new RouterAddress("NTCP2", props, 5)));
        when(router.getRouterInfo()).thenReturn(ri);
        when(_ctx.router()).thenReturn(router);
        when(_ctx.routerHash()).thenReturn(self);

        Clock clock = mock(Clock.class);
        when(clock.now()).thenReturn(NOW);
        when(_ctx.clock()).thenReturn(clock);

        // The exploratory pool's length variance draws from random(); stub it so
        // the variance does not hit a null RandomSource.
        when(_ctx.random()).thenReturn(mock(net.i2p.util.RandomSource.class));
        when(_ctx.profileManager()).thenReturn(mock(net.i2p.router.ProfileManager.class));

        _po = mock(ProfileOrganizer.class);
        when(_ctx.profileOrganizer()).thenReturn(_po);
        // A pool large enough that the penalty is affordable, so the exclusion
        // path is the one under test unless a test says otherwise.
        when(_po.getProfileCount()).thenReturn(1200);
        doAnswer(inv -> {
            // Snapshot: the selector keeps mutating the set it was handed, so
            // holding the reference would report what selection looked like
            // when it finished, not what each select was given.
            _excludeSeen.add(new HashSet<>(inv.getArgument(1)));
            Set<Hash> matches = inv.getArgument(2);
            matches.add(hash(1));
            matches.add(hash(2));
            return null;
        }).when(_po).selectNotFailingPeers(anyInt(), any(Set.class), any(Set.class),
                                          anyBoolean(), anyInt(), any(), anyInt());

        TunnelManagerFacade tmf = mock(TunnelManagerFacade.class);
        when(tmf.getGhostPeerManager()).thenReturn(null);
        when(tmf.getInboundExploratoryPool()).thenReturn(null);
        when(tmf.getOutboundExploratoryPool()).thenReturn(null);
        when(_ctx.tunnelManager()).thenReturn(tmf);

        // Selection consults the banlist while building its exclusion set.
        when(_ctx.banlist()).thenReturn(mock(net.i2p.router.Banlist.class));

        // ConnectChecker.canConnect resolves RouterInfos through netDb; an
        // unknown pair fails the tunnel check, which is not what is under test.
        when(_ctx.netDb()).thenReturn(mock(NetworkDatabaseFacade.class));

        CommSystemFacade comm = mock(CommSystemFacade.class);
        when(comm.getStatus()).thenReturn(CommSystemFacade.Status.OK);
        when(comm.countActivePeers()).thenReturn(0);
        when(comm.haveInboundCapacity(anyInt())).thenReturn(true);
        when(comm.haveHighOutboundCapacity()).thenReturn(true);
        when(_ctx.commSystem()).thenReturn(comm);

        // Tuning defaults (min active peers and friends) keep the selection on
        // the not-failing path rather than the high-capacity one.
        when(_ctx.getProperty(anyString(), anyInt())).thenReturn(6);

        TunnelPeerSelector._peerCooldowns.clear();
        TunnelPeerSelector._firstHopFails.clear();
        _selector = new ExploratoryPeerSelector(_ctx);
    }

    /** <p>Leaves no cooldown behind for the next test, and no log files on disk. */
    @After
    public void tearDown() {
        TunnelPeerSelector._peerCooldowns.clear();
        TunnelPeerSelector._firstHopFails.clear();
        File[] children = _tmpDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        _tmpDir.delete();
    }

    /**
     * @param b the first byte, and the second derived from it, so each argument
     *          gives a different hash
     * @return a hash usable as a peer or router id
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        data[1] = (byte) (5 - b);
        return Hash.create(data);
    }

    /**
     * <p>A two-hop exploratory pool.
     *
     * @param isInbound true for the inbound pool
     * @return the settings for that pool
     */
    private static TunnelPoolSettings settings(boolean isInbound) {
        TunnelPoolSettings s = new TunnelPoolSettings(isInbound);
        s.setLength(2);
        return s;
    }

    /**
     * <p>The exclusion sets the selection handed to the profile organizer, one per
     * select call it made.
     *
     * @return the snapshots, in call order; empty if no select ran
     */
    private List<Set<Hash>> seenExcludes() {
        assertFalse("the selection made no not-failing select", _excludeSeen.isEmpty());
        return _excludeSeen;
    }

    /**
     * <p>Records a peer as having just failed to carry a build request, the way the
     * build executor does on a timeout or an undeliverable build message.
     *
     * @param peer the peer that failed
     * @param when when it failed, in ms
     */
    private static void failAt(Hash peer, long when) {
        TunnelPeerSelector._firstHopFails.put(peer, Long.valueOf(when));
    }

    /**
     * <p>An outbound exploratory build request lands on the hop next to us, so a
     * peer that just failed there must not be selected again.
     */
    @Test
    public void outboundSelectionExcludesASilentPeer() {
        Hash silent = hash(7);
        failAt(silent, NOW - 60_000L);
        _selector.selectPeers(settings(false));
        for (Set<Hash> exclude : seenExcludes()) {
            assertTrue(exclude.contains(silent));
        }
    }

    /**
     * <p>The inbound request lands on the inbound gateway, whose slot is only
     * decided by the ordering at the end of selection, so the peer has to be kept
     * out of the whole selection to keep it out of that slot.
     */
    @Test
    public void inboundSelectionExcludesASilentPeer() {
        Hash silent = hash(7);
        failAt(silent, NOW - 60_000L);
        _selector.selectPeers(settings(true));
        for (Set<Hash> exclude : seenExcludes()) {
            assertTrue(exclude.contains(silent));
        }
    }

    /**
     * <p>Once the cooldown has run out the peer is selectable again: the record is a
     * short penalty, not a verdict.
     */
    @Test
    public void anExpiredFailureExcludesNobody() {
        Hash peer = hash(7);
        failAt(peer, NOW - TunnelPeerSelector.FIRST_HOP_FAIL_COOLDOWN_MS - 1000L);
        _selector.selectPeers(settings(false));
        for (Set<Hash> exclude : seenExcludes()) {
            assertFalse(exclude.contains(peer));
        }
    }

    /** <p>A peer that never failed is selectable. */
    @Test
    public void nothingFailedExcludesNobody() {
        _selector.selectPeers(settings(false));
        for (Set<Hash> exclude : seenExcludes()) {
            assertFalse(exclude.contains(hash(7)));
        }
    }

    /**
     * <p>A router short of peers keeps its options: the penalty is skipped rather
     * than leaving the pool with nothing to build from.
     */
    @Test
    public void aSmallPoolSkipsThePenalty() {
        when(_po.getProfileCount()).thenReturn(ExploratoryPeerSelector.SILENT_FIRST_HOP_MIN_PROFILES - 1);
        Hash peer = hash(7);
        failAt(peer, NOW - 60_000L);
        _selector.selectPeers(settings(false));
        for (Set<Hash> exclude : seenExcludes()) {
            assertFalse(exclude.contains(peer));
        }
    }

    /** <p>A pool at the minimum can afford the penalty. */
    @Test
    public void theMinimumPoolAppliesThePenalty() {
        when(_po.getProfileCount()).thenReturn(ExploratoryPeerSelector.SILENT_FIRST_HOP_MIN_PROFILES);
        assertTrue(ExploratoryPeerSelector.mayExcludeSilentFirstHops(
                       ExploratoryPeerSelector.SILENT_FIRST_HOP_MIN_PROFILES, 1));
    }

    /**
     * <p>The penalty stops being worth it once it reaches a quarter of the pool: the
     * exclusions then cost more candidates than the builds they save.
     */
    @Test
    public void thePenaltyStopsWhenItTakesTooMuchOfThePool() {
        int profiles = 1000;
        int share = ExploratoryPeerSelector.SILENT_FIRST_HOP_MAX_SHARE_PERCENT;
        assertTrue(ExploratoryPeerSelector.mayExcludeSilentFirstHops(profiles, profiles * share / 100));
        assertFalse(ExploratoryPeerSelector.mayExcludeSilentFirstHops(profiles, profiles * share / 100 + 1));
    }

    /**
     * <p>The live shape: the failure map is capped at 128 peers, and a router with
     * over a thousand profiled peers can afford to drop all of them.
     */
    @Test
    public void aFullFailureMapIsAffordableOnALargePool() {
        assertTrue(ExploratoryPeerSelector.mayExcludeSilentFirstHops(1200, TunnelPeerSelector.FAILURE_MAP_MAX_SIZE));
    }

    /** <p>No profiles at all means no penalty - there is nothing to choose from. */
    @Test
    public void noProfilesMeansNoPenalty() {
        assertFalse(ExploratoryPeerSelector.mayExcludeSilentFirstHops(0, 0));
    }
}
