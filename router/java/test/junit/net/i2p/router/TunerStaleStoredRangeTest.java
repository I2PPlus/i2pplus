package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests when a stored tuning range is stale rather than a narrowing kept on
 * purpose.
 *
 * <p>A range an operator narrowed around the value the code ships is worth keeping
 * across an upgrade: the tuner's revert-to-default, its healing of a persisted value
 * and its RTT-derived floor all land inside it. A stored range that puts the shipped
 * value outside itself, while the code range holds it, cannot have been written under
 * the code that is running - it is what an older build left behind, and each of those
 * three mechanisms is then clamped to a number the code no longer ships. Measured
 * live on {@code profileOrganizer.maxProfiles}: a ceiling of 8,000 written under a
 * 1GB heap survived the move to 4GB against a code range of 800-16,000, so the
 * profile cap stayed halved with 5,103 profiles active and 7,138 peers known.
 *
 * @since 0.9.72+
 */
public class TunerStaleStoredRangeTest {

    /** <p>Builds nothing - the decision under test is a static of {@link Tuner.BaseParam}. */
    public TunerStaleStoredRangeTest() {
    }

    /**
     * <p>The live profile-cap case: the code range holds the shipped 16,000, the
     * stored range stops at 8,000, so the stored range is stale.
     */
    @Test
    public void storedCeilingBelowTheShippedDefaultIsStale() {
        assertTrue(Tuner.BaseParam.staleStoredRange(800, 8000, 800, 16000, 16000));
        // and the same for a floor pushed above the shipped value
        assertTrue(Tuner.BaseParam.staleStoredRange(4096, 65536, 3072, 49152, 3072));
    }

    /** <p>A narrowing that still brackets the shipped value is kept.</p> */
    @Test
    public void narrowingAroundTheDefaultIsKept() {
        assertFalse(Tuner.BaseParam.staleStoredRange(2000, 12000, 800, 16000, 8000));
        assertFalse(Tuner.BaseParam.staleStoredRange(800, 16000, 800, 16000, 16000));
        assertFalse(Tuner.BaseParam.staleStoredRange(1000, 15000, 800, 16000, 8000));
    }

    /**
     * <p>A shipped default the code range itself excludes is not the stored range's
     * fault - that is a band definition, and resetting the stored range would not
     * put the default anywhere it can be reached.
     */
    @Test
    public void codeBandExcludingItsOwnDefaultIsNotStoredRangeFault() {
        assertFalse(Tuner.BaseParam.staleStoredRange(1000, 4980, 1000, 4980, 8000));
        assertFalse(Tuner.BaseParam.staleStoredRange(131072, 262144, 131072, 262144, 65536));
    }

    /**
     * <p>A stored range that reaches outside the code range was written under a
     * different code range. Nothing narrows a band past the one the code enforces -
     * the console form and the loader's clamp both keep a stored bound inside it -
     * so a bound outside the code band is a leftover, and the loader's clamp only
     * hides it: the file keeps saying 100-40,000 while the router tunes inside
     * 800-16,000.
     */
    @Test
    public void storedRangeOutsideTheCodeRangeIsStale() {
        assertTrue(Tuner.BaseParam.staleStoredRange(100, 40000, 800, 16000, 16000));
        assertTrue(Tuner.BaseParam.staleStoredRange(100, 16000, 800, 16000, 16000));
        assertTrue(Tuner.BaseParam.staleStoredRange(800, 40000, 800, 16000, 16000));
    }

    /**
     * <p>The live {@code netdb.singleSearchTime} case: a stored 1,000-6,000 sat
     * beside a stamp of 2,500-8,000-250, and the shipped 6,000 sits inside the
     * stored band, so the shipped-default test saw nothing. The stored ceiling
     * bound the band to 2,500-6,000 - exactly the default - so the per-peer search
     * budget could not grow above its own default while LeaseSet searches were
     * failing for hours. The out-of-band floor is what catches it.
     */
    @Test
    public void aStoredBandLeftBehindByTheCodeFloorIsStale() {
        assertTrue(Tuner.BaseParam.staleStoredRange(1000, 6000, 2500, 8000, 6000));
        // and the same band narrowed by hand inside the code band is kept
        assertFalse(Tuner.BaseParam.staleStoredRange(2500, 6000, 2500, 8000, 6000));
    }

    /**
     * <p>Boundary forms: a stored range whose end sits exactly on the shipped value
     * holds it, and one step past is stale.
     */
    @Test
    public void boundariesAreInclusive() {
        assertFalse(Tuner.BaseParam.staleStoredRange(16000, 20000, 800, 20000, 16000));
        assertFalse(Tuner.BaseParam.staleStoredRange(800, 16000, 800, 16000, 16000));
        assertTrue(Tuner.BaseParam.staleStoredRange(16001, 20000, 800, 20000, 16000));
        assertTrue(Tuner.BaseParam.staleStoredRange(800, 15999, 800, 16000, 16000));
    }
}
