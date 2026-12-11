package org.rrd4j.graph;

import java.awt.Font;
import java.awt.Paint;
import java.math.BigDecimal;
import java.math.MathContext;
import org.rrd4j.core.Util;

/**
 * <p>
 * Represents value axis (y-axis) in RRD graphs. Handles value-based grid lines, labels, and scaling
 * with automatic tick placement. Supports linear, logarithmic, and MRTG-style axis formatting.
 */
class ValueAxis extends Axis {
    /** <p>Names of the axes that can be labelled. */
    private static final YLabel[] ylabels = {
        new YLabel(0.1, 1, 2, 5, 10),
        new YLabel(0.2, 1, 5, 10, 20),
        new YLabel(0.5, 1, 2, 4, 10),
        new YLabel(1.0, 1, 2, 5, 10),
        new YLabel(2.0, 1, 5, 10, 20),
        new YLabel(5.0, 1, 2, 4, 10),
        new YLabel(10.0, 1, 2, 5, 10),
        new YLabel(20.0, 1, 5, 10, 20),
        new YLabel(50.0, 1, 2, 4, 10),
        new YLabel(100.0, 1, 2, 5, 10),
        new YLabel(200.0, 1, 5, 10, 20),
        new YLabel(500.0, 1, 2, 4, 10),
        new YLabel(1000.0, 1, 2, 5, 10),
        new YLabel(2000.0, 1, 5, 10, 20),
        new YLabel(5000.0, 1, 2, 4, 10),
        new YLabel(10000.0, 1, 2, 5, 10),
        new YLabel(20000.0, 1, 5, 10, 20),
        new YLabel(50000.0, 1, 2, 4, 10),
        new YLabel(100000.0, 1, 2, 5, 10),
        new YLabel(0.0, 0, 0, 0, 0)
    };
    /** <p>Where the axis is drawn. */
    private final ImageParameters im;
    /** <p>The worker drawing the graph. */
    private final ImageWorker worker;
    /** <p>The graph being drawn. */
    private final RrdGraphDef gdef;
    /** <p>Maps data values to pixels. */
    private final Mapper mapper;

    /**
     * <p>Used for tests
     *
     * @param rrdGraph the graph whose image and definition set up this axis
     * @param worker the image worker painting the graph
     */
    ValueAxis(RrdGraph rrdGraph, ImageWorker worker) {
        this.im = rrdGraph.im;
        this.gdef = rrdGraph.gdef;
        this.worker = worker;
        this.mapper = new Mapper(this.gdef, this.im);
    }

