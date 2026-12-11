package org.rrd4j.graph;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.awt.Color;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;
import org.rrd4j.ConsolFun;
import org.rrd4j.DsType;
import org.rrd4j.core.ArcDef;
import org.rrd4j.core.DsDef;
import org.rrd4j.core.RrdBackendFactory;
import org.rrd4j.core.RrdDb;
import org.rrd4j.core.RrdDef;
import org.rrd4j.core.Sample;

/**
 * <p>How many values the value axis prints, and how that count follows the height of the plot.
 *
 * <p>The grid step is chosen for the value range, so the spacing between printed values used to
 * depend on the range and not at all on the height available: the console's graphs page draws
 * every graph 296x60, a plot about 53px tall, and its fast-peer-count axis printed
 * {@code 200 400 600 800} in rows 14px apart - text laid on text. The grid lines are left where
 * they are, so graphs of different heights still read the same way across, and only the printed
 * values scale with the plot: at least two text heights between adjacent rows, and the top value
 * alone on a plot too short to hold three rows.
 *
 * <p>A single label is the deliberate answer at that height, which supersedes the earlier rule
 * that a short graph must carry two: two numbers with no room between them carry no more scale
 * than one, and the grid lines carry it either way.
 *
 * <p>The console only turns the MRTG axis on at 400x200 and above, so every size here is on the
 * automatic-selection side of that line except where a test says otherwise.
 *
 * @since 0.9.72+
 */
public class ValueAxisLabelCountTest {

    private static final String DS_NAME = "value";
    private static final int STEP = 60;
    private static final int ROWS = 120;
    private static final long END = 1_700_000_000L;

    /** <p>The factors an axis definition offers, ascending - the shape {@code YLabel} uses. */
    private static final int[] FACTS = {1, 2, 5, 10};

    /** <p>The console's axis font size for a graph narrower than 800px. */
    private static final int AXIS_FONT_PX = 10;

    /**
     * <p>The case from the console: a 100K-600K bandwidth window 34 pixels tall, the spacing
     * rule having settled on a factor of 5, leaves only the 500K position inside the window.
     * The largest smaller factor that reaches two labels, without printing them on top of
     * each other, is 2.
     */
    @Test
    public void aSingleLabelAxisGetsAFactorThatReachesTwoLabels() {
        int fact = ValueAxis.keepTwoLabels(5, FACTS, 100_000, 600_000, 100_000, 6, 12);
        assertEquals("two labels at 12 pixels apart is readable; one label is not a scale",
                     2, fact);
        assertTrue("the fix must not leave the axis with one label",
                   ValueAxis.countLabels(100_000, 600_000, 100_000, fact) >= 2);
    }

    /** <p>A factor that already puts two or more labels in the window is left alone. */
    @Test
    public void aFactorThatAlreadyReachesTwoLabelsIsLeftAlone() {
        assertEquals(2, ValueAxis.keepTwoLabels(2, FACTS, 100_000, 600_000, 50_000, 12, 12));
        assertEquals(1, ValueAxis.keepTwoLabels(1, FACTS, 0, 500_000, 100_000, 40, 12));
    }

    /**
     * <p>A smaller factor that would print labels on top of each other is refused: the single
     * label it replaces is the lesser defect, and the spacing rule that produced it still
     * stands.
     */
    @Test
    public void aFactorThatWouldOverlapLabelsIsRefused() {
        // one pixel per gridline: no factor clears one line of 12-pixel text
        assertEquals(5, ValueAxis.keepTwoLabels(5, FACTS, 100_000, 600_000, 100_000, 1, 12));
        // two pixels per gridline: factor 2 reaches two labels but lands 4 pixels apart
        assertEquals(5, ValueAxis.keepTwoLabels(5, FACTS, 100_000, 600_000, 100_000, 2, 12));
    }

    /**
     * <p>A window holding fewer than two grid positions at any factor cannot be fixed, and the
     * chosen factor is returned rather than a factor that still draws one label.
     */
    @Test
    public void aWindowTooNarrowForTwoLabelsIsLeftAlone() {
        // only the 300K position lies inside 250K-350K, at any factor
        assertEquals(1, ValueAxis.keepTwoLabels(1, FACTS, 250_000, 350_000, 100_000, 40, 12));
    }

