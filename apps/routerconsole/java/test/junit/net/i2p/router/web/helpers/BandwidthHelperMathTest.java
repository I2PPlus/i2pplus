package net.i2p.router.web.helpers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.router.Router;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;

/**
 * <p>The arithmetic behind the bandwidth page.
 * <p>
 * Pins the rate math, the ring scores and the rate history the rings plot. Every
 * figure on
 * that page is derived from a coalesced rate window, and the same arithmetic appears
 * in {@code CoalesceStatsEvent} for the sidebar graph, so a mistake here is a
 * mistake the operator sees in two places. The "no data yet" paths matter as much as
 * the measured ones: a stat that has never coalesced must read as zero, not as a
 * missing row or a division by zero.
 * <p>
 * The stats here are built with a one-millisecond period so a coalesce is always
 * due, which is what lets a completed window be produced without waiting on a timer.
 * The rate figures are read at the instant a window closes, which is the one moment
 * the sliding span is exactly one period and the arithmetic can be pinned to a
 * number.
 *
 * @since 0.9.72+
 */
public class BandwidthHelperMathTest {

    /** <p>A period short enough that every coalesce visit is due. */
    private static final long FAST_PERIOD = 1;

    /** <p>The coalesce interval the router's byte stats are fed on. */
    private static final long COALESCE = Router.COALESCE_TIME;

    /**
     * <p>Runs the cases; the helpers under test are static and hold nothing.
     */
    public BandwidthHelperMathTest() {
    }

    /**
     * <p>A rate against its cap, for the ring's fill: nothing measured or no cap
     * configured reads as "collecting", and a rate over the cap is clamped rather
     * than drawn past the ring.
     */
    @Test
    public void theRingScoreIsClamped() {
        assertEquals(-1, BandwidthHelper.score(0, 1000), 0.0001);
        assertEquals(-1, BandwidthHelper.score(500, 0), 0.0001);
        assertEquals(0.5, BandwidthHelper.score(500, 1000), 0.0001);
        assertEquals(1.0, BandwidthHelper.score(5000, 1000), 0.0001);
    }

    /**
     * <p>A stat that does not exist, or that has carried nothing, reads as zero
     * rather than throwing, so a page rendered a second after boot has rows.
     */
    @Test
    public void noDataReadsAsZero() {
        assertEquals(0, BandwidthHelper.bytesPerSecond(null, FAST_PERIOD, 1), 0.0001);
        assertEquals(0, BandwidthHelper.periodBytes(null, FAST_PERIOD));
        assertEquals(0, BandwidthHelper.periodCount(null, FAST_PERIOD));
        assertEquals(0, BandwidthHelper.lifetimeBytes(null));
        assertEquals(0, BandwidthHelper.lifetimeCount(null));
        RateStat stat = stat("transport.sentBytes.build");
        Rate rate = stat.getRate(FAST_PERIOD);
        double unmeasured = BandwidthHelper.bytesPerSecond(stat, FAST_PERIOD, rate.getCreationDate());
        assertEquals("a stat that has measured nothing", 0, unmeasured, 0.0001);
        assertNull("one sample is not a line", BandwidthHelper.recentRates(stat, FAST_PERIOD, 30));
    }

    /**
     * <p>The span a figure is divided by is the window that closed plus the one
     * still filling, never more. A rate only closes a window when its period has
     * elapsed on its own grid, so a figure taken from the closed window alone is up
     * to a whole period stale: on a live router ten minutes into a busy stretch the
     * page still showed the quiet startup, 269 KBps against a live 940 KBps.
     */
    @Test
    public void theSpanIsTheClosedWindowPlusTheOneFilling() {
        RateStat stat = stat("transport.sentBytes.buildReply");
        Rate rate = stat.getRate(FAST_PERIOD);
        long created = rate.getCreationDate();
        assertEquals("before the first coalesce, the rate's whole life", 5,
                     BandwidthHelper.measuredSpan(rate, created + 5));
        assertEquals("a rate that has not run at all has no span", 0,
                     BandwidthHelper.measuredSpan(rate, created));
        stat.addData(100);
        rate.coalesce();
        assertEquals("the closed window, read as it closes", FAST_PERIOD,
                     BandwidthHelper.measuredSpan(rate, rate.getLastCoalesceDate()));
        assertEquals("the closed window and one filling window", 2 * FAST_PERIOD,
                     BandwidthHelper.measuredSpan(rate, rate.getLastCoalesceDate() + FAST_PERIOD));
    }

