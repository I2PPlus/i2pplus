package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The peers page reports the bandwidth it already measures.
 *
 * <p>{@link PeerHelper#getTransportBandwidth} summed a rate per address family and
 * direction for every transport on every refresh of the transport summary, and the
 * array holding it was never read: the page counted peers and threw the rate away.
 * A row saying 40 IPv4 inbound peers said nothing about whether those peers carry
 * anything, which is the question the page is opened to answer.
 *
 * @since 0.9.72+
 */
public class PeerSummaryBandwidthCellTest {

    /**
     * <p>Builds nothing - the cell under test is a static of {@link PeerHelper} and
     * its inputs are passed in as arguments.
     */
    public PeerSummaryBandwidthCellTest() {
    }

    /** <p>A tier with peers names the rate they carry, beside the count.</p> */
    @Test
    public void aTierWithPeersShowsItsRate() {
        String cell = PeerHelper.summaryCell(40, 640, false);
        assertTrue(cell, cell.startsWith("<td>"));
        assertTrue(cell, cell.contains("<span class=cnt>40</span>"));
        assertTrue("the rate rides in the same cell: " + cell,
                   cell.contains("<span class=rate>640Bps</span>"));
    }

    /**
     * <p>A tier with no peers has no rate to report. Printing "0Bps" beside "0"
     * would be two renderings of the same nothing.
     */
    @Test
    public void anEmptyTierReportsNoRate() {
        String cell = PeerHelper.summaryCell(0, 0, true);
        assertEquals("<td class=notice><span class=cnt>0</span></td>", cell);
    }

    /** <p>The warning style is only there when the caller asks for it.</p> */
    @Test
    public void theNoticeStyleFollowsTheCaller() {
        assertTrue(PeerHelper.summaryCell(0, 0, false).startsWith("<td>"));
        assertTrue(PeerHelper.summaryCell(0, 0, true).startsWith("<td class=notice>"));
    }

    /**
     * <p>The rate is scaled to its unit on the binary scale the counters use:
     * bytes below a kibibyte a second, KBps above it, MBps above that. The unit
     * words are matched rather than the digits, because the shared formatter
     * takes the page locale for its decimal separator.
     */
    @Test
    public void theRateCarriesItsUnit() {
        assertTrue(PeerHelper.summaryCell(1, 999, false).contains("999Bps"));
        assertTrue(PeerHelper.summaryCell(1, 64_000, false).contains("KBps"));
        assertTrue(PeerHelper.summaryCell(1, 6_400_000, false).contains("MBps"));
        assertFalse("no unit-less number: " + PeerHelper.summaryCell(1, 64_000, false),
                    PeerHelper.summaryCell(1, 64_000, false).matches(".*<span class=rate>\\d+</span>.*"));
    }
}