    /** <p>The count is exact, including a window that straddles zero, where position 0 counts once. */
    @Test
    public void countLabelsCountsThePositionsInsideTheWindow() {
        assertEquals(1, ValueAxis.countLabels(100_000, 600_000, 100_000, 5));
        assertEquals(3, ValueAxis.countLabels(100_000, 600_000, 100_000, 2));
        assertEquals(6, ValueAxis.countLabels(100_000, 600_000, 100_000, 1));
        assertEquals(6, ValueAxis.countLabels(0, 500_000, 100_000, 1));
        assertEquals(5, ValueAxis.countLabels(-100, 100, 50, 1));
        assertEquals(1, ValueAxis.countLabels(-100, 100, 50, 10));
    }

    /** <p>A degenerate window or step counts nothing rather than looping or dividing by zero. */
    @Test
    public void countLabelsHandlesADegenerateWindow() {
        assertEquals(0, ValueAxis.countLabels(0, 0, 0, 1));
        assertEquals(0, ValueAxis.countLabels(100, 200, -1, 1));
        assertEquals(0, ValueAxis.countLabels(100, 200, 50, 0));
        assertEquals(0, ValueAxis.countLabels(300, 200, 50, 1));
        assertEquals(0, ValueAxis.countLabels(Double.NaN, 200, 50, 1));
    }

    /**
     * <p>A label row costs its own text height plus a gap of the same height, the same spacing
     * rule the axis already uses to choose its label factor.
     */
    @Test
    public void aLabelRowCostsTwoTextHeights() {
        assertEquals(24, Axis.labelSpacingPx(12));
        assertEquals(21, Axis.labelSpacingPx(10.4));
        assertEquals("an unmeasurable font leaves the spacing rule alone",
                     0, Axis.labelSpacingPx(0));
    }

    /**
     * <p>Two numbers with nothing readable between them are not a scale, so a plot that cannot
     * hold three rows prints its top value alone.
     */
    @Test
    public void aPlotTooShortForThreeRowsPrintsOnlyTheTopValue() {
        int spacing = Axis.labelSpacingPx(AXIS_FONT_PX);
        assertTrue("the console's 296x60 graph has a plot about 53px tall",
                   Axis.onlyTopValueLabel(53, spacing));
        assertTrue("and 34px tall just as much", Axis.onlyTopValueLabel(34, spacing));
        assertEquals("three rows fit at three rows' worth of height",
                     false, Axis.onlyTopValueLabel(3 * spacing, spacing));
        assertEquals("no spacing rule means no thinning",
                     false, Axis.onlyTopValueLabel(53, 0));
    }