    /**
     * <p>The rate of a window is its total bytes over the window length, read at the
     * instant the window closes so the span is exactly one period.
     */
    @Test
    public void aCompletedWindowDividesByItsPeriod() {
        RateStat stat = stat("transport.sentBytes.data");
        stat.addData(400);
        stat.addData(200);
        Rate rate = stat.getRate(FAST_PERIOD);
        rate.coalesce();
        long closedAt = rate.getLastCoalesceDate();
        assertEquals("600 bytes over a 1ms window", 600000,
                     BandwidthHelper.bytesPerSecond(stat, FAST_PERIOD, closedAt), 0.0001);
        assertEquals(600, BandwidthHelper.periodBytes(stat, FAST_PERIOD));
        assertEquals(2, BandwidthHelper.periodCount(stat, FAST_PERIOD));
        assertEquals("the lifetime total needs no coalesce", 600,
                     BandwidthHelper.lifetimeBytes(stat));
        assertEquals(2, BandwidthHelper.lifetimeCount(stat));
    }

    /**
     * <p>What the window still filling has carried is part of the figure. Skipping
     * it is what left the page a whole period behind the traffic, and it is not
     * double counting: the closed window stopped at the coalesce and the filling one
     * began there, so the two are one span with no overlap.
     */
    @Test
    public void theFillingWindowIsPartOfTheFigure() {
        RateStat stat = stat("transport.receivedBytes.netDb");
        stat.addData(500);
        Rate rate = stat.getRate(FAST_PERIOD);
        rate.coalesce();
        stat.addData(111);
        assertEquals(611, BandwidthHelper.periodBytes(stat, FAST_PERIOD));
        assertEquals(2, BandwidthHelper.periodCount(stat, FAST_PERIOD));
        long closedAt = rate.getLastCoalesceDate();
        assertEquals("611 bytes, both windows, over the one period since the first began",
                     611000, BandwidthHelper.bytesPerSecond(stat, FAST_PERIOD, closedAt), 0.0001);
        assertEquals(611, BandwidthHelper.lifetimeBytes(stat));
    }

    /**
     * <p>The sparkline history is one point per coalesced sample, each point the
     * sample's bytes over its own window.
     */
    @Test
    public void theHistoryIsOneRatePerSample() {
        RateStat stat = stat("transport.sentBytes.other");
        stat.addData(100);
        stat.getRate(FAST_PERIOD).coalesce();
        stat.addData(50);
        stat.getRate(FAST_PERIOD).coalesce();
        double[] rates = BandwidthHelper.recentRates(stat, FAST_PERIOD, 30);
        assertEquals(2, rates.length);
        assertEquals(100000, rates[0], 0.0001);
        assertEquals(50000, rates[1], 0.0001);
    }

    /**
     * <p>The history strip is read from the window the page names, not from the
     * stat's shortest window. A stat with a fast window and a slow one has samples
     * only in the fast one, so asking for the slow window draws no line while
     * asking for the fast one draws two - the difference is what shows the lookup
     * goes by period. The strip and the rate figure beside it must come from the
     * same window or the page contradicts itself.
     */
    @Test
    public void theHistoryComesFromTheNamedWindow() {
        RateStat stat = new RateStat("transport.sentBytes.tunnel", "test", "Test",
                                     new long[] {FAST_PERIOD, RateConstants.TEN_MINUTES});
        stat.addData(100);
        stat.getRate(FAST_PERIOD).coalesce();
        stat.addData(50);
        stat.getRate(FAST_PERIOD).coalesce();
        assertEquals(2, BandwidthHelper.recentRates(stat, FAST_PERIOD, 8).length);
        assertNull("the ten-minute window has not completed a sample yet",
                   BandwidthHelper.recentRates(stat, RateConstants.TEN_MINUTES, 8));
    }


