package org.rrd4j.graph;

import java.awt.*;
import java.awt.geom.Point2D;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import org.rrd4j.core.Util;
import org.rrd4j.data.DataProcessor;

/**
 * <p>
 * Core graph generation engine for RRD graphs. Orchestrates entire graph creation process from data
 * processing to image rendering. Handles data fetching, scaling, layout, and all rendering
 * operations.
 */
class RrdGraphGenerator {

    /**
     * <p>Width the axis container lines are drawn with, chosen so the SVG post-processor
     * tags them {@code class="axis"}. Not the width the user sees: the theme's
     * {@code .axis} rule sets that.
     *
     * @since 0.9.71
     */
    static final float AXIS_STROKE_WIDTH = 5f;

    /** <p>Axis bounds chosen when the data gives no good one. */
    private static final double[] SENSIBLE_VALUES = {
        1000.0, 900.0, 800.0, 750.0, 700.0, 600.0, 500.0, 400.0, 300.0, 250.0, 200.0, 125.0, 100.0,
        90.0, 80.0, 75.0, 70.0, 60.0, 50.0, 40.0, 30.0, 25.0, 20.0, 10.0, 9.0, 8.0, 7.0, 6.0, 5.0,
        4.0, 3.5, 3.0, 2.5, 2.0, 1.8, 1.5, 1.2, 1.0, 0.8, 0.7, 0.6, 0.5, 0.4, 0.3, 0.2, 0.1, 0.0, -1
    };
    /** <p>Index of the base unit in the symbol table. */
    private static final int SYMBOLS_CENTER = 8;
    /** <p>Unit symbols, ordered by magnitude. */
    private static final char[] SYMBOLS = {
        'y', 'z', 'a', 'f', 'p', 'n', 'µ', 'm', ' ', 'K', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y'
    };
    /** <p>The graph definition this generator renders. */
    final RrdGraphDef gdef;
    /** <p>The worker that runs and caches the rendering. */
    final ImageWorker worker;
    /** <p>The processor that reads source data and applies consolidation. */
    private final DataProcessor dproc;
    /** <p>The rule set that maps data sources to graph lines and areas. */
    Mapper mapper;
    /** <p>Metadata about the graph, such as its value range and time bounds. */
    final RrdGraphInfo info = new RrdGraphInfo();
    /** <p>Cache key identifying this definition's settings. */
    private final String signature;
    /** <p>The dimensions and text layout of the rendered image. */
    final ImageParameters im;

    /**
     * <p>Create a generator for one graph definition.
     *
     * @param gdef the definition describing what to plot
     * @param worker the worker that runs and caches the rendering
     * @param dproc the processor supplying consolidated data
     */
    RrdGraphGenerator(RrdGraphDef gdef, ImageWorker worker, DataProcessor dproc) {
        this.gdef = gdef;
        this.worker = worker;
        this.dproc = dproc;
        signature = gdef.getSignature();
        im = new ImageParameters();
    }
    /**
     * <p>Create graph
     * @throws IOException if the source RRD cannot be read while fetching data
     *                     or the rendered image cannot be written out
     */

    void createGraph() throws IOException {
        boolean lazy = lazyCheck();
        if (!lazy || gdef.printStatementCount() != 0) {
            fetchData();
            resolveTextElements();
            if (gdef.shouldPlot() && !lazy) {
                initializeLimits();
                calculatePlotValues();
                findMinMaxValues();
                identifySiUnit();
                expandValueRange();
                removeOutOfRangeRules();
                removeOutOfRangeSpans();
                mapper = new Mapper(gdef, im);
                placeLegends();
                createImageWorker();
                drawBackground();
                drawData();
                drawGrid();
                drawAxis();
                drawText();
                drawLegend();
                drawRulesAndSpans();
                gator();
                drawOverlay();
                saveImage();
            }
        }
        collectInfo();
    }
    /**
     * <p>Collect info
     */

    private void collectInfo() {
        info.filename = gdef.filename;
        info.width = im.xgif;
        info.height = im.ygif;
        for (CommentText comment : gdef.comments) {
            if (comment instanceof PrintText) {
                PrintText pt = (PrintText) comment;
                if (pt.isPrint()) {
                    info.addPrintLine(pt.resolvedText);
                }
            }
        }
        if (gdef.imageInfo != null) {
            info.imgInfo =
                    Util.sprintf(gdef.locale, gdef.imageInfo, gdef.filename, im.xgif, im.ygif);
        }
    }
    /**
     * <p>Save image
     *
     * @throws IOException if the image file cannot be written
     */

    private void saveImage() throws IOException {
        if (!RrdGraphConstants.IN_MEMORY_IMAGE.equals(gdef.filename)) {
            Path imgpath = Paths.get(gdef.filename);
            worker.saveImage(gdef.filename);
            info.bytesSource =
                    () -> {
                        try {
                            return Files.readAllBytes(imgpath);
                        } catch (IOException e) {
                            throw new IllegalStateException("Unable to read image bytes", e);
                        }
                    };
            info.bytesCount =
                    () -> {
                        try {
                            return (int) Files.size(imgpath);
                        } catch (IOException e) {
                            throw new IllegalStateException("Unable to read image informations", e);
                        }
                    };
        } else {
            byte[] content = worker.getImageBytes();
            info.bytesSource = () -> Arrays.copyOf(content, content.length);
            info.bytesCount = () -> content.length;
        }
    }
    /**
     * <p>Draw overlay
     *
     * @throws IOException if the overlay image file cannot be read
     */

