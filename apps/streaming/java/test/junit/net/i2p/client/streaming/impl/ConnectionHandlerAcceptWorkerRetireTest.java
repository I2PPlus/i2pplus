package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import net.i2p.I2PAppContext;
import net.i2p.stat.StatManager;
import net.i2p.util.SimpleTimer2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

/**
 * <p>Pins the way down of the accept-pool rule: a pool above the configured
 * accept-worker count retires its surplus, within one sweep.
 * <p>The scale-up rule opens workers, so a raise to
 * {@code i2p.streaming.acceptWorkerThreads} was served in a second - but an accept
 * worker loops while the handler is active and never ends itself, so a lowering
 * changed nothing at all. Measured on the live router minutes after the tuning
 * parameter landed: the tuning page reported
 * {@code i2p.streaming.acceptWorkerThreads} at 2 while
 * {@code stream.con.acceptWorkers} reported 3.961, because every handler still ran
 * the pool it had started at 4. A parameter whose lower half does nothing is not
 * tuned, it is a display of the shipped default.
 */
public class ConnectionHandlerAcceptWorkerRetireTest {

    /** <p>Handler under test, activated and deactivated per test. */
    private ConnectionHandler _handler;
    /** <p>Context supplying the log, the stats and no config overrides. */
    private I2PAppContext _ctx;
    /** <p>Manager the handler reports to; never touched by these tests. */
    private ConnectionManager _mgr;
    /** <p>Timer the handler arms its sweeper on, captured rather than run. */
    private SimpleTimer2 _timer;

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public ConnectionHandlerAcceptWorkerRetireTest() {}

    /**
     * <p>Collaborators bare enough to build a handler against, with the accept
     * worker count taken from the streaming override so a test can move it.
     */
    @Before
    public void setUp() {
        _ctx = mock(I2PAppContext.class);
        // LogManager.getLog() is final, so it cannot be stubbed: use the real log
        // from the global context, which any TimedEvent already builds.
        when(_ctx.logManager()).thenReturn(I2PAppContext.getGlobalContext().logManager());
        when(_ctx.statManager()).thenReturn(mock(StatManager.class));
        net.i2p.util.Clock clock = mock(net.i2p.util.Clock.class);
        when(clock.now()).thenReturn(1_000_000_000L);
        when(_ctx.clock()).thenReturn(clock);
        _mgr = mock(ConnectionManager.class);
        _timer = mock(SimpleTimer2.class);
    }

    /**
     * <p>The accept-worker override is a process-wide static; leave it unset for
     * every other test in the tree.
     */
    @After
    public void tearDown() {
        if (_handler != null) {
            _handler.setActive(false);
        }
        ConnectionOptions.setAcceptWorkerThreads(0);
    }

    /**
     * <p>A pool of four, a setting of two, and one sweep: the surplus workers end
     * themselves at the loop top, and the live count falls to the setting.
     *
     * @throws Exception if the sweeper event cannot be captured
     */
    @Test
    public void aPoolAboveTheSettingRetiresItsSurplus() throws Exception {
        ConnectionOptions.setAcceptWorkerThreads(4);
        _handler = new ConnectionHandler(_ctx, _mgr, _timer);
        _handler.setActive(true);
        assertEquals("the period starts the pool the setting asks for",
                     4, _handler.getActiveWorkerCount());

        ConnectionOptions.setAcceptWorkerThreads(2);
        reaperOf().timeReached();

        assertTrue("surplus workers stood down", waitForCount(_handler, 2, 5_000));
    }

    /**
     * <p>A pool at the setting is left alone: the sweep asks for no retirement, so
     * a router with one accept worker per hosted destination keeps it.
     *
     * @throws Exception if the sweeper event cannot be captured
     */
    @Test
    public void aPoolAtTheSettingKeepsItsWorkers() throws Exception {
        ConnectionOptions.setAcceptWorkerThreads(2);
        _handler = new ConnectionHandler(_ctx, _mgr, _timer);
        _handler.setActive(true);
        assertEquals(2, _handler.getActiveWorkerCount());

        reaperOf().timeReached();
        reaperOf().timeReached();

        assertTrue("and no worker left", waitForCount(_handler, 2, 500));
        assertEquals(2, _handler.getActiveWorkerCount());
    }

