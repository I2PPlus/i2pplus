package net.i2p.router;

import static org.junit.Assert.*;

import java.io.File;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>Tests the autotune.config property keys a param precomputes at construction.
 *
 * <p>{@code BaseParam.refreshRanges()} and {@code refreshDefault()} run on every
 * tuning cycle — including the 5s fast cycle for transport worker params — so
 * their five keys ("<i>name</i>.min", ".max", ".step", ".value", ".default") are
 * built once in the constructor instead of concatenated on every pass. The name
 * is final, so a key can never need rebuilding; only the value behind it can.
 *
 * <p>The risk in that change is a key that stops matching the string the old
 * concatenation produced, which would silently stop a param picking up its
 * persisted range. These tests drive real keys through a real {@link
 * Tuner.AutotuneConfig} and assert they still land on the param fields and on
 * the persisted property.
 *
 * @since 0.9.71+
 */
public class TunerAutotuneKeyTest {

    /**
     * <p>Runs the key checks against a shared context and a fresh autotune config
     * per test; the test object itself holds no state.
     */
    public TunerAutotuneKeyTest() {
    }

    /** <p>Context shared by the cases; it only supplies a router directory. */
    private static RouterContext _ctx;

    /** <p>Unique per test case, so a stale autotune.config cannot leak in. */
    private String _param;
    /** <p>The config the param under test reads and writes its keys through. */
    private Tuner.AutotuneConfig _autotune;

    /** <p>Minimal param: the keys are what is under test, not the tuning logic. */
    private static class ProbeParam extends Tuner.BaseParam {
        /**
         * @param name the param name, also the prefix of every key it reads
         * @param ctx the context to log and read defaults through
         * @param autotune the config holding this param's keys
         */
        ProbeParam(String name, RouterContext ctx, Tuner.AutotuneConfig autotune) {
            super(name, "Test key probe", "test", 1, 100, 5, name + ".stat", ctx, autotune, 50);
        }

        /** <p>Nothing to drive - the value is only ever read back from the keys. */
        @Override
        protected void applyValue(int value) { }
        /** <p>Fixed, so a persisted value can be recognised as unchanged. */
        @Override
        protected int getRuntimeValue() { return 50; }
        /** <p>No stat - the tuning cycle is not what is under test. */
        @Override
        protected double getObservedStat(RouterContext ctx) { return 0; }
        /** <p>Fixed target, never applied. */
        @Override
        protected int computeTarget(double observed) { return 50; }
    }

    /**
     * <p>One context for the whole class, and a skip rather than a failure when the
     * test environment cannot build one.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /**
     * <p>A param name no earlier case used, and a config reloaded from the file so
     * a key written by one case cannot be mistaken for this case's own.
     */
    @Before
    public void setUp() {
        _param = "i2p.tunnel.testKeyProbe." + System.nanoTime();
        _autotune = new Tuner.AutotuneConfig(_ctx);
    }

    /**
     * <p>The autotune file must resolve under the context's router directory.
     * A context that answers {@code getRouterDir()} with null - a mock left
     * half-stubbed, say - turns {@code new File(null, name)} into a relative
     * path, and the file is then created in the current working directory,
     * i.e. the source tree, on every save.
     */
    @Test
    public void autotuneFileIsAbsoluteAndUnderTheRouterDir() {
        File file = _autotune.getFile();
        assertNotNull(file);
        assertTrue("autotune.config must not be a path relative to the cwd: " + file,
                   file.isAbsolute());
        File routerDir = _ctx.getRouterDir();
        assertTrue("autotune.config must live in the router dir " + routerDir + ", not " + file,
                   file.toPath().startsWith(routerDir.toPath()));
    }

    /**
     * <p>A stored min, max and step are what the param tunes inside - the keys have
     * to be the ones the param reads, not the ones the old inline concatenation
     * produced.
     */
    @Test
    public void refreshRangesReadsTheMinMaxAndStepKeys() {
        _autotune.setProperty(_param + ".min", "5");
        _autotune.setProperty(_param + ".max", "80");
        _autotune.setProperty(_param + ".step", "7");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        assertEquals(5, param.getMin());
        assertEquals(80, param.getMax());
        assertEquals(7, param.getStep());
    }

    /** <p>With no keys stored at all, the constructor's range is the range. */
    @Test
    public void refreshRangesFallsBackToConstructorDefaults() {
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        assertEquals(1, param.getMin());
        assertEquals(100, param.getMax());
        assertEquals(5, param.getStep());
    }