    private void drawOverlay() throws IOException {
        if (gdef.overlayImage != null) {
            worker.loadImage(gdef.overlayImage, 0, 0, im.xgif, im.ygif);
        }
    }
    /**
     * <p>Draws the vertical graph signature along the left edge.
     */

    private void gator() {
        if (!gdef.onlyGraph && gdef.showSignature) {
            worker.setTextAntiAliasing(gdef.textAntiAliasing);
            Font font = gdef.getFont(RrdGraphConstants.FONTTAG_WATERMARK);
            int x = (int) (im.xgif - 2 - worker.getFontAscent(font));
            int y = 4;
            worker.transform(x, y, Math.PI / 2);
            worker.drawString(signature, 0, 0, font, Color.LIGHT_GRAY);
            worker.reset();
            worker.setTextAntiAliasing(false);
        }
    }
    /**
     * <p>Counts the independently plotted series in a graph, which decides whether the lines
     * are drawn solid or dotted.
     *
     * <p>Counts {@link Line} and {@link Area} together. An area counts because it is drawn
     * with an outline, so a graph made of a filled total plus a subset line has two lines
     * on it and the subset must be dotted to match. {@link Stack} stays excluded: a stack is
     * one quantity split into bands, not several series.
     *
     * @param plotElements the graph's plot elements, may be null
     * @return number of plotted series, zero for an empty or null list
     * @since 0.9.71
     */
    static int countPlottedSeries(java.util.List<PlotElement> plotElements) {
        if (plotElements == null) {return 0;}
        int count = 0;
        for (PlotElement plotElement : plotElements) {
            if (plotElement instanceof Line || plotElement instanceof Area) {count++;}
        }
        return count;
    }

    /**
     * <p>Draw rules and spans
     */

    private void drawRulesAndSpans() {
        boolean found = false;
        for (PlotElement pe : gdef.plotElements) {
            if (pe instanceof HRule) {
                HRule hr = (HRule) pe;
                if (hr.value >= im.minval && hr.value <= im.maxval) {
                    int y = mapper.ytr(hr.value);
                    if (!found) {
                        worker.clip(
                                im.xorigin + 1,
                                im.yorigin - gdef.height - 1,
                                gdef.width - 1,
                                gdef.height + 2);
                        found = true;
                    }
                    worker.drawLine(im.xorigin, y, im.xorigin + im.xsize, y, hr.color, hr.stroke);
                }
            } else if (pe instanceof VRule) {
                VRule vr = (VRule) pe;
                if (vr.timestamp >= im.start && vr.timestamp <= im.end) {
                    int x = mapper.xtr(vr.timestamp);
                    if (!found) {
                        worker.clip(
                                im.xorigin + 1,
                                im.yorigin - gdef.height - 1,
                                gdef.width - 1,
                                gdef.height + 2);
                        found = true;
                    }
                    worker.drawLine(x, im.yorigin, x, im.yorigin - im.ysize, vr.color, vr.stroke);
                }
            } else if (pe instanceof HSpan) {
                HSpan hr = (HSpan) pe;
                int ys = mapper.ytr(hr.start);
                int ye = mapper.ytr(hr.end);
                int height = ys - ye;
                if (!found) {
                    worker.clip(
                            im.xorigin + 1,
                            im.yorigin - gdef.height - 1,
                            gdef.width - 1,
                            gdef.height + 2);
                    found = true;
                }
                worker.fillRect(im.xorigin, ys - height, im.xsize, height, hr.color);
            } else if (pe instanceof VSpan) {
                VSpan vr = (VSpan) pe;
                int xs = mapper.xtr(vr.start);
                int xe = mapper.xtr(vr.end);
                if (!found) {
                    worker.clip(
                            im.xorigin + 1,
                            im.yorigin - gdef.height - 1,
                            gdef.width - 1,
                            gdef.height + 2);
                    found = true;
                }
                worker.fillRect(xs, im.yorigin - im.ysize, xe - xs, im.ysize, vr.color);
            }
        }
        if (found) worker.reset();
    }
    /**
     * <p>Draw text
     */

    private void drawText() {
        if (!gdef.onlyGraph) {
            worker.setTextAntiAliasing(gdef.textAntiAliasing);
            if (gdef.title != null) {
                // I2P truncate on the right only
                int x =
                        Math.max(
                                2,
                                im.xgif / 2
                                        - (int)
                                                (worker.getStringWidth(
                                                                gdef.title,
                                                                gdef.getFont(
                                                                        RrdGraphConstants
                                                                                .FONTTAG_TITLE))
                                                        / 2));
                // I2P a little less padding on top and more on the bottom
                int y =
                        RrdGraphConstants.PADDING_TOP * 2 / 3
                                + (int)
                                        worker.getFontAscent(
                                                gdef.getFont(RrdGraphConstants.FONTTAG_TITLE));
                worker.drawString(
                        gdef.title,
                        x,
                        y,
                        gdef.getFont(RrdGraphConstants.FONTTAG_TITLE),
                        gdef.getColor(ElementsNames.font));
            }
            if (gdef.verticalLabel != null) {
                int y =
                        im.yorigin
                                - im.ysize / 2
                                + (int)
                                                worker.getStringWidth(
                                                        gdef.verticalLabel,
                                                        gdef.getFont(
                                                                RrdGraphConstants.FONTTAG_UNIT))
                                        / 2;
                int ascent =
                        (int) worker.getFontAscent(gdef.getFont(RrdGraphConstants.FONTTAG_UNIT));
                worker.transform(RrdGraphConstants.PADDING_LEFT, y, -Math.PI / 2);
                worker.drawString(
                        gdef.verticalLabel,
                        0,
                        ascent,
                        gdef.getFont(RrdGraphConstants.FONTTAG_UNIT),
                        gdef.getColor(ElementsNames.font));
                worker.reset();
            }
            worker.setTextAntiAliasing(false);
        }
    }
    /**
     * <p>Draw grid
     */

