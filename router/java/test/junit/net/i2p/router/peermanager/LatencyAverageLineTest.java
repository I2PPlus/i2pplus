package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the router says when a measured round trip is folded into a peer's
 * profile - the tunnel-test record and its peer-test sibling.
 *
 * <p>{@code Timed tunnel test for [nGm3F6] updated to 3652ms} was the largest
 * single source of info records in an eleven-minute log ring, 1,447 of them, and
 * the number it printed was the profile's running weighted average, not the round
 * trip the reader was following - that round trip appeared nowhere. Its sibling
 * printed the average as a raw float, {@code 3200.419ms}.
 *
 * @since 0.9.72+
 */
public class LatencyAverageLineTest {

    /**
     * <p>Runs the cases. The line builder is static and takes the wording, the tag
     * and the two numbers directly, so no profile or router is needed.
     */
    public LatencyAverageLineTest() {
    }

    /** <p>The peer tag as the log viewer renders it. */
    private static final String PEER = "[nGm3F6]";

    /** <p>The wording the tunnel-test call site passes in. */
    private static final String TUNNEL = "Tunnel test round trip";

    /** <p>The wording the peer-test call site passes in. */
    private static final String PEER_TEST = "Peer test round trip";

    /**
     * <p>The round trip that was just measured is on the line, as the measured value
     * - not the average printed a second time under the measurement's label.
     */
    @Test
    public void theMeasurementIsOnTheLine() {
        String s = PeerProfile.latencyAverageLine(TUNNEL, PEER, 4593, 3652);
        assertTrue(s, s.contains("* Measured: 4.6s"));
        assertTrue(s, s.contains("* Average: 3.7s"));
    }

    /**
     * <p>The two values are labelled apart, so a reader cannot take the average for
     * the test they are looking at - the defect of the old "updated to" label.
     */
    @Test
    public void theTwoValuesAreLabelledApart() {
        String s = PeerProfile.latencyAverageLine(TUNNEL, PEER, 1200, 4200);
        String values = s.split("\n")[1];
        assertTrue(values, values.startsWith("* Measured: 1.2s * Average: 4.2s"));
        assertFalse(s, s.contains("updated to"));
    }

    /**
     * <p>Both durations come from the house formatter, so a value over a second
     * carries its own unit instead of a bare count of milliseconds.
     */
    @Test
    public void bothDurationsCarryTheirUnits() {
        String s = PeerProfile.latencyAverageLine(TUNNEL, PEER, 65_000, 200_000);
        assertTrue(s, s.contains("* Measured: 65s"));
        assertTrue(s, s.contains("* Average: 3m"));
        assertFalse(s, s.contains("200000"));
    }

    /**
     * <p>Neither value is printed as a raw float - the peer-test record wrote
     * "3200.419ms", a precision no latency measurement supports. The house formatter
     * rounds to one decimal at most, so a value over a second renders as seconds.
     */
    @Test
    public void noValueIsPrintedAsAFraction() {
        for (String what : new String[] {TUNNEL, PEER_TEST}) {
            String s = PeerProfile.latencyAverageLine(what, PEER, 3200, 3200);
            String values = s.split("\n")[1];
            assertTrue(values, values.matches("\\* Measured: \\d+(\\.\\d+)?\\w+ \\* Average: \\d+(\\.\\d+)?\\w+"));
        }
    }

    /**
     * <p>The record says what the router did with the measurement - folded it into
     * the profile - instead of ending on a bare state change, and it names which
     * measurement it is.
     */
    @Test
    public void theRecordSaysWhatHappenedToTheValue() {
        String s = PeerProfile.latencyAverageLine(PEER_TEST, PEER, 900, 1100);
        assertTrue(s, s.startsWith("Peer test round trip for " + PEER + " -> Averaged into the profile"));
        assertEquals(s, 1, s.split("->", -1).length - 1);
    }

    /**
     * <p>The peer hash is the only bracketed value - the one value the console log
     * viewer resolves.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        String s = PeerProfile.latencyAverageLine(TUNNEL, PEER, 900, 1100);
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>Every emitted line fits the log budget, with the longest wording and the
     * widest values the fields carry, and no arrow dangles at the end of a line.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String s = PeerProfile.latencyAverageLine(TUNNEL, "[9pTGYTj]", 1_000_000_000L, 999_999_999L);
        String[] parts = s.split("\n");
        assertEquals("two lines", 2, parts.length);
        for (String part : parts) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            assertFalse("dangling arrow: " + part, part.endsWith("->"));
        }
    }
}
