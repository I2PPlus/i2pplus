package org.rrd4j.graph;

import java.awt.*;
import org.rrd4j.core.Util;

/**
 * <p>
 * Represents MRTG-style value axis (y-axis) in RRD graphs. Provides MRTG-compatible axis formatting
 * with quadrant-based scaling.
 */
class ValueAxisMrtg extends Axis {
    /** <p>Colours and fonts for the rendered graph. */
    private final ImageParameters im;
    /** <p>Where the drawing happens. */
    private final ImageWorker worker;
    /** <p>The graph definition being drawn. */
    private final RrdGraphDef gdef;

    /**
     * <p>Sets up the axis from a graph already rendered by the image worker.
     *
     * @param rrdGraph the graph whose image and definition set up this axis
     * @param worker the image worker painting the graph
     */
    ValueAxisMrtg(RrdGraph rrdGraph, ImageWorker worker) {
        this.im = rrdGraph.im;
        this.gdef = rrdGraph.gdef;
        this.worker = worker;
    }

    /**
     * <p>Sets up the axis from a graph still being built by the generator.
     *
     * @param generator the generator whose image, definition and worker set up this axis
     */
    ValueAxisMrtg(RrdGraphGenerator generator) {
        this.im = generator.im;
        this.gdef = generator.gdef;
        this.worker = generator.worker;
    }
    /**
     * <p>True if axis labels were drawn.
     * @return true if labels were drawn, false for a NaN range
     */
    boolean draw() {
        Font font = gdef.getFont(FONTTAG_AXIS);
        Paint mGridColor = gdef.getColor(ElementsNames.mgrid);
        Paint fontColor = gdef.getColor(ElementsNames.font);
        int labelOffset = (int) (worker.getFontAscent(font) / 2);

        if (Double.isNaN((im.maxval - im.minval) / im.magfact)) {
            return false;
        }

        int xLeft = im.xorigin;
        int xRight = im.xorigin + im.xsize;
        String labfmt;
        if (im.scaledstep / im.magfact * Math.max(Math.abs(im.quadrant), Math.abs(4 - im.quadrant))
                <= 1.0) {
            labfmt = "%5.2f";
        } else {
            double scaledStepRatio = im.scaledstep / im.magfact;
            labfmt =
                    Util.sprintf(
                            gdef.locale,
                            "%%4.%df",
                            1
                                    - ((scaledStepRatio > 10.0
                                                    || Math.abs(
                                                                    Math.ceil(scaledStepRatio)
                                                                            - scaledStepRatio)
                                                            < 1e-10)
                                            ? 1
                                            : 0));
        }
        if (im.symbol != ' ' || gdef.unit != null) {
            labfmt += " ";
        }
        if (im.symbol != ' ') {
            labfmt += Character.toString(im.symbol);
        }
        if (gdef.unit != null) {
            labfmt += gdef.unit;
        }
        // Grid lines stay at the quarters on every graph, so two graphs of different
        // heights still read the same way across. Only the printed values scale: MRTG
        // prints one at every quarter whatever the height, so a short graph stacks five
        // of them over a few tens of pixels - the console's 400x100 image has a plot
        // area barely 45px tall and still printed 0 200 400 600 800.
        int spacing = labelSpacingPx(worker.getFontHeight(font));
        boolean topOnly = onlyTopValueLabel(im.ysize, spacing);
        for (int i = 0; i <= 4; i++) {
            int y = im.yorigin - im.ysize * i / 4;
            if (y >= im.yorigin - im.ysize && y <= im.yorigin) {
                // The top value is always printed; the ones below it only when the
                // plot is tall enough to hold them apart.
                if (i == 4 || !topOnly) {
                    String graph_label =
                            Util.sprintf(
                                    gdef.locale,
                                    labfmt,
                                    im.scaledstep / im.magfact * (i - im.quadrant));
                    int length = (int) (worker.getStringWidth(graph_label, font));
                    worker.drawString(
                            graph_label,
                            xLeft - length - PADDING_VLABEL,
                            y + labelOffset,
                            font,
                            fontColor);
                }
                if (gdef.drawTicks()) {
                    worker.drawLine(xLeft - 2, y, xLeft + 2, y, mGridColor, gdef.tickStroke);
                    worker.drawLine(xRight - 2, y, xRight + 2, y, mGridColor, gdef.tickStroke);
                }
                worker.drawLine(xLeft, y, xRight, y, mGridColor, gdef.gridStroke);
            }
        }
        return true;
    }
}
