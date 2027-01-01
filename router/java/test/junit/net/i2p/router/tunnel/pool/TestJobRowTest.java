package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins how {@link TestJob} lays out a deferral row that names a tunnel.
 *
 * <p>The tunnel is the long part of the row: a pool named after a torrent title runs
 * its own name to 65 characters. Both rows used to name it inside the sentence, where
 * the head alone reached 105 columns - past the log page before a single measurement
 * was added - so the tunnel is a segment and the packer decides where the line breaks.
 *
 * @since 0.9.72+
 */
public class TestJobRowTest {

    /**
     * <p>Runs the cases. Every row under test is a static of {@link TestJob} that takes
     * the tunnel as a string, so no pool, job or router context is needed.
     */
    public TestJobRowTest() {
    }

    /** <p>A tunnel named the way a snark pool names one. */
    private static final String TUNNEL = "Inbound Client tunnel I2PSnark - Pool 1 [mhfpuahj]";

    /** <p>The longest nickname the identity producers allow, 32 characters. */
    private static final String LONG_TUNNEL = "Inbound Client tunnel " +
                                              "The-Complete-Humble-Bundle-Cyber" +
                                              " [mhfpuahj]";

    /**
     * <p>A row that fits is one line - the measurement and the tunnel do not earn a
     * line of their own.
     */
    @Test
    public void aRowThatFitsStaysOnOneLine() {
        String row = TestJob.queueLagRow(TUNNEL, "1s");
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.endsWith(" * " + TUNNEL));
        assertTrue(row + " (" + row.length() + ')', row.length() <= 100);
    }

    /**
     * <p>At the nickname cap the tunnel no longer fits under the head, so it moves to
     * a continuation line and every line stays inside the page. Named inside the
     * sentence, this row's first line ran 105 columns.
     */
    @Test
    public void anOverlongTunnelMovesDownNotPastThePage() {
        String row = TestJob.queueLagRow(LONG_TUNNEL, "1s");
        String[] parts = row.split("\n");
        assertEquals(row, 2, parts.length);
        assertEquals("* " + LONG_TUNNEL, parts[1]);
        for (String part : parts) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
        }
    }

    /**
     * <p>The no-partner deferral says which direction has no tunnel, and holds the
     * page at the nickname cap too.
     */
    @Test
    public void theNoPartnerRowNamesTheDirectionAndKeepsThePage() {
        String row = TestJob.noPartnerDeferralRow("outbound", TUNNEL);
        assertTrue(row, row.startsWith("Deferring a test -> No outbound tunnel"));
        assertTrue(row, row.contains(TUNNEL));
        for (String part : TestJob.noPartnerDeferralRow("inbound", LONG_TUNNEL).split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
        }
    }

    /**
     * <p>Exactly one arrow per row, and it never dangles at the end of a line.
     */
    @Test
    public void oneArrowPerRow() {
        String[] rows = {TestJob.queueLagRow(TUNNEL, "1s"),
                         TestJob.queueLagRow(LONG_TUNNEL, "1s"),
                         TestJob.noPartnerDeferralRow("inbound", TUNNEL),
                         TestJob.noPartnerDeferralRow("inbound", LONG_TUNNEL)};
        for (String row : rows) {
            assertEquals(row, 1, row.split("->", -1).length - 1);
            for (String part : row.split("\n")) {
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
