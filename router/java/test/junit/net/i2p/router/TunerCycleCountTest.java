package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A count of Tuner cycles in words, as the hold rows print it.
 *
 * <p>Every hold row says how long it has held, and the count is one far more often than
 * not: all 142 deadband hold rows in a 21-minute window on a live router read "Held for:
 * 1 cycles", and the pin reason could print "pushed 1 cycles" the same way.
 *
 * @since 0.9.72+
 */
public class TunerCycleCountTest {

    /** <p>Holds no state; the count is a static that takes the number as an argument. */
    public TunerCycleCountTest() {
    }

    /** <p>One cycle is one cycle, not one cycles.</p> */
    @Test
    public void oneCycleIsSingular() {
        assertEquals("1 cycle", Tuner.cycleCount(1));
        assertFalse(Tuner.cycleCount(1).contains("cycles"));
    }

    /** <p>Zero and many are plural, which is what English does with them.</p> */
    @Test
    public void otherCountsArePlural() {
        assertEquals("0 cycles", Tuner.cycleCount(0));
        assertEquals("2 cycles", Tuner.cycleCount(2));
        assertEquals("16 cycles", Tuner.cycleCount(16));
    }

    /**
     * <p>The number is carried verbatim - a hold row's value is the finding, so the
     * wording may not round it, reformat it or drop it.
     */
    @Test
    public void theNumberIsCarriedVerbatim() {
        assertTrue(Tuner.cycleCount(1234567L).startsWith("1234567 "));
    }
}
