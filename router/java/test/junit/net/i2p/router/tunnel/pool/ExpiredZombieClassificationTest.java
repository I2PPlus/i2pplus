package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.TunnelTestStatus;

/**
 * <p>Which pool entries the sweep treats as expired zombies - tunnels past their
 * expiration that the expiry job should already have removed.
 *
 * <p>The sweep read the expiration before the test status, so every UNTESTED tunnel
 * sitting past its expiration was pulled out and counted as a zombie. Those tunnels are
 * not orphans: ExpireJob extends an untested tunnel's expiry up to six times, 30s each,
 * to give the test pipeline one more cycle, so the sweep was removing them roughly two
 * minutes before that budget ran out - defeating the extension it was made for, and
 * reporting a leak that was not happening. Measured over 13h30m on a live router: 7,450
 * zombie rows, one per pool every hundred seconds, against 58 rows from the path that
 * handles an expired untested tunnel properly - in-use protection, a last-chance test,
 * then the stale-untested prune.
 *
 * @since 0.9.72+
 */
public class ExpiredZombieClassificationTest {

    /** <p>A time to start from, away from 0 so an epoch bug cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>The statuses a tunnel can hold once the test pipeline has reached it. */
    private static final TunnelTestStatus[] TESTED = {
        TunnelTestStatus.TESTING, TunnelTestStatus.GOOD, TunnelTestStatus.FAILING,
        TunnelTestStatus.FAILED, TunnelTestStatus.TOO_SLOW, TunnelTestStatus.OVER_BUDGET
    };

    /**
     * <p>Runs the classification cases; holds no state.
     */
    public ExpiredZombieClassificationTest() {}

    /**
     * <p>A tunnel the test pipeline has reached, past its expiration, is a zombie: the
     * expiry job removes a tested tunnel 30s before it expires, so one still in the
     * pool after that was never scheduled or was dropped from the expiry map.
     */
    @Test
    public void aTestedTunnelPastExpirationIsAZombie() {
        for (TunnelTestStatus status : TESTED) {
            assertTrue(status + " past expiration",
                       TunnelPool.isExpiredZombie(status, NOW - 1, NOW));
        }
    }

    /**
     * <p>An UNTESTED tunnel past its expiration is not a zombie. The expiry job holds
     * those on purpose, up to six extensions of 30s, so the pool still owes them the
     * stale-untested handling: in-use protection, a last-chance test, then the prune.
     */
    @Test
    public void anUntestedTunnelPastExpirationIsNotAZombie() {
        assertFalse(TunnelPool.isExpiredZombie(TunnelTestStatus.UNTESTED, NOW - 1, NOW));
        // Well past it - the extension budget is six times 30s, and beyond that the
        // stale-untested path still decides, so the sweep never claims a zombie here.
        assertFalse(TunnelPool.isExpiredZombie(TunnelTestStatus.UNTESTED,
                                               NOW - 10 * 60 * 1000L, NOW));
    }

    /**
     * <p>The expiration is inclusive: at the expiration itself the entry is past it,
     * one ms later it is not. A tunnel that has not expired is never a zombie, whatever
     * its status - including UNTESTED, whose handling is unchanged.
     */
    @Test
    public void aLiveTunnelIsNeverAZombie() {
        assertTrue(TunnelPool.isExpiredZombie(TunnelTestStatus.GOOD, NOW, NOW));
        assertFalse(TunnelPool.isExpiredZombie(TunnelTestStatus.GOOD, NOW + 1, NOW));
        assertFalse(TunnelPool.isExpiredZombie(TunnelTestStatus.UNTESTED, NOW + 1, NOW));
        assertFalse(TunnelPool.isExpiredZombie(TunnelTestStatus.FAILED, NOW + 1, NOW));
    }

    /**
     * <p>The two paths are disjoint: an entry is either a zombie the sweep removes and
     * counts as one, or an untested entry the stale-untested path owns. Nothing is both,
     * and nothing past expiration is left in neither.
     */
    @Test
    public void everyExpiredEntryIsClassifiedExactlyOnce() {
        for (TunnelTestStatus status : TunnelTestStatus.values()) {
            boolean zombie = TunnelPool.isExpiredZombie(status, NOW - 1, NOW);
            boolean untested = status == TunnelTestStatus.UNTESTED;
            assertTrue(status + " falls in neither path", zombie || untested);
            assertTrue(status + " falls in both paths", !(zombie && untested));
        }
    }
}
