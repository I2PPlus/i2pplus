package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link I2PTunnelHTTPClient} writes the row for a naming lookup that ran out
 * of time.
 *
 * <p>The old row printed the timeout as raw milliseconds ({@code after 5000ms}) and put a
 * hand-written marker in front of the host name, so the name was on a line of its own even
 * when a short one fit beside the finding. The helper hands both parts to
 * {@link net.i2p.util.Log#packRow} and the wait to the house duration formatter; a full
 * base32 name still gets its own line, because cutting a name loses the suffix that says
 * what kind of name it was.
 *
 * @since 0.9.72+
 */
public class NamingLookupRowTest {

    /**
     * <p>Runs the cases. The row builder is a static taking the name and the timeout
     * directly, so no naming service, lookup thread or request handler is needed.
     */
    public NamingLookupRowTest() {
    }

    /** <p>A name as a user types it. */
    private static final String HOST = "somehost.i2p";

    /** <p>A destination written out in full, the longest name the naming service is given. */
    private static final String B32 = "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqr.i2p";

    /**
     * <p>A short name and a five second timeout fit one line - 84 characters carry the
     * finding, the wait and the name, where the hand-placed marker spent two lines on them.
     */
    @Test
    public void aShortNameAndTimeoutFillOneLine() {
        String row = I2PTunnelHTTPClient.namingTimeoutRow(HOST, 5000L);
        assertEquals(row, 1, row.split("\n").length);
        assertEquals("[HTTPClient] Naming lookup timed out after 5s -> No destination" +
                     " * Host: " + HOST, row);
    }

    /**
     * <p>The wait is a duration, not a millisecond count the reader has to divide -
     * {@code 5000ms} and {@code 90000ms} are the same kind of number the house formatter
     * already turns into {@code 5s} and {@code 90s}.
     */
    @Test
    public void theWaitIsADurationNotMillisecondCount() {
        String row = I2PTunnelHTTPClient.namingTimeoutRow(HOST, 90000L);
        assertTrue(row, row.contains("timed out after 90s"));
        assertFalse(row, row.contains("90000ms"));
        assertFalse(row, row.contains("ms ->"));
    }

    /**
     * <p>A full base32 name is 56 characters and indivisible - the {@code .i2p} suffix is
     * what tells a reader the lookup was given a destination and not a nickname - so it
     * takes the second line whole rather than the finding being shortened to make it fit.
     */
    @Test
    public void aFullNameTakesItsOwnLineWhole() {
        String row = I2PTunnelHTTPClient.namingTimeoutRow(B32, 5000L);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertEquals("[HTTPClient] Naming lookup timed out after 5s -> No destination", lines[0]);
        assertEquals("* Host: " + B32, lines[1]);
        assertEquals("the name is not cut", B32.length(), lines[1].length() - "* Host: ".length());
    }

    /**
     * <p>The finding's line stays inside the page whatever the name is, and a name longer
     * than the page is still written whole on its own line rather than broken mid-address.
     */
    @Test
    public void theFindingLineKeepsThePageWhateverTheName() {
        StringBuilder longName = new StringBuilder();
        while (longName.length() < 200) {
            longName.append("segment");
        }
        String row = I2PTunnelHTTPClient.namingTimeoutRow(longName.toString(), 15000L);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(lines[0] + " (" + lines[0].length() + ')', lines[0].length() <= 100);
        assertEquals("* Host: " + longName, lines[1]);
        assertEquals(row, 1, row.split("->", -1).length - 1);
        for (String line : lines) {
            assertFalse("dangling arrow: " + line, line.endsWith("->"));
        }
    }
}
