package net.i2p.router.tunnel;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.TunnelTestStatus;

/**
 * <p>A test round borrows the tunnel's standing: {@code setTestStarted()} flips it
 * to TESTING before the round has chosen its partner legs, and a round that then
 * gives up - no partner, no test slot, nothing dispatched - has proven nothing
 * either way. {@link TunnelCreatorConfig#restoreTestStanding} hands the borrowed
 * standing back, and these tests pin what that does and, just as much, what it
 * must not do: it records no verdict of its own, and it leaves the consecutive
 * failure ladder exactly where it was, because that ladder is what retires a
 * tunnel that keeps failing rounds.
 *
 * @since 0.9.72+
 */
public class TunnelCreatorConfigStandingRestoreTest {

    /**
     * <p>JUnit fixture object; each test builds its own config, so the instance
     * itself carries no state.
     */
    public TunnelCreatorConfigStandingRestoreTest() {
    }

    /**
     * <p>A 3-hop tunnel config over a mocked context. Nothing on the standing path
     * reads the context, so the mock is never asked for anything.
     *
     * @param isInbound true for an inbound tunnel, false for an outbound one
     * @return a fresh config in UNTESTED standing with no failures recorded
     */
    private static TunnelCreatorConfig config(boolean isInbound) {
        return new StandingTestConfig(mock(RouterContext.class), isInbound);
    }

    /**
     * <p>The smallest concrete tunnel the standing path can be exercised on.
     * {@code TunnelCreatorConfig} is abstract by declaration only, and its pooled
     * subclass insists on a live {@code TunnelPool} that the standing path never
     * touches.
     */
    private static class StandingTestConfig extends TunnelCreatorConfig {
        /**
         * <p>A 3-hop tunnel of the given direction.
         *
         * @param ctx the router context to hold
         * @param isInbound true for an inbound tunnel, false for an outbound one
         */
        StandingTestConfig(RouterContext ctx, boolean isInbound) {
            super(ctx, 3, isInbound);
        }
    }

    /**
     * <p>The round that never dispatched leaves the standing exactly as it found
     * it, in both directions.
     */
    @Test
    public void undispatchedRoundHandsBackTheStandingItBorrowed() {
        TunnelCreatorConfig in = config(true);
        in.clearTestFailures();
        in.setTestStarted();
        assertEquals(TunnelTestStatus.TESTING, in.getTestStatus());
        in.restoreTestStanding(TunnelTestStatus.GOOD);
        assertEquals(TunnelTestStatus.GOOD, in.getTestStatus());

        TunnelCreatorConfig out = config(false);
        out.setTestStarted();
        out.restoreTestStanding(TunnelTestStatus.UNTESTED);
        assertEquals(TunnelTestStatus.UNTESTED, out.getTestStatus());
    }

    /**
     * <p>Restoring the standing is not a reset: a tunnel two failures into its
     * ladder keeps both, so the next failed round still takes it to FAILED. A
     * restore that zeroed the count would keep a failing tunnel in the pool for
     * the rest of its life.
     */
    @Test
    public void restoreKeepsTheFailureLadder() {
        TunnelCreatorConfig cfg = config(false);
        cfg.incrementTestFailures();
        cfg.incrementTestFailures();
        cfg.setTestFailing();
        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());

        cfg.setTestStarted();
        cfg.restoreTestStanding(TunnelTestStatus.FAILING);

        assertEquals(TunnelTestStatus.FAILING, cfg.getTestStatus());
        assertEquals(2, cfg.getTunnelFailures());
    }

    /**
     * <p>A hard failure is not softened by a restore - the standing that comes back
     * is the one that was taken away, FAILED included, and the tunnel stays
     * condemned.
     */
    @Test
    public void restoreDoesNotReviveAFailedTunnel() {
        TunnelCreatorConfig cfg = config(true);
        for (int i = 0; i < 4; i++) {
            cfg.incrementTestFailures();
        }
        cfg.setTestFailed();
        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());

        cfg.setTestStarted();
        cfg.restoreTestStanding(TunnelTestStatus.FAILED);

        assertEquals(TunnelTestStatus.FAILED, cfg.getTestStatus());
        assertTrue(cfg.getTunnelFailed());
    }

    /**
     * <p>No snapshot, no change: a restore with nothing to restore to leaves the
     * standing alone rather than inventing UNTESTED, so a round that has already
     * written its verdict is not walked back by a second restore.
     */
    @Test
    public void restoreWithoutAPriorStandingChangesNothing() {
        TunnelCreatorConfig cfg = config(false);
        cfg.setTestStarted();
        cfg.restoreTestStanding(null);
        assertEquals(TunnelTestStatus.TESTING, cfg.getTestStatus());
    }
}
