package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * <p>Tests the row one failsafe sweep writes for one map of stalled establishment
 * states.
 * <p>The sweep runs every three minutes and used to write one WARN per state: a live
 * router wrote 145 of them in 117 minutes, five or six sharing a single timestamp, so
 * the reader saw a burst of per-router warnings with nothing saying they were one
 * pass, how many went, or how stale they had got. One row per map per pass carries
 * all three.
 *
 * @since 0.9.72+
 */
public class EstablishmentManagerFailsafeRowTest {

    /** <p>The cases call a static formatter, so no transport or context is needed. */
    public EstablishmentManagerFailsafeRowTest() {
    }

    /** <p>The event, the limit it applied, the count and the stalest lifetime. */
    @Test
    public void theRowNamesThePassAndItsMeasurements() {
        String row = EstablishmentManager.failsafeRemovalRow("hash-tracked sessions",
                                                             10 * 1000L, 6, 41 * 1000L,
                                                             Collections.<String>emptyList());
        String first = row.substring(0, row.indexOf('\n'));
        assertTrue("the arrow follows the event: " + first,
                   first.startsWith("Failsafe removal of stalled hash-tracked sessions ->"));
        assertTrue("the limit is a duration: " + first, first.contains("No reply within 10s"));
        assertTrue(row.contains("* States: 6"));
        assertTrue("the stalest state's age, not a threshold: " + row, row.contains("* Oldest: 41s"));
    }

    /** <p>Peers are bracketed six-character hashes, the only form the console links. */
    @Test
    public void peersAreBracketedHashes() {
        String row = EstablishmentManager.failsafeRemovalRow("introductions", 10 * 1000L, 2,
                                                             12 * 1000L,
                                                             Arrays.asList("[abc123]", "[d~eF45]"));
        assertTrue(row, row.contains("* Peers: [abc123] [d~eF45]"));
    }

    /** <p>No peers to name is no segment, not an empty one. */
    @Test
    public void noPeersNoSegment() {
        String row = EstablishmentManager.failsafeRemovalRow("claimed-address sessions",
                                                             10 * 1000L, 1, 11 * 1000L,
                                                             new ArrayList<String>());
        assertFalse(row, row.contains("Peers"));
        assertFalse("no dangling separator: " + row, row.endsWith("*"));
    }

    /** <p>One row, one continuation line, nothing padded. */
    @Test
    public void theRowIsTwoLines() {
        String row = EstablishmentManager.failsafeRemovalRow("introductions", 10 * 1000L, 3,
                                                             30 * 1000L,
                                                             Collections.singletonList("[zzz999]"));
        String[] lines = row.split("\n");
        assertEquals(Arrays.toString(lines), 2, lines.length);
        for (String line : lines) {
            assertFalse("trailing space in: " + line, line.endsWith(" "));
            assertTrue("continuation is a * line: " + line,
                       line.equals(lines[0]) || line.startsWith("* "));
        }
    }

    /**
     * <p>A sub-minute stale lifetime still prints a duration: an integer divide would
     * print "0" beside a unit that is not there.
     */
    @Test
    public void subMinuteLifetimesStillCarryAUnit() {
        String row = EstablishmentManager.failsafeRemovalRow("introductions", 10 * 1000L, 1,
                                                             950L, Collections.<String>emptyList());
        assertTrue(row, row.contains("* Oldest: 950ms"));
    }
}