    /**
     * <p>Two surplus workers are asked for at once, and two are retired - no more.
     * A flag instead of a count would end every worker in the pool the first time
     * the setting was lowered.
     *
     * @throws Exception if the sweeper event cannot be captured
     */
    @Test
    public void onlyTheSurplusIsRetired() throws Exception {
        ConnectionOptions.setAcceptWorkerThreads(4);
        _handler = new ConnectionHandler(_ctx, _mgr, _timer);
        _handler.setActive(true);
        assertEquals(4, _handler.getActiveWorkerCount());

        ConnectionOptions.setAcceptWorkerThreads(3);
        reaperOf().timeReached();

        assertTrue("one worker stood down", waitForCount(_handler, 3, 5_000));
        Thread.sleep(300);
        assertEquals("and only that one", 3, _handler.getActiveWorkerCount());
    }

    /**
     * <p>The surplus is what the setting says is extra, clamped by the same ceiling
     * the scale-up rule honours.
     */
    @Test
    public void theSurplusIsTheCountAboveTheSetting() {
        assertEquals(2, ConnectionHandler.acceptWorkerSurplus(4, 2));
        assertEquals(0, ConnectionHandler.acceptWorkerSurplus(2, 4));
        assertEquals(0, ConnectionHandler.acceptWorkerSurplus(2, 2));
        // An unset count is not a request for an empty pool - the same reading
        // acceptWorkerFloor() gives it.
        assertEquals(0, ConnectionHandler.acceptWorkerSurplus(3, 0));
    }

    /**
     * <p>A configured count past the streaming ceiling is served down to the
     * ceiling, not to the number in the config: the scale-up rule will not start
     * more than {@code MAX_ACCEPT_WORKERS} anyway, so a pool above that is surplus
     * whatever the setting says, and a pool at it has nothing to retire.
     */
    @Test
    public void theSurplusHonoursTheWorkerCeiling() {
        int max = ConnectionHandler.MAX_ACCEPT_WORKERS;
        assertEquals(4, ConnectionHandler.acceptWorkerSurplus(max + 4, 50));
        assertEquals(0, ConnectionHandler.acceptWorkerSurplus(max, 50));
        assertEquals(0, ConnectionHandler.acceptWorkerSurplus(max, max));
    }

    /**
     * <p>The row names the setting change as the event and the retirement as the
     * action, then the two counts on house segments; it fits one line, so a pair of
     * small numbers never spends a continuation line.
     */
    @Test
    public void theRowNamesTheChangeAndCarriesTheCounts() {
        String row = ConnectionHandler.acceptWorkerRetireText(2, 4);
        assertEquals("Accept worker count lowered -> Retiring surplus" +
                     " * Running: 4 of 2", row);
        assertFalse(row, row.contains("\n"));
        assertTrue(row.length() + " chars", row.length() <= 100);
    }

    /**
     * <p>The sweeper event the handler armed on activation, taken from the mocked
     * timer so a test can run one pass of it.
     *
     * @return the armed reaper event
     */
    private SimpleTimer2.TimedEvent reaperOf() {
        ArgumentCaptor<SimpleTimer2.TimedEvent> cap =
                ArgumentCaptor.forClass(SimpleTimer2.TimedEvent.class);
        verify(_timer, atLeastOnce()).addEvent(cap.capture(), anyLong());
        java.util.List<SimpleTimer2.TimedEvent> all = cap.getAllValues();
        return all.get(all.size() - 1);
    }

    /**
     * <p>Waits for the live-worker count to fall to the given value.
     *
     * @param handler the handler to watch
     * @param wanted the count to wait for
     * @param timeoutMs how long to wait, in ms
     * @return true if the count was reached before the timeout
     */
    private static boolean waitForCount(ConnectionHandler handler, int wanted, int timeoutMs) {
        long until = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < until) {
            if (handler.getActiveWorkerCount() == wanted) {return true;}
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return handler.getActiveWorkerCount() == wanted;
    }
}
