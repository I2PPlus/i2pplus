package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import net.i2p.router.TunnelInfo;
import net.i2p.router.TunnelTestStatus;

/**
 * <p>Decision tests for the prune pass that retires a client pool's non-GOOD
 * tunnels: {@link TunnelPool#isPrunableNonGood},
 * {@link TunnelPool#isRetestRecoverable},
 * {@link TunnelPool#computeNonGoodReserve} and
 * {@link TunnelPool#keepBestReserve}.
 *
 * A client pool used to retire every tunnel that was not GOOD, on every
 * ensure pass, because only a pool publishing a LeaseSet got a reserve.  One
 * failed test round therefore threw away a tunnel that still carries traffic —
 * the send path does not filter by test status — in exchange for a replacement
 * build that lands barely over half the time on a struggling router.  These
 * pin the leniency: the deficit is filled with tunnels a retest can restore,
 * dead tunnels still go, a tunnel with a test round on the wire is never
 * touched, and the reserve keeps the healthiest candidates rather than the
 * zombies.
 *
 * @since 0.9.72+
 */
public class TunnelPoolPruneReserveTest {

    /** <p>One past the reserve's zombie bar (TunnelPool.MAX_RESERVE_FAILURES). */
    private static final int ZOMBIE_FAILURES = 6;

    /**
     * <p>Runs the prune-reserve cases; it holds no state between them.
     */
    public TunnelPoolPruneReserveTest() {}

    /**
     * <p>A tunnel with the given test facts.
     *
     * @param status the test status to report
     * @param failed what getTunnelFailed() answers
     * @param failures what getConsecutiveFailures() answers
     * @return a mocked TunnelInfo
     */
    private static TunnelInfo tunnel(TunnelTestStatus status, boolean failed, int failures) {
        TunnelInfo t = mock(TunnelInfo.class);
        when(t.getTestStatus()).thenReturn(status);
        when(t.getTunnelFailed()).thenReturn(failed);
        when(t.getConsecutiveFailures()).thenReturn(failures);
        return t;
    }

    /**
     * <p>A tunnel that failed test rounds the ordinary way: not hard-failed, no
     * send failures of its own.
     *
     * @param status the test status to report
     * @return a mocked TunnelInfo
     */
    private static TunnelInfo testTunnel(TunnelTestStatus status) {
        return tunnel(status, false, 0);
    }

    /**
     * <p>A tunnel with a test round on the wire keeps its slot in either kind of
     * pool, even one already marked failed — the reply is already coming back.
     */
    @Test
    public void testTunnelWithTestOnTheWireIsNeverPrunable() {
        TunnelInfo testing = testTunnel(TunnelTestStatus.TESTING);
        assertFalse(TunnelPool.isPrunableNonGood(testing, false));
        assertFalse(TunnelPool.isPrunableNonGood(testing, true));
        assertFalse(TunnelPool.isPrunableNonGood(tunnel(TunnelTestStatus.TESTING, true, 0), false));
    }

    /** <p>An untested tunnel is the test pass's business, not the prune pass's. */
    @Test
    public void testUntestedTunnelIsLeftForTheTestPass() {
        assertFalse(TunnelPool.isPrunableNonGood(testTunnel(TunnelTestStatus.UNTESTED), false));
    }

    /** <p>A GOOD tunnel is never a prune candidate. */
    @Test
    public void testGoodTunnelIsNeverPrunable() {
        assertFalse(TunnelPool.isPrunableNonGood(testTunnel(TunnelTestStatus.GOOD), false));
        assertFalse(TunnelPool.isPrunableNonGood(testTunnel(TunnelTestStatus.GOOD), true));
    }