    /**
     * <p>Create a value axis for the given generator's graph.
     *
     * @param generator the generator whose definition and image parameters to use
     */
    ValueAxis(RrdGraphGenerator generator) {
        this.im = generator.im;
        this.gdef = generator.gdef;
        this.worker = generator.worker;
        this.mapper = generator.mapper;
    }
    /**
     * <p>True if axis labels were drawn.
     * @return true if labels were drawn, false for a NaN range
     */
    boolean draw() {
        Font font = gdef.getFont(FONTTAG_AXIS);
        Paint gridColor = gdef.getColor(ElementsNames.grid);
        Paint mGridColor = gdef.getColor(ElementsNames.mgrid);
        Paint fontColor = gdef.getColor(ElementsNames.font);
        int labelOffset = (int) (worker.getFontAscent(font) / 2);
        int labfact;
        double range = im.maxval - im.minval;
        double scaledrange = range / im.magfact;
        double gridstep;
        if (Double.isNaN(scaledrange)) {
            return false;
        }
        String labfmt = null;
        if (Double.isNaN(im.ygridstep)) {
            if (gdef.altYGrid) {
                /* find the value with max number of digits. Get number of digits */
                int decimals =
                        (int)
                                Math.ceil(
                                        Math.log10(
                                                Math.max(
                                                        Math.abs(im.maxval), Math.abs(im.minval))));
                if (decimals <= 0) /* everything is small. make place for zero */ {
                    decimals = 1;
                }
                int fractionals = (int) Math.floor(Math.log10(range));
                if (fractionals < 99999999) {
                    labfmt =
                            Util.sprintf(
                                    gdef.locale,
                                    "%%%d.%df",
                                    decimals - fractionals + 1,
                                    -fractionals + 1);
                }
                gridstep = Math.pow(10, fractionals);
                if (gridstep == 0) /* range is one -> 0.1 is reasonable scale */ {
                    gridstep = 0.1;
                }
                /* should have at least 5 lines but no more then 15 */
                if (range / gridstep < 5) {
                    gridstep /= 10;
                }
                if (range / gridstep > 15) {
                    gridstep *= 10;
                }
                if (range / gridstep > 5) {
                    labfact = 1;
                    if (range / gridstep > 8) {
                        labfact = 2;
                    }
                } else {
                    gridstep /= 5;
                    labfact = 5;
                }
            } else {
                // Start looking for a minimum of 3 labels, but settle for 2 or 1 if need be
                int minimumLabelCount = 3;
                YLabel selectedYLabel = null;
                while (selectedYLabel == null) {
                    selectedYLabel = findYLabel(minimumLabelCount);
                    minimumLabelCount--;
                }
                gridstep = selectedYLabel.grid * im.magfact;
                labfact = findLabelFactor(selectedYLabel);
                if (labfact == -1) {
                    // as a fallback, use the largest label factor of the selected label
                    labfact = selectedYLabel.labelFacts[3];
                }
                int pixelsPerGridline = getPixelsPerGridline(selectedYLabel);
                int fontHeight = (int) Math.ceil(worker.getFontHeight(font));
                labfact = keepTwoLabels(labfact, selectedYLabel.labelFacts, im.minval, im.maxval,
                                        gridstep, pixelsPerGridline, fontHeight);
            }
        } else {
            gridstep = im.ygridstep;
            labfact = im.ylabfact;
        }
        int x0 = im.xorigin, x1 = x0 + im.xsize;
        int sgrid = (int) (im.minval / gridstep - 1);
        int egrid = (int) (im.maxval / gridstep + 1);
        double scaledstep = gridstep / im.magfact;
        boolean fractional = isFractional(scaledstep, labfact);
        // Pass 1: draw all grid lines (minor and major)
        drawGridLines(sgrid, egrid, gridstep, x0, x1, gridColor, mGridColor, labfact);
        // Pass 2: draw all labels (major positions only)
        drawLabels(sgrid, egrid, gridstep, x0, scaledstep, fractional, labfact, font, fontColor,
                labelOffset);
        return true;
    }

    /**
     * <p>Draws all grid lines for the value axis. Minor grid lines use the grid color; major grid
     * lines use the mgrid color. Separated from label drawing to produce consecutive SVG elements
     * with identical stroke/paint, enabling tighter SVG grouping.
     *
     * @param sgrid index of the first grid line to consider, one below the minimum value
     * @param egrid index of the last grid line to consider, one above the maximum value
     * @param gridstep distance in graph values between adjacent grid lines
     * @param x0 left pixel of the line
     * @param x1 right pixel of the line
     * @param gridColor paint used for the minor grid lines
     * @param mGridColor paint used for the major grid lines
     * @param labfact every labfact-th grid line counts as major, so 1 makes all of them major
     */
    private void drawGridLines(int sgrid, int egrid, double gridstep, int x0, int x1,
            Paint gridColor, Paint mGridColor, int labfact) {
        for (int i = sgrid; i <= egrid; i++) {
            int y = mapper.ytr(gridstep * i);
            if (y >= im.yorigin - im.ysize && y <= im.yorigin) {
                if (i % labfact == 0) {
                    worker.drawLine(x0, y, x1, y, mGridColor, gdef.majorGridStroke);
                } else if (!(gdef.noMinorGrid)) {
                    worker.drawLine(x0, y, x1, y, gridColor, gdef.gridStroke);
                }
            }
        }
    }

