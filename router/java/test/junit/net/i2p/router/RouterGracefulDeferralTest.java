package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins which shutdown requests wait for the hosted server tunnels to stop before
 * the router announces anything.
 * <p>The server shutdown delay exists so a site going offline is not correlated with
 * the router going down: the router stays fully up - accepting transit, rebuilding and
 * testing its own tunnels - while its servers stop one at a time at drawn times, and
 * only then does it tell the network it is leaving. A request that announced first
 * would put every server's offline time inside the router's own downtime, which is the
 * correlation the delay was built to break.
 * <p>The immediate actions must not be held, either. They arrive through the same
 * entry point with a hard exit code, and a request that says immediately waiting for a
 * server delay of minutes reads as a restart button that does nothing.
 *
 * @since 0.9.72+
 */
public class RouterGracefulDeferralTest {

    /**
     * <p>Runs the deferral rule; the fixtures are per test.
     */
    public RouterGracefulDeferralTest() {}

    /**
     * <p>A graceful shutdown or restart stops the delayed servers first and begins the
     * shutdown proper once they are down.
     */
    @Test
    public void testAGracefulShutdownDefersForTheServers() {
        assertTrue(Router.defersForDelayedServers(Router.EXIT_GRACEFUL));
        assertTrue(Router.defersForDelayedServers(Router.EXIT_GRACEFUL_RESTART));
    }

    /**
     * <p>A hard shutdown or restart is not held for a configured server delay, which
     * runs to minutes. The servers are stopped by the shutdown path itself instead.
     */
    @Test
    public void testAHardShutdownDoesNotWaitForTheServers() {
        assertFalse(Router.defersForDelayedServers(Router.EXIT_HARD));
        assertFalse(Router.defersForDelayedServers(Router.EXIT_HARD_RESTART));
    }

    /**
     * <p>An out-of-memory exit is the most urgent of them all and is not held either.
     */
    @Test
    public void testAnOutOfMemoryExitDoesNotWaitForTheServers() {
        assertFalse(Router.defersForDelayedServers(Router.EXIT_OOM));
    }
}
