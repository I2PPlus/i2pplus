package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the router says when the congestion capability it advertises changes.
 *
 * <p>The capability is a single letter on the wire - {@code D} moderate,
 * {@code E} severe, {@code G} no capacity for new tunnels - and the log carried
 * only that letter: {@code Congestion cap 'G' activated}. A reader with the
 * source open could work out which of the three it was; a reader at 3am could
 * not, and could not tell an appearance from a lifting, because only the
 * appearance was ever logged - the field that suppressed repeats was never
 * cleared, so a cap that went away and came back looked unchanged.
 *
 * <p>Alongside it sat the input to that decision, written at INFO on every pass
 * through the capability calculation - 57,186 records in a 14-minute ring, 10 %
 * of everything at INFO or above - reporting two raw doubles and pointing its
 * arrow at one of them.
 *
 * @since 0.9.72+
 */
public class RouterCongestionCapTest {

    /**
     * <p>Runs the cases. The helpers under test are static and hold nothing, so no
     * router is needed.
     */
    public RouterCongestionCapTest() {
    }

    /**
     * <p>Each capability the router can advertise has words, and they are the words
     * for the level the letter means - not the letter itself.
     */
    @Test
    public void everyCapIsNamedInWords() {
        assertEquals("Moderate congestion", Router.congestionCapName(Router.CAPABILITY_CONGESTION_MODERATE));
        assertEquals("Severe congestion", Router.congestionCapName(Router.CAPABILITY_CONGESTION_SEVERE));
        assertEquals("No capacity for new tunnels", Router.congestionCapName(Router.CAPABILITY_NO_TUNNELS));
        assertEquals("No congestion cap", Router.congestionCapName((char) 0));
    }

    /**
     * <p>The names are keyed to the wire values. If a capability letter is ever
     * renumbered, the mapping has to move with it or the log names the wrong
     * level.
     */
    @Test
    public void theNamesFollowTheWireValues() {
        assertEquals('D', Router.CAPABILITY_CONGESTION_MODERATE);
        assertEquals('E', Router.CAPABILITY_CONGESTION_SEVERE);
        assertEquals('G', Router.CAPABILITY_NO_TUNNELS);
        String all = Router.congestionCapName('D') + Router.congestionCapName('E') +
                     Router.congestionCapName('G') + Router.congestionCapName((char) 0);
        assertFalse(all, all.contains("cap '"));
    }

    /**
     * <p>An unrecognised char is named as unrecognised rather than passing through
     * as a bare letter.
     */
    @Test
    public void anUnknownCapIsNamedAsUnknown() {
        assertEquals("Unknown congestion cap", Router.congestionCapName('Z'));
    }

    /**
     * <p>A change names both the level now advertised and the one before, so the
     * three cases - appearance, escalation, lifting - read apart without the
     * source.
     */
    @Test
    public void theChangeLineNamesBothSides() {
        assertEquals("Congestion capability changed -> Moderate congestion * Previous: No congestion cap",
                     Router.capChangeLine(Router.CAPABILITY_CONGESTION_MODERATE, (char) 0));
        assertEquals("Congestion capability changed -> No congestion cap * Previous: Severe congestion",
                     Router.capChangeLine((char) 0, Router.CAPABILITY_CONGESTION_SEVERE));
        assertEquals("Congestion capability changed -> Severe congestion * Previous: Moderate congestion",
                     Router.capChangeLine(Router.CAPABILITY_CONGESTION_SEVERE,
                                          Router.CAPABILITY_CONGESTION_MODERATE));
    }

    /**
     * <p>A lifting is not the same line as an appearance - the old code logged only
     * appearances, and never said what happened to a cap that went away.
     */
    @Test
    public void aLiftingReadsDifferentlyFromACap() {
        String lifted = Router.capChangeLine((char) 0, Router.CAPABILITY_CONGESTION_MODERATE);
        String applied = Router.capChangeLine(Router.CAPABILITY_CONGESTION_MODERATE, (char) 0);
        assertNotEquals(lifted, applied);
        assertTrue(lifted, lifted.startsWith("Congestion capability changed -> No congestion cap"));
    }

    /**
     * <p>A cap that goes away is reported, and one that stays put is not. The old
     * code logged only appearances and left the suppression value set, so a cap
     * that lifted and came back at the same level produced no line at all.
     */
    @Test
    public void aLiftIsReportedAndARepeatIsNot() {
        String lifted = Router.capChangeIfChanged((char) 0, Router.CAPABILITY_CONGESTION_MODERATE);
        assertTrue(lifted, lifted != null && lifted.contains("-> No congestion cap"));
        assertNull(Router.capChangeIfChanged(Router.CAPABILITY_CONGESTION_MODERATE,
                                            Router.CAPABILITY_CONGESTION_MODERATE));
        assertNull(Router.capChangeIfChanged((char) 0, (char) 0));
        String back = Router.capChangeIfChanged(Router.CAPABILITY_CONGESTION_MODERATE, (char) 0);
        assertTrue(back, back != null && back.contains("-> Moderate congestion"));
    }

    /**
     * <p>The bandwidth estimate carries a unit on both rates and the ratio the
     * thresholds are compared with, instead of two raw doubles.
     */
    @Test
    public void theCapacityLineCarriesUnitsAndTheRatio() {
        assertEquals("Capacity check -> Estimating the bandwidth the tunnels use" +
                     "\n* Allocated: 559 KB/s * Limit: 9335 KB/s * Use: 6%",
                     Router.capacityLine(572416d, 9559244.8d));
    }

    /**
     * <p>A router with no bandwidth limit configured cannot have a use percentage,
     * and dividing by the zero would print an unmeasurable value as a number.
     */
    @Test
    public void aZeroLimitIsReportedAsUnmeasurable() {
        String line = Router.capacityLine(1024d, 0d);
        assertTrue(line, line.contains("* Limit: 0 KB/s * Use: not measurable"));
        assertFalse(line, line.contains("NaN"));
        assertFalse(line, line.contains("Infinity"));
    }
}
