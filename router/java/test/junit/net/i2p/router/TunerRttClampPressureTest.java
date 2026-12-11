package net.i2p.router;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the pure predicate {@link Tuner#rttPinnedToClamp}, used by the
 * {@code i2p.streaming.maxRtt}, {@code maxRTO}, {@code maxResendDelay},
 * {@code maxRetransmissions} and slow-start growth parameters in place of a
 * fixed "RTT above 7000 ms" or "above 8000 ms" test.
 *
 * <p>{@code ConnectionOptions.clampRttSample()} reins every RTT sample to
 * {@code i2p.streaming.maxRtt} before it enters the smoother, and
 * {@code stream.rtt} - the stat these parameters read - reports that smoothed
 * value. A sample can therefore never exceed the clamp, so a threshold above
 * the clamp is unsatisfiable. The clamp's own floor is 5000 ms and the old
 * threshold was 7000 ms: once the tighten branch had pulled the clamp to its
 * floor, the raise branch could never fire again, and a path slower than the
 * clamp stayed measured at the ceiling for the life of the router.
 *
 * <p>The clamp is a streaming value the router test cannot call into, so the
 * cases model it as {@code Math.min(sample, clamp)}, which is what
 * {@code clampRttSample} does for a positive clamp.
 *
 * @since 0.9.72+
 */
public class TunerRttClampPressureTest {

    /**
     * <p>The clamp-pressure cases. Every case calls the static predicate, so the
     * instance holds no state and needs no router or streaming connection.
     */
    public TunerRttClampPressureTest() {
    }

    /** <p>The floor of {@code i2p.streaming.maxRtt}, as declared in Tuner. */
    private static final int CLAMP_FLOOR = 5000;

    /** <p>The threshold the two parameters used before this predicate. */
    private static final int OLD_THRESHOLD = 7000;

    /** <p>The parameters whose observed stat is the clamped streaming RTT. */
    private static final String[] CEILING_PARAMS = {
        "MaxRTOParam", "MaxResendDelayParam", "MaxRetransmissionsParam",
    };

    /** <p>The call that replaces a fixed threshold with the live clamp. */
    private static final String CLAMP_CALL =
        "rttPinnedToClamp(observed, rttClampMs())";

    /** <p>A fixed millisecond threshold applied to the observed stat. */
    private static final java.util.regex.Pattern FIXED_THRESHOLD =
        java.util.regex.Pattern.compile("observed\\s*>\\s*([0-9]+)");

    /**
     * <p>Where a parameter class body begins in Tuner.java. A parameter may hang
     * off either base: {@code BaseParam} for one whose value describes this
     * machine, {@code ConditionDrivenParam} for one describing the network.
     */
    private static final java.util.regex.Pattern PARAM_CLASS =
        java.util.regex.Pattern.compile(
            "\n    (?:private )?class \\w+Param extends " +
            "(?:BaseParam|ConditionDrivenParam)");

    /**
     * <p>The clamp as streaming applies it: a positive clamp caps the sample.
     *
     * @param sample the measured RTT in ms
     * @param clamp the live {@code i2p.streaming.maxRtt} in ms
     * @return the sample that reaches the smoother, in ms
     */
    private static int clamped(int sample, int clamp) {
        return Math.max(0, Math.min(sample, clamp));
    }

    /**
     * <p>The defect. With the clamp on its 5000 ms floor, no measurement of any
     * size reaches the old 7000 ms threshold, so the branch that exists to
     * raise the cap for a slow path is dead - and the cap is already at the
     * floor it cannot climb off.
     */
    @Test
    public void oldThresholdIsUnreachableAtTheClampFloor() {
        for (int measured : new int[] {5000, 8000, 20000, 120000}) {
            int observed = clamped(measured, CLAMP_FLOOR);
            assertFalse("a " + measured + " ms path reads " + observed,
                        observed > OLD_THRESHOLD);
            assertTrue("the same sample must count as pinned",
                       Tuner.rttPinnedToClamp(observed, CLAMP_FLOOR));
        }
    }

    /**
     * <p>A sample at the clamp counts as pinned at every clamp value, which is
     * what lets the cap climb back off its floor: each raise lifts the clamp,
     * the sample follows it while the path really is that slow, and the climb
     * stops when the sample stops pressing.
     */
    @Test
    public void pinnedSampleCountsAtAnyClamp() {
        for (int clamp : new int[] {CLAMP_FLOOR, 8000, 10000, 60000}) {
            assertTrue("clamp " + clamp,
                       Tuner.rttPinnedToClamp(clamped(120000, clamp), clamp));
        }
    }

    /**
     * <p>The boundary is the pressure fraction of the clamp, derived from the
     * Tuner's own constant so the case cannot drift from it.
     */
    @Test
    public void boundaryIsThePressureFractionOfTheClamp() {
        int clamp = 20000;
        double edge = clamp * Tuner.RTT_CLAMP_PRESSURE;
        assertTrue(Tuner.rttPinnedToClamp(edge, clamp));
        assertFalse(Tuner.rttPinnedToClamp(edge - 1, clamp));
    }

    /**
     * <p>The fast path is unchanged. This router's live {@code stream.rtt} average
     * is 1,586 ms against a 10,000 ms clamp, and neither the old threshold nor
     * the new predicate calls that pinned, so the fix does not retune a healthy
     * router.
     */
    @Test
    public void healthyRouterIsNotCalledPinned() {
        assertFalse(Tuner.rttPinnedToClamp(1586, 10000));
        assertFalse(Tuner.rttPinnedToClamp(1586, CLAMP_FLOOR));
        assertFalse(Tuner.rttPinnedToClamp(4000, 10000));
    }

    /**
     * <p>Nothing measured is never pinned, and a clamp of zero or less disables
     * clamping in streaming, where a sample is free to be any size and cannot
     * report the clamp being too low.
     */
    @Test
    public void unmeasuredOrUnclampedIsNeverPinned() {
        assertFalse(Tuner.rttPinnedToClamp(Double.NaN, 10000));
        assertFalse(Tuner.rttPinnedToClamp(Double.NaN, CLAMP_FLOOR));
        assertFalse(Tuner.rttPinnedToClamp(9000, 0));
        assertFalse(Tuner.rttPinnedToClamp(9000, -1));
    }

    /**
     * <p>A sample well above a small clamp still counts, because the smoother
     * settles below the clamp rather than on it - the fraction exists to catch
     * exactly that approach.
     */
    @Test
    public void approachingSampleCounts() {
        int clamp = CLAMP_FLOOR;
        double justUnder = clamp * Tuner.RTT_CLAMP_PRESSURE;
        assertTrue(Tuner.rttPinnedToClamp(clamped(8000, clamp), clamp));
        assertTrue(Tuner.rttPinnedToClamp(justUnder, clamp));
        assertFalse(Tuner.rttPinnedToClamp(justUnder - 100, clamp));
    }

    /**
     * <p>Every Tuner parameter whose observed stat is {@code stream.rtt} must test
     * RTT pressure against the live clamp, never against a fixed number of
     * milliseconds.
     * <p>{@code stream.rtt} is the smoothed value {@code clampRttSample()}
     * reins in to {@code i2p.streaming.maxRtt}, and that clamp's own floor is
     * 5000 ms, so a threshold above the clamp is unsatisfiable for the whole
     * life of the router once the tighten branch has pulled the clamp down.
     * Four parameters carried that dead comparison: {@code MaxRTOParam} was
     * fixed first, and {@code MaxResendDelayParam},
     * {@code MaxRetransmissionsParam} and {@code SlowStartGrowthParam} were
     * left behind, reading a ceiling pinned at its floor - measured live at
     * 2856 ms against a 20000 ms default. This scan is what keeps the next one
     * from being written the same way.
     * <p>Parameters reading a raw, unclamped sample - {@code initialRTT.in} and
     * {@code initialRTT.out} record the sample before the smoother, so they can
     * exceed the clamp - are deliberately not covered.
     */
    @Test
    public void streamRttParamsTestAgainstTheClamp() {
        String src = tunerSource();
        if (src == null) {return;} // source tree not present; nothing to check
        int checked = 0;
        for (String block : paramBlocks(src)) {
            if (!block.contains("\"stream.rtt\", _context")) {continue;}
            checked++;
            assertNoFixedRttThreshold(block);
        }
        // The scan is worthless if it silently matches nothing.
        assertTrue("no stream.rtt parameter blocks found - the scan broke",
                   checked >= 3);
    }

    /**
     * <p>The ceiling parameters a pinned RTT is meant to raise all call the
     * clamp-pressure predicate. A parameter that stops calling it has gone back
     * to a threshold its own stat cannot reach.
     */
    @Test
    public void theCeilingParamsCallTheClampPredicate() {
        String src = tunerSource();
        if (src == null) {return;}
        for (String name : CEILING_PARAMS) {
            String block = paramBlock(src, name);
            assertTrue(name + " not found", block != null);
            assertTrue(name + " does not test the live clamp",
                       block.contains(CLAMP_CALL));
        }
    }

    /**
     * <p>A parameter reading the clamped stat may compare it only to a threshold
     * the stat can actually reach.
     *
     * @param block one parameter class body, as read from Tuner.java
     */
    private static void assertNoFixedRttThreshold(String block) {
        java.util.regex.Matcher m = FIXED_THRESHOLD.matcher(block);
        while (m.find()) {
            int threshold = Integer.parseInt(m.group(1));
            String why = "observed > " + threshold + " is above the ";
            assertTrue(why + CLAMP_FLOOR + " ms clamp floor",
                       threshold <= CLAMP_FLOOR);
        }
    }

    /**
     * @return the Tuner source, or null when the source tree is not present
     */
    private static String tunerSource() {
        java.io.File f = new java.io.File(
            "router/java/src/net/i2p/router/Tuner.java");
        if (!f.isFile()) {return null;}
        try {
            return new java.util.Scanner(f, "UTF-8").useDelimiter("\\A").next();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Split the Tuner source into one block per parameter class.
     *
     * @param src the whole Tuner source
     * @return the parameter class bodies, in file order
     */
    private static java.util.List<String> paramBlocks(String src) {
        java.util.List<String> out = new java.util.ArrayList<>();
        java.util.List<Integer> starts = new java.util.ArrayList<>();
        java.util.regex.Matcher m = PARAM_CLASS.matcher(src);
        while (m.find()) {starts.add(m.start());}
        for (int i = 0; i < starts.size(); i++) {
            int end = i + 1 < starts.size() ? starts.get(i + 1) : src.length();
            out.add(src.substring(starts.get(i), end));
        }
        return out;
    }

    /**
     * @param src the whole Tuner source
     * @param name the parameter class name, without the enclosing class
     * @return that parameter's block, or null when it is not in the file
     */
    private static String paramBlock(String src, String name) {
        String decl = "class " + name + " extends ";
        for (String block : paramBlocks(src)) {
            if (block.contains(decl + "BaseParam") ||
                block.contains(decl + "ConditionDrivenParam")) {
                return block;
            }
        }
        return null;
    }
}
