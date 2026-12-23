package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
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
 * <p>The resume edge itself was also in the wrong place: it sat on the next retransmit
 * pass, and a stream that recovers and finishes its transfer drains the window, so no
 * further pass runs and the recovery was counted as an unresolved episode. Over 73
 * minutes the two counters read 9 recovered against 678 closed. These pin that the
 * recovery is recorded on the progress itself, that both exits claim the episode flag
 * atomically so one episode is counted once, and that neither name reads as a unit -
 * the console's exporter has already served event counts on a time axis because a
 * counter's name carried the word "Timeout".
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
        String outcome = Connection.STAT_STALL_ROTATION_OUTCOME;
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

    /**
     * <p>The recovery is recorded where the progress happens, not on the next retransmit
     * pass. A stream that recovers and finishes its transfer drains the window, an empty
     * window does not re-arm the retransmit timer, and the pass that would have closed
     * the episode never runs - the close exit then counts a completed transfer as an
     * unresolved episode.
     *
     * @throws Exception if the source cannot be read back from disk
     */
    @Test
    public void testTheAckPathClosesTheEpisode() throws Exception {
        String body = connectionSource();
        int progress = body.indexOf("_ackProgress = true;");
        assertTrue("forward progress is not recorded", progress >= 0);
        int edge = body.indexOf("_retransmitStallLogged.compareAndSet(true, false)",
                                progress);
        assertTrue("the progress edge must close the episode", edge > progress);
        String block = body.substring(edge, body.indexOf('}', edge));
        assertTrue("the progress edge must record the outcome",
                   block.contains("endStallEpisode()"));
    }

    /**
     * <p>One episode lands in exactly one of the two counters. Both exits claim the
     * episode flag by compare-and-set, so only the thread that ends the episode records
     * it, and a stream that recovers and then closes cannot be counted twice.
     *
     * @throws Exception if the source cannot be read back from disk
     */
    @Test
    public void testAnEpisodeIsCountedOnce() throws Exception {
        String body = connectionSource();
        int closeExit = body.indexOf("boolean stallOpenAtClose =");
        assertTrue("the close exit is gone", closeExit >= 0);
        int ifAt = body.indexOf("if (stallOpenAtClose)", closeExit);
        String exit = body.substring(closeExit, body.indexOf(';', ifAt));
        assertTrue("the close exit must claim the flag atomically",
                   exit.contains("_retransmitStallLogged.compareAndSet(true, false)"));
        int helper = body.indexOf("private void endStallEpisode()");
        assertTrue("the shared ending is gone", helper >= 0);
        String helperBody = body.substring(helper, body.indexOf("\n    }", helper));
        assertTrue("the helper must write the outcome counter",
                   helperBody.contains("addRateData(STAT_STALL_ROTATION_OUTCOME"));
        assertEquals("the outcome is recorded once per episode",
                     1, occurrences(helperBody, "addRateData("));
    }

    /**
     * <p>Reads the connection source the same way the timing cases read theirs.
     *
     * @return the source of {@code Connection.java}
     * @throws Exception if the file cannot be read
     */
    private static String connectionSource() throws Exception {
        String rel = "apps/streaming/java/src/net/i2p/client/streaming/impl/Connection.java";
        java.io.File src = new java.io.File(rel);
        if (!src.isFile()) {
            src = new java.io.File("src/net/i2p/client/streaming/impl/Connection.java");
        }
        Assume.assumeTrue("source not available", src.isFile());
        return new String(java.nio.file.Files.readAllBytes(src.toPath()), "UTF-8");
    }

    /**
     * <p>How many times a fragment appears, for a check that an action happens once.
     *
     * @param body the text to scan
     * @param needle the fragment to count
     * @return the number of non-overlapping occurrences
     */
    private static int occurrences(String body, String needle) {
        int n = 0;
        for (int at = body.indexOf(needle); at >= 0; at = body.indexOf(needle, at + 1)) {
            n++;
        }
        return n;
    }
}
