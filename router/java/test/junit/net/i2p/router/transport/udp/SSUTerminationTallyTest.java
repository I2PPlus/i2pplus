package net.i2p.router.transport.udp;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the one row that reports a minute of SSU2 TERMINATION blocks, and the
 * cadence that keeps it to one row.
 *
 * <p>A peer ends our handshake, or a session we already have, with a TERMINATION
 * block, and each one used to write its own WARN row. Measured over 2h32m on a
 * live router: 460 rows and 920 log lines, of which 302 were the routine
 * "resource limits exceeded" refusal the transport already answers with a
 * five-minute retry delay - and those 302 came from 209 different peers, so no
 * row apiece was pointing at a repeat offender. The tally says how many ended and
 * why; the per-block row, which names the peer, stays at DEBUG.
 *
 * @since 0.9.72+
 */
public class SSUTerminationTallyTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A reason name long enough that no other reason fits beside it. */
    private static final String LONG_REASON =
        "A reason long enough that it cannot share its line with any other reason";

    /**
     * <p>Builds nothing - the row and the cadence are statics of {@link
     * EstablishmentManager} and take their inputs as arguments.
     */
    public SSUTerminationTallyTest() {
    }

    /**
     * <p>Counts a window's blocks by tally key, as {@link
     * EstablishmentManager#tallyTermination(int)} does.
     *
     * @param reasons the SSU2 reason codes seen in the window
     * @return tally key to how many times each fired, in the order given
     */
    private static Map<String, Long> window(int... reasons) {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(reasons.length + 2);
        for (int reason : reasons) {
            String key = SSU2Util.terminationCodeToTallyKey(reason);
            Long seen = counts.get(key);
            counts.put(key, Long.valueOf(seen != null ? seen.longValue() + 1 : 1));
        }
        return counts;
    }

    /**
     * <p>The live window, pinned: 302 peers full, 104 message 1 errors and 50
     * bans in 2h32m, reported as one row that names all three and totals them.
     */
    @Test
    public void liveWindowFitsOnOneRow() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(4);
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_LIMITS), Long.valueOf(302));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_MSG1), Long.valueOf(104));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_BANNED), Long.valueOf(50));
        String row = EstablishmentManager.terminationTally(counts);
        String[] lines = row.split("\n");
        assertEquals("one row, not 460", 2, lines.length);
        assertTrue("the total is on the first line: " + lines[0],
                   lines[0].contains("456 blocks"));
        for (String reason : counts.keySet()) {
            assertTrue("the row names " + reason, row.contains(reason + ": "));
        }
    }

    /** <p>The reasons are ordered by how often they fired, busiest first. */
    @Test
    public void busiestReasonIsNamedFirst() {
        String row = EstablishmentManager.terminationTally(
                window(SSU2Util.REASON_BANNED, SSU2Util.REASON_LIMITS, SSU2Util.REASON_LIMITS));
        int limits = row.indexOf(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_LIMITS));
        int banned = row.indexOf(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_BANNED));
        assertTrue("limits fired twice and leads the line", limits < banned);
    }

    /** <p>One block is reported as one block, not one blocks, and its reason shares
     * the total's line. */
    @Test
    public void oneBlockIsSingular() {
        String row = EstablishmentManager.terminationTally(window(SSU2Util.REASON_MSG1));
        assertTrue(row, row.startsWith("[SSU] Terminations received -> 1 block * "));
        assertFalse(row, row.contains("1 blocks"));
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /**
     * <p>A reason too long to fit beside the others is still named: it is the
     * finding, and a row that names nothing is not a tally.
     */
    @Test
    public void busiestReasonIsNamedHoweverLong() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(4);
        counts.put(LONG_REASON, Long.valueOf(900));
        counts.put("Message 1 error", Long.valueOf(2));
        String row = EstablishmentManager.terminationTally(counts);
        assertTrue(row, row.contains(LONG_REASON + ": 900"));
        assertTrue("the small reason is collapsed instead", row.contains("Remaining reasons: 2"));
    }

    /**
     * <p>Past the reasons that fit, the rest are collapsed into one segment that
     * carries their total, so no block goes unreported even when it is unnamed.
     */
    @Test
    public void unnamedReasonsAreStillCounted() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(8);
        for (int i = 0; i < 9; i++) {
            counts.put("Reason number " + i + " with a name long enough to matter",
                       Long.valueOf(i + 1));
        }
        String row = EstablishmentManager.terminationTally(counts);
        long total = 0;
        long named = 0;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            total += e.getValue().longValue();
            if (row.contains(e.getKey() + ":")) {named += e.getValue().longValue();}
        }
        assertTrue("some reasons are named", named > 0);
        assertTrue("the remainder carries the rest",
                   row.contains("Remaining reasons: " + (total - named)));
        assertTrue("the first line totals every block", row.contains(" -> " + total + " blocks"));
    }

    /** <p>One row a minute, whatever the rate, and the first one is never held. */
    @Test
    public void cadenceIsOneRowAMinute() {
        long now = 1_765_000_000_000L;
        assertTrue("the first block after startup is reported",
                   EstablishmentManager.terminationTallyDue(0, now));
        assertTrue("a minute later is due",
                   EstablishmentManager.terminationTallyDue(now, now + 60_000L));
        assertFalse("fifty-nine seconds is not",
                    EstablishmentManager.terminationTallyDue(now, now + 59_999L));
    }

    /**
     * <p>A breakdown that fits shares the total's line. The row used to break after the
     * total whatever the breakdown held, so a single reason spent a whole second line
     * under a 36-character head - one of the 21 such rows in a 21-minute window on a
     * live router, and the other 20 left the total alone on the first line.
     */
    @Test
    public void reasonsThatFitShareTheTotalLine() {
        String row = EstablishmentManager.terminationTally(
                window(SSU2Util.REASON_LIMITS, SSU2Util.REASON_BANNED));
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
    }

    /**
     * <p>No rendered line runs past the log page - the breakdown may span
     * continuation lines, and the row is only worth having if the reader gets all
     * of it.
     */
    @Test
    public void everyRowFitsTheLogPage() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(8);
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_LIMITS), Long.valueOf(123456));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_MSG1), Long.valueOf(999));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_BANNED), Long.valueOf(88));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_SKEW), Long.valueOf(7));
        counts.put("A reason from a code the transport has never seen", Long.valueOf(6));
        for (String line : EstablishmentManager.terminationTally(counts).split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