    /**
     * <p>Draws all labels for the value axis at major grid positions.
     *
     * @param sgrid index of the first grid position to consider, one below the minimum value
     * @param egrid index of the last grid position to consider, one above the maximum value
     * @param gridstep distance in graph values between adjacent grid lines, used to find the pixel
     *                 row of each position
     * @param x0 left pixel of the plot, the label is drawn to end this far in from it
     * @param scaledstep gridstep divided by the magnitude factor, the value printed per label
     * @param fractional true to print one decimal place in the label, false to print whole numbers
     * @param labfact only positions divisible by this get a label
     * @param font font used to draw and measure the label text
     * @param fontColor paint used for the label text
     * @param labelOffset pixels added to the grid line's row to place the label's baseline
     */
    private void drawLabels(int sgrid, int egrid, double gridstep, int x0, double scaledstep,
            boolean fractional, int labfact, Font font, Paint fontColor, int labelOffset) {
        // The grid step is chosen for the value range, so the spacing between printed
        // values depends on the range, not on how tall the plot is: a short plot ends up
        // with rows of text almost touching. The console's graphs page draws each graph
        // 296x60, a plot about 53px tall, and printed 200 400 600 800 in rows 14px apart.
        // Grid lines are left exactly as they are, so graphs of different heights still
        // read the same way across, and only the printed values thin out with height.
        int spacing = labelSpacingPx(worker.getFontHeight(font));
        boolean topOnly = onlyTopValueLabel(im.ysize, spacing);
        boolean printed = false;
        int lastY = 0;
        // Walked from the highest value down, so the walk visits the plot from its top
        // edge to its bottom edge and the topmost label is always the one kept.
        for (int i = egrid; i >= sgrid; i--) {
            int y = mapper.ytr(gridstep * i);
            if (y >= im.yorigin - im.ysize && y <= im.yorigin) {
                if (i % labfact == 0 && (!printed || (!topOnly && y - lastY >= spacing))) {
                    String graph_label;
                    if (i == 0 || im.symbol == ' ') {
                        if (fractional) {
                            graph_label = Util.sprintf(gdef.locale, "%4.1f", scaledstep * i);
                        } else {
                            graph_label = Util.sprintf(gdef.locale, "%4.0f", scaledstep * i);
                        }
                    } else {
                        if (im.symbol == 'm') {
                            // I2P show 0.xxx instead of xxx m
                            graph_label = Util.sprintf(gdef.locale, "%.3f", scaledstep * i / 1000);
                        } else if (fractional) {
                            graph_label =
                                    Util.sprintf(gdef.locale, "%4.1f%c", scaledstep * i, im.symbol);
                        } else {
                            graph_label =
                                    Util.sprintf(gdef.locale, "%4.0f%c", scaledstep * i, im.symbol);
                        }
                    }

                    int length = (int) (worker.getStringWidth(graph_label, font));
                    worker.drawString(
                            graph_label,
                            x0 - length - PADDING_VLABEL,
                            y + labelOffset,
                            font,
                            fontColor);
                    printed = true;
                    lastY = y;
                }
            }
        }
    }