    private void drawGrid() {
        if (!gdef.onlyGraph) {
            worker.setTextAntiAliasing(gdef.textAntiAliasing);
            Paint shade1 = gdef.getColor(ElementsNames.shadea);
            Paint shade2 = gdef.getColor(ElementsNames.shadeb);
            Stroke borderStroke = new BasicStroke(1);
            worker.drawLine(0, 0, im.xgif - 1, 0, shade1, borderStroke);
            worker.drawLine(1, 1, im.xgif - 2, 1, shade1, borderStroke);
            worker.drawLine(0, 0, 0, im.ygif - 1, shade1, borderStroke);
            worker.drawLine(1, 1, 1, im.ygif - 2, shade1, borderStroke);
            worker.drawLine(im.xgif - 1, 0, im.xgif - 1, im.ygif - 1, shade2, borderStroke);
            worker.drawLine(0, im.ygif - 1, im.xgif - 1, im.ygif - 1, shade2, borderStroke);
            worker.drawLine(im.xgif - 2, 1, im.xgif - 2, im.ygif - 2, shade2, borderStroke);
            worker.drawLine(1, im.ygif - 2, im.xgif - 2, im.ygif - 2, shade2, borderStroke);
            if (gdef.drawXGrid) {
                new TimeAxis(this).draw();
            }
            if (gdef.drawYGrid) {
                boolean ok;
                if (gdef.altYMrtg) {
                    ok = new ValueAxisMrtg(this).draw();
                } else if (gdef.logarithmic) {
                    ok = new ValueAxisLogarithmic(this, worker, gdef.locale).draw();
                } else {
                    ok = new ValueAxis(this).draw();
                }
                if (!ok) {
                    String msg = "No Data Found";
                    worker.drawString(
                            msg,
                            im.xgif / 2
                                    - (int)
                                                    worker.getStringWidth(
                                                            msg,
                                                            gdef.getFont(
                                                                    RrdGraphConstants
                                                                            .FONTTAG_TITLE))
                                            / 2,
                            (2 * im.yorigin - im.ysize) / 2,
                            gdef.getFont(RrdGraphConstants.FONTTAG_TITLE),
                            gdef.getColor(ElementsNames.font));
                }
            }
            worker.setTextAntiAliasing(false);
        }
    }
    /**
     * <p>Build the vertical gradient that shades a series line by its value.
     *
     * <p>The gradient runs from the bottom of the plot area to the top, which is what makes it
     * read by value rather than by position: a point's height above the baseline is its
     * magnitude, so the paint at that height is the colour for that magnitude. Three or more
     * stops need {@link LinearGradientPaint}, the only one of the two gradient types that holds
     * an arbitrary number; either way the stops are spread evenly over the span.
     *
     * @param stops bottom-to-top colour stops, or null for a flat line
     * @return the gradient paint, or null when no shading was asked for
     */
    private Paint valueShadePaint(Color[] stops) {
        if (stops == null || stops.length < 2) {
            return null;
        }
        // im.yorigin is the baseline; the plot area is ysize tall above it. Either dimension
        // being zero or negative means there is no area to span, and a gradient across a
        // zero-length span is rejected outright, so the line is left flat rather than lost.
        double top = im.yorigin - im.ysize;
        double bottom = im.yorigin;
        if (im.ysize <= 0 || top >= bottom) {
            return null;
        }
        if (stops.length == 2) {
            return new GradientPaint(new Point2D.Double(0, top), stops[0],
                                     new Point2D.Double(0, bottom), stops[stops.length - 1]);
        }
        float[] fractions = new float[stops.length];
        for (int i = 0; i < fractions.length; i++) {
            fractions[i] = (float) i / (fractions.length - 1);
        }
        return new LinearGradientPaint(new Point2D.Double(0, top),
                                       new Point2D.Double(0, bottom), fractions, stops);
    }

    /**
     * <p>Draw data
     */

