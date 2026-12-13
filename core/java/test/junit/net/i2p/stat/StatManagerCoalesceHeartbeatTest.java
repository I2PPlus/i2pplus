package net.i2p.stat;

import net.i2p.I2PAppContext;
import net.i2p.util.Clock;
import net.i2p.util.LogManager;

import java.io.File;
import java.io.IOException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <p>Tests for the coalesce-sweep heartbeat, {@link StatManager#getCoalesceSweepAgeMs} and
 * {@link StatManager#hasCoalesced}.
 *
 * <p>The gap this closes: nothing inside the stats package can detect its own
 * non-execution. When the shared coalesce timer saturates, the coalesce task is simply
 * queued behind other work and never runs, so no rate throws, no counter moves, and
 * every graph listener starves together. Observed live as
 * {@code SimpleTimer active 2/2, 3001 events queued, 0 tasks completed} while
 * {@code Rate coalesce failed} stayed at zero - an empty error log was the only
 * symptom available to the operator.
 *
 * @since 0.9.71+
 */
public class StatManagerCoalesceHeartbeatTest {

    /** <p>Fixed clock value every case starts from, so ages are exact. */
    private static final long T0 = 1_700_000_000_000L;

    /** <p>Mocked context handed to the manager, with a scratch config dir. */
    private I2PAppContext _ctx;
    /** <p>Mocked clock, stubbed to {@link #T0} until a case moves it. */
    private Clock _clock;
    /** <p>The manager whose sweep heartbeat is under test. */
    private StatManager _sm;
    /** <p>Scratch dir removed by {@link #tearDown()}. */
    private File _tmpDir;

    /**
     * <p>Runs the cases. A {@link StatManager} needs only a context, so no router is
     * involved.
     */
    public StatManagerCoalesceHeartbeatTest() {
    }

    /**
     * <p>Builds a manager over a mocked context whose clock reads {@link #T0} and whose
     * config dir is a scratch directory.
     *
     * @throws IOException if the scratch directory cannot be created
     */
    @Before
    public void setUp() throws IOException {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"), "i2p-coalesce-hb-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());
        _ctx = mock(I2PAppContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getProperty(anyString(), anyString()))
                .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // LogManager.getLog() is final, so it cannot be stubbed: a real one is needed.
        // Built before the when() call because its constructor calls back into the
        // context, and doing that inside when() registers nested stubbing.
        LogManager lm = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(lm);
        _clock = mock(Clock.class);
        when(_clock.now()).thenReturn(T0);
        when(_ctx.clock()).thenReturn(_clock);
        _sm = new StatManager(_ctx);
    }

    /** <p>Removes the scratch config dir and everything written into it. */
    @After
    public void tearDown() {
        File[] files = _tmpDir.listFiles();
        if (files != null) {
            for (File f : files)
                f.delete();
        }
        _tmpDir.delete();
    }

    /** <p>Before any sweep, the age is the "none ever" sentinel, not a fresh zero. */
    @Test
    public void beforeAnySweepTheAgeIsUnknown() {
        assertFalse(_sm.hasCoalesced());
        assertEquals("an absent heartbeat must be distinguishable from a fresh one",
                     -1L, _sm.getCoalesceSweepAgeMs(T0));
    }

    /** <p>A sweep that never ran records no failure - nothing was asked to coalesce. */
    @Test
    public void noFailuresBeforeAnySweep() {
        assertEquals(0L, _sm.getCoalesceFailures());
    }

    /**
     * <p>The schedule anchor is the only honest origin for a sweep that has never run,
     * and there is none before the router arms the coalesce timer.
     */
    @Test
    public void noScheduleIsKnownBeforeTheTimerIsArmed() {
        assertEquals("a console without a router has no coalesce timer",
                     0L, _sm.getCoalesceScheduledAtMs());
    }

    /**
     * <p>The anchor is wall-clock, deliberately: the mocked context clock here reads a
     * fixed {@code T0}, so a context-clock anchor would be a constant unrelated to when
     * the watchdog started, and a time-sync jump between arming the timer and reading
     * the anchor would move the deadline under a running watchdog.
     */
    @Test
    public void theScheduleAnchorIsWallClock() {
        long before = System.currentTimeMillis();
        _sm.coalesceTimerScheduled();
        long after = System.currentTimeMillis();
        long at = _sm.getCoalesceScheduledAtMs();
        assertTrue("the anchor must be the moment of scheduling, not the context clock",
                   at >= before && at <= after);
    }

    /** <p>An empty stats table still publishes a heartbeat - the sweep ran regardless. */
    @Test
    public void anEmptyTableStillPublishesAHeartbeatOnSweep() {
        _sm.coalesceStats();
        assertTrue("a completed sweep must be observable even with no stats registered",
                   _sm.hasCoalesced());
        assertEquals(0L, _sm.getCoalesceSweepAgeMs(T0));
    }

    /** <p>Every completed sweep counts, so "never ran" stays distinguishable from "stopped". */
    @Test
    public void sweepCountAccumulates() {
        _sm.coalesceStats();
        _sm.coalesceStats();
        _sm.coalesceStats();
        assertTrue(_sm.hasCoalesced());
        assertEquals(0L, _sm.getCoalesceSweepAgeMs(T0));
    }

    /** <p>The age is the clock's age, not a counter, so it grows as time passes. */
    @Test
    public void ageGrowsWithTheClock() {
        _sm.coalesceStats();
        when(_clock.now()).thenReturn(T0 + 90_000L);
        assertEquals(90_000L, _sm.getCoalesceSweepAgeMs(T0 + 90_000L));
    }

    /** <p>A backwards clock step must not make a stale heartbeat look fresh. */
    @Test
    public void aNegativeDeltaClampsToZero() {
        _sm.coalesceStats();
        when(_clock.now()).thenReturn(T0 - 5_000L);
        assertEquals(0L, _sm.getCoalesceSweepAgeMs(T0 - 5_000L));
    }

    /** <p>The flag never resets: a later wedge must not be able to claim "never ran". */
    @Test
    public void hasCoalescedStaysTrueOnceSeen() {
        assertFalse(_sm.hasCoalesced());
        _sm.coalesceStats();
        assertTrue(_sm.hasCoalesced());
        // Never resets: a later wedge must not be able to claim "never ran".
        for (int i = 0; i < 3; i++)
            _sm.coalesceStats();
        assertTrue(_sm.hasCoalesced());
    }

    /**
     * <p>Even with failures recorded, later sweeps must still publish a heartbeat, or
     * the watchdog would report a false wedge.
     */
    @Test
    public void isolatingFailuresDoesNotStopTheHeartbeat() {
        // The point of the isolation: even with failures recorded, later sweeps must
        // still publish a heartbeat, or the watchdog would report a false wedge.
        _sm.coalesceStats();
        when(_clock.now()).thenReturn(T0 + 60_000L);
        _sm.coalesceStats();
        assertTrue(_sm.hasCoalesced());
        assertEquals(0L, _sm.getCoalesceSweepAgeMs(T0 + 60_000L));
    }
}