    /**
     * <p>Finds an acceptable YLabel object for the current graph If the graph covers positive and
     * negative on the y-axis, then desiredMinimumLabelCount is checked as well, to ensure the
     * chosen YLabel definition will result in the required number of labels
     *
     * <p>If none of the built-in definitions is acceptable, one is generated from the range.
     *
     * @param desiredMinimumLabelCount the label count the axis must exceed, only checked when the
     *                                 graph spans both positive and negative values
     * @return the first definition with more than five pixels per gridline and enough labels, or a
     *         generated power-of-ten definition when none of the built-in ones qualifies
     */
    private YLabel findYLabel(int desiredMinimumLabelCount) {
        double scaledrange = this.getScaledRange();
        int labelFactor;
        // Check each YLabel definition to see if it's acceptable
        for (int i = 0; ylabels[i].grid > 0; i++) {
            YLabel thisYLabel = ylabels[i];
            // First cut is whether this gridstep would give enough space per gridline
            if (this.getPixelsPerGridline(thisYLabel) > 5) {
                // Yep; now we might have to check the number of labels
                if (im.minval < 0.0 && im.maxval > 0.0) {
                    // The graph covers positive and negative values, so we need the
                    // desiredMinimumLabelCount number of labels, which is going to
                    // usually be 3, then maybe 2, then only as a last resort, 1.
                    // So, we need to find out what the label factor would be
                    // if we chose this ylab definition
                    labelFactor = findLabelFactor(thisYLabel);
                    if (labelFactor == -1) {
                        // Default to too many to satisfy the label count test, unless we're looking
                        // for just 1
                        // in which case be sure to satisfy the label count test
                        labelFactor =
                                desiredMinimumLabelCount == 1 ? 1 : desiredMinimumLabelCount + 1;
                    }
                    // Adding one?  Think fenceposts (need one more than just dividing length by
                    // space between)
                    int labelCount = ((int) (scaledrange / thisYLabel.grid) / labelFactor) + 1;
                    if (labelCount > desiredMinimumLabelCount) {
                        return thisYLabel; // Enough pixels, *and* enough labels
                    }

                } else {
                    // Only positive or negative on the graph y-axis.  No need to care about the
                    // label count.
                    return thisYLabel;
                }
            }
        }

        double val = 1;
        while (val < scaledrange) {
            val = val * 10;
        }
        return new YLabel(val / 10, 1, 2, 5, 10);
    }

    /**
     * <p>Find the smallest labelFactor acceptable (can fit labels) for the given YLab definition
     * Returns the label factor if one is ok, otherwise returns -1 if none are acceptable
     *
     * @param thisYLabel the definition whose four label factors are tried in order
     * @return the first label factor that leaves at least two lines of text between grid lines,
     *         or -1 when none of the four fits
     */
    private int findLabelFactor(YLabel thisYLabel) {
        int pixel = this.getPixelsPerGridline(thisYLabel);
        int fontHeight = (int) Math.ceil(worker.getFontHeight(gdef.getFont(FONTTAG_AXIS)));
        for (int j = 0; j < 4; j++) {
            if (pixel * thisYLabel.labelFacts[j] >= 2 * fontHeight) {
                return thisYLabel.labelFacts[j];
            }
        }
        return -1;
    }

    /**
     * <p>Reduce the label factor when it would leave the value axis with a single label.
     *
     * <p>The factor is picked so that labels cannot overlap, which on a short graph pushes it
     * to the largest factor the definition offers. Labels sit on multiples of the grid step
     * counted from zero, and the console raises the axis floor whenever a series lives in a
     * band away from zero, so the low multiples fall outside the window and a large factor
     * can leave exactly one label inside it - the reader then sees one number and cannot read
     * the scale of the graph at all.
     * <p>Of the factors smaller than the chosen one, the largest that still puts two labels
     * in the window is returned, and only if it leaves a line of text between adjacent
     * labels: factors grow sparser as they grow, and printing labels on top of each other is
     * worse than the single label it replaces.
     * <p>Pure, so the decision can be unit tested without an RRD or a renderer.
     *
     * @param chosen the factor the spacing rule settled on
     * @param labelFacts the factors the selected definition offers, in ascending order
     * @param minval the axis minimum, in graph values
     * @param maxval the axis maximum, in graph values
     * @param gridstep distance between grid lines, in graph values
     * @param pixelsPerGridline pixels between two grid lines under the selected definition
     * @param fontHeight height of the axis font, in pixels
     * @return a factor putting two or more labels in the window when one exists, otherwise
     *         {@code chosen}, unchanged
     * @since 0.9.72+
     */
    static int keepTwoLabels(int chosen, int[] labelFacts, double minval, double maxval,
            double gridstep, int pixelsPerGridline, int fontHeight) {
        if (labelFacts == null || countLabels(minval, maxval, gridstep, chosen) >= 2) {
            return chosen;
        }
        // The factors are ascending and the labels they draw only get sparser as the factor
        // grows, so scanning down from the largest and taking the first that reaches two
        // labels gives the loosest spacing that still fixes the axis.
        for (int i = labelFacts.length - 1; i >= 0; i--) {
            int fact = labelFacts[i];
            if (fact >= chosen || pixelsPerGridline * fact < fontHeight) {
                continue;
            }
            if (countLabels(minval, maxval, gridstep, fact) >= 2) {
                return fact;
            }
        }
        return chosen;
    }

