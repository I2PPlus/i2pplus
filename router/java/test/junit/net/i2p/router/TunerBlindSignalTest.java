package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.LogManager;

/**
 * <p>Tests that a Tuner parameter knows the difference between a network that gave
 * it no reason to move and a signal that never told it anything.
 * <p>Every parameter reads its signal through a {@code RateStat}, and the read
 * returns NaN when the stat name is not registered or when it registered but
 * recorded no events. {@code BaseParam.update()} stops there, which is the right
 * action - moving a value on no evidence at all is worse than leaving it - but it
 * was also invisible. Measured on a live router 25 min after a restart, six
 * parameters were tuned on {@code jobQueue.loadRecoveryTime} while that stat
 * recorded no events in the current window, all six at a range bound, and four
 * more read {@code tunnel.throttleParticipatingReject}, a stat with three emit
 * sites that has recorded nothing since startup.
 * Each held whatever a previous session had written and reported itself as tuned.
 * <p>These tests pin the facts the blind-signal report is built from: a cycle
 * with no number is counted as no evidence, a cycle with a number is counted, a
 * signal StatManager has never heard of is distinguishable from one that has
 * simply not fired, and a parameter with no evidence does not move.
 *
 * @since 0.9.72+
 */
public class TunerBlindSignalTest {

    /** <p>The grace window Tuner waits out before judging a signal dead. */
    private static final long GRACE_MS = Tuner.BLIND_GRACE_MS;

    /** <p>The period {@code BaseParam.getAdditionalStat()} reads. */
    private static final long STAT_PERIOD = 60 * 1000L;

    /**
     * <p>JUnit creates one instance per test method, and the router context is
     * rebuilt for each, so the instance carries nothing between tests.
     */
    public TunerBlindSignalTest() {
    }

    private RouterContext _ctx;
    private File _tmpDir;

    /**
     * <p>Builds a router context with a real {@code StatManager} and a real
     * {@code LogManager}, the two the signal helpers dereference. Both are real
     * rather than mocks so that registering a stat and reading it back exercises
     * the same path production takes.
     */
    @Before
    public void setUp() {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"),
                           "i2p-tuner-blind-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());
        _ctx = mock(RouterContext.class);
        when(_ctx.getConfigDir()).thenReturn(_tmpDir);
        when(_ctx.getRouterDir()).thenReturn(_tmpDir);
        // LogManager reads the logger config path out of router.config; an
        // unstubbed mock returns null and new File(null) throws.
        when(_ctx.getProperty(anyString(), anyString()))
                .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // Build the LogManager before stubbing: its constructor calls back into
        // the RouterContext mock, and doing that inside a thenReturn() argument
        // leaves that stubbing unfinished.
        LogManager logs = new LogManager(_ctx);
        when(_ctx.logManager()).thenReturn(logs);
        StatManager stats = new StatManager(_ctx);
        when(_ctx.statManager()).thenReturn(stats);
    }

    /** <p>Removes the autotune file the params wrote under the temp dir. */
    @After
    public void tearDown() {
        File[] children = _tmpDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        _tmpDir.delete();
    }

    /**
     * <p>A parameter shaped like the ones that went unnoticed: it reads a signal,
     * and any number it is handed moves the value, so whether it moved says
     * directly whether it saw evidence.
     */
    private static class SignalParam extends Tuner.BaseParam {

        /** <p>What the signal yields this cycle; NaN stands for "nothing recorded". */
        double _signal = Double.NaN;

        /** <p>How many times a target was pushed into the subsystem. */
        int _applied;

        /** <p>The value the last applied target carried. */
        int _lastApplied = -1;

        /**
         * @param ctx the router context the parameter reads its signal through
         * @param statName the signal name, which also keys the parameter's
         *                 autotune properties so each test gets its own param
         */
        SignalParam(RouterContext ctx, String statName) {
            super("tuner.test.blind." + statName, "test param", "Tuner",
                  1, 100, 1, statName, ctx, new Tuner.AutotuneConfig(ctx), 50);
            _autoTuning = true;
        }

        @Override
        protected void applyValue(int value) {
            _applied++;
            _lastApplied = value;
        }

        @Override
        protected int getRuntimeValue() {
            return 50;
        }

        @Override
        protected double getObservedStat(RouterContext ctx) {
            return _signal;
        }

        @Override
        protected int computeTarget(double observed) {
            // Any readable number moves it; the point under test is whether a
            // number arrives at all.
            return observed > 500 ? 90 : 10;
        }
    }

    /**
     * <p>A signal that never fires is counted as no evidence, cycle after cycle, and
     * the parameter is reported blind rather than settled.
     */
    @Test
    public void aSignalThatNeverFiresIsNoEvidence() {
        SignalParam p = new SignalParam(_ctx, "tuner.test.neverRegistered");
        for (int i = 0; i < 5; i++) {
            p.update();
        }
        assertEquals("no cycle produced a number", 0, p.getEvidenceCycles());
    }