    private void drawData() {
        worker.setAntiAliasing(gdef.antiAliasing);
        worker.clip(im.xorigin, im.yorigin - gdef.height - 1, gdef.width, gdef.height + 2);
        double areaZero = mapper.ytr((im.minval > 0.0) ? im.minval : Math.min(im.maxval, 0.0));
        boolean smooth = gdef.smoothing;
        // The doubled xtr/ytr pair exists to force a staircase, which leaves every value change on
        // a zero-width edge. Smoothing needs one point per sample so transitions have room.
        double[] x = gdef.downsampler == null
                ? (smooth ? xtrDistinct(dproc.getTimestamps()) : xtr(dproc.getTimestamps()))
                : null;
        double[] lastY = null;
        // Counted once: it decides the stroke for every series, and walking the element
        // list again inside the loop would be quadratic in the number of series.
        int seriesCount = countPlottedSeries(gdef.plotElements);
        // Dot length and gap are themeable; an unstated or too-tight gap falls back to the
        // minimum that keeps the dots apart, computed per stroke width below.
        float dashLength = gdef.getSeriesDash();
        float dashGap = gdef.getSeriesDashGap();
        // draw line, area and stack
        for (PlotElement plotElement : gdef.plotElements) {
            if (plotElement instanceof SourcedPlotElement) {
                SourcedPlotElement source = (SourcedPlotElement) plotElement;
                double[] y;
                if (gdef.downsampler != null) {
                    DownSampler.DataSet set =
                            gdef.downsampler.downsize(dproc.getTimestamps(), source.getValues());
                    x = smooth ? xtrDistinct(set.timestamps) : xtr(set.timestamps);
                    y = smooth ? ytrDistinct(set.values) : ytr(set.values);
                } else {
                    y = smooth ? ytrDistinct(source.getValues()) : ytr(source.getValues());
                }
                if (Line.class.isAssignableFrom(source.getClass())) {
                    // Dotted only when something else shares the axis; a lone series
                    // stays solid, since dashes on it are noise rather than information.
                    Stroke lineStroke = RrdGraphConstants.seriesStroke(seriesCount,
                            ((Line) source).stroke.getLineWidth(), dashLength, dashGap);
                    // A value shade is a vertical gradient across the plot area, which is what
                    // makes it read by value: a point's height is its value. Built here rather
                    // than by the caller because only this class knows where the plot area is,
                    // once the title, legend and axis margins have taken their space. Per line,
                    // so two plots on one axis can be shaded independently.
                    Paint paint = valueShadePaint(((Line) source).valueShade);
                    if (paint == null) {
                        paint = source.color;
                    }
                    if (smooth) {
                        worker.drawPolylineSmooth(x, y, paint, lineStroke);
                    } else {
                        worker.drawPolyline(x, y, paint, lineStroke);
                    }
                } else if (Area.class.isAssignableFrom(source.getClass())) {
                    if (source.parent == null) {
                        // Flat baseline, so the smoothed outline provably cannot fold over.
                        if (smooth) {
                            worker.fillPolygonSmooth(x, areaZero, y, source.color);
                        } else {
                            worker.fillPolygon(x, areaZero, y, source.color);
                        }
                    } else {
                        // Stacked band: left as steps, see RrdGraphDef.setSmoothing.
                        worker.fillPolygon(x, lastY, y, source.color);
                        worker.drawPolyline(x, lastY, source.getParentColor(),
                                RrdGraphConstants.TICK_STROKE);
                    }
                } else if (source instanceof Stack) {
                    Stack stack = (Stack) source;
                    float width = stack.getParentLineWidth();
                    if (width >= 0F) {
                        // line
                        Stroke stackStroke = RrdGraphConstants.seriesStroke(seriesCount, width, dashLength, dashGap);
                        if (smooth) {
                            worker.drawPolylineSmooth(x, y, stack.color, stackStroke);
                        } else {
                            worker.drawPolyline(x, y, stack.color, stackStroke);
                        }
                    } else {
                        // Stacked area: left as steps, see RrdGraphDef.setSmoothing.
                        worker.fillPolygon(x, lastY, y, stack.color);
                        worker.drawPolyline(x, lastY, stack.getParentColor(),
                                RrdGraphConstants.TICK_STROKE);
                    }
                } else {
                    // should not be here
                    throw new IllegalStateException(
                            "Unknown plot source: " + source.getClass().getName());
                }
                lastY = y;
            }
        }
        worker.reset();
        worker.setAntiAliasing(false);
    }
    /**
     * <p>Draw axis
     */

    private void drawAxis() {
        if (!gdef.onlyGraph) {
            Paint gridColor = gdef.getColor(ElementsNames.grid);
            Paint xaxisColor = gdef.getColor(ElementsNames.xaxis);
            Paint yaxisColor = gdef.getColor(ElementsNames.yaxis);
            Paint arrowColor = gdef.getColor(ElementsNames.arrow);
            Stroke stroke = new BasicStroke(1);
            // Recognised by SVGGraphics2D, which rewrites a stroke-width:5 line into
            // class="axis" and lets the theme's .axis rule set the visible width.
            Stroke axisStroke = new BasicStroke(AXIS_STROKE_WIDTH);
            worker.drawLine(
                    im.xorigin + im.xsize,
                    im.yorigin,
                    im.xorigin + im.xsize,
                    im.yorigin - im.ysize,
                    gridColor,
                    stroke);
            worker.drawLine(
                    im.xorigin,
                    im.yorigin - im.ysize,
                    im.xorigin + im.xsize,
                    im.yorigin - im.ysize,
                    gridColor,
                    stroke);
            // The two container lines are drawn at AXIS_STROKE_WIDTH so the SVG
            // post-processor recognises them as the axis and tags them class="axis",
            // where the theme supplies the real stroke. At the default width they stayed
            // generic style="stroke:..." groups, and the normalising regexes that collapse
            // adjacent stroke groups dropped them whenever a neighbouring group happened to
            // have a matching shape - which is why the axis appeared on some graphs and not
            // others with identical settings.
            worker.drawLine(
                    im.xorigin - 4,
                    im.yorigin,
                    im.xorigin + im.xsize + 4,
                    im.yorigin,
                    xaxisColor,
                    axisStroke);
            worker.drawLine(
                    im.xorigin,
                    im.yorigin + 4,
                    im.xorigin,
                    im.yorigin - im.ysize - 4,
                    yaxisColor,
                    axisStroke);

            // I2P skip arrowheads if transparent
            if (((Color) arrowColor).getAlpha() == 0) return;

            // Do X axis arrow
            double[] xArrowX = {
                im.xorigin + im.xsize + 4, im.xorigin + im.xsize + 9, im.xorigin + im.xsize + 4,
            };
            double[] xArrowY = {
                im.yorigin - 3, im.yorigin, im.yorigin + 3,
            };
            worker.fillPolygon(xArrowX, im.yorigin + 3.0, xArrowY, arrowColor);

            // Do y axis arrow
            double[] yArrowX = {
                im.xorigin - 3, im.xorigin, im.xorigin + 3,
            };
            double[] yArrowY = {
                im.yorigin - im.ysize - 4, im.yorigin - im.ysize - 9, im.yorigin - im.ysize - 4,
            };
            worker.fillPolygon(yArrowX, im.yorigin - im.ysize - 4.0, yArrowY, arrowColor);
        }
    }
    /**
     * <p>Draw background
     *
     * @throws IOException if a background or canvas image file cannot be read
     */

