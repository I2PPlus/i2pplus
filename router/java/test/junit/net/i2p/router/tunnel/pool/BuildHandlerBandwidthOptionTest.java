package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The bandwidth a peer may propose in a build request.
 *
 * <p>The m, r and l build options are kilobytes per second. The code used to call
 * {@link Integer#parseInt(String)} on each one and throw the result away, so the only
 * thing checked was that the string was an int: a floor of -5000, or a 2 GB/s figure
 * that no longer fits an int once it is converted to bytes per second, was agreed to
 * without a second look. A stock peer rejects both, so agreeing to one here built a
 * tunnel whose other end kept rejecting its own numbers.
 *
 * @since 0.9.72+
 */
public class BuildHandlerBandwidthOptionTest {

    /** <p>The largest KBps value that still fits an int after multiplying by 1000. */
    private static final int MAX_KBPS = Integer.MAX_VALUE / 1000;

    /**
     * <p>Builds nothing - the predicate is a static taking the option's string.
     */
    public BuildHandlerBandwidthOptionTest() {
    }

    /**
     * <p>An option the requester did not send is not a bad option - the absence of a
     * proposal must not reject the build.
     */
    @Test
    public void anAbsentOptionIsAccepted() {
        assertTrue(BuildHandler.validBandwidthOption(null));
    }

    /**
     * <p>A proposal of zero is a real proposal - it is what a requester sends when it
     * has no floor at all - and the largest one that survives the conversion to bytes
     * per second is accepted one step below the first that does not.
     */
    @Test
    public void zeroAndTheLargestConvertingValueAreAccepted() {
        assertTrue(BuildHandler.validBandwidthOption("0"));
        assertTrue(BuildHandler.validBandwidthOption(Integer.toString(MAX_KBPS)));
        assertFalse("one KBps past the conversion limit: " + (MAX_KBPS + 1),
                    BuildHandler.validBandwidthOption(Integer.toString(MAX_KBPS + 1)));
        assertFalse(BuildHandler.validBandwidthOption(Integer.toString(Integer.MAX_VALUE)));
    }

    /**
     * <p>A negative floor is not a bandwidth. It parses as an int, which is exactly
     * what the old check let through.
     */
    @Test
    public void aNegativeBandwidthIsRejected() {
        assertFalse(BuildHandler.validBandwidthOption("-1"));
        assertFalse(BuildHandler.validBandwidthOption("-5000"));
        assertFalse(BuildHandler.validBandwidthOption(Integer.toString(Integer.MIN_VALUE)));
    }

    /**
     * <p>Anything that is not a plain integer is rejected, including the forms that
     * parse as something else: a decimal point, a radix prefix, padding whitespace, and
     * the empty string a form with a blank field sends.
     */
    @Test
    public void aMalformedValueIsRejected() {
        assertFalse(BuildHandler.validBandwidthOption(""));
        assertFalse(BuildHandler.validBandwidthOption("abc"));
        assertFalse(BuildHandler.validBandwidthOption("5.0"));
        assertFalse(BuildHandler.validBandwidthOption("0x10"));
        assertFalse(BuildHandler.validBandwidthOption(" 5"));
        assertFalse(BuildHandler.validBandwidthOption("5 "));
    }

    /**
     * <p>A leading plus sign parses, and the value it parses to is in range, so it is
     * accepted: the check is about the number, not about the spelling, and rejecting it
     * would break a build over a formatting choice a peer made harmlessly.
     */
    @Test
    public void aSignedButSaneValueIsAccepted() {
        assertTrue(BuildHandler.validBandwidthOption("+5"));
        assertFalse(BuildHandler.validBandwidthOption("+" + (MAX_KBPS + 1)));
    }
}