    /**
     * <p>The console's sizes: a 296x60 mini-graph printed {@code 200 400 600 800} in rows 14px
     * apart. It now prints the top value, and the grid lines still divide the plot.
     *
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    @Test
    public void aMiniGraphPrintsItsTopValueAlone() throws IOException {
        for (int h : new int[] {34, 40, 50, 60}) {
            Rendered graph = render(296, h);
            assertEquals("a 296x" + h + " graph must not stack value labels: " + graph.labels,
                         1, graph.labels.size());
            assertTrue("the grid lines still carry the scale: " + graph.gridLines,
                       graph.gridLines >= 4);
        }
    }

    /**
     * <p>The count follows the height, and never falls as the plot grows: the same series prints
     * one value at 60px, three at 80px, six at 120px and eleven at 350px.
     *
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    @Test
    public void moreHeightPrintsMoreValues() throws IOException {
        int previous = 0;
        for (int h : new int[] {34, 60, 80, 120, 200, 350, 700}) {
            int count = render(296, h).labels.size();
            assertTrue("a 296x" + h + " graph printed fewer values than a shorter one",
                       count >= previous);
            previous = count;
        }
        assertTrue("350px must print more than 120px",
                   render(296, 350).labels.size() > render(296, 120).labels.size());
    }

    /**
     * <p>No graph, at any height the console draws, leaves two value labels closer together than
     * two rows of text: that crowding is the defect, and it is what the thinning enforces.
     *
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    @Test
    public void printedValuesAreNeverCrowded() throws IOException {
        for (int h : new int[] {80, 100, 120, 200, 350, 700}) {
            Rendered graph = render(296, h);
            int spacing = Axis.labelSpacingPx(AXIS_FONT_PX);
            assertTrue("a 296x" + h + " graph has rows " + graph.minGap + "px apart, and "
                       + graph.labels + " is crowded",
                       graph.labels.size() < 2 || graph.minGap >= spacing);
        }
    }

    /**
     * <p>The MRTG axis divides its plot at the quarters on every graph, so its grid lines stay
     * where they are; only its printed values thin out, down to the top value alone.
     *
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    @Test
    public void theMrtgAxisKeepsItsQuartersAndPrintsOneValueWhenShort() throws IOException {
        Rendered shortGraph = render(296, 60, true);
        assertEquals("a short MRTG plot must not stack five quarter labels: " + shortGraph.labels,
                     1, shortGraph.labels.size());
        Rendered tallGraph = render(1497, 350, true);
        assertEquals("a tall MRTG plot keeps all five quarters printed: " + tallGraph.labels,
                     5, tallGraph.labels.size());
        assertTrue("the short graph must keep its quarter grid lines: " + shortGraph.gridLines,
                   shortGraph.gridLines >= 5);
        assertEquals("and the same number as the tall graph - the grid does not scale, only the "
                     + "printed values do",
                     tallGraph.gridLines, shortGraph.gridLines);
    }

    /**
     * <p>A graph tall enough for its quarters is left exactly as MRTG draws them, so the thinning
     * cannot change a console graph that was already readable.
     *
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    @Test
    public void aTallGraphKeepsItsLabels() throws IOException {
        List<String> labels = render(296, 120).labels;
        assertTrue("a tall graph must keep every label it had: " + labels, labels.size() >= 5);
    }

    /**
     * <p>The labels, their rows and the grid lines of one rendered graph.
     */
    private static final class Rendered {

        /** <p>The value-axis label texts, top to bottom. */
        final List<String> labels;

        /** <p>Horizontal grid lines drawn across the plot. */
        final int gridLines;

        /** <p>Least vertical distance between two printed labels, 0 with fewer than two. */
        final int minGap;

        /**
         * <p>Holds what was read back out of a rendered document.
         *
         * @param labels the value-axis label texts, top to bottom
         * @param gridLines the horizontal grid lines drawn across the plot
         * @param minGap least vertical distance between two printed labels
         */
        Rendered(List<String> labels, int gridLines, int minGap) {
            this.labels = labels;
            this.gridLines = gridLines;
            this.minGap = minGap;
        }
    }