    /**
     * <p>The window every rate on the page is read over is an exact multiple of the
     * interval the byte stats are coalesced on. A rate only completes a window when
     * its own period has elapsed on its grid, so a window that is not a multiple of
     * the coalesce interval holds one sample some visits and two others - the same
     * traffic then reads 17% low or 67% high depending on when the page was loaded.
     * One minute is not a multiple of the 50s coalesce interval; ten minutes is.
     */
    @Test
    public void theWindowIsAMultipleOfTheCoalesceInterval() {
        assertEquals("the coalesce interval divides the window cleanly", 0,
                     BandwidthHelper.RATE_PERIOD % COALESCE);
        assertTrue("a window shorter than the coalesce interval has no completed sample",
                   BandwidthHelper.RATE_PERIOD > COALESCE);
    }

    /**
     * <p>The window is shorter than its name until the router has been up for as
     * long as the name says. The figure is still a measurement - the span
     * {@link BandwidthHelper#measuredSpan} works out is the whole of it - but the
     * page says which stretch it averages, because "ten minutes" over a router two
     * minutes up is a claim the number does not support.
     */
    @Test
    public void theWindowIsShorterThanItsNameAtFirst() {
        assertTrue(BandwidthHelper.windowIncomplete(0));
        assertTrue(BandwidthHelper.windowIncomplete(BandwidthHelper.RATE_PERIOD - 1));
        assertFalse(BandwidthHelper.windowIncomplete(BandwidthHelper.RATE_PERIOD));
        assertFalse(BandwidthHelper.windowIncomplete(BandwidthHelper.RATE_PERIOD * 3));
    }

    /**
     * <p>A footer row is opened once. The label-cell writer opens the row as well
     * as the cell, so a footer that opens a row of its own leaves an empty row in
     * the document and the totals row unstyled - and the fragment parser the live
     * refresh diffs the page against does not close an open row, so it nests the
     * two rows and the footer renders doubled after the first refresh.
     */
    @Test
    public void theFooterRowIsOpenedOnce() {
        StringBuilder buf = new StringBuilder();
        BandwidthHelper.writeFooterLabelCell(buf);
        String cell = buf.toString();
        assertEquals("one row opener", 1, cell.split("<tr", -1).length - 1);
        assertTrue("the totals row carries the class the styling looks for",
                   cell.startsWith("<tr class=bwUsage>"));
        assertTrue("the label cell is left open for the caller", cell.endsWith("<td class=bw-label>"));
    }

    /**
     * <p>A peer cell with nothing in it is recognised as nothing. The renderer
     * always writes a hash and a flag for a peer it has a RouterInfo for, so a
     * cell with neither text nor image is a peer the page cannot name - and a
     * blank first column gives the reader nothing to sort, search or recognise.
     */
    @Test
    public void anUnknownPeerCellHasNothingToRead() {
        assertTrue(BandwidthHelper.isBlankPeerCell(null));
        assertTrue(BandwidthHelper.isBlankPeerCell(""));
        assertTrue("the shape a cell is left as once its content has gone",
                   BandwidthHelper.isBlankPeerCell("<table class=rid><tbody><tr>" +
                       "<td class=rif></td><td class=rih></td><td class=\"rbw X isff\"></td>" +
                       "</tr></tbody></table>"));
        assertFalse("a peer with no RouterInfo still shows a placeholder flag and its hash",
                    BandwidthHelper.isBlankPeerCell("<table class=rid><tr><td class=rif>" +
                        "<img class=unknownflag width=24 height=18 alt=\"??\" src=\"/flags.jsp?c=xx\">" +
                        "</td><td class=rih>lcMs</td><td class=rbw>?</td></tr></table>"));
        assertFalse(BandwidthHelper.isBlankPeerCell("<table class=rid><tr><td class=rif>" +
                        "<a href=\"/netdb?c=se\"><img src=\"/flags.jsp?c=se\"></a></td>" +
                        "<td class=rih><a href=\"netdb?r=lcMsycPSLT\">lcMs</a></td></tr></table>"));
    }

    /**
     * <p>A stat with one window, short enough that a coalesce is always due.
     *
     * @param name the stat name
     * @return a fresh stat with no data
     */
    private static RateStat stat(String name) {
        return new RateStat(name, "test", "Test", new long[] {FAST_PERIOD});
    }
}
