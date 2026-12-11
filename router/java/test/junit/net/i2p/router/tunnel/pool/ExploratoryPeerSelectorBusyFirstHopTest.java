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
 * <p>The first hops the build executor is already using, as the exploratory
 * selector sees them.
 * <p>
 * The executor hands each pool the first hops of the builds it has already
 * configured in this batch, because stacking two build requests on one peer
 * slows both down. The exploratory pool inherited a {@code selectPeers} that
 * dropped that set on the floor, so an exploratory build was answered with a
 * gateway the executor had just used. Exploratory builds succeed at 22% against
 * 58% for client builds, and every build request and RouterInfo lookup we send
 * rides through one of them.
 *
 * @since 0.9.72+
 */
public class ExploratoryPeerSelectorBusyFirstHopTest {

    private static final long NOW = 1_000_000_000L;

    /**
     * <p>Runs the checks on the busy first-hop exclusion in exploratory
     * selection; it holds no state.
     */
    public ExploratoryPeerSelectorBusyFirstHopTest() {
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
     * with spare capacity in both directions, and a profile organizer that
     * hands out two not-failing peers and records the exclusion set it was
     * given.
     *
     * @throws Exception if the scratch config directory the logger writes into
     *                   cannot be created
     */
    @Before
    public void setUp() throws Exception {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"),
                           "i2p-eps-busy-test-" + System.nanoTime());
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
        _selector = new ExploratoryPeerSelector(_ctx);
    }

    /** <p>Leaves no cooldown behind for the next test, and no log files on disk. */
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
     * <p>An outbound exploratory build request lands on the hop next to us, so a
     * peer already carrying a build in this batch must not be selected again.
     */
    @Test
    public void outboundSelectionExcludesTheBusyPeer() {
        Hash busy = hash(7);
        _selector.selectPeers(settings(false), Collections.singleton(busy));
        for (Set<Hash> exclude : seenExcludes()) {
            assertTrue(exclude.contains(busy));
        }
    }

    /**
     * <p>The inbound request lands on the inbound gateway, which is chosen from
     * the same selection, so the exclusion applies there too.
     */
    @Test
    public void inboundSelectionExcludesTheBusyPeer() {
        Hash busy = hash(7);
        _selector.selectPeers(settings(true), Collections.singleton(busy));
        for (Set<Hash> exclude : seenExcludes()) {
            assertTrue(exclude.contains(busy));
        }
    }

    /**
     * <p>With nothing busy, the peer is selectable: the exclusion is the batch's,
     * not a standing penalty.
     */
    @Test
    public void nothingBusyExcludesNobody() {
        Hash peer = hash(7);
        _selector.selectPeers(settings(false));
        for (Set<Hash> exclude : seenExcludes()) {
            assertFalse(exclude.contains(peer));
        }
    }

    /**
     * <p>A null busy set is the same answer as an empty one, and neither throws.
     */
    @Test
    public void nullBusySetIsAccepted() {
        _selector.selectPeers(settings(false), null);
        for (Set<Hash> exclude : seenExcludes()) {
            assertFalse(exclude.contains(hash(7)));
        }
    }
}