    /**
     * <p>Renders the console's rule for a count-like stat over a series in the 120K-510K band.
     *
     * @param w graph width in pixels
     * @param h graph height in pixels
     * @return what the value axis drew
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    private static Rendered render(int w, int h) throws IOException {
        // the console's rule: the MRTG axis only at 400x200 and above
        return render(w, h, w >= 400 && h >= 200);
    }

    /**
     * <p>Renders a graph and reads its value axis back out of the document.
     *
     * @param w graph width in pixels
     * @param h graph height in pixels
     * @param mrtg true to draw the MRTG-style value axis
     * @return what the value axis drew
     * @throws IOException if the in-memory RRD cannot be rendered to SVG
     */
    private static Rendered render(int w, int h, boolean mrtg) throws IOException {
        String path = "value-axis-label-count-" + w + "x" + h + (mrtg ? "-mrtg" : "");
        RrdDef def = new RrdDef(path);
        def.setStartTime(END - (long) ROWS * STEP);
        def.setStep(STEP);
        def.addDatasource(new DsDef(DS_NAME, DsType.GAUGE, STEP * 10, 0, Double.MAX_VALUE));
        def.addArchive(new ArcDef(ConsolFun.AVERAGE, 0.5, 1, ROWS));
        RrdDb db = RrdDb.getBuilder().setRrdDef(def)
                .setBackendFactory(RrdBackendFactory.getFactory("MEMORY")).build();
        try {
            long t = END - (long) ROWS * STEP;
            for (int i = 0; i < ROWS; i++) {
                t += STEP;
                Sample sample = db.createSample();
                sample.setTime(t);
                // a bandwidth-like band well away from zero, which is what makes the console
                // raise the axis floor and strand the low grid positions below the plot
                sample.setValue(DS_NAME, 120_000 + (i % 40) * 10_000);
                sample.update();
            }
            RrdGraphDef gdef = new RrdGraphDef(END - (long) ROWS * STEP, END);
            gdef.setWidth(w);
            gdef.setHeight(h);
            gdef.setNoLegend(true);
            gdef.setShowSignature(false);
            gdef.setAntiAliasing(false);
            gdef.setTextAntiAliasing(false);
            gdef.setAltYMrtg(mrtg);
            gdef.datasource(DS_NAME, path, DS_NAME, ConsolFun.AVERAGE,
                            RrdBackendFactory.getFactory("MEMORY"));
            gdef.line(DS_NAME, Color.RED, "v", 1);
            byte[] svg = new RrdGraph(gdef, new SVGImageWorker(0, 0, false, false, "dark"))
                    .getRrdGraphInfo().getBytes();
            return read(new String(svg, StandardCharsets.UTF_8));
        } finally {
            db.close();
        }
    }

    /**
     * <p>Pick out what the value axis drew. Its labels are the texts made of digits and a
     * magnitude suffix; the time axis labels carry a colon and the legend and title carry
     * words. Grid lines are the horizontal lines drawn with the theme's grid opacity.
     *
     * @param svg the rendered SVG text to scan
     * @return the labels, their rows and the grid lines
     */
    private static Rendered read(String svg) {
        List<String> labels = new ArrayList<>();
        List<Integer> rows = new ArrayList<>();
        int at = 0;
        while ((at = svg.indexOf("<text", at)) >= 0) {
            int gt = svg.indexOf('>', at);
            int end = svg.indexOf("</text>", gt);
            if (end < 0) {
                break;
            }
            String body = svg.substring(gt + 1, end).replaceAll("<[^>]*>", "").trim();
            if (body.matches("\\d+(\\.\\d+)?\\s?[KMGkmg]?")) {
                labels.add(body);
                rows.add(rowOf(svg.substring(at, gt)));
            }
            at = end;
        }
        int gridLines = 0;
        for (String line : svg.split("<line ")) {
            if (line.contains("stroke-opacity") && line.contains("y1=")) {
                String y1 = attribute(line, "y1");
                if (y1 != null && y1.equals(attribute(line, "y2"))) {
                    gridLines++;
                }
            }
        }
        int minGap = 0;
        for (int i = 1; i < rows.size(); i++) {
            int gap = Math.abs(rows.get(i) - rows.get(i - 1));
            if (minGap == 0 || gap < minGap) {
                minGap = gap;
            }
        }
        return new Rendered(labels, gridLines, minGap);
    }

    /**
     * <p>The y attribute of an opening tag.
     *
     * @param tag the tag text, without the leading &lt;
     * @return the row, or 0 when the tag carries none
     */
    private static int rowOf(String tag) {
        String y = attribute(tag, "y");
        return y == null ? 0 : Integer.parseInt(y);
    }

    /**
     * <p>Reads one quoted attribute out of a tag.
     *
     * @param tag the tag text to search
     * @param name the attribute name
     * @return its value, or null when the attribute is absent
     */
    private static String attribute(String tag, String name) {
        int gt = tag.indexOf('>');
        String head = gt < 0 ? tag : tag.substring(0, gt);
        int at = head.indexOf(name + "=\"");
        if (at < 0) {
            return null;
        }
        int start = at + name.length() + 2;
        int end = head.indexOf('"', start);
        return end < 0 ? null : head.substring(start, end);
    }
}
