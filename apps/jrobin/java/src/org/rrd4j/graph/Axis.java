package org.rrd4j.graph;

/**
 * <p>Abstract base class for graph axes in RRD graphs. Provides common functionality for time and
 * value axes. All axis implementations must implement the {@link #draw()} method to render the axis.
 */
public abstract class Axis implements RrdGraphConstants {

    /**
     * <p>Constructs an Axis.
     */
    protected Axis() {}

    /**
     * <p>Draws the axis on the graph.
     *
     * @return true if the axis was successfully drawn, false otherwise
     */
    abstract boolean draw();

    /**
     * <p>The least vertical room two printed value labels may share a plot with.
     * <p>A label needs its own text height plus a gap of the same height before two
     * of them read as separate rows rather than one blurred band, which is the same
     * spacing rule the value axis already uses to choose its label factor.
     *
     * @param fontHeight height of the axis font, as the renderer measures it
     * @return the minimum distance in pixels between the rows of adjacent labels
     * @since 0.9.72+
     */
    static int labelSpacingPx(double fontHeight) {
        return fontHeight <= 0 ? 0 : (int) Math.ceil(2 * fontHeight);
    }

    /**
     * <p>Whether a plot is too short to carry a scale at all, in which case its value
     * axis prints the top value alone.
     * <p>Two labels tell a reader nothing about the scale - there is no interval to
     * read between them - so a plot that cannot hold three at the spacing above is
     * better served by one honest number at the top than by a stack of overlapping
     * ones. The console's graphs page draws each graph 296x60, a plot about 53px
     * tall, and printed {@code 200 400 600 800} in rows 14px apart.
     * <p>Pure, so the threshold can be pinned without rendering a graph.
     *
     * @param plotHeightPx height of the plot area in pixels
     * @param spacingPx the spacing from {@link #labelSpacingPx(double)}
     * @return true to print only the topmost value label
     * @since 0.9.72+
     */
    static boolean onlyTopValueLabel(int plotHeightPx, int spacingPx) {
        return spacingPx > 0 && (long) plotHeightPx < 3L * spacingPx;
    }
}
