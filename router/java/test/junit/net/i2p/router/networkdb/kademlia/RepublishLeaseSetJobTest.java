package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.Before;
import org.junit.Test;

import java.io.File;

import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.router.ClientManagerFacade;
import net.i2p.router.Job;
import net.i2p.router.JobQueue;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.stat.StatManager;
import net.i2p.util.Clock;
import net.i2p.util.Log;
import net.i2p.util.LogManager;

/**
 * <p>Verifies the republish dispatch for local LeaseSets that are not published
 * to the network ({@code i2cp.dontPublishLeaseSet}, e.g. the HTTP proxy).
 * Such clients must have their local copy re-minted on the lease timescale,
 * never failed as if they had stopped.
 */
public class RepublishLeaseSetJobTest {

    /**
     * <p>The republish dispatch cases. Each case builds its own job against the
     * mocks assembled in {@link #setUp()}, so the instance holds no state.
     */
    public RepublishLeaseSetJobTest() {
    }

    /** <p>A clock value every case shares, past the startup grace window. */
    private static final long NOW = 1_000_000_000L;

    /** <p>The mocked context every job under test is built against. */
    private RouterContext _ctx;
    /** <p>The client manager, asked whether this destination publishes at all. */
    private ClientManagerFacade _cm;
    /** <p>The facade the job stores through and claims its publishing slot from. */
    private KademliaNetworkDatabaseFacade _facade;
    /** <p>The queue the job hands its successor to. */
    private JobQueue _jobQueue;

