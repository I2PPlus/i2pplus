package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link ProfileOrganizer} writes a peer demotion.
 *
 * <p>The high-cap tier rows joined the same parts by hand at both sites: the reason sat in
 * a parenthetical in front of the peer hash, the request counts sat in a second
 * parenthetical with no label of their own, and the cooldown was divided into whole
 * minutes, so a cooldown under a minute read as "0 min" and the row spent three lines
 * where two carry the same text. The helper hands the parts to
 * {@link net.i2p.util.Log#packRow} and the cooldown to the house duration formatter.
 *
 * @since 0.9.72+
 */
public class PeerDemotionRowTest {

    /**
     * <p>Runs the cases. The row under test is a static taking plain values, so no peer,
     * profile, tunnel history or router context is needed.
     */
    public PeerDemotionRowTest() {
    }

    /** <p>A peer hash as {@code toShortBase64()} renders it. */
    private static final String HASH = "abc123";

    /** <p>An acceptance ratio under both the normal and the attack-mode minimums. */
    private static final double RATIO = 0.125d;

    /**
     * <p>The cooldown row names the cooldown in words and keeps the peer, the ratio and
     * the counts - two lines, where the hand-placed markers spent three.
     */
    @Test
    public void theCooldownRowNamesTheCooldownInWords() {
        String row = ProfileOrganizer.demoteRow("high-cap tier", "Bandwidth cooldown active",
                                                HASH, RATIO, 3, 7, 1, 4 * 60 * 1000L);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("Demoting peer from high-cap tier -> Bandwidth cooldown active [" +
                     HASH + "] * Acceptance: 12.50%", lines[0]);
        assertEquals("* Accepted: 3 * Rejected: 7 * Timed out: 1 * " +
                     "Cooldown remaining: 4m", lines[1]);
        assertEquals(row, 1, row.split("->", -1).length - 1);
    }

    /**
     * <p>The request counts are labelled segments, not a bare parenthetical - the console
     * linkifier reads brackets, and an unlabelled "3 accept / 7 reject" says what the
     * numbers are only if the reader has the source open.
     */
    @Test
    public void theCountsAreLabelledNotAParenthetical() {
        String row = ProfileOrganizer.demoteRow("high-cap tier", "Low tunnel acceptance",
                                                HASH, RATIO, 3, 7, 1, 0);
        assertTrue(row, row.contains("Accepted: 3 * Rejected: 7 * Timed out: 1"));
        assertFalse("no parenthetical asides: " + row, row.contains("("));
    }

    /**
     * <p>A cooldown under a minute is printed as seconds. Dividing the remaining
     * milliseconds into whole minutes read as "0 min" for the last 59 seconds of a
     * ten-minute cooldown, which is most of the time the row is written.
     */
    @Test
    public void aShortCooldownIsNotZeroMinutes() {
        String row = ProfileOrganizer.demoteRow("high-cap tier", "Bandwidth cooldown active",
                                                HASH, RATIO, 3, 7, 1, 45 * 1000L);
        assertTrue(row, row.contains("Cooldown remaining: 45s"));
        assertFalse(row, row.contains("0 min"));
    }

    /**
     * <p>The low-acceptance row has no cooldown to report, so it says nothing about one -
     * the cooldown segment is only there when one is running.
     */
    @Test
    public void noCooldownLeavesTheSegmentOut() {
        String row = ProfileOrganizer.demoteRow("high-cap tier", "Low tunnel acceptance",
                                                HASH, RATIO, 3, 7, 1, 0);
        assertFalse(row, row.contains("Cooldown"));
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("Demoting peer from high-cap tier -> Low tunnel acceptance [" +
                     HASH + "] * Acceptance: 12.50%", lines[0]);
        assertEquals("* Accepted: 3 * Rejected: 7 * Timed out: 1", lines[1]);
    }

    /**
     * <p>A percentage carries the decimals the reader needs and the {@code .} separator,
     * whatever locale the router is running in - a comma here is a number the reader
     * cannot compare against the tier threshold.
     */
    @Test
    public void aPercentageKeepsItsSeparator() {
        assertEquals("12.50%", ProfileOrganizer.percent(RATIO, 2));
        assertEquals("20%", ProfileOrganizer.percent(0.2d, 0));
        assertEquals("0.00%", ProfileOrganizer.percent(0d, 2));
    }

    /**
     * <p>Every rendered line stays inside the page and no line ends with a dangling arrow,
     * for both rows and a peer hash at full length.
     */
    @Test
    public void everyLineKeepsThePage() {
        for (String reason : new String[] {"Bandwidth cooldown active",
                                           "Low tunnel acceptance"}) {
            String row = ProfileOrganizer.demoteRow("high-cap tier", reason, HASH, RATIO,
                                                    1234567890L, 9876543210L, 42L,
                                                    9 * 60 * 1000L + 59 * 1000L);
            for (String line : row.split("\n")) {
                assertTrue(line + " (" + line.length() + ')', line.length() <= 100);
                assertFalse("dangling arrow: " + line, line.endsWith("->"));
            }
        }
    }
}