    private void drawBackground() throws IOException {
        worker.fillRect(0, 0, im.xgif, im.ygif, gdef.getColor(ElementsNames.back));
        if (gdef.backgroundImage != null) {
            worker.loadImage(gdef.backgroundImage, 0, 0, im.xgif, im.ygif);
        }
        if (gdef.canvasImage != null) {
            worker.loadImage(
                    gdef.canvasImage, im.xorigin, im.yorigin - im.ysize, im.xsize, im.ysize);
        }
        worker.fillRect(
                im.xorigin,
                im.yorigin - im.ysize,
                im.xsize,
                im.ysize,
                gdef.getColor(ElementsNames.canvas));
    }
    /**
     * <p>Create image worker
     */

    private void createImageWorker() {
        worker.resize(im.xgif, im.ygif);
    }
    /**
     * <p>Place legends
     */

    private void placeLegends() {
        if (!gdef.noLegend && !gdef.onlyGraph) {
            int border =
                    (int)
                            (getFontCharWidth(RrdGraphConstants.FontTag.LEGEND)
                                    * RrdGraphConstants.PADDING_LEGEND);
            LegendComposer lc = new LegendComposer(this, border, im.ygif, im.xgif - 2 * border);
            im.ygif = lc.placeComments() + RrdGraphConstants.PADDING_BOTTOM;
        }
    }
    /**
     * <p>Initialize limits
     */

    private void initializeLimits() {
        im.xsize = gdef.width;
        im.ysize = gdef.height;
        im.unitslength = gdef.unitsLength;

        if (gdef.onlyGraph) {
            im.xorigin = 0;
        } else {
            im.xorigin =
                    (int)
                            (RrdGraphConstants.PADDING_LEFT
                                    + im.unitslength
                                            * getFontCharWidth(RrdGraphConstants.FONTTAG_AXIS));
        }

        if (!gdef.onlyGraph && gdef.verticalLabel != null) {
            im.xorigin += (int) getFontHeight(RrdGraphConstants.FONTTAG_UNIT);
        }

        if (gdef.onlyGraph) {
            im.yorigin = im.ysize;
        } else {
            im.yorigin = RrdGraphConstants.PADDING_TOP + im.ysize;
        }

        if (!gdef.onlyGraph && gdef.title != null) {
            im.yorigin +=
                    (int)
                            (getFontHeight(RrdGraphConstants.FONTTAG_TITLE)
                                    + RrdGraphConstants.PADDING_TITLE);
        }

        if (gdef.onlyGraph) {
            im.xgif = im.xsize;
            im.ygif = im.yorigin;
        } else {
            im.xgif = RrdGraphConstants.PADDING_RIGHT + im.xsize + im.xorigin;
            im.ygif =
                    im.yorigin
                            + (int)
                                    (RrdGraphConstants.PADDING_PLOT
                                            * getFontHeight(RrdGraphConstants.FONTTAG_AXIS));
        }
    }
    /**
     * <p>Remove out of range rules
     */

    private void removeOutOfRangeRules() {
        for (PlotElement plotElement : gdef.plotElements) {
            if (plotElement instanceof HRule) {
                ((HRule) plotElement)
                        .setLegendVisibility(im.minval, im.maxval, gdef.forceRulesLegend);
            } else if (plotElement instanceof VRule) {
                ((VRule) plotElement).setLegendVisibility(im.start, im.end, gdef.forceRulesLegend);
            }
        }
    }
    /**
     * <p>Remove out of range spans
     */

    private void removeOutOfRangeSpans() {
        for (PlotElement plotElement : gdef.plotElements) {
            if (plotElement instanceof HSpan) {
                ((HSpan) plotElement)
                        .setLegendVisibility(im.minval, im.maxval, gdef.forceRulesLegend);
            } else if (plotElement instanceof VSpan) {
                ((VSpan) plotElement).setLegendVisibility(im.start, im.end, gdef.forceRulesLegend);
            }
        }
    }
    /**
     * <p>Expand value range
     */