    /**
     * <p>Assembles the mocks: a router past the startup grace window, a clock
     * parked at {@link #NOW}, inbound pool settings with a target of 2, and a
     * facade that accepts the publishing job.
     */
    @Before
    public void setUp() {
        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(new File("/tmp"));
        when(_ctx.getProperty(anyString(), anyString())).thenReturn("/tmp/i2p-junit-logger.config");
        LogManager lm = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(lm);

        Router router = mock(Router.class);
        // past the startup-grace window so runJob() reaches the dispatch
        when(router.getUptime()).thenReturn(60_000L);
        when(_ctx.router()).thenReturn(router);

        when(_ctx.clock()).thenReturn(mock(Clock.class));
        Clock clock = mock(Clock.class);
        when(clock.now()).thenReturn(NOW);
        when(_ctx.clock()).thenReturn(clock);

        _cm = mock(ClientManagerFacade.class);
        when(_ctx.clientManager()).thenReturn(_cm);

        TunnelPoolSettings settings = mock(TunnelPoolSettings.class);
        when(settings.getQuantity()).thenReturn(2);
        when(settings.getDestinationNickname()).thenReturn("tunnel");
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(settings);
        when(tm.getOutboundSettings(any(Hash.class))).thenReturn(settings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        when(_ctx.statManager()).thenReturn(mock(StatManager.class));

        _jobQueue = mock(JobQueue.class);
        when(_ctx.jobQueue()).thenReturn(_jobQueue);

        when(_ctx.getProperty(anyString(), anyLong())).thenReturn(180_000L);
        when(_ctx.getProperty(anyString(), anyInt())).thenReturn(10_000);

        _facade = mock(KademliaNetworkDatabaseFacade.class);
        when(_facade.hasActiveRepublishJob(any())).thenReturn(false);
        when(_facade.registerPublishingJob(any(RepublishLeaseSetJob.class))).thenReturn(true);
    }

    /**
     * <p>An active local client whose LeaseSet is not published to the network
     * must keep the republish cycle alive so the local copy is re-minted
     * before its ~6-minute lease expires.  It must never floodfill, never be
     * failed, and never stop publishing.
     */
    @Test
    public void testActiveLocalNonPublishingClientKeepsLocalCopyFresh() {
        Hash hash = newHash(1);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(false);
        when(_cm.isLocal(hash)).thenReturn(true);
        LeaseSet ls = localLeaseSet(hash);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        // no floodfill, no stop, no fail, no rebuild request (not expiring yet)
        verify(_facade, never()).sendStore(any(Hash.class), any(LeaseSet.class), any(Job.class), any(Job.class), anyLong(), any());
        verify(_facade, never()).stopPublishing(hash);
        verify(_facade, never()).fail(hash);
        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        verify(_ctx.statManager(), never()).addRateData(anyString(), anyLong());
        // test job plus its successor registered; successor queued to re-mint
        verify(_facade, times(2)).registerPublishingJob(any(RepublishLeaseSetJob.class));
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>A client whose I2CP session is closed by close-on-idle but whose tunnel
     * pools still exist must keep the local re-mint cycle alive. The
     * isTrackedLocal() gate prevents treating a temporarily-closed session as
     * a stop, so the local copy is not failed and publishing is not stopped.
     */
    @Test
    public void testClosedSessionWithPoolKeepsLocalCopyFresh() {
        Hash hash = newHash(8);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(false);
        when(_cm.isLocal(hash)).thenReturn(false);
        LeaseSet ls = localLeaseSet(hash);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_facade, never()).stopPublishing(hash);
        verify(_facade, never()).fail(hash);
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>An active local publishing client must still floodfill — the local-only
     * fast path must not swallow the normal publish path.
     */
    @Test
    public void testActiveLocalPublishingClientStillFloodfills() {
        Hash hash = newHash(2);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);
        // 7-minute runway keeps this clear of the 5-minute re-mint window
        LeaseSet ls = localLeaseSet(hash, NOW + 7L * 60 * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_facade).sendStore(eq(hash), eq(ls), any(Job.class), any(Job.class), anyLong(), any());
        verify(_ctx.statManager()).addRateData(eq("netDb.republishLeaseSetCount"), anyLong());
        verify(_ctx.statManager(), never()).addRateData(eq("netDb.republishLeaseSetRemint"),
                                                        anyLong());
        verify(_jobQueue).addJob(any(Job.class));
    }

/**
 * <p>A publishing client whose stored LeaseSet is expiring must never flood
 * the near-expiry copy to the network — it would die before propagation.
 * Instead the job must request a re-mint from the pool's current tunnels
 * (whose LS expiry extends beyond the stored copy) and reschedule.
 */
    @Test
    public void testExpiringPublishingClientRemintsInsteadOfFlooding() {
        Hash hash = newHash(5);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        // stored LS expiring soon (within the 3-minute EXPIRY_WINDOW)
        LeaseSet ls = localLeaseSet(hash, NOW + 60L * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // the pool's current LeaseSet extends well beyond the stored copy
        // and carries enough fresh leases to satisfy the re-mint gate
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 5L * 60 * 1000, 2);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        // never flood the expiring stored copy
        verify(_facade, never()).sendStore(eq(hash), eq(ls), any(Job.class), any(Job.class), anyLong(), any());
        // re-mint requested with the pool's healthy current LS, not the stored copy
        verify(_cm).requestLeaseSet(eq(hash), eq(freshPoolLs));
        verify(_jobQueue).addJob(any(Job.class));
        // and the cycle is still visible in the stats: it re-minted, and it did
        // not publish, which is exactly when republishLeaseSetCount goes silent
        verify(_ctx.statManager()).addRateData(eq("netDb.republishLeaseSetRemint"),
                                               anyLong());
        verify(_ctx.statManager(), never()).addRateData(eq("netDb.republishLeaseSetCount"),
                                                        anyLong());
    }

/**
 * <p>An expiring LeaseSet whose pool holds too few fresh tunnels must NOT
 * re-mint — the re-mint gate only fires when the pool can actually extend
 * the lease past the fresh window.  Below target minus one, and still
 * outside the emergency re-mint window, the job defers, requests fresh
 * tunnel builds, and reschedules; it never floods the dying copy and
 * never re-signs the same near-expired leases.
 */
    @Test
    public void testExpiringBelowTargetDefersAndRequestsBuilds() {
        Hash hash = newHash(7);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        // stored LS expiring within the 4-minute EXPIRY_WINDOW but still
        // outside the 2-minute emergency re-mint window
        LeaseSet ls = localLeaseSet(hash, NOW + 180L * 1000);
        when(ls.getLeaseCount()).thenReturn(1);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // pool's current LeaseSet extends beyond the stored copy but has only
        // 1 fresh lease — below the target of 3, so the gate holds
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 5L * 60 * 1000, 1);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        TunnelPoolSettings targetSettings = settings(3);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        // never flood the expiring stored copy, never re-mint below target
        verify(_facade, never()).sendStore(eq(hash), eq(ls), any(Job.class), any(Job.class), anyLong(), any());
        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        // fresh builds requested so the next cycle can re-mint
        verify(pool).requestFreshTunnelBuild();
        verify(_jobQueue).addJob(any(Job.class));
    }

/**
 * <p>A pool stuck below target must not defer forever: after
 * MAX_REMINT_DEFERS consecutive deferred cycles (each outside the
 * emergency window) it falls back to a thin re-mint that still extends
 * the stored copy's expiry, then resets the deferral counter so the next
 * cycle requests fresh builds again instead of re-minting thin copies
 * indefinitely.
 */
    @Test
    public void testPersistentDeficitFallsBackAfterMaxDefers() {
        Hash hash = newHash(8);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        // stored LS expiring within the EXPIRY_WINDOW but outside the
        // 2-minute emergency window, so the deficit defers instead of
        // re-minting immediately
        LeaseSet ls = localLeaseSet(hash, NOW + 180L * 1000);
        when(ls.getLeaseCount()).thenReturn(1);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // pool extends expiry but stays at 1 fresh lease — below the gate
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 5L * 60 * 1000, 1);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        TunnelPoolSettings targetSettings = settings(3);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        // three deferred cycles request fresh builds but never re-mint
        for (int i = 0; i < 3; i++) {
            RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
            assertTrue(job.registerSelf());
            job.runJob();
        }
        verify(pool, times(3)).requestFreshTunnelBuild();
        verify(_cm, never()).requestLeaseSet(eq(hash), any());