    /**
     * <p>Dead tunnels — three failed test rounds, or a retirement mark from the
     * early-expiry gate — leave either kind of pool.  A tunnel the dispatcher
     * gave up on while its tests still pass is different: a server pool keeps
     * it to the end because the LeaseSet already propagated to peers still
     * references it, and a client pool does not.
     */
    @Test
    public void testDeadTunnelsArePrunableFromEitherPoolKind() {
        for (TunnelTestStatus dead : Arrays.asList(TunnelTestStatus.FAILED,
                                                  TunnelTestStatus.TOO_SLOW,
                                                  TunnelTestStatus.OVER_BUDGET)) {
            assertTrue(dead.name(), TunnelPool.isPrunableNonGood(testTunnel(dead), false));
            assertTrue(dead.name(), TunnelPool.isPrunableNonGood(testTunnel(dead), true));
        }
        TunnelInfo sendFailed = tunnel(TunnelTestStatus.GOOD, true, 0);
        assertFalse(TunnelPool.isPrunableNonGood(sendFailed, true));
        assertTrue(TunnelPool.isPrunableNonGood(sendFailed, false));
    }

    /**
     * <p>A server pool keeps FAILING for the LeaseSet propagation window; a
     * client pool has no propagated LeaseSet, so its reserve, not the
     * predicate, decides whether the tunnel survives.
     */
    @Test
    public void testServerPoolKeepsFailingButClientPoolMayPruneIt() {
        TunnelInfo failing = testTunnel(TunnelTestStatus.FAILING);
        assertFalse(TunnelPool.isPrunableNonGood(failing, true));
        assertTrue(TunnelPool.isPrunableNonGood(failing, false));
    }

    /** <p>Only a FAILING tunnel can be brought back by a retest. */
    @Test
    public void testOnlyFailingTunnelsAreRetestRecoverable() {
        assertTrue(TunnelPool.isRetestRecoverable(testTunnel(TunnelTestStatus.FAILING)));
        for (TunnelTestStatus other : Arrays.asList(TunnelTestStatus.FAILED,
                                                   TunnelTestStatus.TOO_SLOW,
                                                   TunnelTestStatus.OVER_BUDGET,
                                                   TunnelTestStatus.TESTING,
                                                   TunnelTestStatus.UNTESTED,
                                                   TunnelTestStatus.GOOD)) {
            assertFalse(other.name(), TunnelPool.isRetestRecoverable(testTunnel(other)));
        }
    }

    /**
     * <p>A FAILING tunnel that is hard-failed, or one already carrying zombie
     * send failures, is not worth a retest slot.
     */
    @Test
    public void testDeadOrZombieTunnelsAreNotRetestRecoverable() {
        assertFalse(TunnelPool.isRetestRecoverable(tunnel(TunnelTestStatus.FAILING, true, 0)));
        assertFalse(TunnelPool.isRetestRecoverable(
                tunnel(TunnelTestStatus.FAILING, false, ZOMBIE_FAILURES)));
        assertTrue(TunnelPool.isRetestRecoverable(
                tunnel(TunnelTestStatus.FAILING, false, ZOMBIE_FAILURES - 1)));
    }