    /**
     * <p>Count the grid positions inside the window that would carry a label.
     *
     * <p>Arithmetic rather than a walk: a fine grid step across a wide window is millions of
     * positions, and the count is only ever used as a threshold.
     *
     * @param minval the axis minimum, in graph values
     * @param maxval the axis maximum, in graph values
     * @param gridstep distance between grid lines, in graph values
     * @param labfact only positions whose index divides by this carry a label
     * @return how many labels fall inside the window, zero for a degenerate window or step
     * @since 0.9.72+
     */
    static int countLabels(double minval, double maxval, double gridstep, int labfact) {
        if (!(gridstep > 0) || labfact <= 0 || !(maxval >= minval)) {
            return 0;
        }
        long first = (long) Math.ceil(minval / gridstep);
        long last = (long) Math.floor(maxval / gridstep);
        // ceil(first / labfact) and floor(last / labfact), both rounding away from the window
        // rather than towards zero, so a window straddling zero counts position 0 once
        long lo = -Math.floorDiv(-first, labfact);
        long hi = Math.floorDiv(last, labfact);
        return hi >= lo ? (int) Math.min(hi - lo + 1, Integer.MAX_VALUE) : 0;
    }

    /**
     * <p>Finds the number of pixels per gridline that the given YLabel definition will result in
     *
     * @param thisYLabel the definition whose grid step is measured against the graph height
     * @return the whole pixels between two grid lines, rounded down, zero if the grid is finer
     *         than one pixel
     */
    private int getPixelsPerGridline(YLabel thisYLabel) {
        double scaledrange = this.getScaledRange();
        return (int) (im.ysize / (scaledrange / thisYLabel.grid));
    }

    /**
     * <p>The axis range in scaled units.
     * @return maxval minus minval, divided by the magnitude factor
     */
    private double getScaledRange() {
        double range = im.maxval - im.minval;
        return range / im.magfact;
    }

    /**
     * <p>Returns true if some or all labels have fractional part (other than zero).
     *
     * @param scaledstep the label step in scaled units, never fractional when it is 1 or more
     * @param labfact the number of grid steps between two printed labels
     * @return true when scaledstep times labfact is not a whole number, so the labels need a
     *         decimal place
     */
    private static boolean isFractional(double scaledstep, int labfact) {
        if (scaledstep >= 1) {
            return false;
        }
        BigDecimal bd =
                BigDecimal.valueOf(scaledstep)
                        .multiply(BigDecimal.valueOf(labfact), MathContext.DECIMAL32);
        return !(bd.signum() == 0 || bd.scale() <= 0 || bd.stripTrailingZeros().scale() <= 0);
    }

    /**
     * <p>
     * Configuration for Y-axis labels and grid spacing. Defines grid step values and label factors
     * for axis formatting.
     */
    static class YLabel {
        /** <p>The grid step */
        final double grid;
        /** <p>The label factors */
        final int[] labelFacts;

        /**
         * <p>Create a y-axis label placement.
         *
         * @param grid the value of the gridline this label sits on
         * @param lfac1 label factor for the first label row
         * @param lfac2 label factor for the second label row
         * @param lfac3 label factor for the third label row
         * @param lfac4 label factor for the fourth label row
         */
        YLabel(double grid, int lfac1, int lfac2, int lfac3, int lfac4) {
            this.grid = grid;
            labelFacts = new int[] {lfac1, lfac2, lfac3, lfac4};
        }
    }
}
