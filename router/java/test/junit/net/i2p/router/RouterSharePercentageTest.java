package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * <p>How the bandwidth-share config string is read. A value above one is a
 * percentage and a value of one or below is a fraction, so 90 and 0.9 mean the same
 * thing; the parse is what the cached getter hands to the tunnel-admission path, so
 * its edges are pinned here.
 *
 * @since 0.9.72+
 */
public class RouterSharePercentageTest {

    /** <p>Runs the cases; each passes its own string. */
    public RouterSharePercentageTest() {}

    /**
     * <p>A percentage above one is divided by a hundred, and the same share written
     * as a fraction comes out identical.
     */
    @Test
    public void testPercentageAndFractionAgree() {
        assertEquals(0.90d, Router.shareFromProperty("90"), 1e-9);
        assertEquals(0.90d, Router.shareFromProperty("0.9"), 1e-9);
        assertEquals(0.25d, Router.shareFromProperty("25"), 1e-9);
        assertEquals(0.25d, Router.shareFromProperty("0.25"), 1e-9);
    }

    /** <p>One is the whole of the bandwidth, and zero none of it.</p> */
    @Test
    public void testBoundsOfTheFractionForm() {
        assertEquals(1.0d, Router.shareFromProperty("1"), 1e-9);
        assertEquals(0.0d, Router.shareFromProperty("0"), 1e-9);
    }

    /**
     * <p>A percentage over one hundred is not clamped - 150 means one and a half
     * times the configured limit, which is how the value has always been read.
     */
    @Test
    public void testOverOneHundredIsNotClamped() {
        assertEquals(1.5d, Router.shareFromProperty("150"), 1e-9);
    }

    /** <p>A value that is not a number is reported to the caller, not swallowed.</p> */
    @Test
    public void testNotANumberIsReported() {
        try {
            Router.shareFromProperty("ninety");
            fail("a non-numeric share must not parse");
        } catch (NumberFormatException expected) {
            // the getter turns this into the default and logs it
        }
    }
}