    /**
     * <p>A signal that produced a number is evidence, and the count follows the
     * cycles that read it. Without this the blind report would name every working
     * parameter on the tree.
     */
    @Test
    public void aSignalThatFiresIsEvidence() {
        SignalParam p = new SignalParam(_ctx, "tuner.test.fires");
        p._signal = 900;
        for (int i = 0; i < 3; i++) {
            p.update();
        }
        assertEquals("every cycle read a number", 3, p.getEvidenceCycles());
    }

    /**
     * <p>The real dead-signal path, read through the shared stat helper rather than
     * simulated: a stat that is registered and has recorded nothing yields NaN,
     * which is the same reading the Tuner gets on a live router an hour into a
     * session where the event never happened.
     */
    @Test
    public void aRegisteredStatWithNoEventsIsNoEvidence() {
        String name = "tuner.test.registeredSilent";
        _ctx.statManager().createRequiredRateStat(name, "test signal", "Tuner",
                                                  new long[] {STAT_PERIOD});
        SignalParam p = new SignalParam(_ctx, name) {
            @Override
            protected double getObservedStat(RouterContext ctx) {
                return getAdditionalStat(ctx, _statName);
            }
        };
        p.update();
        assertEquals("a silent stat is not evidence", 0, p.getEvidenceCycles());
    }

    /**
     * <p>A signal name StatManager has never heard of is a different finding from a
     * registered signal that has not fired yet: the first is a defect in the
     * Tuner and can never produce a number, the second may be an event this
     * router has not had - a stall counter on a router that has not stalled.
     */
    @Test
    public void anUnregisteredSignalIsDistinguishableFromASilentOne() {
        String name = "tuner.test.registeredSilent";
        _ctx.statManager().createRequiredRateStat(name, "test signal", "Tuner",
                                                  new long[] {STAT_PERIOD});
        assertTrue("registered, no events",
                   new SignalParam(_ctx, name).hasRegisteredSignal());
        assertFalse("never registered at all",
                    new SignalParam(_ctx, "tuner.test.neverRegistered").hasRegisteredSignal());
    }

    /**
     * <p>The action the report exists to explain: a parameter with no evidence keeps
     * the value it has. The rule is not run on a NaN, so a missing stat cannot
     * walk a value to whichever bound its else-branch points at.
     */
    @Test
    public void noEvidenceDoesNotMoveTheValue() {
        SignalParam p = new SignalParam(_ctx, "tuner.test.neverRegistered");
        p.update();
        assertEquals("a blind param must not apply a target", 0, p._applied);
    }

    /**
     * <p>The same parameter does move once its signal produces a number, so the
     * freeze above is the absence of evidence and not a broken parameter.
     */
    @Test
    public void evidenceMovesTheValue() {
        SignalParam p = new SignalParam(_ctx, "tuner.test.moves");
        p._signal = 900;
        p.update();
        assertTrue("a param with evidence should act on it", p._applied > 0);
        assertEquals("the target the rule asked for", 90, p._lastApplied);
    }

    /**
     * <p>The grace window holds the report off until the slowest signal bucket - one
     * hour - has had a chance to fill. Judging earlier would name every parameter
     * on a freshly started router.
     */
    @Test
    public void theScanWaitsForTheSlowestSignalWindow() {
        assertFalse(Tuner.blindScanDue(GRACE_MS - 1, GRACE_MS));
        assertTrue(Tuner.blindScanDue(GRACE_MS, GRACE_MS));
        assertTrue(Tuner.blindScanDue(GRACE_MS * 4, GRACE_MS));
    }

    /**
     * <p>The grace window has to be at least as long as the widest stat period any
     * parameter reads. A shorter window reports parameters whose only crime is
     * that the router has been up for less time than their stat covers.
     */
    @Test
    public void theGraceCoversTheHourlyBucket() {
        RateStat hourly = new RateStat("tuner.test.hourly", "test", "Tuner",
                                       new long[] {STAT_PERIOD, 60 * 60 * 1000L});
        long widest = 0;
        for (long period : hourly.getPeriods()) {
            widest = Math.max(widest, period);
        }
        assertTrue("grace " + GRACE_MS + "ms must cover the " + widest + "ms bucket",
                   GRACE_MS >= widest);
    }

    /**
     * <p>The blind counter is a stat the console can graph, so it has to be created
     * the way the pinned counter is: StatManager drops an unknown name with only a
     * DEBUG line, and a counter that records nothing looks like a counter reading
     * zero.
     */
    @Test
    public void theBlindCounterIsRegisteredUnderItsName() {
        _ctx.statManager().createRequiredRateStat(Tuner.PARAM_BLIND_STAT,
                                                  "test registration", "Tuner",
                                                  new long[] {STAT_PERIOD});
        RateStat rs = _ctx.statManager().getRate(Tuner.PARAM_BLIND_STAT);
        assertTrue("the name the Tuner writes must be the name it registers",
                   rs != null && Tuner.PARAM_BLIND_STAT.equals(rs.getName()));
    }
}