    /**
     * <p>A client pool short of its target fills the deficit with FAILING
     * tunnels instead of trading them for coin-flip rebuilds.
     */
    @Test
    public void testClientPoolReservesItsDeficitWithFailingTunnels() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(testTunnel(TunnelTestStatus.FAILING),
                                                                   testTunnel(TunnelTestStatus.FAILING),
                                                                   testTunnel(TunnelTestStatus.FAILING)));
        assertEquals(2, TunnelPool.computeNonGoodReserve(candidates, 2, 4, false));
    }

    /** <p>Dead tunnels are never a client pool's reserve. */
    @Test
    public void testClientPoolReservesNothingForDeadTunnels() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(testTunnel(TunnelTestStatus.FAILED),
                                                                   testTunnel(TunnelTestStatus.TOO_SLOW),
                                                                   testTunnel(TunnelTestStatus.OVER_BUDGET)));
        assertEquals(0, TunnelPool.computeNonGoodReserve(candidates, 1, 4, false));
    }

    /** <p>At target there is no deficit to fill, so the FAILING tunnels go. */
    @Test
    public void testClientPoolAtTargetReservesNothing() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(testTunnel(TunnelTestStatus.FAILING),
                                                                   testTunnel(TunnelTestStatus.FAILING)));
        assertEquals(0, TunnelPool.computeNonGoodReserve(candidates, 4, 4, false));
    }

    /** <p>A zombie FAILING tunnel is not reserved even by a starving pool. */
    @Test
    public void testClientPoolReserveIgnoresZombies() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                tunnel(TunnelTestStatus.FAILING, false, ZOMBIE_FAILURES),
                tunnel(TunnelTestStatus.FAILING, false, ZOMBIE_FAILURES)));
        assertEquals(0, TunnelPool.computeNonGoodReserve(candidates, 0, 4, false));
    }

    /**
     * <p>A publishing pool keeps its LeaseSet fallback: with no GOOD tunnels the
     * published LeaseSet still needs leases, and with GOOD ones it keeps only
     * the deficit.
     */
    @Test
    public void testPublishingPoolKeepsItsLeaseSetFallback() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(testTunnel(TunnelTestStatus.FAILED),
                                                                   testTunnel(TunnelTestStatus.FAILED),
                                                                   testTunnel(TunnelTestStatus.FAILED)));
        assertEquals(3, TunnelPool.computeNonGoodReserve(candidates, 0, 4, true));
        assertEquals(2, TunnelPool.computeNonGoodReserve(candidates, 2, 4, true));
    }

    /** <p>Zombie fallback tunnels are dropped from a publishing pool too. */
    @Test
    public void testPublishingPoolNeverReservesZombies() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(
                tunnel(TunnelTestStatus.FAILED, false, ZOMBIE_FAILURES),
                tunnel(TunnelTestStatus.FAILED, false, ZOMBIE_FAILURES + 3)));
        assertEquals(0, TunnelPool.computeNonGoodReserve(candidates, 0, 4, true));
    }

    /**
     * <p>Given one slot, the reserve keeps the tunnel a retest can restore rather
     * than a FAILED or early-expired one.
     */
    @Test
    public void testReserveKeepsRecoverableAheadOfDeadTunnels() {
        TunnelInfo failing = testTunnel(TunnelTestStatus.FAILING);
        TunnelInfo tooSlow = testTunnel(TunnelTestStatus.TOO_SLOW);
        TunnelInfo failed = testTunnel(TunnelTestStatus.FAILED);
        List<TunnelInfo> kept = TunnelPool.keepBestReserve(
                new ArrayList<>(Arrays.asList(failed, tooSlow, failing)), 2);
        assertEquals(1, kept.size());
        assertSame(failing, kept.get(0));
    }

    /**
     * <p>When the reserve has to shrink inside one rank, the tunnel with the
     * fewest send failures is the one kept — the ordering that used to key on
     * failure count alone kept the zombie and retired the healthy tunnel.
     */
    @Test
    public void testReserveKeepsTheFewestFailuresOfItsRank() {
        TunnelInfo healthy = tunnel(TunnelTestStatus.FAILING, false, 1);
        TunnelInfo beaten = tunnel(TunnelTestStatus.FAILING, false, 4);
        List<TunnelInfo> kept = TunnelPool.keepBestReserve(
                new ArrayList<>(Arrays.asList(beaten, healthy)), 1);
        assertEquals(1, kept.size());
        assertSame(healthy, kept.get(0));
    }

    /** <p>Reserving every candidate removes nothing. */
    @Test
    public void testReserveOfEveryCandidateKeepsThemAll() {
        List<TunnelInfo> candidates = new ArrayList<>(Arrays.asList(testTunnel(TunnelTestStatus.FAILED),
                                                                   testTunnel(TunnelTestStatus.FAILING)));
        assertEquals(2, TunnelPool.keepBestReserve(candidates, 0).size());
    }
}
