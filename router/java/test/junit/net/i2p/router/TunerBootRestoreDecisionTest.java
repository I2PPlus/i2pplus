package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>What a value left in autotune.config does to the first tuning pass after a
 * restart.
 *
 * <p>{@link Tuner.BaseParam#update()} applies the persisted value before it looks
 * at any measurement, which is right for a limit this router's own load drove:
 * what it settled on last session describes this machine, and starting from it
 * avoids walking the range again. It is wrong for a limit remote peers drove. A
 * transit throttle raised by a flood of transit requests describes the flood, and
 * the flood is not there at boot, so restoring it hands every later session the
 * loosest limit the worst session ever reached, with nothing left to decay it.
 * Those params answer false to {@link Tuner.BaseParam#restorePersistedValue()}
 * and start from the configured value instead.
 *
 * <p>A value the operator pinned is a third thing again. It travels in its own
 * {@code .override} key and is applied whatever the restore policy says, because
 * that policy is about a limit remote peers drove, not about a value this router
 * was told to hold.
 *
 * <p>A fourth case is a value that is legal and no longer wanted: inside the range,
 * so the range gate says nothing, and left there by a session whose load is gone. It
 * is restored, and the same pass that restored it moves it back, because a rollback
 * toward the shipped default is not ramped.
 *
 * @since 0.9.72+
 */
public class TunerBootRestoreDecisionTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public TunerBootRestoreDecisionTest() {}

    /** <p>Context for the autotune.config the params read. */
    private static RouterContext _ctx;

    /** <p>The value left in autotune.config by the previous session. */
    private static final int PERSISTED = 937;
    /** <p>The value the runtime starts at, from config or code. */
    private static final int CONFIGURED = 100;

    /**
     * <p>A pin the operator set through the console, as opposed to a value the
     * tuner settled on by itself.
     */
    private static final int PINNED = 800;

    /** <p>Unique per test case, so one case's persisted value cannot leak into another. */
    private String _param;
    private Tuner.AutotuneConfig _autotune;

    /**
     * <p>One context for the autotune.config the params read. The tests are skipped
     * if no context can be built at all.
     */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>A param name no other case has used, so no other case's persisted value leaks in. */
    @Before
    public void setUp() {
        _param = "i2p.tunnel.bootRestoreProbe." + System.nanoTime();
        _autotune = new Tuner.AutotuneConfig(_ctx);
        // The state a session that has already run leaves behind: the configured
        // value under .default, and the tuned one under .value. A param with no
        // .default key rewrites .value to the default in its own constructor, so
        // both keys have to be there for the persisted value to be readable.
        _autotune.setProperty(_param + ".default", String.valueOf(CONFIGURED));
        _autotune.setProperty(_param + ".value", String.valueOf(PERSISTED));
    }

    /** <p>The standing behaviour: the persisted value is applied on the first pass. */
    @Test
    public void persistedValueIsRestoredOnTheFirstPass() {
        ProbeParam param = new ProbeParam(_param, true, _ctx, _autotune);
        param.update();
        assertEquals(PERSISTED, param.getRuntimeValue());
    }

    /** <p>A param whose measurement peers drive keeps the value it starts with. */
    @Test
    public void peerDrivenParamStartsFromTheConfiguredValue() {
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        assertEquals(CONFIGURED, param.getRuntimeValue());
    }

    /**
     * <p>Opting out of the restore is not opting out of tuning: the next pass tunes
     * from where the param actually is.
     */
    @Test
    public void peerDrivenParamStillTunesAfterBoot() {
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        param._tune = true;
        param.update();
        assertEquals(CONFIGURED + 10, param.getRuntimeValue());
    }

    /**
     * <p>The persisted value is still in autotune.config after a pass that declined
     * to apply it, so the file is not rewritten behind the operator's back before
     * the param has anything new to report.
     */
    @Test
    public void decliningToRestoreLeavesTheConfigFileAlone() {
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        assertEquals(String.valueOf(PERSISTED), _autotune.getProperty(_param + ".value"));
    }

    /**
     * <p>A value the operator pinned is restored even by a param that refuses to
     * restore what auto-tuning left behind. The two are different things in
     * autotune.config: the refusal is about a limit remote peers drove during a
     * flood that is not there at boot, not about a value this router was told to
     * hold. Pre-fix the pin was only ever a {@code .value} key, the refusal threw
     * it away, and the only trace was one INFO line at startup.
     */
    @Test
    public void aPinnedValueIsRestoredEvenForAPeerDrivenParam() {
        _autotune.setProperty(_param + ".override", String.valueOf(PINNED));
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        assertEquals(PINNED, param.getRuntimeValue());
    }

    /**
     * <p>A pin also takes the param off the auto-tuning path, so the next pass does
     * not move what the operator set. Pre-fix nothing was read back, so
     * auto-tuning stayed on and the pin was tuned away.
     */
    @Test
    public void aPinnedValueKeepsAutoTuningOff() {
        _autotune.setProperty(_param + ".override", String.valueOf(PINNED));
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        param._tune = true;
        param.update();
        assertFalse("a pinned param kept tuning", param._autoTuning);
        assertEquals(PINNED, param.getRuntimeValue());
    }

    /** <p>No pin key means no pin: the param reads as auto-tuning and tunes. */
    @Test
    public void noPinKeyLeavesAutoTuningOn() {
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        assertEquals(-1, param._override);
        assertTrue(param._autoTuning);
    }

    /**
     * <p>Setting an override writes its own key, and clearing it drops that key -
     * otherwise the next restart re-pins a value nobody asked for any more.
     */
    @Test
    public void clearingAnOverrideDropsItsKey() {
        ProbeParam param = new ProbeParam(_param, true, _ctx, _autotune);
        param.setOverride(500);
        assertEquals("500", _autotune.getProperty(_param + ".override"));
        param.setOverride(-1);
        assertNull(_autotune.getProperty(_param + ".override"));
        assertEquals(-1, param._override);
        assertTrue(param._autoTuning);
    }

    /**
     * <p>A pin outside the range the param has now - the range scales with the
     * hardware - is clamped into it, and the clamped value is what the next
     * restart reads back rather than the stale one.
     */
    @Test
    public void aPinOutsideTheRangeIsClamped() {
        _autotune.setProperty(_param + ".override", "999999");
        ProbeParam param = new ProbeParam(_param, false, _ctx, _autotune);
        param.update();
        assertEquals(param._max, param.getRuntimeValue());
        assertEquals(String.valueOf(param._max), _autotune.getProperty(_param + ".override"));
    }

    /**
     * <p>A code-level bound raised above the value the previous session left in
     * autotune.config. The restore runs before any measurement is read, so a
     * value applied verbatim here is in force for the whole session, ahead of
     * every measurement that would have rejected it.
     */
    @Test
    public void aPersistedValueOutsideTheRangeIsClamped() {
        int raised = PERSISTED + 13;
        ProbeParam param = new ProbeParam(_param, true, _ctx, _autotune, raised);
        param.update();
        assertEquals(raised, param.getRuntimeValue());
        assertEquals(String.valueOf(raised), _autotune.getProperty(_param + ".value"));
    }

    /** <p>The clamp itself, including a value already inside the range. */
    @Test
    public void restoredValueClampsToTheBounds() {
        assertEquals(950, Tuner.clampRestoredValue(937, 950, 1000));
        assertEquals(1000, Tuner.clampRestoredValue(1200, 950, 1000));
        assertEquals(937, Tuner.clampRestoredValue(937, 900, 1000));
    }

    /**
     * <p>A persisted value that is inside the range is still a value the previous
     * session chose, not this one, and the range gate says nothing about it. The live
     * case was a handler ceiling left high by a session whose load had gone: legal,
     * restored, and then walked back down at two threads every 15s because the
     * rollback was capped at twice the tuning step - 31 minutes of log rows to undo
     * one stale number. The first pass restores it and the same pass puts it right,
     * because a rollback that targets the shipped default is the one move a ramp has
     * no reason to slow.
     */
    @Test
    public void aStaleValueInsideTheRangeIsGoneAfterTheFirstTuningPass() {
        StaleParam param = new StaleParam(_param, _ctx, _autotune);
        param.update();
        assertEquals(CONFIGURED, param.getRuntimeValue());
        assertEquals(String.valueOf(CONFIGURED), _autotune.getProperty(_param + ".value"));
    }

    /**
     * <p>A stale value the signal has not turned against is left alone: the restore
     * is the point of the first pass, and a param whose measurement still supports
     * last session's number must not be moved by the fact that it came from a file.
     * This is also the proof the previous case is about the rollback and not about a
     * restore that never happened - the same fixture with the same persisted value
     * holds 937 once the signal stops asking for the default.
     */
    @Test
    public void aStaleValueTheSignalStillWantsIsNotMoved() {
        StaleParam param = new StaleParam(_param, _ctx, _autotune);
        param._seekDefault = false;
        param.update();
        assertEquals(PERSISTED, param.getRuntimeValue());
        param.update();
        assertEquals(PERSISTED, param.getRuntimeValue());
    }

    /**
     * <p>A param that only exists to be tuned: the observed stat is a constant, so
     * the pass reaches {@code computeTarget} instead of stopping at a missing
     * stat, and the target is a fixed move from wherever the value stands.
     */
    private class ProbeParam extends Tuner.BaseParam {

        /** <p>Whether the first pass applies the persisted value. */
        private final boolean _restore;
        /** <p>The value this param holds, standing in for a runtime getter. */
        private int _value = CONFIGURED;
        /** <p>Whether a later pass should move the value at all. */
        private boolean _tune;

        ProbeParam(String name, boolean restore, RouterContext ctx, Tuner.AutotuneConfig autotune) {
            this(name, restore, ctx, autotune, 10);
        }

        /**
         * <p>The same param with a lower bound of its own, to stand in for a
         * code-level bound raised above what a previous session persisted.
         */
        ProbeParam(String name, boolean restore, RouterContext ctx, Tuner.AutotuneConfig autotune,
                   int min) {
            super(name, "Boot restore probe", "test", min, 1000, 10, name + ".stat", ctx, autotune,
                  CONFIGURED);
            _restore = restore;
        }

        protected void applyValue(int value) { _value = value; }

        protected int getRuntimeValue() { return _value; }

        protected double getObservedStat(RouterContext ctx) { return 99; }

        protected int computeTarget(double observed) {
            return _tune ? _value + 10 : _value;
        }

        protected boolean restorePersistedValue() { return _restore; }
    }

    /**
     * <p>The same param with a signal that wants the shipped default, which is the
     * shape a stale restore leaves behind: the value in the file is legal, the
     * measurement this session has taken says the default is what the load needs.
     */
    private class StaleParam extends ProbeParam {

        /** <p>Whether the signal asks for the default or for wherever the value stands. */
        private boolean _seekDefault = true;

        StaleParam(String name, RouterContext ctx, Tuner.AutotuneConfig autotune) {
            super(name, true, ctx, autotune);
        }

        /**
         * <p>The default when seeking it, otherwise the current value, so the pass
         * converges and moves nothing.
         *
         * @param observed the constant this fixture always reports
         * @return the value this pass asks for
         */
        protected int computeTarget(double observed) {
            return _seekDefault ? _defaultValue : getRuntimeValue();
        }
    }

    /** <p>Sanity check on the fixture: the persisted key really is what the param reads. */
    @Test
    public void theFixtureSeesThePersistedValue() {
        ProbeParam param = new ProbeParam(_param, true, _ctx, _autotune);
        assertEquals(PERSISTED, param._initialValue);
    }
}
