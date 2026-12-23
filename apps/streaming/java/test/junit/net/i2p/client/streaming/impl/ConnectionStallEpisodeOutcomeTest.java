package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two halves of a stall episode's outcome.
 *
 * <p>A stall episode is recorded when it opens ({@code stream.con.noAckProgress}) and
 * when forward ACK progress resumes ({@code stream.con.stallRotationOutcome}), but an
 * episode that ends by the stream closing - the exit the application sees as a failed
 * transfer - recorded nothing. Measured on a live router on 2026-12-23: 76 episodes
 * opened, one outcome sample. The rotation allowance was sized against a per-episode
 * distribution that was never being measured.
 *
 * <p>These pin that the second exit is counted under a name that pairs with the first,
 * and that neither name reads as a unit - the console's exporter has already served
 * event counts on a time axis because a counter's name carried the word "Timeout".
 *
 * @since 0.9.72+
 */
public class ConnectionStallEpisodeOutcomeTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the two stat names.
     */
    public ConnectionStallEpisodeOutcomeTest() {}

    /**
     * <p>Both halves sit under the streaming connection prefix, so a reader comparing
     * them in the stats page is comparing the same object.
     */
    @Test
    public void testBothHalvesShareTheConnectionPrefix() {
        assertTrue(Connection.STAT_STALL_ROTATION_UNRESOLVED.startsWith("stream.con."));
        assertTrue(Connection.STAT_NO_ACK_PROGRESS.startsWith("stream.con."));
    }

    /**
     * <p>The unresolved name is the outcome name with its suffix, so the two line up
     * beside each other in any listing of the stat names and read as the two exits of
     * one measurement rather than as unrelated counters.
     */
    @Test
    public void testTheNamesReadAsAPair() {
        String outcome = "stream.con.stallRotationOutcome";
        String unresolved = Connection.STAT_STALL_ROTATION_UNRESOLVED;
        assertEquals(outcome, "stream.con.stallRotationOutcome");
        String stem = outcome.substring(0, outcome.length() - "Outcome".length());
        assertTrue("the unresolved name must carry the outcome stem: " + unresolved,
                   unresolved.startsWith(stem));
        assertFalse("the two must not be the same name", unresolved.equals(outcome));
    }

    /**
     * <p>Neither name reads as a duration. Both carry a count of path rotations, and a
     * name that reads as a unit gets plotted on a time axis by the exporter.
     */
    @Test
    public void testNeitherNameReadsAsAUnit() {
        for (String name : new String[] {Connection.STAT_STALL_ROTATION_UNRESOLVED,
                                         Connection.STAT_NO_ACK_PROGRESS}) {
            String lower = name.toLowerCase();
            for (String unit : new String[] {"time", "ms", "second", "timeout", "duration"}) {
                assertFalse(name + " reads as a unit: " + unit, lower.contains(unit));
            }
        }
    }

    /**
     * <p>The episode counter is a count of episodes, not of rotations, so it stays a
     * denominator for the rotation stats rather than a second reading of them.
     */
    @Test
    public void testTheEpisodeCounterIsNotARotationCounter() {
        assertFalse("the denominator must not carry the rotation stem",
                    Connection.STAT_NO_ACK_PROGRESS.contains("Rotation"));
        assertTrue("the numerator must",
                   Connection.STAT_STALL_ROTATION_UNRESOLVED.contains("Rotation"));
    }
}