    private void expandValueRange() {
        im.ygridstep =
                (gdef.valueAxisSetting != null) ? gdef.valueAxisSetting.gridStep : Double.NaN;
        im.ylabfact = (gdef.valueAxisSetting != null) ? gdef.valueAxisSetting.labelFactor : 0;
        if (!gdef.rigid && !gdef.logarithmic) {
            double scaledMin;
            double scaledMax;
            double adj;
            if (Double.isNaN(im.ygridstep)) {
                if (gdef.altYMrtg) {
                    /* mrtg */
                    im.decimals =
                            Math.ceil(
                                    Math.log10(Math.max(Math.abs(im.maxval), Math.abs(im.minval))));
                    im.quadrant = 0;
                    if (im.minval < 0) {
                        im.quadrant = 2;
                        if (im.maxval <= 0) {
                            im.quadrant = 4;
                        }
                    }
                    switch (im.quadrant) {
                        case 2:
                            im.scaledstep =
                                    Math.ceil(
                                                    50
                                                            * Math.pow(10, -(im.decimals))
                                                            * Math.max(
                                                                    Math.abs(im.maxval),
                                                                    Math.abs(im.minval)))
                                            * Math.pow(10, im.decimals - 2);
                            scaledMin = -2 * im.scaledstep;
                            scaledMax = 2 * im.scaledstep;
                            break;
                        case 4:
                            im.scaledstep =
                                    Math.ceil(
                                                    25
                                                            * Math.pow(10, -(im.decimals))
                                                            * Math.abs(im.minval))
                                            * Math.pow(10, im.decimals - 2);
                            scaledMin = -4 * im.scaledstep;
                            scaledMax = 0;
                            break;
                        default: /* quadrant 0 */
                            im.scaledstep =
                                    Math.ceil(25 * Math.pow(10, -(im.decimals)) * im.maxval)
                                            * Math.pow(10, im.decimals - 2);
                            scaledMin = 0;
                            scaledMax = 4 * im.scaledstep;
                            break;
                    }
                    im.minval = scaledMin;
                    im.maxval = scaledMax;
                } else if (gdef.altAutoscale || (gdef.altAutoscaleMin && gdef.altAutoscaleMax)) {
                    /* measure the amplitude of the function. Make sure that
                    graph boundaries are slightly higher than max/min vals,
                    so we can see amplitude on the graph */
                    double delt;
                    double fact;

                    delt = im.maxval - im.minval;
                    adj = delt * 0.1;
                    fact =
                            2.0
                                    * Math.pow(
                                            10.0,
                                            Math.floor(
                                                            Math.log10(
                                                                    Math.max(
                                                                            Math.abs(im.minval),
                                                                            Math.abs(im.maxval))))
                                                    - 2);
                    if (delt < fact) {
                        adj = (fact - delt) * 0.55;
                    }
                    im.minval -= adj;
                    im.maxval += adj;
                } else if (gdef.altAutoscaleMin) {
                    /* measure the amplitude of the function. Make sure that
                    graph boundaries are slightly lower than min vals,
                    so we can see amplitude on the graph */
                    adj = (im.maxval - im.minval) * 0.1;
                    im.minval -= adj;
                } else if (gdef.altAutoscaleMax) {
                    /* measure the amplitude of the function. Make sure that
                    graph boundaries are slightly higher than max vals,
                    so we can see amplitude on the graph */
                    adj = (im.maxval - im.minval) * 0.1;
                    im.maxval += adj;
                } else {
                    scaledMin = im.minval / im.magfact;
                    scaledMax = im.maxval / im.magfact;
                    for (int i = 1; SENSIBLE_VALUES[i] > 0; i++) {
                        if (SENSIBLE_VALUES[i - 1] >= scaledMin
                                && SENSIBLE_VALUES[i] <= scaledMin) {
                            im.minval = SENSIBLE_VALUES[i] * im.magfact;
                        }
                        if (-SENSIBLE_VALUES[i - 1] <= scaledMin
                                && -SENSIBLE_VALUES[i] >= scaledMin) {
                            im.minval = -SENSIBLE_VALUES[i - 1] * im.magfact;
                        }
                        if (SENSIBLE_VALUES[i - 1] >= scaledMax
                                && SENSIBLE_VALUES[i] <= scaledMax) {
                            im.maxval = SENSIBLE_VALUES[i - 1] * im.magfact;
                        }
                        if (-SENSIBLE_VALUES[i - 1] <= scaledMax
                                && -SENSIBLE_VALUES[i] >= scaledMax) {
                            im.maxval = -SENSIBLE_VALUES[i] * im.magfact;
                        }
                    }
                }
            } else {
                im.minval =
                        im.ylabfact
                                * im.ygridstep
                                * Math.floor(im.minval / (im.ylabfact * im.ygridstep));
                im.maxval =
                        im.ylabfact
                                * im.ygridstep
                                * Math.ceil(im.maxval / (im.ylabfact * im.ygridstep));
            }
        }
    }
    /**
     * <p>Identify si unit
     */

    private void identifySiUnit() {
        im.unitsexponent = gdef.unitsExponent;
        im.base = gdef.base;
        if (!gdef.logarithmic) {
            double digits;
            if (im.unitsexponent != Integer.MAX_VALUE) {
                digits = Math.floor(im.unitsexponent / 3.0);
            } else {
                digits =
                        Math.floor(
                                Math.log(Math.max(Math.abs(im.minval), Math.abs(im.maxval)))
                                        / Math.log(im.base));
            }
            im.magfact = Math.pow(im.base, digits);
            if (((digits + SYMBOLS_CENTER) < SYMBOLS.length) && ((digits + SYMBOLS_CENTER) >= 0)) {
                im.symbol = SYMBOLS[(int) digits + SYMBOLS_CENTER];
            } else {
                im.symbol = '?';
            }
        }
    }
    /**
     * <p>Find min max values
     */

