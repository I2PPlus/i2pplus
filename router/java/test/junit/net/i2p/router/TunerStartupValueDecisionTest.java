package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>What a parameter starts on when {@code autotune.config} holds a value from an
 * earlier session.
 *
 * <p>A parameter's band is not always the one its constructor was handed. Seven
 * parameters recompute their bounds from live state - the two RED queue thresholds
 * from the participating bandwidth share, the NTCP send pool from cores, heap and
 * the active peer count, three lookup timeouts and the streaming stream ceiling from
 * another parameter they are chained to. At construction time only the code band
 * exists, and clamping a persisted value into it discards what the tuning cycle
 * reached: measured on a live router, a tuned 2,352,751-byte RED maximum threshold
 * became 131,072 and the minimum 65,536 at every startup, and the ladder started
 * again from that placeholder ceiling.
 *
 * <p>The clamp is still right for a band that is a constant - it is what catches a
 * value left over from before a code change lowered the ceiling - so the decision is
 * about which band is being compared against, not about whether to check at all. The
 * live band is in force before the first update, and the restore path clamps against
 * it, so a scaled band's value is checked there instead.
 *
 * @since 0.9.72+
 */
public class TunerStartupValueDecisionTest {

    /**
     * <p>Runs the decision cases; the helper under test is static and pure, so the
     * instance holds no state.
     */
    public TunerStartupValueDecisionTest() {
    }

    /** <p>The placeholder band the RED maximum threshold is constructed with. */
    private static final int RED_BAND_FLOOR = 2_048;

    /** <p>The placeholder ceiling the RED maximum threshold is constructed with. */
    private static final int RED_BAND_CEILING = 131_072;

    /** <p>The value the tuning cycle reached on the live router, in bytes. */
    private static final int TUNED = 2_352_751;

    /**
     * <p>A band that is a constant still clamps: a value left over from before the
     * code lowered a ceiling has to come back inside it, which is the case the clamp
     * was written for.
     */
    @Test
    public void aConstantBandStillClamps() {
        assertEquals(20, Tuner.BaseParam.startupPersistedValue(512, 1, 20, false));
        assertEquals(1, Tuner.BaseParam.startupPersistedValue(-7, 1, 20, false));
        assertEquals(15, Tuner.BaseParam.startupPersistedValue(15, 1, 20, false));
    }

    /**
     * <p>A band computed from live state keeps the value. The placeholder ceiling is
     * eight times below what this router's bandwidth share implies, and the value is
     * inside the band that is actually in force one cycle later.
     */
    @Test
    public void aScaledBandKeepsTheTunedValue() {
        assertEquals(TUNED, Tuner.BaseParam.startupPersistedValue(TUNED, RED_BAND_FLOOR,
                                                                  RED_BAND_CEILING, true));
    }

    /**
     * <p>Keeping the value is not the same as skipping the check - a scaled band's
     * value is clamped later, against the live band. A value below a placeholder
     * floor is kept for the same reason: the live floor may sit far below it.
     */
    @Test
    public void aScaledBandKeepsAValueBelowItsPlaceholderToo() {
        assertEquals(64, Tuner.BaseParam.startupPersistedValue(64, 1_024, 65_536, true));
    }

    /**
     * <p>A value inside the placeholder band is unaffected by which band is in force,
     * so the decision cannot change what a router that never re-tuned starts on.
     */
    @Test
    public void aValueInsideThePlaceholderIsKeptEitherWay() {
        assertEquals(65_536, Tuner.BaseParam.startupPersistedValue(65_536, RED_BAND_FLOOR,
                                                                   RED_BAND_CEILING, true));
        assertEquals(65_536, Tuner.BaseParam.startupPersistedValue(65_536, RED_BAND_FLOOR,
                                                                   RED_BAND_CEILING, false));
    }

    /**
     * <p>A degenerate band with one value in it clamps a constant band's value onto
     * that value and leaves a scaled band's value alone - a scaled band of one value
     * is a transient state of a moving bound, not a limit on the stored value.
     */
    @Test
    public void aBandOfOneValueIsHandled() {
        assertEquals(7, Tuner.BaseParam.startupPersistedValue(500, 7, 7, false));
        assertEquals(500, Tuner.BaseParam.startupPersistedValue(500, 7, 7, true));
    }
}