    /**
     * <p>A persisted value outside the current range is clamped and the clamp is
     * written back, so the next cycle and the console both read the clamped one.
     */
    @Test
    public void refreshRangesClampsPersistedValueThroughTheValueKey() {
        // The default has to exist first: with no "<name>.default" the
        // constructor seeds "<name>.value" from the factory default.
        _autotune.setProperty(_param + ".default", "50");
        _autotune.setProperty(_param + ".min", "5");
        _autotune.setProperty(_param + ".max", "80");
        _autotune.setProperty(_param + ".value", "200");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        // The clamp has to be written back under "<name>.value" for the next
        // cycle and for the console to read.
        assertEquals("80", _autotune.getProperty(_param + ".value"));
    }

    /**
     * <p>The factory default is persisted under its own key at construction, so a
     * param converges on it instead of rewriting it every time it is built.
     */
    @Test
    public void constructorPersistsTheDefaultUnderTheDefaultKey() {
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);
        // A param that could not find or write "<name>.default" would rewrite it
        // on every construction instead of converging on the factory default.
        assertEquals("50", _autotune.getProperty(_param + ".default"));
        assertEquals(50, param.getDefaultValue());

        param.refreshDefault(_ctx);
        assertEquals(50, param.getDefaultValue());
    }

    /** <p>Only the key is precomputed, never the value behind it. */
    @Test
    public void rangesAreReReadOnEveryRefreshNotCached() {
        _autotune.setProperty(_param + ".min", "5");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);
        param.refreshRanges(_ctx);
        assertEquals(5, param.getMin());

        // The console edits autotune.config while the router runs; the next
        // cycle has to see the new floor, so only the key is fixed, not the
        // value behind it.
        _autotune.setProperty(_param + ".min", "11");
        param.refreshRanges(_ctx);
        assertEquals(11, param.getMin());
    }

    /**
     * <p>A stored range with no stamp beside it is kept as it is: an upgrade must
     * not destroy a range an operator narrowed by hand. The param is stamped with
     * what the code asks for, so the next code change is seen.
     */
    @Test
    public void aStoredRangeSurvivesAnUpgrade() {
        _autotune.setProperty(_param + ".min", "20");
        _autotune.setProperty(_param + ".max", "60");
        _autotune.setProperty(_param + ".step", "2");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        assertEquals(20, param.getMin());
        assertEquals(60, param.getMax());
        assertEquals(2, param.getStep());
        assertEquals("1-100-5", _autotune.getProperty(_param + ".range"));
    }

    /**
     * <p>An operator's narrowing survives every cycle that does not change the code
     * range: the stamp still matches, so the stored range stays authoritative.
     */
    @Test
    public void anOperatorNarrowingSurvivesWhileTheCodeRangeHolds() {
        _autotune.setProperty(_param + ".range", "1-100-5");
        _autotune.setProperty(_param + ".min", "20");
        _autotune.setProperty(_param + ".max", "60");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        assertEquals(20, param.getMin());
        assertEquals(60, param.getMax());
    }

    /**
     * <p>The defect this exists for: a range change in code is otherwise invisible,
     * because refreshRanges() clamps a stored range toward the code range but
     * never widens it. netdb.searchLimit went from 8-24 to 16-40 and routers
     * holding the old keys kept tuning inside 16-24, the stored ceiling binding
     * where the code no longer does.
     */
    @Test
    public void aCodeRangeChangeResetsTheStoredRange() {
        _autotune.setProperty(_param + ".range", "8-24-1");
        _autotune.setProperty(_param + ".min", "8");
        _autotune.setProperty(_param + ".max", "24");
        _autotune.setProperty(_param + ".step", "1");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        assertEquals(1, param.getMin());
        assertEquals(100, param.getMax());
        assertEquals(5, param.getStep());
        assertEquals("1-100-5", _autotune.getProperty(_param + ".range"));
        assertEquals("1", _autotune.getProperty(_param + ".min"));
        assertEquals("100", _autotune.getProperty(_param + ".max"));
    }

    /**
     * <p>The reset happens once: after it the stamp matches, so the next cycle has
     * nothing to rewrite and a param is not re-ranged every 15s.
     */
    @Test
    public void theRangeResetConverges() {
        _autotune.setProperty(_param + ".range", "8-24-1");
        _autotune.setProperty(_param + ".min", "8");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        _autotune.setProperty(_param + ".min", "30");
        param.refreshRanges(_ctx);
        // The stamp now matches the code range, so a stored floor is honoured
        // again - an operator editing autotune.config still gets it.
        assertEquals(30, param.getMin());
    }

    /** <p>The stamp is the code range, min to max to step. */
    @Test
    public void theStampRecordsTheCodeRange() {
        assertEquals("1-100-5", Tuner.BaseParam.rangeStamp(1, 100, 5));
    }

    /**
     * <p>A parameter whose range is derived from live state: its floor moves the way
     * {@code ntcp.sendPool.capacity}'s does with the active peer count.
     */
    private static class LiveRangeProbeParam extends ProbeParam {

        /** <p>The figure the floor is derived from, changed by the test. */
        int _live;

        /**
         * @param name the param name, also the prefix of every key it reads
         * @param ctx the context to log and read defaults through
         * @param autotune the config holding this param's keys
         */
        LiveRangeProbeParam(String name, RouterContext ctx, Tuner.AutotuneConfig autotune) {
            super(name, ctx, autotune);
            _live = 10;
        }

        @Override
        protected int getDefaultMin(RouterContext ctx) {
            return _live;
        }

        @Override
        protected boolean rangeTracksLiveState() {
            return true;
        }
    }

    /**
     * <p>The defect. A range built from a moving figure never stamps the same way
     * twice, so the "the range moved in code" reset ran on every cycle: 1,425 times
     * for {@code ntcp.sendPool.capacity} in 5h20m, each one rewriting autotune.config
     * and logging a row that was not true - the peers moved, not the code.
     */
    @Test
    public void aLiveRangeWritesNoStamp() {
        LiveRangeProbeParam param = new LiveRangeProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        param._live = 44;
        param.refreshRanges(_ctx);
        param._live = 61;
        param.refreshRanges(_ctx);

        assertNull("a moving range must not be stamped as a code range: " +
                   _autotune.getProperty(_param + ".range"),
                   _autotune.getProperty(_param + ".range"));
        assertEquals(61, param.getMin());
    }

    /**
     * <p>A stored range cannot describe a range that moves under it, and honouring one
     * is what ratchets a chained ceiling down: {@code i2p.streaming.maxRTO} held
     * 4,462 against a constructor ceiling of 60,000 because that is how low the
     * backoff ceiling it follows once dipped.
     */
    @Test
    public void aLiveRangeIgnoresTheStoredRange() {
        _autotune.setProperty(_param + ".min", "8");
        _autotune.setProperty(_param + ".max", "24");
        LiveRangeProbeParam param = new LiveRangeProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);
        // the stored ceiling of 24 sits under the live one and must not bind
        assertEquals(10, param.getMin());
        assertEquals(100, param.getMax());
    }

    /**
     * <p>A live floor that outruns the code ceiling leaves an empty range; the range
     * stays valid by collapsing to the floor rather than inverting.
     */
    @Test
    public void aLiveFloorAboveTheCeilingKeepsTheRangeValid() {
        LiveRangeProbeParam param = new LiveRangeProbeParam(_param, _ctx, _autotune);
        param._live = 140;

        param.refreshRanges(_ctx);
        assertEquals(140, param.getMin());
        assertEquals(140, param.getMax());
    }

    /**
     * <p>The persisted value is still held inside the live range: a value written when
     * the range was wider has to come back inside it, and that clamp is what the
     * chained ceiling exists to enforce.
     */
    @Test
    public void aLiveRangeStillClampsThePersistedValue() {
        LiveRangeProbeParam param = new LiveRangeProbeParam(_param, _ctx, _autotune);
        // written after construction, the way the console edits a running router's
        // config - the constructor seeds the key from the runtime value
        _autotune.setProperty(_param + ".value", "500");

        param.refreshRanges(_ctx);
        assertEquals("100", _autotune.getProperty(_param + ".value"));
    }

    /**
     * <p>A parameter on the ordinary path is unaffected by any of this: its stored
     * range and stamp keep working.
     */
    @Test
    public void aStaticRangeStillCarriesAStamp() {
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);
        param.refreshRanges(_ctx);
        assertEquals("1-100-5", _autotune.getProperty(_param + ".range"));
    }

    /**
     * <p>The half-written state the live profile cap was stuck in: a stamp that
     * matches the code range, beside a stored range that cannot hold the value the
     * code ships. The stamp says the range was written under this code, so it is the
     * range keys that did not land, and honouring them keeps the shipped default out
     * of reach - measured as a ceiling of 8,000 against a shipped 16,000.
     */
    @Test
    public void aStampedRangeThatExcludesTheDefaultIsReset() {
        _autotune.setProperty(_param + ".range", "1-100-5");
        _autotune.setProperty(_param + ".min", "8");
        _autotune.setProperty(_param + ".max", "40");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);

        assertEquals("1", _autotune.getProperty(_param + ".min"));
        assertEquals("100", _autotune.getProperty(_param + ".max"));
        assertEquals(1, param.getMin());
        assertEquals(100, param.getMax());
    }

    /**
     * <p>A narrowing that still brackets the shipped default is an operator's choice,
     * and the same check leaves it alone.
     */
    @Test
    public void aStampedNarrowingThatHoldsTheDefaultSurvives() {
        _autotune.setProperty(_param + ".range", "1-100-5");
        _autotune.setProperty(_param + ".min", "20");
        _autotune.setProperty(_param + ".max", "90");
        ProbeParam param = new ProbeParam(_param, _ctx, _autotune);

        param.refreshRanges(_ctx);

        assertEquals(20, param.getMin());
        assertEquals(90, param.getMax());
    }
}