    private void findMinMaxValues() {
        double minval = Double.NaN;
        double maxval = Double.NaN;
        for (PlotElement pe : gdef.plotElements) {
            if (pe instanceof SourcedPlotElement) {
                minval = Util.min(((SourcedPlotElement) pe).getMinValue(), minval);
                maxval = Util.max(((SourcedPlotElement) pe).getMaxValue(), maxval);
            }
        }
        if (Double.isNaN(minval)) {
            minval = 0D;
        }
        if (Double.isNaN(maxval)) {
            maxval = 1D;
        }
        im.minval = gdef.minValue;
        im.maxval = gdef.maxValue;
        /* adjust min and max values */
        if (Double.isNaN(im.minval) || ((!gdef.logarithmic && !gdef.rigid) && im.minval > minval)) {
            im.minval = minval;
        }
        if (Double.isNaN(im.maxval) || (!gdef.rigid && im.maxval < maxval)) {
            if (gdef.logarithmic) {
                im.maxval = maxval * 1.1;
            } else {
                im.maxval = maxval;
            }
        }
        /* make sure min is smaller than max */
        if (im.minval > im.maxval) {
            im.minval = 0.99 * im.maxval;
        }
        /* make sure min and max are not equal */
        if (Math.abs(im.minval - im.maxval) < .0000001) {
            im.maxval *= 1.01;
            if (!gdef.logarithmic) {
                im.minval *= 0.99;
            }
            /* make sure min and max are not both zero */
            if (im.maxval == 0.0) {
                im.maxval = 1.0;
            }
        }
        if (gdef.logarithmic) {
            im.log = LogService.resolve(im);
        }
    }
    /**
     * <p>Calculate plot values
     */

    private void calculatePlotValues() {
        for (PlotElement pe : gdef.plotElements) {
            if (pe instanceof SourcedPlotElement) {
                ((SourcedPlotElement) pe).assignValues(dproc);
            }
        }
    }
    /**
     * <p>Resolve text elements
     */

    private void resolveTextElements() {
        ValueScaler valueScaler = new ValueScaler(gdef.base);
        for (CommentText comment : gdef.comments) {
            comment.resolveText(gdef.locale, dproc, valueScaler);
        }
    }
    /**
     * <p>Fetch data
     *
     * @throws IOException if a source's RRD file cannot be read
     */

    private void fetchData() throws IOException {
        dproc.setPixelCount(gdef.width);
        if (gdef.poolUsed) {
            dproc.setPoolUsed(true);
            dproc.setPool(gdef.getPool());
        }
        dproc.setTimeZone(gdef.tz);
        if (gdef.step > 0) {
            dproc.setStep(gdef.step);
            dproc.setFetchRequestResolution(gdef.step);
        }
        for (Source src : gdef.sources) {
            src.requestData(dproc);
        }
        dproc.processData();
        im.start = gdef.startTime;
        im.end = gdef.endTime;
    }
    /**
     * <p>Lazy check
     *
     * @return true if the existing image is fresh enough that the graph need not be redrawn
     * @throws IOException if the image file's last-modified time cannot be read
     */

    private boolean lazyCheck() throws IOException {
        // redraw if lazy option is not set or file does not exist
        if (!gdef.lazy || !Util.fileExists(gdef.filename)) {
            return false; // 'false' means 'redraw'
        }
        // redraw if not enough time has passed
        long secPerPixel = (gdef.endTime - gdef.startTime) / gdef.width;
        long elapsed = Util.getTimestamp() - Util.getLastModifiedTime(gdef.filename);
        return elapsed <= secPerPixel;
    }
    /**
     * <p>Draw legend
     */

    private void drawLegend() {
        if (!gdef.onlyGraph && !gdef.noLegend) {
            worker.setTextAntiAliasing(gdef.textAntiAliasing);
            int ascent = (int) worker.getFontAscent(gdef.getFont(RrdGraphConstants.FONTTAG_LEGEND));
            int box = (int) getBox();
            int boxSpace = (int) (getBoxSpace());
            for (CommentText c : gdef.comments) {
                if (c.isValidGraphElement()) {
                    int x = c.x;
                    int y = c.y + ascent;
                    if (c instanceof LegendText) {
                        // draw with BOX
                        worker.fillRect(x, y - box, box, box, gdef.getColor(ElementsNames.frame));
                        Paint bc = gdef.getColor(ElementsNames.back);
                        Paint lc = ((LegendText) c).legendColor;
                        boolean bt = bc.getTransparency() != Transparency.OPAQUE;
                        boolean lt = lc.getTransparency() != Transparency.OPAQUE;
                        // no use drawing unless both the two on top have some transparency
                        if (bt && lt)
                            worker.fillRect(
                                    x + 1,
                                    y - box + 1,
                                    box - 2,
                                    box - 2,
                                    gdef.getColor(ElementsNames.canvas));
                        // no use drawing unless the one on top has some transparency
                        if (lt) worker.fillRect(x + 1, y - box + 1, box - 2, box - 2, bc);
                        worker.fillRect(x + 1, y - box + 1, box - 2, box - 2, lc);
                        worker.drawString(
                                c.resolvedText,
                                x + boxSpace,
                                y,
                                gdef.getFont(RrdGraphConstants.FONTTAG_LEGEND),
                                gdef.getColor(ElementsNames.font));
                    } else {
                        worker.drawString(
                                c.resolvedText,
                                x,
                                y,
                                gdef.getFont(RrdGraphConstants.FONTTAG_LEGEND),
                                gdef.getColor(ElementsNames.font));
                    }
                }
            }
            worker.setTextAntiAliasing(false);
        }
    }

