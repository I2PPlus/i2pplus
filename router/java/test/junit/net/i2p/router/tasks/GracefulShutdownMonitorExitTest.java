package net.i2p.router.tasks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import net.i2p.router.Router;
import net.i2p.router.RouterContext;

import org.junit.After;
import org.junit.Test;

/**
 * The graceful-shutdown monitor stops when the router stops, instead of being
 * left parked or spinning on a re-flagged interrupt.
 */
public class GracefulShutdownMonitorExitTest {

    /**
     * <p>Runs the graceful-shutdown monitor cases; JUnit instantiates one of
     * these per test.
     */
    public GracefulShutdownMonitorExitTest() {}

    /** <p>Context the monitor runs against, with a mocked Router for its state queries. */
    private RouterContext _ctx;
    /** <p>Monitor under test, one per test method. */
    private GracefulShutdown _gs;
    /** <p>Thread running the monitor. */
    private Thread _thread;

    /**
     * <p>Starts the monitor on its own thread against a router reporting the
     * given liveness, then gives it time to park in its idle branch. A mocked
     * Router reports no graceful shutdown in progress, so the monitor always
     * starts idle.
     *
     * @param alive what the router should report for isAlive()
     * @throws Exception if the start-up pause is interrupted
     */
    private void startMonitor(boolean alive) throws Exception {
        Router router = mock(Router.class);
        when(router.isAlive()).thenReturn(alive);
        _ctx = new RouterContext(router);
        _gs = new GracefulShutdown(_ctx);
        _thread = new Thread(_gs, "TestGraceShutdn");
        _thread.setDaemon(true);
        _thread.start();
        Thread.sleep(100);
    }

    /**
     * <p>Leaves no monitor thread behind if a case ended before it stopped one.
     *
     * @throws Exception if the wait for the monitor to finish is interrupted
     */
    @After
    public void tearDown() throws Exception {
        if (_gs != null) {
            _gs.stop();
            _thread.join(2000);
        }
    }

    /**
     * The monitor is parked, not exited, before anything stops it.
     *
     * @throws Exception if the start-up pause is interrupted
     */
    @Test
    public void testMonitorRunsUntilStopped() throws Exception {
        startMonitor(true);
        assertTrue(_thread.isAlive());
    }

    /**
     * stop() clears the loop flag and wakes the parked wait, so the monitor
     * finishes on its own.
     *
     * @throws Exception if the wait for the monitor to finish is interrupted
     */
    @Test
    public void testStopEndsTheMonitor() throws Exception {
        startMonitor(true);
        _gs.stop();
        _thread.join(2000);
        assertFalse(_thread.isAlive());
    }

    /**
     * An interrupt ends the monitor once the router is no longer alive, which is
     * the state Router.shutdown() has reached by the time it interrupts this
     * thread. The wait is not simply re-armed, so the thread cannot spin on the
     * interrupt flag.
     *
     * @throws Exception if the wait for the monitor to finish is interrupted
     */
    @Test
    public void testInterruptEndsTheMonitorWhenTheRouterIsStopping() throws Exception {
        startMonitor(false);
        _thread.interrupt();
        _thread.join(2000);
        assertFalse(_thread.isAlive());
    }

    /**
     * An interrupt while the router is still alive is not a stop signal: the
     * monitor takes one more look and stays parked.
     *
     * @throws Exception if the start-up pause or the check pause is interrupted
     */
    @Test
    public void testInterruptKeepsTheMonitorWhileTheRouterIsAlive() throws Exception {
        startMonitor(true);
        _thread.interrupt();
        Thread.sleep(100);
        assertTrue(_thread.isAlive());
    }
}