        // the fourth falls back to a thin re-mint that still extends expiry
        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();
        verify(_cm).requestLeaseSet(eq(hash), eq(freshPoolLs));

        // counter reset after the fallback: the next cycle defers again
        RepublishLeaseSetJob job5 = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job5.registerSelf());
        job5.runJob();
        verify(pool, times(4)).requestFreshTunnelBuild();
        verify(_cm, times(1)).requestLeaseSet(eq(hash), any());
        verify(_jobQueue, times(5)).addJob(any(Job.class));
    }

    /**
     * <p>Inside the emergency re-mint window a pool stuck below target must
     * re-mint immediately on its single viable lease rather than defer. A
     * thin-but-alive public LeaseSet beats letting the copy lapse while the
     * deferral waits for capacity.  The required-count gate and the deferral
     * counter are both bypassed.
     */
    @Test
    public void testEmergencyDeficitRemintsImmediately() {
        Hash hash = newHash(9);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        // stored LS critically near lapse with only 1 lease against target 3
        LeaseSet ls = localLeaseSet(hash, NOW + 60L * 1000);
        when(ls.getLeaseCount()).thenReturn(1);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // pool holds a single viable lease — below required but still extending
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 5L * 60 * 1000, 1);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        TunnelPoolSettings targetSettings = settings(3);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        // re-mint on the first cycle despite being 1/3 — no deferral
        verify(_cm).requestLeaseSet(eq(hash), eq(freshPoolLs));
        verify(pool, never()).requestFreshTunnelBuild();
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>Inside the emergency window a pool holding no viable leases must still
     * NOT re-mint — re-signing near-dead leases would not push expiry forward.
     * The job keeps deferring and requesting fresh builds so the next cycle
     * (or the handleExpiredLeaseSet rebuild) can produce a real copy.
     */
    @Test
    public void testEmergencyNoViableLeasesStillDefers() {
        Hash hash = newHash(10);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        LeaseSet ls = localLeaseSet(hash, NOW + 60L * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // pool's single lease dies within the viability window — not countable
        LeaseSet dyingPoolLs = freshPoolLeaseSet(NOW + 60L * 1000, 1);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(dyingPoolLs);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        verify(pool).requestFreshTunnelBuild();
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>A publishing client whose stored LeaseSet is expiring but whose pool has
     * no usable LeaseSet right now must NOT flood the dying copy either —
     * it requests the client to build fresh tunnels and reschedules.
     */
    @Test
    public void testExpiringPublishingClientWithoutPoolStillSkipsFlood() {
        Hash hash = newHash(6);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        LeaseSet ls = localLeaseSet(hash, NOW + 60L * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(null);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_facade, never()).sendStore(eq(hash), eq(ls), any(Job.class), any(Job.class), anyLong(), any());
        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>A client that is no longer local, should not publish, AND has no tunnel
     * pools left has truly stopped — its LeaseSet is failed and publishing
     * stopped.  The isTrackedLocal() gate keeps the re-mint cycle alive only
     * while a pool still exists (close-on-idle), so a pool-less destination
     * must fall through to the stop path.
     */
    @Test
    public void testStoppedClientStopsPublishing() {
        Hash hash = newHash(3);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(false);
        when(_cm.isLocal(hash)).thenReturn(false);
        LeaseSet ls = localLeaseSet(hash);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);
        // no pools configured for this destination — truly stopped
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_facade).stopPublishing(hash);
        verify(_facade).fail(hash);
        verify(_facade, never()).sendStore(any(Hash.class), any(LeaseSet.class), any(Job.class), any(Job.class), anyLong(), any());
        // only the test job registered — no successor scheduled
        verify(_facade).registerPublishingJob(any(RepublishLeaseSetJob.class));
        verify(_jobQueue, never()).addJob(any(Job.class));
    }

    /**
     * <p>A publishing client that is no longer local gets the normal
     * not-local cleanup: the stored LeaseSet is failed (dropping any stale
     * raw-store copy) and publishing stopped.
     */
    @Test
    public void testNonLocalPublishingClientStopsPublishing() {
        Hash hash = newHash(4);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(false);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(null);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_facade).stopPublishing(hash);
        verify(_facade).fail(hash);
        verify(_facade, never()).sendStore(any(Hash.class), any(LeaseSet.class), any(Job.class), any(Job.class), anyLong(), any());
    }

    /**
     * <p>The deferral-bounded fallback may not sign a copy that dies before the one
     * it replaces. A pool of aging tunnels can hold every lease the target asks
     * for and still offer a shorter-lived set than what is published, and
     * swapping the longer copy for the shorter one is how a live router lost one
     * destination's LeaseSet for two minutes: a fallback reporting 8 of 8 viable
     * leases replaced a copy with roughly 4 minutes left with one that died in
     * roughly 2, after which 117 sends failed against a key with nothing stored
     * while the expiry path stayed silent.
     */
    @Test
    public void testFallbackRefusesACopyShorterThanThePublishedOne() {
        Hash hash = newHash(10);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        // published copy has 200s left: inside the 4-minute expiry window so the
        // cycle re-mints, outside the 2-minute emergency window so a copy that
        // cannot extend the expiry defers instead of re-minting
        LeaseSet ls = localLeaseSet(hash, NOW + 200L * 1000);
        withLeases(ls, 3, NOW + 200L * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // pool is at target (3 of 3 viable leases, the mocked context's viability
        // window being the 2-minute floor) but every lease is aging: the set it
        // can sign dies 10s sooner than the one already published
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 190L * 1000, 3);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelPoolSettings targetSettings = settings(3);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        // three deferred cycles, then the fallback - which must decline to shorten
        for (int i = 0; i < 4; i++) {
            RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
            assertTrue(job.registerSelf());
            job.runJob();
        }
        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        // and it keeps asking the pool for tunnels it can actually sign
        verify(pool, times(4)).requestFreshTunnelBuild();
    }

    /**
     * <p>A fallback copy that lives exactly as long as the published one is still
     * worth signing: rotating the leases is what makes the floodfill re-flood the
     * set, and an equal horizon cannot shorten anything.
     */
    @Test
    public void testFallbackPublishesACopyThatOutlivesThePublishedOne() {
        Hash hash = newHash(11);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);

        LeaseSet ls = localLeaseSet(hash, NOW + 200L * 1000);
        withLeases(ls, 3, NOW + 200L * 1000);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(ls);

        // same horizon, different tunnels: rotating the leases is what makes the
        // floodfill re-flood the set, and an equal horizon cannot shorten anything
        LeaseSet freshPoolLs = freshPoolLeaseSet(NOW + 200L * 1000, 3);
        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(freshPoolLs);
        TunnelPoolSettings targetSettings = settings(3);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        for (int i = 0; i < 3; i++) {
            RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
            assertTrue(job.registerSelf());
            job.runJob();
        }
        verify(_cm, never()).requestLeaseSet(eq(hash), any());

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();
        verify(_cm).requestLeaseSet(eq(hash), eq(freshPoolLs));
    }

    /**
     * <p>The pure horizon test behind that decision: equal or longer is publishable,
     * anything shorter is not, and the comparison is on remaining life, not on
     * absolute lease dates, so a clock that moves between the two reads cannot
     * change the verdict.
     */
    @Test
    public void testFallbackHorizonDecision() {
        assertTrue(RepublishLeaseSetJob.fallbackCopyOutlivesStored(400L, 400L));
        assertTrue(RepublishLeaseSetJob.fallbackCopyOutlivesStored(401L, 400L));
        assertFalse(RepublishLeaseSetJob.fallbackCopyOutlivesStored(399L, 400L));
        // a candidate already past its earliest lease never replaces anything
        assertFalse(RepublishLeaseSetJob.fallbackCopyOutlivesStored(-1L, 0L));
        // both already gone: signing it cannot shorten a copy that has no life left
        assertTrue(RepublishLeaseSetJob.fallbackCopyOutlivesStored(0L, 0L));
    }

    /**
     * <p>A local destination whose LeaseSet is missing, on a pool that already holds
     * leases it could sign, must be nudged even while builds are in flight. The
     * hold-off assumed the pool's build-complete hook would land the LeaseSet; on
     * a live router that state lasted minutes - the HTTP Proxy pool failed six
     * inbound builds in a row while 38 sends to its own destination timed out and
     * 44 LeaseSet copies went unacknowledged.
     */
    @Test
    public void testMissingLeaseSetNudgesABusyPoolThatHasLeasesToSign() {
        Hash hash = newHash(12);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(null);

        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInProgressCount()).thenReturn(2);
        when(pool.getTestingTunnelCount()).thenReturn(1);
        LeaseSet signable = freshPoolLeaseSet(NOW + 300L * 1000, 3);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(signable);
        TunnelPoolSettings targetSettings = settings(3);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_cm).requestLeaseSet(eq(hash), isNull());
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>The hold-off still applies to a pool with nothing signable yet: it re-signs
     * on the build that gives it something, and a request now is dropped.
     */
    @Test
    public void testMissingLeaseSetHoldsOffForABuildingPoolWithNothingToSign() {
        Hash hash = newHash(13);
        when(_cm.shouldPublishLeaseSet(hash)).thenReturn(true);
        when(_cm.isLocal(hash)).thenReturn(true);
        when(_facade.lookupLeaseSetLocally(hash)).thenReturn(null);

        TunnelPool pool = mock(TunnelPool.class);
        when(pool.getInProgressCount()).thenReturn(2);
        when(pool.getTestingTunnelCount()).thenReturn(1);
        // leases inside the pool's own eligibility floor: nothing to sign
        LeaseSet unsignable = freshPoolLeaseSet(NOW + 60L * 1000, 3);
        when(pool.getInboundTunnelsAsLeaseSet()).thenReturn(unsignable);
        TunnelPoolSettings targetSettings = settings(3);
        TunnelManagerFacade tm = mock(TunnelManagerFacade.class);
        when(tm.getInboundPool(hash)).thenReturn(pool);
        when(tm.getInboundSettings(any(Hash.class))).thenReturn(targetSettings);
        when(_ctx.tunnelManager()).thenReturn(tm);

        RepublishLeaseSetJob job = new RepublishLeaseSetJob(_ctx, _facade, hash);
        assertTrue(job.registerSelf());
        job.runJob();

        verify(_cm, never()).requestLeaseSet(eq(hash), any());
        verify(_jobQueue).addJob(any(Job.class));
    }

    /**
     * <p>The two pure decisions behind that path: a pool with leases to sign is
     * always nudged, a busy pool without them is not, and a quiet pool always is;
     * and the same pool state picks the retry interval, so a destination waiting
     * only on a re-sign is asked again in a third of the time.
     */
    @Test
    public void testMissingLeaseSetDecisions() {
        assertTrue(RepublishLeaseSetJob.missingLeaseSetNeedsNudge(2, 1, 1));
        assertTrue(RepublishLeaseSetJob.missingLeaseSetNeedsNudge(9, 9, 4));
        assertFalse(RepublishLeaseSetJob.missingLeaseSetNeedsNudge(2, 1, 0));
        // no pool at all, or a quiet one: nothing in flight, so the nudge is the only hope
        assertTrue(RepublishLeaseSetJob.missingLeaseSetNeedsNudge(0, 0, 0));

        assertEquals(30_000L, RepublishLeaseSetJob.missingLeaseSetRetryMs(0));
        assertEquals(10_000L, RepublishLeaseSetJob.missingLeaseSetRetryMs(1));
        assertEquals(10_000L, RepublishLeaseSetJob.missingLeaseSetRetryMs(8));
    }

    /**
     * <p>A unique hash per scenario so the static per-destination job state
     * cannot leak between test methods.
     *
     * @param salt the first byte of the hash
     * @return the hash
     */
    private static Hash newHash(int salt) {
        Hash hash = new Hash(new byte[Hash.HASH_LENGTH]);
        hash.getData()[0] = (byte) salt;
        return hash;
    }

    /**
     * <p>A valid, unexpired local LeaseSet mock for a local client.
     *
     * @param hash the destination hash
     * @return the mocked LeaseSet
     */
    private LeaseSet localLeaseSet(Hash hash) {
        return localLeaseSet(hash, NOW + 5L * 60 * 1000);
    }

    /**
     * <p>A valid local LeaseSet mock with an explicit latest-lease date.
     *
     * @param hash the destination hash
     * @param latestLeaseDate the expiry the mocked LeaseSet reports
     * @return the mocked LeaseSet
     */
    private LeaseSet localLeaseSet(Hash hash, long latestLeaseDate) {
        Destination dest = mock(Destination.class);
        when(dest.calculateHash()).thenReturn(hash);
        LeaseSet ls = mock(LeaseSet.class);
        when(ls.getDestination()).thenReturn(dest);
        when(ls.isCurrent(anyLong())).thenReturn(true);
        when(ls.getLatestLeaseDate()).thenReturn(latestLeaseDate);
        when(ls.getEarliestLeaseDate()).thenReturn(latestLeaseDate);
        withLeases(ls, 2, latestLeaseDate);
        return ls;
    }

    /**
     * <p>Stubs a mocked LeaseSet to carry count leases, all ending at endDate.
     * <p>The re-mint gate compares the two copies lease by lease, so a mock that
     * reports a count with nothing behind it reads as a copy whose routes died in
     * 1970, and every fresh copy out-dates it.
     *
     * @param ls the mocked LeaseSet to fill
     * @param count the lease count to report
     * @param endDate the end date every lease reports
     */
    private static void withLeases(LeaseSet ls, int count, long endDate) {
        when(ls.getLeaseCount()).thenReturn(count);
        for (int i = 0; i < count; i++) {
            Lease lease = mock(Lease.class);
            when(lease.getEndTime()).thenReturn(endDate);
            when(ls.getLease(i)).thenReturn(lease);
        }
    }

    /**
     * <p>A pool LeaseSet mock whose leases all extend to the given date, so the
     * re-mint gate's fresh-lease count matches the given count.
     *
     * @param latestLeaseDate the expiry every lease reports
     * @param leaseCount the number of leases, all fresh
     * @return the mocked LeaseSet
     */
    private static LeaseSet freshPoolLeaseSet(long latestLeaseDate, int leaseCount) {
        LeaseSet ls = mock(LeaseSet.class);
        when(ls.getLatestLeaseDate()).thenReturn(latestLeaseDate);
        when(ls.getEarliestLeaseDate()).thenReturn(latestLeaseDate);
        when(ls.getLeaseCount()).thenReturn(leaseCount);
        for (int i = 0; i < leaseCount; i++) {
            Lease lease = mock(Lease.class);
            when(lease.getEndTime()).thenReturn(latestLeaseDate);
            when(ls.getLease(i)).thenReturn(lease);
        }
        return ls;
    }

    /**
     * <p>Tunnel pool settings with the given quantity.
     *
     * @param quantity the target lease count
     * @return the mocked settings
     */
    private static TunnelPoolSettings settings(int quantity) {
        TunnelPoolSettings s = mock(TunnelPoolSettings.class);
        when(s.getQuantity()).thenReturn(quantity);
        return s;
    }
}