    /**
     * <p>Return the font height
     *
     * @param fonttag the text element whose configured font is measured
     * @return the height in pixels of a line of that element's font
     */
    double getFontHeight(RrdGraphConstants.FontTag fonttag) {
        return worker.getFontHeight(gdef.getFont(fonttag));
    }

    /**
     * <p>Return the font char width
     *
     * @param fonttag the text element whose configured font is measured
     * @return the width in pixels of one average character of that font
     */
    double getFontCharWidth(RrdGraphConstants.FontTag fonttag) {
        return worker.getStringWidth("a", gdef.getFont(fonttag));
    }

    /**
     * <p>Return the inter-legend space
     *
     * @return the blank gap in pixels left between inter-legend rows
     */
    double getInterlegendSpace() {
        return getFontCharWidth(RrdGraphConstants.FONTTAG_LEGEND)
                * RrdGraphConstants.LEGEND_INTERSPACING;
    }

    /**
     * <p>The vertical advance applied between legend rows.
     *
     * @return the line advance in pixels applied between legend rows
     */
    double getLeading() {
        return getFontHeight(RrdGraphConstants.FONTTAG_LEGEND) * RrdGraphConstants.LEGEND_LEADING;
    }

    /**
     * <p>Line spacing for small legend text.
     * @return the legend font height times the small leading factor
     */
    double getSmallLeading() {
        return getFontHeight(RrdGraphConstants.FONTTAG_LEGEND)
                * RrdGraphConstants.LEGEND_LEADING_SMALL;
    }

    /**
     * <p>Space around the legend box.
     * @return the legend font height times the box space factor, rounded up
     */
    double getBoxSpace() {
        return Math.ceil(
                getFontHeight(RrdGraphConstants.FONTTAG_LEGEND)
                        * RrdGraphConstants.LEGEND_BOX_SPACE);
    }

    /**
     * <p>Chooses a round grid spacing for the axis.
     *
     * @return the spacing between grid lines
     */
    private double getBox() {
        return getFontHeight(RrdGraphConstants.FONTTAG_LEGEND) * RrdGraphConstants.LEGEND_BOX;
    }
    /**
     * <p>Converts timestamps to pixel coordinates, duplicating each step.
     *
     * @param timestamps the sample timestamps to map, at least one
     * @return the pixel x of each timestamp, each repeated so the polyline steps
     */

    private double[] xtr(long[] timestamps) {
        double[] timestampsDev = new double[2 * timestamps.length - 1];
        for (int i = 0, j = 0; i < timestamps.length; i += 1, j += 2) {
            timestampsDev[j] = mapper.xtr(timestamps[i]);
            if (i < timestamps.length - 1) {
                timestampsDev[j + 1] = timestampsDev[j];
            }
        }
        return timestampsDev;
    }

    /**
     * <p>Converts timestamps to pixel x with one point per sample.
     *
     * <p>{@link #xtr(long[])} deliberately writes each sample's x twice so that the polyline is
     * forced into a staircase: a horizontal run to each sample, then a vertical jump to the next.
     * That is what gives the plots their stepped look, but it also means every value change lands
     * on a zero-width edge, leaving no horizontal room for a curve to cross. The smoothed
     * renderer needs the undoubled positions so a transition spans the pixels between samples.
     *
     * @param timestamps sample timestamps, one per data point and not pre-doubled
     * @return one pixel x per timestamp
     * @since 0.9.71
     */
    private double[] xtrDistinct(long[] timestamps) {
        double[] x = new double[timestamps.length];
        for (int i = 0; i < timestamps.length; i++) {
            x[i] = mapper.xtr(timestamps[i]);
        }
        return x;
    }
    /**
     * <p>Converts values to pixel coordinates, duplicating each step.
     *
     * @param values the sample values to map, NaN marks a gap, at least one
     * @return the pixel y of each value, each repeated so the polyline steps
     */

    private double[] ytr(double[] values) {
        double[] valuesDev = new double[2 * values.length - 1];
        for (int i = 0, j = 0; i < values.length; i += 1, j += 2) {
            if (Double.isNaN(values[i])) {
                valuesDev[j] = Double.NaN;
            } else {
                valuesDev[j] = mapper.ytr(values[i]);
            }
            if (j > 0) {
                valuesDev[j - 1] = valuesDev[j];
            }
        }
        return valuesDev;
    }

    /**
     * <p>Converts values to pixel y with one point per sample.
     *
     * <p>The undoubled counterpart of {@link #ytr(double[])}; see {@link #xtrDistinct(long[])} for
     * why the doubled form exists and why the smoothed renderer must not use it. Gaps stay NaN so
     * {@link PathIterator} still splits the series where the data does.
     *
     * @param values sample values, possibly containing NaN
     * @return one pixel y per value
     * @since 0.9.71
     */
    private double[] ytrDistinct(double[] values) {
        double[] y = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            y[i] = Double.isNaN(values[i]) ? Double.NaN : mapper.ytr(values[i]);
        }
        return y;
    }
}
