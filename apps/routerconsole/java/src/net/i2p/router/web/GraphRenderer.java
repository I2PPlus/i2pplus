package net.i2p.router.web;

import java.io.File;
import static net.i2p.router.web.GraphConstants.*;

import eu.bengreen.data.utility.LargestTriangleThreeBucketsTime;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Paint;
import java.awt.Stroke;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.util.EventLog;
import net.i2p.stat.Rate;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import org.rrd4j.core.FetchData;
import org.rrd4j.core.FetchRequest;
import org.rrd4j.core.RrdDb;
import org.rrd4j.data.Variable;
import org.rrd4j.graph.ElementsNames;
import org.rrd4j.graph.RrdGraph;
import org.rrd4j.graph.RrdGraphConstants;
import org.rrd4j.graph.RrdGraphDef;
import org.rrd4j.graph.RrdGraphInfo;
import org.rrd4j.graph.RrdGraphMeta;
import org.rrd4j.graph.SVGImageWorker;

/**
 * <p>Generate the RRD graph png images,
 * including the combined rate graph.
 */
class GraphRenderer {
    /** <p>Logger for graph rendering. */
    private final Log _log;
    /** <p>Source of the stat data being graphed. */
    private final GraphListener _listener;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Config key for the console theme. */
    private static final String PROP_THEME_NAME = "routerconsole.theme";


    /** <p>Theme assumed when none is configured. */
    private static final String DEFAULT_THEME = "dark";

    /**
     * <p>Nothing drawn: the canvas margin, the chrome-less sidebar tiles' axes and the grid a
     * tile too small for one cannot show anything against whatever the page puts behind.
     */
    private static final Color TRANSPARENT = new Color(0, 0, 0, 0);

    /** <p>Minor grid colour for a tile with no room for a grid, which hides it outright. */
    private static final Color GRID_COLOR_HIDDEN = new Color(0, 0, 0, 0);

    /** <p>The plot border, which no theme draws; the gridlines carry the frame instead. */
    private static final Color FRAME_COLOR = new Color(0, 0, 0, 0);

    /**
     * <p>Fill for the wide, chrome-less sidebar sparkline.
     * <p>Neutral on purpose: that tile carries no legend and no labels, so its colour must
     * not read as a first plot from the themed palette.
     */
    private static final Color SPARKLINE_AREA_COLOR = new Color(128, 128, 128, 128);

    /**
     * <p>Stroke width for the line overlaid on a filled plot.
     * <p>The line drawn over a filled area is not the plot line, so
     * {@code --graph_plotLineWidth} and its plain, wide and condensed siblings do not apply to
     * it; it has {@code --graph_plotLineWidthFilled}. It used to be half the plot width, which
     * tied an edge that exists to keep the fill readable to a weight chosen for a line that is
     * not being drawn.
     * <p>Reads only the filled family. An edge on a fill does not take its weight from the plot
     * line it sits on - letting it track that meant the two could never be set apart - but it
     * does answer the same three questions the plot line does, through its own plain, wide and
     * condensed variables. The width test is shared with {@link #lineWidth} so the two families
     * switch at the same frame width; the values are not shared.
     *
     * @param cfg the render configuration
     * @return stroke width in pixels
     * @see GraphThemeColors#plotLineWidthFilled
     * @since 0.9.71+
     */
    private float filledLineWidth(GraphRenderConfig cfg) {
        File themeDir = GraphThemeColors.installedThemeDir();
        if (isCondensedTile(cfg)) {
            return GraphThemeColors.plotLineWidthFilledCondensed(themeDir, cfg.theme);
        }
        return cfg.width > GraphThemeColors.WIDE_WIDTH
             ? GraphThemeColors.plotLineWidthFilledWide(themeDir, cfg.theme)
             : GraphThemeColors.plotLineWidthFilled(themeDir, cfg.theme);
    }

    /**
     * <p>Stroke width for the sidebar sparkline.
     * <p>A legibility decision: at 250x50 with nothing else drawn, a hairline nearly vanishes.
     * See {@link #lineWidth}.
     */
    private static final float SPARKLINE_LINE_WIDTH = 3f;

    /**
     * <p>Stroke width for a tile carrying enough periods that a heavier line would merge them.
     * <p>A legibility decision, and the reason a theme's width is not obeyed unconditionally.
     * See {@link #lineWidth}.
     */
    private static final float CROWDED_LINE_WIDTH = 1f;

    /** <p>Whether to render every series as a filled path under a thin line. @since 0.9.71+. */
    private static final String PROP_FILL = "routerconsole.graphFill";

    /**
     * <p>The arrow on an axis break, which no theme draws.
     * <p>Already rrd4j's own default, so setting it is stating the intent rather than
     * changing anything - which is the point: it used to be set for two of the four themes
     * only, implying the arrow was a dark-theme decision when it never was.
     */
    private static final Color ARROW_COLOR = new Color(0, 0, 0, 0);

    /** <p>Whether we are running on Windows. */
    private static final boolean IS_WIN = SystemVersion.isWindows();
    /** <p>Config key for line smoothing. */
    private static final String PROP_SMOOTH = "routerconsole.graphSmooth";
    /**
     * <p>Keep the historical zero-floored y-axis even when the window's data lives in a
     * narrow band far from zero. Off by default, so the data-driven floor applies.
     *
     * @since 0.9.71+
     */
    private static final String PROP_ZERO_BASE = "routerconsole.graphZeroBase";
    /** <p>Config key for the unit label font. */
    private static final String PROP_FONT_MONO = "routerconsole.graphFont.unit";
    /** <p>Config key for the legend font. */
    private static final String PROP_FONT_LEGEND = "routerconsole.graphFont.legend";
    /** <p>Config key for the title font. */
    private static final String PROP_FONT_TITLE = "routerconsole.graphFont.title";
    /** <p>Default unit label font size. */
    private static final int SIZE_MONO = 10;
    /** <p>Default legend font size. */
    private static final int SIZE_LEGEND = 11;
    /** <p>Default title font size. */
    private static final int SIZE_TITLE = 12;
    /**
     * <p>Headroom left under the data minimum, as a fraction of the window's data range.
     * <p>Proportional rather than absolute, so it behaves the same for a rate that
     * hovers around 0.05 and one that sits at 100,000.
     *
     * @since 0.9.71+
     */
    private static final double AXIS_FLOOR_MARGIN = 0.1d;
    /** <p>The stroke drawing the graph grid lines. */
    private static final Stroke GRID_STROKE =
            new BasicStroke(1, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1, new float[] {1, 1}, 0);
    /** <p>Matches the start of a camel case word in a stat name. */
    private static final Pattern CAMEL_CASE_PATTERN = Pattern.compile("(?<=[a-z])([A-Z])");

    /**
     * <p>SimpleDateFormats are expensive to construct and not thread-safe, so
     * cache one per thread for each timezone variant instead of allocating
     * new ones on every {@link #render(OutputStream)} call.
     */
    private static final ThreadLocal<SimpleDateFormat> LOCAL_DATE_FMT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("dd MMM HH:mm", Locale.US));
    /** <p>Per-thread UTC date format for the graph labels. */
    private static final ThreadLocal<SimpleDateFormat> UTC_DATE_FMT = ThreadLocal.withInitial(() -> {
        SimpleDateFormat sdf = new SimpleDateFormat("dd MMM HH:mm", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf;
    });

    /** <p>Graphics environment holding the available fonts. */
    private static final GraphicsEnvironment GE = GraphicsEnvironment.getLocalGraphicsEnvironment();
    /** <p>Font families available on this system. */
    private static final List<String> FONTLIST = Arrays.asList(GE.getAvailableFontFamilyNames());

    /**
     * <p>Binds a renderer to the listener whose RRD it draws.
     *
     * @param ctx the app context, for console properties, logging and translations
     * @param lsnr the listener supplying the RRD, the rate and the router clock
     */
    public GraphRenderer(I2PAppContext ctx, GraphListener lsnr) {
        _log = ctx.logManager().getLog(GraphRenderer.class);
        _listener = lsnr;
        _context = ctx;
    }

    /**
     * <p>Renders the whole archive at the default size, with legend, grid and title.
     *
     * @param out where the SVG is written
     * @throws IOException if the graph cannot be produced
     */
    public void render(OutputStream out) throws IOException {
        render(out, DEFAULT_X, DEFAULT_Y, false, false, false, false, -1, 0, false);
    }

    /**
     * <p>Single graph, drawn as a filled area under a line.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @throws IOException if the graph cannot be produced
     */
    public void render(
            OutputStream out,
            int width,
            int height,
            boolean hideLegend,
            boolean hideGrid,
            boolean hideTitle,
            boolean showEvents,
            int periodCount,
            int endp,
            boolean showCredit)
            throws IOException {
        render(
                out,
                width,
                height,
                hideLegend,
                hideGrid,
                hideTitle,
                showEvents,
                periodCount,
                endp,
                showCredit,
                (java.util.List<GraphListener>) null,
                null,
                true);
    }

    /**
     * <p>Single or two-data-source graph.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param lsnr2 2nd data source to plot on same graph, or null. Not recommended for events.
     * @param titleOverride If non-null, overrides the title
     * @param showRestarts if true, draw the vertical restart lines and "Router restarted" label
     * @throws IOException if the graph cannot be produced
     * @since 0.9.6 consolidated from {@link GraphGenerator} for bw.combined
     */
    public void render(
            OutputStream out,
            int width,
            int height,
            boolean hideLegend,
            boolean hideGrid,
            boolean hideTitle,
            boolean showEvents,
            int periodCount,
            int endp,
            boolean showCredit,
            GraphListener lsnr2,
            String titleOverride,
            boolean showRestarts)
            throws IOException {
        render(out, width, height, hideLegend, hideGrid, hideTitle, showEvents, periodCount, endp,
               showCredit, lsnr2, titleOverride, showRestarts, false);
    }

    /**
     * <p>As {@link #render}, but optionally emitting the plot metadata rather than the image.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param lsnr2 2nd data source to plot on same graph, or null. Not recommended for events.
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @param meta true to write the geometry and series as JSON instead of drawing
     * @throws IOException if the graph cannot be produced
     * @since 0.9.71+
     */
    public void render(
            OutputStream out,
            int width,
            int height,
            boolean hideLegend,
            boolean hideGrid,
            boolean hideTitle,
            boolean showEvents,
            int periodCount,
            int endp,
            boolean showCredit,
            GraphListener lsnr2,
            String titleOverride,
            boolean showRestarts,
            boolean meta)
            throws IOException {
        GraphRenderConfig cfg = buildRenderConfig(width, height, hideLegend, hideGrid, hideTitle,
                showEvents, periodCount, endp, showCredit,
                (lsnr2 != null ? java.util.Collections.singletonList(lsnr2) : null),
                titleOverride, showRestarts, false, meta);
        RrdGraphDef def = new RrdGraphDef(cfg.start / 1000, cfg.end / 1000);
        configureDownsampler(def, cfg);
        configureTimeZone(def, cfg.useUtc);
        applyTheme(def, cfg);
        configureFonts(def, cfg);
        configureBaseAndDecimals(def, cfg);
        // The only range setting that depends on the data; rrd4j derives the
        // ceiling and rounds the ticks itself.
        resolveAxisRange(cfg);
        def.setMinValue(axisFloor(cfg.dataMin, cfg.dataMax, cfg.forceZero));
        configureTitle(def, cfg);
        configureDataSources(def, cfg);
        configureLegend(def, cfg);
        configureExtraDataSources(def, cfg);
        configureRestartMarkers(def, cfg);
        configureCommentsAndSignature(def, cfg);
        configureGridAndRendering(def, cfg);
        renderGraph(def, out, cfg);
    }

    /**
     * <p>Render a graph with any number of extra series overlaid. All series share
     * one axis, so they must measure the same thing; see {@link GraphGroups}.
     * The primary is drawn first and supplies the axis range; each extra is
     * drawn as a line, never an area, and is named in the legend.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param extras extra series in legend order, or null or empty for none
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @throws IOException if the graph cannot be produced
     * @since 0.9.71+
     */
    public void render(
            OutputStream out,
            int width,
            int height,
            boolean hideLegend,
            boolean hideGrid,
            boolean hideTitle,
            boolean showEvents,
            int periodCount,
            int endp,
            boolean showCredit,
            List<GraphListener> extras,
            String titleOverride,
            boolean showRestarts)
            throws IOException {
        render(out, width, height, hideLegend, hideGrid, hideTitle, showEvents, periodCount, endp,
               showCredit, extras, titleOverride, showRestarts, false);
    }

    /**
     * <p>As {@link #render}, but optionally emitting the plot metadata rather than the image.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param extras extra series in legend order, or null or empty for none
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @param meta true to write the geometry and series as JSON instead of drawing
     * @throws IOException if the graph cannot be produced
     * @since 0.9.71+
     */
    public void render(
            OutputStream out,
            int width,
            int height,
            boolean hideLegend,
            boolean hideGrid,
            boolean hideTitle,
            boolean showEvents,
            int periodCount,
            int endp,
            boolean showCredit,
            List<GraphListener> extras,
            String titleOverride,
            boolean showRestarts,
            boolean meta)
            throws IOException {
        GraphRenderConfig cfg = buildRenderConfig(width, height, hideLegend, hideGrid, hideTitle,
                showEvents, periodCount, endp, showCredit, extras, titleOverride, showRestarts,
                false, meta);
        RrdGraphDef def = new RrdGraphDef(cfg.start / 1000, cfg.end / 1000);
        configureDownsampler(def, cfg);
        configureTimeZone(def, cfg.useUtc);
        applyTheme(def, cfg);
        configureFonts(def, cfg);
        configureBaseAndDecimals(def, cfg);
        resolveAxisRange(cfg);
        def.setMinValue(axisFloor(cfg.dataMin, cfg.dataMax, cfg.forceZero));
        configureTitle(def, cfg);
        configureDataSources(def, cfg);
        configureLegend(def, cfg);
        configureExtraDataSources(def, cfg);
        configureRestartMarkers(def, cfg);
        configureCommentsAndSignature(def, cfg);
        configureGridAndRendering(def, cfg);
        renderGraph(def, out, cfg);
    }

    /**
     * <p>Render a graph with every series, including the primary, drawn as a line.
     * <p>Used for combined graphs. Filling the primary would put a solid block behind the
     * other series and hide any that cross it, which defeats the point of overlaying them.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param extras extra series in legend order, or null or empty for none
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @throws IOException if the graph cannot be produced
     * @see #render(OutputStream, int, int, boolean, boolean, boolean, boolean, int, int, boolean, List, String, boolean)
     * @since 0.9.71+
     */
    public void renderLines(OutputStream out, int width, int height, boolean hideLegend, boolean hideGrid,
                            boolean hideTitle, boolean showEvents, int periodCount, int endp,
                            boolean showCredit, List<GraphListener> extras, String titleOverride,
                            boolean showRestarts) throws IOException {
        renderLines(out, width, height, hideLegend, hideGrid, hideTitle, showEvents, periodCount,
                    endp, showCredit, extras, titleOverride, showRestarts, false);
    }

    /**
     * <p>As {@link #renderLines}, but optionally emitting the plot metadata rather than the image.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param endp number of periods before now
     * @param showCredit true to show the signature line
     * @param extras extra series in legend order, or null or empty for none
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @param meta true to write the geometry and series as JSON instead of drawing
     * @throws IOException if the graph cannot be produced
     * @since 0.9.71+
     */
    public void renderLines(OutputStream out, int width, int height, boolean hideLegend, boolean hideGrid,
                            boolean hideTitle, boolean showEvents, int periodCount, int endp,
                            boolean showCredit, List<GraphListener> extras, String titleOverride,
                            boolean showRestarts, boolean meta) throws IOException {
        GraphRenderConfig cfg = buildRenderConfig(width, height, hideLegend, hideGrid, hideTitle,
                showEvents, periodCount, endp, showCredit, extras, titleOverride, showRestarts,
                true, meta);
        RrdGraphDef def = new RrdGraphDef(cfg.start / 1000, cfg.end / 1000);
        configureDownsampler(def, cfg);
        configureTimeZone(def, cfg.useUtc);
        applyTheme(def, cfg);
        configureFonts(def, cfg);
        configureBaseAndDecimals(def, cfg);
        resolveAxisRange(cfg);
        def.setMinValue(axisFloor(cfg.dataMin, cfg.dataMax, cfg.forceZero));
        configureTitle(def, cfg);
        configureDataSources(def, cfg);
        configureLegend(def, cfg);
        configureExtraDataSources(def, cfg);
        configureRestartMarkers(def, cfg);
        configureCommentsAndSignature(def, cfg);
        configureGridAndRendering(def, cfg);
        renderGraph(def, out, cfg);
    }

    /**
     * <p>Assemble the render settings for one graph.
     *
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents true to plot the event count rather than the stat
     * @param periodCount periods in the window; zero or more than the
     *                    archive draws all of them
     * @param endp number of periods before now; ignored unless positive
     * @param showCredit true to show the signature line
     * @param extras extra series in legend order, or null or empty for none
     * @param titleOverride title to draw, or null for the primary stat
     *                      description
     * @param showRestarts true to draw a vertical line per router restart
     * @param allLines draw the primary as a line rather than a filled area
     * @param meta true to write the geometry and series as JSON instead of
     *             drawing
     * @return the assembled configuration, never null
     */
    private GraphRenderConfig buildRenderConfig(int width, int height, boolean hideLegend,
            boolean hideGrid, boolean hideTitle, boolean showEvents, int periodCount, int endp,
            boolean showCredit, List<GraphListener> extras, String titleOverride, boolean showRestarts,
            boolean allLines, boolean meta) {
        long begin = System.currentTimeMillis();
        long end = Math.min(_listener.now(), begin - GraphListener.GRAPH_END_OFFSET_SECONDS * 1000);
        long period = _listener.getRate().getPeriod();
        if (endp > 0) {
            end -= period * endp;
        }
        if (periodCount <= 0 || periodCount > _listener.getRows()) {
            periodCount = _listener.getRows();
        }
        long start = end - (period * periodCount);
        String theme = _context.getProperty(PROP_THEME_NAME, DEFAULT_THEME);
        boolean useUtc = _context.getBooleanProperty("routerconsole.graphUtc");
        // Default on: a bezier curve reads better than a staircase at every density the
        // graphs page offers. Kept in step with GraphHelper's own default so the checkbox
        // on the graphs page reflects what a graph will actually be drawn as.
        boolean smooth = _context.getBooleanPropertyDefaultTrue(PROP_SMOOTH);
        // Opt-in: default off lets the y-axis follow the data instead of zero
        boolean forceZero = _context.getBooleanProperty(PROP_ZERO_BASE);
        String lang = Messages.getLanguage(_context);
        if (lang == null) {
            lang = "en";
        }

        return GraphRenderConfig.builder()
                .start(start)
                .end(end)
                .period(period)
                .width(width)
                .height(height)
                .periodCount(periodCount)
                .theme(theme)
                .hideLegend(hideLegend)
                .hideGrid(hideGrid)
                .hideTitle(hideTitle)
                .showEvents(showEvents)
                .showCredit(showCredit)
                .showRestarts(showRestarts)
                .titleOverride(titleOverride)
                .rate(_listener.getRate())
                .extras(extras)
                .allLines(allLines)
                .meta(meta)
                .fillSeries(_context.getBooleanProperty(PROP_FILL))
                .useUtc(useUtc)
                .smooth(smooth)
                .forceZero(forceZero)
                .lang(lang)
                .listener(_listener)
                .build();
    }

    /**
     * <p>Caps how many points are plotted so that each has room to be drawn.
     * <p>Uncapped, the renderer is handed roughly one point per pixel, and once
     * points are closer together than a pixel a value change falls inside a
     * single column with no width to draw across. The cap is derived from the
     * width instead, and only applied when smoothing is on, so the default
     * rendering is untouched.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureDownsampler(RrdGraphDef def, GraphRenderConfig cfg) {
        if (!cfg.smooth) {
            return;
        }
        // The processed series is about min(periods, width) points long, so compare against that
        // rather than the period count alone. Half a pixel per point is the point at which
        // transitions stop being interpolatable, so aim for two pixels and keep a margin.
        int plotted = Math.min(cfg.periodCount, cfg.width);
        int budget = Math.max(2, cfg.width / 2);
        if (plotted > budget) {
            def.setDownsampler(new LargestTriangleThreeBucketsTime(budget));
        }
    }

    /**
     * <p>Sets the graph's time zone.
     *
     * @param def the graph definition
     * @param useUtc whether to use UTC
     */
    private void configureTimeZone(RrdGraphDef def, boolean useUtc) {
        if (useUtc) {
            def.setTimeZone(TimeZone.getTimeZone("UTC"));
        }
    }

    /**
     * <p>Sets the graph's fonts from the config.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureFonts(RrdGraphDef def, GraphRenderConfig cfg) {
        int smallSize = SIZE_MONO;
        int legendSize = SIZE_LEGEND;
        int largeSize = SIZE_TITLE;
        if ("ar".equals(cfg.lang) || "ja".equals(cfg.lang) || ("zh".equals(cfg.lang) && !IS_WIN)) {
            smallSize += 2;
            legendSize += 2;
            largeSize += 3;
        } else if (cfg.width >= 800) {
            smallSize += 1;
            legendSize += 1;
            largeSize += 2;
        }

        FontNames fonts = selectFontNames(cfg.lang);
        String ssmall = _context.getProperty(PROP_FONT_MONO, fonts.mono);
        String slegend = _context.getProperty(PROP_FONT_LEGEND, fonts.legend);
        String stitle = _context.getProperty(PROP_FONT_TITLE, fonts.title);
        cfg.small = new Font(ssmall, Font.PLAIN, smallSize);
        cfg.legend = new Font(slegend, Font.PLAIN, legendSize);
        cfg.title = new Font(stitle, Font.PLAIN, largeSize);
        def.setFont(RrdGraphDef.FONTTAG_DEFAULT, cfg.small);
        def.setFont(RrdGraphDef.FONTTAG_AXIS, cfg.small);
        def.setFont(RrdGraphDef.FONTTAG_UNIT, cfg.small);
        def.setFont(RrdGraphDef.FONTTAG_LEGEND, cfg.legend);
        def.setFont(RrdGraphDef.FONTTAG_TITLE, cfg.title);
    }

    /**
     * <p>Derives the unit base and decimal places for the stat, and hands the base to
     * rrd4j.
     * <p>
     * The base only takes effect if it is handed over: {@link RrdGraphDef} scales the
     * axis labels and the legend's unit suffix by its own base, which stays at its
     * default 1000 until something sets it. Deciding the base and leaving it on the
     * render configuration changed only the decimal places, so a graph of bytes printed
     * "K" for a thousand bytes while every table on the page divided the same counter
     * by 1024 - two figures a few pixels apart, naming the same traffic, meaning
     * different quantities.
     *
     * @param def the graph definition to scale by the stat's base
     * @param cfg the render configuration to update
     */
    private void configureBaseAndDecimals(RrdGraphDef def, GraphRenderConfig cfg) {
        String name = cfg.rate.getRateStat().getName();
        cfg.derivedTitle = deriveTitle(name);
        StatMeta meta = metaFor(name, cfg.showEvents);
        cfg.base = meta.base;
        cfg.noDecimalPlace = meta.noDecimalPlace;
        cfg.singleDecimalPlace = meta.singleDecimalPlace;
        def.setBase(cfg.base);
        cfg.numberFormat = cfg.noDecimalPlace ? "%.0f" : cfg.singleDecimalPlace ? "%.1f%s" : "%.2f%s";
    }

    /**
     * <p>How one stat is scaled and printed: the base its axis and legend scale by, and
     * the decimal places.
     * <p>
     * A stat whose values are bytes is scaled by 1024, because 1024 is the scale the
     * counters, the bandwidth limiter's configuration and the console's tables all use,
     * and a "K" that meant 1000 would be a different quantity wearing the same letter.
     * Counts, times and percentages keep 1000, where the SI step is what the number
     * means. A queue's "size" is a count of what is queued, not a number of bytes. A
     * graph of events scales by 1000 whatever the stat measures, because its axis counts
     * events rather than the stat's own values.
     * <p>
     * Explicit metadata wins; the name matching is the fallback for a stat nobody has
     * described yet. The name is folded once and as ASCII, and every test below reads
     * that fold: the keywords are ASCII, so a fold that followed the machine's locale
     * would turn an upper-case I in a stat name into a dotless ı and pick the wrong
     * units for the axis.
     * <p>
     * Pure, so the units a stat gets can be tested without a router, an RRD or a clock.
     *
     * @param name the stat's name, as it is registered with the StatManager
     * @param showEvents whether the graph draws event columns instead of the values
     * @return the metadata to render the stat with, never null
     * @since 0.9.72+
     */
    static StatMeta metaFor(String name, boolean showEvents) {
        StatMeta meta = STAT_META.get(name);
        if (meta != null) {
            return meta;
        }
        String lc = name.toLowerCase(Locale.US);
        boolean isByteOrRate = lc.contains("b/s") || lc.contains("bps") ||
                               lc.contains("bandwidth") || lc.contains("byte") || lc.contains("memory");
        boolean isSize = lc.contains("size") || lc.contains("memory") || lc.contains("bytecache");
        boolean isQueueSize = isSize && lc.contains("queue");
        boolean isBytes = (isByteOrRate || (isSize && !isQueueSize)) && !showEvents;
        boolean isCount = !isByteOrRate || lc.contains("keyset") || lc.contains("keysize") || isQueueSize;
        boolean noDecimalPlace = lc.contains("percent") || name.contains("%") ||
                                 (isCount && !lc.endsWith("rate"));
        // A byte figure carries two decimals, named or not, so the fallback cannot put
        // one stat's bytes on a different scale from the next.
        boolean singleDecimalPlace = !noDecimalPlace && !isBytes;
        return new StatMeta(isBytes ? 1024 : 1000, noDecimalPlace, singleDecimalPlace);
    }

    /**
     * <p>Choose the y-axis floor for a window, so a series that lives in a narrow band far
     * from zero is not flattened against a zero baseline.
     * <p>Only the floor is ever returned. The ceiling and the tick rounding are left to
     * rrd4j, which snaps the floor down to cover any value that does not fit and
     * otherwise rounds both ends to its own idea of a sensible label value.
     * <p>Pure, so the decision can be unit tested without a router, an RRD or a clock.
     *
     * @param dataMin  smallest finite value in the window, NaN if none
     * @param dataMax  largest finite value in the window, NaN if none
     * @param forceZero true to keep the historical zero-floored axis
     * @return the floor to pass to RrdGraphDef.setMinValue
     * @since 0.9.71+
     */
    static double axisFloor(double dataMin, double dataMax, boolean forceZero) {
        if (forceZero || !Double.isFinite(dataMin) || !Double.isFinite(dataMax)) {
            return 0;
        }
        // A flat window has no range to scale, and a window reaching below zero is
        // measured against its own sign - both keep the historical axis.
        if (dataMin >= dataMax || dataMin < 0) {
            return 0;
        }
        double floor = dataMin - (dataMax - dataMin) * AXIS_FLOOR_MARGIN;
        if (!Double.isFinite(floor) || floor < 0) {
            return 0;
        }
        return floor;
    }

/**
 * <p>Measure the window's data range so {@link #axisFloor} has something to scale.
 * <p>The values cannot be taken off the definition before the graph is built:
 * rrd4j computes them internally, while rendering. So this reads the same window
 * from the listener's already-open RRD - the read {@link RrdGraph} performs a
 * moment later anyway - and reduces it in one pass.
 * <p>One read hands back every datasource it is asked for, so the series of a
 * graph are first grouped by the archive they live in: each archive is opened
 * once per graph and only the datasources whose range matters are read out of
 * it. Before that, a combined graph read every archive once per plotted series,
 * and every read pulled the archive's event count column too.
 * <p>Skipped entirely when a floor could not take effect anyway: {@code forceZero}
 * asks for the historical axis, and {@link #usesMrtgScaling} means rrd4j rebuilds
 * the range itself.
 *
 * @param cfg the render configuration, whose range fields are filled in
 * @since 0.9.71+
 */
    private void resolveAxisRange(GraphRenderConfig cfg) {
        cfg.dataMin = Double.NaN;
        cfg.dataMax = Double.NaN;
        if (cfg.forceZero || usesMrtgScaling(cfg)) {
            return;
        }
        long start = cfg.start / 1000;
        long end = cfg.end / 1000;
        // Events graphs plot the event count rather than the stat itself, matching the
        // datasource configureDataSources() picks for cfg.plotName.
        GraphListener lsnr = cfg.listener;
        Map<RrdDb, List<String>> plan = new LinkedHashMap<>();
        if (lsnr != null) {
            addToReadPlan(plan, lsnr.getData(), cfg.showEvents ? lsnr.getEventName() : lsnr.getName());
        }
        if (cfg.extras != null) {
            for (GraphListener extra : cfg.extras) {
                addToReadPlan(plan, extra.getData(), extra.getName());
            }
        }
        accumulateReads(cfg, plan, (db, names) -> fetchWindow(db, names, start, end));
    }

    /**
     * <p>Files one series under the archive it has to be read from.
     * <p>{@link FetchRequest#fetchData()} reads a whole archive window at once, so
     * the right unit of work is the archive, not the series: two series of one
     * archive are measured by one read. A name already planned for that archive
     * adds nothing.
     *
     * @param plan the plan built so far, archive to the datasources to read
     * @param db the archive holding the series, ignored when null
     * @param dsName the datasource to read, ignored when null
     * @param <K> what the plan is filed by
     * @return the same plan, so calls chain
     * @since 0.9.72+
     */
    static <K> Map<K, List<String>> addToReadPlan(Map<K, List<String>> plan, K db, String dsName) {
        if (db == null || dsName == null) {
            return plan;
        }
        List<String> names = plan.computeIfAbsent(db, k -> new ArrayList<>(2));
        if (!names.contains(dsName)) {
            names.add(dsName);
        }
        return plan;
    }

    /**
     * <p>Reads the datasources of one archive over the render window.
     *
     * @param <K> what the read plan is filed by
     * @since 0.9.72+
     */
    interface WindowReader<K> {
        /**
         * <p>Read the named series out of one archive.
         *
         * @param db the archive to read
         * @param dsNames the datasources to read, in plot order
         * @return the values by datasource name, or null if the archive could not be read
         */
        Map<String, double[]> read(K db, List<String> dsNames);
    }

    /**
     * <p>Read every archive in the plan once and fold every series it holds into the
     * axis range the graph is scaled against.
     * <p>An archive that cannot be read is skipped rather than failing the graph:
     * the axis then falls back to the zero floor {@link #axisFloor} describes.
     *
     * @param cfg the render configuration, updated in place
     * @param plan the archives to read and the datasources each one owes
     * @param reader the read itself, so the grouping can be measured without an RRD
     * @param <K> what the plan is filed by
     * @since 0.9.72+
     */
    static <K> void accumulateReads(GraphRenderConfig cfg, Map<K, List<String>> plan, WindowReader<K> reader) {
        for (Map.Entry<K, List<String>> entry : plan.entrySet()) {
            Map<String, double[]> series = reader.read(entry.getKey(), entry.getValue());
            if (series == null) {
                continue;
            }
            for (String name : entry.getValue()) {
                accumulateRange(cfg, series.get(name));
            }
        }
    }

    /**
     * <p>Read one set of datasources over the render window.
     * <p>The archive is asked for those columns only. Every stat archive also holds
     * an event count, and the axis needs neither the count nor the columns of the
     * series it is not scaling, so the filter halves what the read brings in.
     *
     * @param db the database holding the series, or null
     * @param dsNames the datasources to read, in plot order
     * @param startSec window start, in seconds
     * @param endSec window end, in seconds
     * @return the values by datasource name, or null if none could be read
     * @since 0.9.71+
     */
    private Map<String, double[]> fetchWindow(RrdDb db, List<String> dsNames, long startSec, long endSec) {
        if (db == null || db.isClosed() || dsNames == null || dsNames.isEmpty()) {
            return null;
        }
        try {
            return valuesOf(fetchArchive(db, dsNames.toArray(new String[dsNames.size()]), startSec, endSec), dsNames);
        } catch (IOException | RuntimeException e) {
            // A datasource the archive has never heard of fails the filtered read whole,
            // so fall back to reading every column and let that one name come back
            // missing on its own, exactly as it did before the filter.
            try {
                return valuesOf(fetchArchive(db, null, startSec, endSec), dsNames);
            } catch (IOException | RuntimeException e2) {
                // Benign, and worth no more than a debug line: without a range the axis
                // simply falls back to the zero floor this whole change replaces.
                if (_log.shouldDebug()) {
                    _log.debug("Error reading the window range -> Axis floor stays at zero * Datasources: " +
                               String.join(", ", dsNames), e2);
                }
                return null;
            }
        }
    }

    /**
     * <p>Open one read of the archive window.
     *
     * @param db the archive to read
     * @param filter the datasources to bring back, or null for every column
     * @param startSec window start, in seconds
     * @param endSec window end, in seconds
     * @return what was read, never null
     * @throws IOException if the archive could not be read
     */
    private static FetchData fetchArchive(RrdDb db, String[] filter, long startSec, long endSec) throws IOException {
        FetchRequest req = db.createFetchRequest(GraphListener.CF, startSec, endSec);
        if (filter != null) {
            req.setFilter(filter);
        }
        return req.fetchData();
    }

    /**
     * <p>Pick the planned series out of what was read, in plan order.
     * <p>A name the archive does not hold maps to null: that series has no range
     * to contribute, and the others still get theirs.
     *
     * @param data what was read from the archive
     * @param dsNames the datasources the plan asked for
     * @return the values by datasource name, never null
     */
    private static Map<String, double[]> valuesOf(FetchData data, List<String> dsNames) {
        Map<String, double[]> rv = new LinkedHashMap<>(dsNames.size() * 2);
        for (String name : dsNames) {
            double[] values;
            try {
                values = data.getValues(name);
            } catch (IllegalArgumentException iae) {
                values = null;
            }
            rv.put(name, values);
        }
        return rv;
    }

    /**
     * <p>Fold one series into the running range, ignoring missing and infinite points.
     * <p>One pass over a primitive array: no boxing, no sorting, nothing
     * allocated per point.
     *
     * @param cfg the render configuration, updated in place
     * @param values archived values, or null if unavailable
     * @since 0.9.71+
     */
    private static void accumulateRange(GraphRenderConfig cfg, double[] values) {
        if (values == null) {
            return;
        }
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double v : values) {
            if (!Double.isFinite(v)) {
                continue;
            }
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }
        if (Double.isInfinite(max)) {
            return;
        }
        if (Double.isNaN(cfg.dataMin) || min < cfg.dataMin) {
            cfg.dataMin = min;
        }
        if (Double.isNaN(cfg.dataMax) || max > cfg.dataMax) {
            cfg.dataMax = max;
        }
    }

    /**
     * <p>Whether rrd4j scales the value axis itself, ignoring a floor set on the definition.
     * <p>With {@link RrdGraphDef#setAltYMrtg(boolean)} on, rrd4j's MRTG range expansion
     * rebuilds the y range from the maximum alone and pins the floor at zero, so a floor
     * set on the definition cannot move it. Small graphs turn the option off, which is why
     * they are the ones the data-driven floor helps.
     * <p>Mirrors the decision in {@link #configureGridAndRendering} so the two cannot
     * drift apart, and is only read after {@link #configureBaseAndDecimals} has filled in
     * {@code noDecimalPlace}.
     *
     * @param cfg the render configuration
     * @return true if rrd4j overwrites the range, so {@link #axisFloor} cannot take effect
     * @since 0.9.71+
     */
    private static boolean usesMrtgScaling(GraphRenderConfig cfg) {
        return !cfg.noDecimalPlace && cfg.width >= 400 && cfg.height >= 200;
    }

    /**
     * <p>Explicit metadata for stat rendering behavior.
     * Replaces fragile string-index heuristics with typed lookups.
     * <p>
     * Package-visible so {@link #metaFor} can hand one of these to a test and a test can
     * read the base back off it.
     */
    static final class StatMeta {
        /** <p>Unit base for the stat, 1000 or 1024. */
        final int base;              // 1000 or 1024
        /** <p>True when the stat shows no decimal places. */
        final boolean noDecimalPlace; // true for integer-only metrics
        /** <p>True for one decimal place, false for two. */
        final boolean singleDecimalPlace; // true for single decimal, false for two

        /**
         * <p>Holds the display metadata for one stat.
         *
         * @param base the unit base
         * @param noDecimalPlace whether decimals are dropped
         * @param singleDecimalPlace whether one decimal place is used
         */
        StatMeta(int base, boolean noDecimalPlace, boolean singleDecimalPlace) {
            this.base = base;
            this.noDecimalPlace = noDecimalPlace;
            this.singleDecimalPlace = singleDecimalPlace;
        }
    }

    /** <p>Known stat metadata — add entries for new stats instead of extending heuristics. */
    private static final Map<String, StatMeta> STAT_META;
    static {
        Map<String, StatMeta> m = new java.util.HashMap<>();
        // Byte-based metrics (base 1024, fractional)
        m.put("bw.sendRate", new StatMeta(1024, false, false));
        m.put("bw.recvRate", new StatMeta(1024, false, false));
        m.put("router.memoryUsed", new StatMeta(1024, false, false));
        m.put("router.memoryMax", new StatMeta(1024, false, false));
        m.put("router.byteCacheSize", new StatMeta(1024, false, false));
        m.put("tunnel.participatingBytesIn", new StatMeta(1024, false, false));
        m.put("tunnel.participatingBytesOut", new StatMeta(1024, false, false));
        // The per-kind and per-transport byte breakdowns the bandwidth page reads.
        // Named from the transport's own constants so a renamed kind cannot leave a
        // graph plotting bytes on a count scale.
        for (String kind : TransportImpl.MESSAGE_KINDS) {
            m.put(TransportImpl.SENT_BYTES_PREFIX + kind, new StatMeta(1024, false, false));
            m.put(TransportImpl.RECEIVED_BYTES_PREFIX + kind, new StatMeta(1024, false, false));
            m.put(TransportImpl.EXPIRED_BYTES_PREFIX + TransportImpl.capitalizedKind(kind),
                  new StatMeta(1024, false, false));
        }
        m.put("ntcp.sentBytes", new StatMeta(1024, false, false));
        m.put("ntcp.receivedBytes", new StatMeta(1024, false, false));
        // Named from the transport style, which is what TransportImpl builds the
        // per-transport stat names from: the SSU transport writes ssu.sentBytes, and
        // there is no udp.sentBytes for metadata to describe.
        m.put(TransportImpl.STYLE_SSU.toLowerCase(Locale.US) + ".sentBytes", new StatMeta(1024, false, false));
        m.put(TransportImpl.STYLE_SSU.toLowerCase(Locale.US) + ".receivedBytes", new StatMeta(1024, false, false));
        m.put("udp.receivePacketSize", new StatMeta(1024, false, false));
        m.put("tunnel.participatingBytesDropped", new StatMeta(1024, false, false));
        m.put("tunnel.participatingInboundBytesDropped", new StatMeta(1024, false, false));
        m.put("stream.con.sendDroppedBytes", new StatMeta(1024, false, false));
        // The rate pairs the bandwidth page and the bandwidth graphs plot: the limiter's
        // own accounting of what moved, in bytes per second, and the per-destination
        // pool rates named after the destination ("[skank.i2p] InBps"), which the
        // fallback below picks up by their Bps suffix.
        m.put("bw.sendBps", new StatMeta(1024, false, false));
        m.put("bw.receiveBps", new StatMeta(1024, false, false));
        m.put("tunnel.participating InBps", new StatMeta(1024, false, false));
        m.put("tunnel.participating OutBps", new StatMeta(1024, false, false));
        m.put("stream.con.lifetimeBytesSent", new StatMeta(1024, false, false));
        m.put("stream.con.lifetimeDupBytesSent", new StatMeta(1024, false, false));

        // Count/integer metrics (base 1000, no decimals)
        m.put("router.activePeers", new StatMeta(1000, true, false));
        m.put("router.cpuLoad", new StatMeta(1000, false, true));
        m.put("router.clockSkew", new StatMeta(1000, false, true));
        m.put("router.uptime", new StatMeta(1000, true, false));
        m.put("tunnel.participatingTunnels", new StatMeta(1000, true, false));
        m.put("tunnel.buildSuccessAvg", new StatMeta(1000, false, true));
        m.put("tunnel.buildInboundSuccessRate", new StatMeta(1000, false, true));
        m.put("tunnel.buildOutboundSuccessRate", new StatMeta(1000, false, true));
        m.put("tunnel.buildExploratorySuccessRate", new StatMeta(1000, false, true));
        m.put("tunnel.buildClientSuccessRate", new StatMeta(1000, false, true));
        m.put("tunnel.buildSuccessRate", new StatMeta(1000, false, true));
        m.put("tunnel.testSuccessTime", new StatMeta(1000, false, true));
        m.put("jobQueue.jobLag", new StatMeta(1000, false, true));
        m.put("jobQueue.jobs", new StatMeta(1000, true, false));
        m.put("netDb.knownRouters", new StatMeta(1000, true, false));
        // A queue's size is a count of what is queued, not a number of bytes: the
        // fallback reads "size" and would otherwise put these on the byte scale.
        m.put("ntcp.sendFinisher.queueSize", new StatMeta(1000, true, false));
        m.put("rdns.executor.queueSize", new StatMeta(1000, true, false));
        m.put("netDb.knownLeaseSets", new StatMeta(1000, true, false));
        m.put("ntcp.pumperLoopsPerSecond", new StatMeta(1000, true, false));
        m.put("ntcp.pumperIdleLoops", new StatMeta(1000, true, false));
        m.put("ntcp.pumperKeySetSize", new StatMeta(1000, true, false));
        m.put("ntcp.inboundConn", new StatMeta(1000, true, false));
        m.put("ntcp.inboundEstablishFailed", new StatMeta(1000, true, false));
        m.put("udp.sendRate", new StatMeta(1024, false, false));
        m.put("udp.recvRate", new StatMeta(1024, false, false));
        m.put("transport.sendRate", new StatMeta(1024, false, false));
        m.put("transport.recvRate", new StatMeta(1024, false, false));

        // Percentage metrics (base 1000, no decimals)
        m.put("tunnel.buildSuccessPercent", new StatMeta(1000, true, false));
        m.put("router.cpuPercent", new StatMeta(1000, true, false));
        m.put("router.memoryPercent", new StatMeta(1000, true, false));
        STAT_META = Collections.unmodifiableMap(m);
    }

    /**
     * <p>Sets the graph title and vertical label.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureTitle(RrdGraphDef def, GraphRenderConfig cfg) {
        if (cfg.titleOverride != null) {
            def.setTitle(cfg.titleOverride);
        } else if (!cfg.hideTitle) {
            String p;
            if (IS_WIN && "zh".equals(cfg.lang)) {
                p = DataHelper.formatDuration(cfg.period);
            } else {
                p = DataHelper.formatDuration2(cfg.period).replace("&nbsp;", " ");
            }
            String title = cfg.derivedTitle;
            if (cfg.showEvents) {
                title = title + ' ' + _t("events in {0}", p);
            }
            title = CAMEL_CASE_PATTERN.matcher(title).replaceAll(" $1");
            title = title.substring(0, 1).toUpperCase(Locale.ROOT) + title.substring(1);
            title = title.replace("[Tunnel] [Tunnel]", "[Tunnel]")
                    .replace("Uild Success Avg", "Build Success Average")
                    .replace(" Avg", "Average")
                    .replace(".drop", " Drop")
                    .replace(".delay", " Delay")
                    .replace("Participating", "Transit")
                    .replace("RILookup", "RouterInfo Lookup")
                    .replace(" Per Second", "/s");
            def.setTitle(title);
        }
    }

    /**
     * <p>Adds the stat's data sources to the graph.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     * @throws IOException if the rrd file cannot be read
     */
    private void configureDataSources(RrdGraphDef def, GraphRenderConfig cfg) throws IOException {
        cfg.path = cfg.listener.getData().getPath();
        try {
            cfg.dsNames = cfg.listener.getData().getDsNames();
        } catch (IOException ioe) {
            throw new IOException("Failed to get datasource names", ioe);
        }
        if (cfg.showEvents) {
            cfg.plotName = cfg.dsNames[1];
            cfg.descr = _t("Events per period");
        } else {
            cfg.plotName = cfg.dsNames[0];
            cfg.descr = _t(cfg.rate.getRateStat().getDescription());
        }
        def.datasource(cfg.plotName, cfg.path, cfg.plotName, GraphListener.CF, cfg.listener.getBackendFactory());
        if (cfg.fillSeries) {
            // Filled-path mode: a translucent area with a line drawn over it, so the series
            // still has a readable edge where it crosses another. The area itself is not
            // stroked - that would double the ink on the same edge. The line takes the filled
            // width, not the plot width, since it is an edge on a fill rather than a series in
            // its own right; only the line carries the legend, because a legend row is emitted
            // per plot element that has text.
            def.area(cfg.plotName, plotPathPaint(cfg.theme, 0, cfg.height));
            def.line(cfg.plotName, paletteColor(cfg.theme, 0), cfg.descr + "\\l",
                     filledLineWidth(cfg), plotLineShade(cfg.theme, 0));
        } else if (cfg.allLines) {
            def.line(cfg.plotName, paletteColor(cfg.theme, 0), cfg.descr + "\\l", lineWidth(cfg),
                     plotLineShade(cfg.theme, 0));
        } else {
            configureArea(def, cfg);
        }
    }

    /**
     * <p>Draw the primary as a filled area, which is how a single-value graph has always
     * been rendered.
     * <p>The one exception is the wide, chrome-less sparkline used in the sidebar, which
     * stays a neutral grey: it is drawn small and unlabelled, so it takes a colour from
     * neither the theme nor the plot palette and must not imply a second series.
     *
     * @param def the graph definition being built
     * @param cfg render configuration; the sparkline special case keys off its
     *            width, height and hide flags
     */
    private void configureArea(RrdGraphDef def, GraphRenderConfig cfg) {
        if (cfg.width == 2000 && cfg.height == 160 && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid) {
            def.area(cfg.plotName, SPARKLINE_AREA_COLOR);
            return;
        }
        Paint fill = plotPathPaint(cfg.theme, 0, cfg.height);
        if (!cfg.descr.isEmpty()) {
            def.area(cfg.plotName, fill, cfg.descr + "\\l");
        } else {
            def.area(cfg.plotName, fill);
        }
        // The area carries no stroke of its own - Area is not a Line, so the generator
        // never takes a width from it - which left the primary's outline at the SVG
        // default and outside the reach of every --graph_plotLineWidth* variable. Emit an
        // explicit outline so the theme states this plot's weight like any other. The
        // legend text goes on the line alone, as in the filled-path branch, or the series
        // name appears twice.
        def.line(cfg.plotName, paletteColor(cfg.theme, 0), "\\l", lineWidth(cfg),
                 plotLineShade(cfg.theme, 0));
    }

    /**
     * <p>One value of the summary block the legend prints for a series.
     */
    static final class SummaryField {
        /** <p>Datasource id, also the prefix of the id used for an extra series. */
        final String key;
        /** <p>Translatable label, kept as the msgid so the order can be checked untranslated. */
        final String label;

        /**
         * <p>Names one printed summary value.
         *
         * @param key the datasource id suffix, e.g. {@code min}
         * @param label the translatable label msgid, e.g. {@code Min}
         */
        SummaryField(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    /**
     * <p>The summary block's fields, in the one order every legend uses: min, max, average,
     * now. The combined-graph block once led with the maximum, so the same page read two
     * ways, and the order is a house convention rather than anything rrd4j asks for, so
     * both call sites take it from here and {@code GraphRendererLegendOrderTest} pins it.
     *
     * @since 0.9.72+
     */
    static final SummaryField[] SUMMARY_FIELDS = {
        new SummaryField("min", "Min"),
        new SummaryField("max", "Max"),
        new SummaryField("avg", "Avg"),
        new SummaryField("last", "Now"),
    };

    /** <p>rrd4j's line terminator, ending the legend line the summary block is drawn on. */
    private static final String LINE_END = "\\l";

    /**
     * <p>Adds the summary block to the legend, one line per {@link #SUMMARY_FIELDS} entry.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureLegend(RrdGraphDef def, GraphRenderConfig cfg) {
        if (!cfg.hideLegend) {
            for (int i = 0; i < SUMMARY_FIELDS.length; i++) {
                SummaryField field = SUMMARY_FIELDS[i];
                def.datasource(field.key, cfg.plotName, summaryVariable(field.key));
                // One field per line, so only the last one ends the line.
                String tail = i == SUMMARY_FIELDS.length - 1 ? LINE_END : "";
                def.gprint(field.key, " " + _t(field.label) + ": " + cfg.numberFormat + tail);
            }
        }
    }

    /**
     * <p>Render a combined graph of several stats as overlaid lines.
     *
     * @param out where the SVG is written
     * @param width image width in pixels
     * @param height image height in pixels
     * @param hideLegend true to omit the legend
     * @param hideGrid true to omit the grid lines
     * @param hideTitle true to omit the derived title
     * @param showEvents unused; event mode is not supported for combined graphs
     * @param periodCount periods in the window; zero or more than the archive draws all of them
     * @param end number of periods before now
     * @param showCredit true to show the signature line
     * @param primary the series drawn first; also supplies the axis range
     * @param extras the remaining series, in legend order
     * @param titleOverride title to draw, or null for the primary stat description
     * @param showRestarts true to draw a vertical line per router restart
     * @return true if a graph was written
     * @throws IOException if the graph cannot be produced
     * @since 0.9.71+
     */
    public boolean renderGroup(OutputStream out, int width, int height, boolean hideLegend,
                               boolean hideGrid, boolean hideTitle, boolean showEvents,
                               int periodCount, int end, boolean showCredit,
                               GraphListener primary, List<GraphListener> extras,
                               String titleOverride, boolean showRestarts) throws IOException {
        if (primary == null) {
            throw new IOException("No primary datasource for combined graph");
        }
        render(out, width, height, hideLegend, hideGrid, hideTitle, showEvents,
               periodCount, end, showCredit, extras, titleOverride, showRestarts);
        return true;
    }

    /**
     * <p>Declare and plot every extra series of a combined graph.
     * <p>Each member becomes its own datasource drawn as a line, never an area,
     * with a per-series colour and its description in the legend. Areas are
     * reserved for the primary series: filling several overlaid series hides
     * whichever one is behind.
     * <p>The min/max/avg/now summary block is emitted for the first extra
     * series only when there is exactly one, matching the long-standing
     * combined-bandwidth graph. With more, four legend lines per series would
     * bury the plot.
     *
     * @param def the graph definition being built
     * @param cfg render configuration; extras, theme, fillSeries and
     *            numberFormat drive the series rendering
     * @throws IOException if a listener's datasource names cannot be read
     */
    private void configureExtraDataSources(RrdGraphDef def, GraphRenderConfig cfg) throws IOException {
        List<GraphListener> extras = cfg.extras;
        if (extras == null || extras.isEmpty()) {
            return;
        }
        boolean summary = extras.size() == 1 && !cfg.hideLegend;
        for (int i = 0; i < extras.size(); i++) {
            GraphListener lsnr = extras.get(i);
            String[] dsNames;
            try {
                dsNames = lsnr.getData().getDsNames();
            } catch (IOException ioe) {
                throw new IOException("Failed to get datasource names for "
                                      + GraphListener.statName(lsnr.getName()), ioe);
            }
            String plotName = dsNames[0];
            String descr = _t(lsnr.getRate().getRateStat().getDescription());
            def.datasource(plotName, lsnr.getData().getPath(), plotName,
                           GraphListener.CF, lsnr.getBackendFactory());
            Color color = extraSeriesColor(cfg.theme, cfg.allLines, i);
            if (cfg.fillSeries) {
                // Legend on the line only; see configureDataSources. Shaded like the primary's
                // outline, so a theme's value shading applies in this mode too.
                def.area(plotName, plotPathPaint(cfg.theme, extraPlot(i), cfg.height));
                def.line(plotName, color, descr + "\\l", filledLineWidth(cfg),
                         plotLineShade(cfg.theme, extraPlot(i)));
            } else {
                def.line(plotName, color, descr + "\\l", lineWidth(cfg),
                         plotLineShade(cfg.theme, extraPlot(i)));
            }
            if (summary) {
                // Distinct ids: configureLegend already defines min/max/avg/last on the
                // primary, and a graph definition cannot declare the same id twice.
                addSummaryPrints(def, plotName, Integer.toString(i + 1), cfg.numberFormat);
            }
        }
    }

    /**
     * <p>Emit the summary block for one extra series, keeping the field order of
     * {@link #SUMMARY_FIELDS}.
     *
     * @param def the graph definition being built
     * @param plotName the series' datasource name to summarize
     * @param suffix appended to the min/max/avg/last ids so they do not
     *               collide with the primary's
     * @param numberFormat the rrd format string for each printed value
     */
    private void addSummaryPrints(RrdGraphDef def, String plotName, String suffix, String numberFormat) {
        for (int i = 0; i < SUMMARY_FIELDS.length; i++) {
            SummaryField field = SUMMARY_FIELDS[i];
            String id = field.key + suffix;
            def.datasource(id, plotName, summaryVariable(field.key));
            // The block shares a line with the series' own legend text, so the fields
            // are separated by spaces and only the last one ends the line.
            String tail = i == SUMMARY_FIELDS.length - 1 ? LINE_END : " ";
            def.gprint(id, " " + _t(field.label) + ": " + numberFormat + tail);
        }
    }

    /**
     * <p>The rrd4j variable that reads one summary field off a series.
     *
     * @param key one of the {@link #SUMMARY_FIELDS} ids
     * @return the variable computing that value
     * @throws IllegalArgumentException on an id that is not a summary field
     */
    static Variable summaryVariable(String key) {
        switch (key) {
            case "min":
                return new Variable.MIN();
            case "max":
                return new Variable.MAX();
            case "avg":
                return new Variable.AVERAGE();
            case "last":
                return new Variable.LAST();
            default:
                throw new IllegalArgumentException("not a summary field: " + key);
        }
    }

    /**
     * <p>Stroke width for a plotted series.
     * <p>Three cases are decided here rather than by the theme, because each is a fact about
     * one layout rather than a look the console wants:
     * <ul>
     * <li>Grouped graphs stack up to six lines on one axis and are drawn thinner so they
     * stay separable and the dense case does not fill in.</li>
     * <li>The sidebar sparkline is drawn thick because it is small and unlabelled, and a
     * hairline nearly vanishes at that size.</li>
     * <li>A tile carrying many periods is drawn thinner for the same reason the grouped
     * case is: the series is crowded.</li>
     * </ul>
     * <p>Everything else - an ordinary plot, including one carrying a group of series - takes
     * its weight from the theme. Grouping used to short-circuit to a hard-coded
     * {@code ALL_LINES_WIDTH} of 1.5 before any variable was read, which meant
     * {@code --graph_plotLineWidth} and {@code --graph_plotLineWidthWide} never reached a
     * combined graph and a theme had no way to weight one. The theme now governs, and the
     * constants left here are the cases where a layout reason, not taste, sets the weight:
     * a bare sparkline that a hairline would erase, and a tile crowded enough that any
     * weight merges the series.
     *
     * @param cfg the render configuration
     * @return stroke width in pixels
     */
    private float lineWidth(GraphRenderConfig cfg) {
        if (isSparkline(cfg)) {
            return SPARKLINE_LINE_WIDTH;
        }
        if (isCrowdedTile(cfg)) {
            return CROWDED_LINE_WIDTH;
        }
        if (isCondensedTile(cfg)) {
            return GraphThemeColors.plotLineWidthCondensed(GraphThemeColors.installedThemeDir(), cfg.theme);
        }
        return cfg.width > GraphThemeColors.WIDE_WIDTH
             ? GraphThemeColors.plotLineWidthWide(GraphThemeColors.installedThemeDir(), cfg.theme)
             : GraphThemeColors.plotLineWidth(GraphThemeColors.installedThemeDir(), cfg.theme);
    }

    /**
     * <p>Whether a frame is the wide, chrome-less sidebar sparkline.
     * <p>Identified by its exact size with every other element hidden, which is the only
     * combination the console requests and the only one drawn unlabelled.
     *
     * @param cfg the render configuration to classify
     * @return true if the frame is the 250x50 sparkline with title, legend and
     *         grid all hidden
     */
    private static boolean isSparkline(GraphRenderConfig cfg) {
        return cfg.width == 250 && cfg.height == 50
               && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid;
    }

    /**
     * <p>Whether a tile is carrying enough periods that a thicker line would merge them.
     * <p>A wide tile keeps the thicker line because it has room to show the crowding; the
     * narrow form is what needs thinning.
     *
     * @param cfg the render configuration to classify
     * @return true at 720 or more periods, or 480 or more on a tile 600 pixels
     *         wide or less
     */
    private static boolean isCrowdedTile(GraphRenderConfig cfg) {
        return cfg.periodCount >= 720 || (cfg.periodCount >= 480 && cfg.width <= 600);
    }

    /**
     * <p>Whether a tile is narrow and carrying condensed data, and so takes the theme's condensed
     * plot width.
     * <p>Separate from {@link #isCrowdedTile} because the two answer different questions.
     * A crowded tile has enough periods that any width merges the series, so it takes a fixed
     * hairline. A condensed tile is merely narrow for the number of periods it carries, so the
     * weight stays the theme's to set - thinner than an ordinary plot, but not a hairline.
     * <p>Deliberately independent of smoothing. Smoothing used to exempt a tile from this,
     * because an unsmoothed polyline crowds where a rounded curve does not - but smoothing is
     * itself only a default, and a stepped series is what a user asking for step gets. Gating
     * on it meant the same tile was drawn at two different weights depending on a setting
     * whose value nobody reading the graph could see.
     *
     * @param cfg the render configuration
     * @return true if a narrow, period-dense tile takes the theme's condensed plot width
     */
    static boolean isCondensedTile(GraphRenderConfig cfg) {
        return cfg.width <= GraphThemeColors.CONDENSED_WIDTH
               && cfg.periodCount >= CONDENSED_PERIODS;
    }

    /**
     * <p>Periods at or above which a narrow unsmoothed tile counts as condensed.
     * <p>The graphs page's narrow variant packs a few hundred minutes into a sub-400px frame;
     * well below this a narrow tile has room for its points to separate.
     */
    private static final int CONDENSED_PERIODS = 180;

/**
 * <p>The colour for an extra series: plot ordinal 1, i.e. the theme's second hue.
 * <p>A frame carries at most two plots ({@link GraphGroups#MAX_SERIES}), so
 * "which colour is the extra series" has exactly one answer and it is a
 * themeable one. The two-series bandwidth graph predates grouping and keeps the
 * exact colour it always shipped with.
 *
 * @param theme console theme name
 * @param allLines whether the primary is drawn as a line rather than a filled area
 * @param extraIndex zero-based position among the extra series
 * @return the colour for that series
 */
    static Color extraSeriesColor(String theme, boolean allLines, int extraIndex) {
        return paletteColor(theme, extraPlot(extraIndex));
    }

    /**
     * <p>Which plot slot an extra series occupies.
     * <p>The primary always takes slot 0, so extras start at 1 and, since a frame carries at
     * most two plots, every extra past the first clamps onto slot 1.
     * <p>Every per-plot lookup for an extra series goes through here. Its stroke colour, its
     * fill and its value shading. They used to compute the ordinal separately and one of them
     * disagreed, which gave a series one plot's colour and another plot's gradient.
     *
     * @param extraIndex zero-based position among the extra series
     * @return the plot ordinal, never less than 1
     */
    private static int extraPlot(int extraIndex) {
        return Math.max(1, extraIndex);
    }

    /**
     * <p>Which plot slot an extra series occupies. Package-visible so a test can pin it.
     *
     * @param extraIndex zero-based position among the extra series
     * @return the plot ordinal, never less than 1
     */
    static int extraPlotForTest(int extraIndex) {
        return extraPlot(extraIndex);
    }

    /**
     * <p>The value-shade stops an extra series would be drawn with.
     * <p>Exposed so a test can check that the extra series asks for its own plot's stops rather
     * than a neighbouring plot's. Comparing colours could not catch that, because every shipped
     * theme draws both plots flat and a flat plot has no stops to compare.
     *
     * @param theme console theme name
     * @param extraIndex zero-based position among the extra series
     * @return bottom-to-top stops, or null when that plot is flat
     */
    static Color[] extraLineShadeForTest(String theme, int extraIndex) {
        return plotLineShade(theme, extraPlot(extraIndex));
    }


    /**
     * <p>The stroke colour for a plot on a frame, from the theme's CSS variables or the
     * built-in palette.
     *
     * @param theme console theme name
     * @param plot the plot ordinal; a frame carries at most two
     * @return the colour, never null
     * @since 0.9.71+
     */
    private static Color paletteColor(String theme, int plot) {
        return GraphThemeColors.lineColor(GraphThemeColors.installedThemeDir(), theme, plot);
    }

    /**
     * <p>The fill for a plot as something to paint with: the theme's colour, or a gradient
     * between two of them.
     *
     * @param theme console theme name
     * @param plot the plot ordinal; a frame carries at most two
     * @param frameHeight the frame's height in pixels, which a gradient spans
     * @return the paint, never null
     * @since 0.9.71+
     */
    private static Paint plotPathPaint(String theme, int plot, int frameHeight) {
        return GraphThemeColors.pathPaint(GraphThemeColors.installedThemeDir(), theme, plot,
                                          frameHeight);
    }

    /**
     * <p>The stops that shade one plot line by its value, or null for a flat line.
     * <p>Passed per line rather than set once on the definition, so two plots on one axis are
     * shaded independently - the same independence their colours have.
     *
     * @param theme the console theme name
     * @param plot the plot ordinal, 0 for the first line and 1 for the second
     * @return bottom-to-top stops, or null when the theme named one colour or fewer
     */
    private static Color[] plotLineShade(String theme, int plot) {
        return GraphThemeColors.lineValueShade(GraphThemeColors.installedThemeDir(), theme, plot);
    }

    /**
     * <p>Package-visible accessor so tests can compare a series against the primary.
     *
     * @param theme console theme name
     * @return the first plot's stroke colour, never null
     */
    static Color paletteColorForTest(String theme) {
        return paletteColor(theme, 0);
    }

    /**
     * <p>Adds the router restart markers to the graph.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureRestartMarkers(RrdGraphDef def, GraphRenderConfig cfg) {
        if (!cfg.hideLegend && cfg.showRestarts) {
            cfg.timeLabel = cfg.useUtc ? " UTC" : "";
            cfg.legendSdf = cfg.useUtc ? UTC_DATE_FMT.get() : LOCAL_DATE_FMT.get();
            int count = 0;
            cfg.restartColor = GraphThemeColors.restartMarkerColor(
                    GraphThemeColors.installedThemeDir(), cfg.theme);

            Map<Long, String> events = ((RouterContext) _context).router().eventLog().getEvents(EventLog.STARTED, cfg.start);
            for (Map.Entry<Long, String> event : events.entrySet()) {
                long started = event.getKey().longValue();
                if (started >= cfg.end) {
                    break;
                }
                String legend = (count < 1) ? _t("Router restarted") + "\\l" : null;
                def.vrule(started / 1000, cfg.restartColor, legend, 1.0f);
                count++;
            }
        }
    }

    /**
     * <p>Adds the comments and signature text to the graph.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureCommentsAndSignature(RrdGraphDef def, GraphRenderConfig cfg) {
        if (!cfg.hideLegend) {
            // Small vertical space (\s advances by small leading only) to
            // separate the date line from the legend rows above it
            def.comment("\\s");
            cfg.legendSdf = cfg.useUtc ? UTC_DATE_FMT.get() : LOCAL_DATE_FMT.get();
            def.comment(cfg.legendSdf.format(new Date(cfg.start)) + " \u2014 " + cfg.legendSdf.format(new Date(cfg.end)) + cfg.timeLabel + "\\r");
        }
        if (!cfg.showCredit) {
            def.setShowSignature(false);
        } else if (cfg.hideLegend) {
            cfg.legendSdf = cfg.useUtc ? UTC_DATE_FMT.get() : LOCAL_DATE_FMT.get();
            if (cfg.height > 65) {
                def.setSignature("    " + cfg.legendSdf.format(new Date(cfg.end)) + cfg.timeLabel);
            } else {
                def.setSignature(cfg.legendSdf.format(new Date(cfg.end)) + cfg.timeLabel);
            }
        }
        if (cfg.hideLegend) {
            def.setNoLegend(true);
        }
    }

    /**
     * <p>Sets the grid style and rendering options.
     *
     * @param def the graph definition
     * @param cfg the render configuration
     */
    private void configureGridAndRendering(RrdGraphDef def, GraphRenderConfig cfg) {
        if (cfg.hideGrid) {
            def.setDrawXGrid(false);
            def.setDrawYGrid(false);
        }
        def.setAntiAliasing(false);
        def.setTextAntiAliasing(true);
        def.setSmoothing(cfg.smooth);
        def.setGridStroke(GRID_STROKE);
        def.setWidth(cfg.width);
        def.setHeight(cfg.height);
        def.setLazy(true);
        def.setPoolUsed(true);
        def.setAltYMrtg(usesMrtgScaling(cfg));
        if (cfg.width < 400 || cfg.height < 200) {
            def.setNoMinorGrid(true);
            def.setAltYMrtg(false);
        }

        if ((cfg.width == 250 && cfg.height == 50 && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid)
                || (cfg.width == 2000 && cfg.height == 160 && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid)) {
            def.setOnlyGraph(true);
            def.setColor(RrdGraphDef.COLOR_CANVAS, TRANSPARENT);
            def.setColor(RrdGraphDef.COLOR_BACK, TRANSPARENT);
        }
    }

    /**
     * <p>Renders the graph and writes the image.
     *
     * @param def the graph definition
     * @param out where the image is written
     * @param cfg the render configuration
     * @throws IOException if the image cannot be written
     */
    private void renderGraph(RrdGraphDef def, OutputStream out, GraphRenderConfig cfg) throws IOException {
        RrdGraph graph;
        try {
            graph = new RrdGraph(def, new SVGImageWorker(0, 0,
                    _context.getBooleanPropertyDefaultTrue("routerconsole.graphGlow"),
                    cfg.smooth, cfg.theme));
        } catch (NullPointerException | Error e) {
            _log.error("Error rendering graph -> Not disabling it, transient error", e);
            throw new IOException("Error rendering graph", e);
        }
        RrdGraphInfo info = graph.getRrdGraphInfo();
        if (cfg.meta) {
            // A client that wants a cursor readout cannot read the numbers out of the
            // image: an SVG loaded via <img> is an isolated document. Ask for them
            // instead of drawing, and skip the bytes entirely.
            RrdGraphMeta meta = info.getMeta();
            if (meta == null || !meta.isInvertible()) { throw new IOException("No graph data"); }
            out.write(meta.toJson().getBytes("UTF-8"));
            return;
        }
        out.write(info.getBytes());
    }

    /**
     * <p>Hand the theme's dot pattern to the renderer.
     * <p>A theme may state only the dot length, in which case jrobin derives the gap from
     * the stroke width. When it states a gap too, that value is used unless it would merge
     * the dots, which is decided in {@code RrdGraphConstants.minimumDashGap}. A dot length
     * of zero, from {@code --graph_plotDash:0}, asks for a solid line and leaves no gap to set.
     *
     * @param def the graph definition being built
     * @param cfg render configuration; its theme selects the dot and gap values
     * @since 0.9.71+
     */
    private static void applyDash(RrdGraphDef def, GraphRenderConfig cfg) {
        File dir = GraphThemeColors.installedThemeDir();
        float dot = GraphThemeColors.dashLength(dir, cfg.theme);
        def.setSeriesDash(dot);
        if (dot > 0f) {
            def.setSeriesDashGap(GraphThemeColors.dashGap(dir, cfg.theme));
        }
    }

    /**
     * <p>Apply the theme's colours to the graph definition.
     * <p>Every one of them is the theme's to state in its own {@code console.css}; this class
     * holds only the fallbacks for a stylesheet that declares nothing, so a frame reads as
     * part of the page it is drawn on.
     *
     * @param def the graph definition being built
     * @param cfg render configuration; its theme and frame size select the colours
     */
    private static void applyTheme(RrdGraphDef def, GraphRenderConfig cfg) {
        applyDash(def, cfg);
        File dir = GraphThemeColors.installedThemeDir();
        Color font = GraphThemeColors.textColor(dir, cfg.theme);
        Color axis = GraphThemeColors.axisColor(dir, cfg.theme);
        Color grid = GraphThemeColors.gridMinorColor(dir, cfg.theme);
        Color mgrid = GraphThemeColors.gridMajorColor(dir, cfg.theme);
        def.setGridStroke(gridStroke(GraphThemeColors.gridMinorDash(dir, cfg.theme),
                                     GraphThemeColors.gridMinorDashGap(dir, cfg.theme)));
        def.setMajorGridStroke(gridStroke(GraphThemeColors.gridMajorDash(dir, cfg.theme),
                                          GraphThemeColors.gridMajorDashGap(dir, cfg.theme)));
        def.setColor(ElementsNames.font, font);
        // sidebar minigraph
        if ((cfg.width == 250 && cfg.height == 50 && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid)
                || (cfg.width == 2000 && cfg.height == 160 && cfg.hideTitle && cfg.hideLegend && cfg.hideGrid)) {
            def.setColor(ElementsNames.xaxis, TRANSPARENT);
            def.setColor(ElementsNames.yaxis, TRANSPARENT);
            def.setColor(ElementsNames.frame, TRANSPARENT);
        } else {
            def.setColor(ElementsNames.xaxis, axis);
            def.setColor(ElementsNames.yaxis, axis);
        }
        def.setColor(ElementsNames.back, GraphThemeColors.backgroundColor(dir, cfg.theme));
        // The canvas is the margin ring around the plot, not the plot. It takes the same
        // colour the plot does: in-page the console's graph container supplies the page behind
        // the ring, and a standalone SVG has nothing else to draw an opaque ring on, so
        // leaving it to rrd4j's default would make the same graph look different depending on
        // how it was reached.
        def.setColor(ElementsNames.canvas, GraphThemeColors.backgroundColor(dir, cfg.theme));
        Color shade = GraphThemeColors.edgeShadeColor(dir, cfg.theme);
        def.setColor(ElementsNames.shadea, shade);
        def.setColor(ElementsNames.shadeb, shade);
        def.setColor(ElementsNames.grid, grid);
        def.setColor(ElementsNames.mgrid, mgrid);
        def.setColor(ElementsNames.frame, FRAME_COLOR);
        def.setColor(ElementsNames.arrow, ARROW_COLOR);

        if (cfg.width < 400 || cfg.height < 200 || cfg.periodCount < 120) {
            // Too small for a grid to register: the minor grid goes and the labelled lines are
            // left, in the theme's own compact gridline rather than either of its two grids.
            // Which one that is differs per theme, so it is stated in the stylesheet; changing
            // the asymmetry altered how every small tile on the console looked.
            def.setColor(ElementsNames.grid, GRID_COLOR_HIDDEN);
            def.setColor(ElementsNames.mgrid,
                         GraphThemeColors.compactGridColor(dir, cfg.theme));
        }
    }

    /**
     * <p>The stroke gridlines are drawn with, from a theme's stated dot and gap.
     *
     * @param dot ink length of one dot; zero asks for solid gridlines
     * @param gap space after the dot, or zero to derive it from the stroke width
     * @return a 1-pixel-wide dashed stroke, or a solid one when dot is zero
     */
    private static Stroke gridStroke(float dot, float gap) {
        return RrdGraphConstants.gridStroke(1f, dot, gap);
    }

    /**
     * <p>Title replacement rules, ordered by key length descending (longest first)
     * so that longer prefixes are matched before their shorter ancestors.
     * Each entry: key maps to replacement.
     */
    private static final List<Map.Entry<String, String>> TITLE_REPLACEMENTS;
    static {
        List<Map.Entry<String, String>> list = new java.util.ArrayList<>();
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.participatingTunnels", "[Transit] Tunnel Count"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.participatingMessage", "[Transit] Message"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.buildRatio.exploratory.", "[Exploratory] Build Ratio"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.buildExploratory", "[Exploratory] Build"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.buildClient", "[Tunnel] BuildClient"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.participating", "[Transit]"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("Tunnel.participating", "[Transit]"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("router.", "[Router] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("bw.", "[Router] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("Bandwidth usage", "[Router] Bandwidth Usage"));
        // Must precede the tunnel.build prefix below, which matches this name and
        // concatenates the remainder verbatim — "tunnel.buildSuccessAvg" became
        // "[Tunnel] Build" + "SuccessAvg", which configureTitle() then rendered as
        // "Build SuccessAverage" via its blanket " Avg" -> "Average" rule. Keying on the
        // whole stat name consumes it before that prefix is reached.
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.buildSuccessAvg", "[Tunnel] Build Success Average"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.build", "[Tunnel] Build"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("tunnel.", "[Tunnel] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("netDb.", "[NetDb] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("jobQueue.", "[JobQueue] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("udp.", "[UDP] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("ntcp.", "[NTCP] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("transport.", "[Transport] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("client.", "[Client] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("peer.", "[Peer] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("prng.", "[Crypto] pnrg."));
        list.add(new java.util.AbstractMap.SimpleEntry<>("crypto.", "[Crypto] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("bwLimiter.", "[BWLimiter] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("codel.", "[Router] CODEL."));
        list.add(new java.util.AbstractMap.SimpleEntry<>("stream.", "[Stream] "));
        list.add(new java.util.AbstractMap.SimpleEntry<>("MessageCountAvg", "Message Count Average"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("clock.skew", "[Router] Clock Skew"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("InBps", "Inbound B/s"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("OutBps", "Outbound B/s"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("Bps", "B/s"));
        TITLE_REPLACEMENTS = Collections.unmodifiableList(list);
    }

    /**
     * <p>Post-processing replacements applied after prefix rules.
     * These fix artifacts created by earlier replacements (e.g., "[Tunnel] [Tunnel]").
     */
    private static final List<Map.Entry<String, String>> TITLE_POST_REPLACEMENTS;
    static {
        List<Map.Entry<String, String>> list = new java.util.ArrayList<>();
        list.add(new java.util.AbstractMap.SimpleEntry<>("[Tunnel] Tunnel", "[Tunnel]"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("Tunnel.participating", "[Transit]"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("[Tunnel] Participating Tunnels", "[Transit] Tunnel Count"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("Cpu", "CPU"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("CPULoad", "CPU Load"));
        list.add(new java.util.AbstractMap.SimpleEntry<>(" Avg", " Average"));
        list.add(new java.util.AbstractMap.SimpleEntry<>("[Tunnel]Build", "[Tunnel] Build"));
        TITLE_POST_REPLACEMENTS = Collections.unmodifiableList(list);
    }

    /**
     * <p>Derive a human-readable graph title from the rate stat name.
     * Pure function — no side effects — uses ordered prefix map for deterministic results.
     *
     * @param name the raw rate stat name, e.g. tunnel.buildClient
     * @return the display title: prefix and post replacements applied, then
     *         word-capitalized
     */
    private static String deriveTitle(String name) {
        String graphTitle = name;
        for (Map.Entry<String, String> entry : TITLE_REPLACEMENTS) {
            if (entry.getKey().endsWith(".") || entry.getKey().endsWith(" ")) {
                if (graphTitle.startsWith(entry.getKey())) {
                    graphTitle = entry.getValue().concat(graphTitle.substring(entry.getKey().length()));
                    break; // longest prefix matched, stop
                }
            } else {
                if (graphTitle.equals(entry.getKey()) || graphTitle.startsWith(entry.getKey())) {
                    graphTitle = graphTitle.replace(entry.getKey(), entry.getValue());
                }
            }
        }
        // Special handling for exact match
        if (name.equals("clock.skew")) {
            graphTitle = "[Router] Clock Skew";
        }
        for (Map.Entry<String, String> entry : TITLE_POST_REPLACEMENTS) {
            graphTitle = graphTitle.replace(entry.getKey(), entry.getValue());
        }
        graphTitle = CSSHelper.StringFormatter.capitalizeWord(graphTitle);
        return graphTitle;
    }

    /**
     * <p>Font family configuration for a specific language.
     * Ordered by preference: first available font in the list is used.
     */
    private static final class FontConfig {
        /** <p>Font names tried for titles, in order. */
        final List<String> titleCandidates;
        /** <p>Font names tried for unit labels, in order. */
        final List<String> monoCandidates;
        /** <p>Font used for titles when no candidate exists. */
        final String fallbackTitle;
        /** <p>Font used for unit labels when no candidate exists. */
        final String fallbackMono;

        /**
         * <p>Holds the font choices for the graphs.
         *
         * @param titleCandidates the fonts tried for titles
         * @param monoCandidates the fonts tried for mono text
         * @param fallbackTitle the title font to fall back to
         * @param fallbackMono the mono font to fall back to
         */
        FontConfig(List<String> titleCandidates, List<String> monoCandidates,
                   String fallbackTitle, String fallbackMono) {
            this.titleCandidates = titleCandidates;
            this.monoCandidates = monoCandidates;
            this.fallbackTitle = fallbackTitle;
            this.fallbackMono = fallbackMono;
        }
    }

    /** <p>Per-language font configuration. Legend uses title candidates. */
    private static final Map<String, FontConfig> FONT_CONFIGS;
    static {
        Map<String, FontConfig> m = new java.util.HashMap<>();
        m.put("zh", new FontConfig(
            Arrays.asList("Noto Sans SC", "Noto Sans CJK SC", "Source Han Sans SC"),
            Arrays.asList("Noto Sans Mono SC", "Noto Sans Mono CJK SC"),
            "Dialog", "Monospaced"));
        m.put("jp", new FontConfig(
            Arrays.asList("Noto Sans JP", "Noto Sans CJK JP", "Source Han Sans JP"),
            Arrays.asList("Noto Sans Mono JP", "Noto Sans Mono CJK JP"),
            "Dialog", "Monospaced"));
        m.put("ko", new FontConfig(
            Arrays.asList("Noto Sans KO", "Noto Sans CJK KO", "Source Han Sans KO"),
            Arrays.asList("Noto Sans Mono KO", "Noto Sans Mono CJK KO"),
            "Dialog", "Monospaced"));
        FONT_CONFIGS = Collections.unmodifiableMap(m);
    }

    /**
     * <p>Per-language font family selection for graph rendering.
     * Pure function — no side effects — so it is safe to call from any thread.
     *
     * @param lang the active UI language code (e.g. "en", "zh", "jp", "ko")
     * @return resolved mono / legend / title family names for the current platform
     */
    private static FontNames selectFontNames(String lang) {
        FontConfig config = FONT_CONFIGS.get(lang);
        if (config != null) {
            String title = config.fallbackTitle;
            for (String candidate : config.titleCandidates) {
                if (FONTLIST.contains(candidate)) {
                    title = candidate;
                    break;
                }
            }
            String mono = config.fallbackMono;
            for (String candidate : config.monoCandidates) {
                if (FONTLIST.contains(candidate)) {
                    mono = candidate;
                    break;
                }
            }
            return new FontNames(mono, title, title); // legend == title
        }
        // fall back to generic family names; the renderer selects the
        // concrete face per output format. Legend uses a sans-serif face,
        // while the unit/axis metric text stays monospaced for alignment.
        return new FontNames("Monospaced", "SansSerif", "SansSerif");
    }

    /** <p>Resolved font family names for a render pass. */
    private static final class FontNames {
        /** <p>Font chosen for the unit labels. */
        final String mono;
        /** <p>Font chosen for the legend. */
        final String legend;
        /** <p>Font chosen for the title. */
        final String title;

        /**
         * <p>Holds the fonts chosen for one graph.
         *
         * @param mono the unit label font
         * @param legend the legend font
         * @param title the title font
         */
        FontNames(String mono, String legend, String title) {
            this.mono = mono;
            this.legend = legend;
            this.title = title;
        }
    }

    /**
     * <p>Immutable configuration for a single graph render pass.
     * Built by {@link #buildRenderConfig} and consumed by the various configure* methods.
     */
    static final class GraphRenderConfig {
        /** <p>Window start, in wall-clock ms. */
        final long start;
        /** <p>Window end, in wall-clock ms: now, less the render offset and any endp. */
        final long end;
        /** <p>The rate's period in ms, which is also the archive step. */
        final long period;
        /** <p>Frame width in pixels, which the downsampling budget is derived from. */
        final int width;
        /** <p>Frame height in pixels, which a value gradient spans. */
        final int height;
        /** <p>Periods in the window, already clamped to the number the archive holds. */
        final int periodCount;
        /** <p>Console theme name every colour, font and width is read from. */
        final String theme;
        /** <p>True to omit the legend, and with it the summary block and the restart markers. */
        final boolean hideLegend;
        /** <p>True to omit the grid lines. */
        final boolean hideGrid;
        /** <p>True to omit the title derived from the stat name. */
        final boolean hideTitle;
        /** <p>True to plot the event count instead of the stat itself. */
        final boolean showEvents;
        /** <p>True to keep rrd4j's signature line. */
        final boolean showCredit;
        /** <p>True to rule off each router restart inside the window. */
        final boolean showRestarts;
        /** <p>Title to draw, or null to derive one from the stat name. */
        final String titleOverride;
        /** <p>The tracked rate, for its period, stat name and description. */
        final Rate rate;
        /** <p>Extra series of a combined graph, in legend order; empty for a single-stat graph. */
        final List<GraphListener> extras;

        /**
         * <p>Draw the primary series as a line rather than a filled area. Set for combined
         * graphs: a filled primary hides whichever series crosses it, so every member of a
         * group is drawn the same way.
         */
        final boolean allLines;
        /** <p>Render every series as a translucent filled path under a thin line. @since 0.9.71+. */
        final boolean fillSeries;
        /** <p>True to label the axis and the dates in UTC. */
        final boolean useUtc;
        /** <p>True to interpolate between samples instead of stepping. */
        final boolean smooth;
        /** <p>True to keep the historical zero-floored y-axis ({@link #PROP_ZERO_BASE}). */
        final boolean forceZero;
        /** <p>Emit the plot geometry and series as JSON instead of drawing. @since 0.9.71+. */
        final boolean meta;
        /** <p>Active UI language code, which selects the fonts and the translated title. */
        final String lang;
        /** <p>The listener holding the RRD: the datasource, the archive rows and the clock. */
        final GraphListener listener;

        /** <p>Title derived from the rate stat name. */
        String derivedTitle;
        /** <p>True to format values with no decimals, for counts and percentages. */
        boolean noDecimalPlace;
        /** <p>True to format values with one decimal; two when both decimal flags are false. */
        boolean singleDecimalPlace;
        /** <p>1000 or 1024, the divisor the stat's value format scales by. */
        int base;
        /** <p>Font for the axis ticks and the unit text. */
        Font small;
        /** <p>Font for the legend rows. */
        Font legend;
        /** <p>Font for the title. */
        Font title;
        /** <p>RRD4j format string the legend's min/max/avg/now figures are printed with. */
        String numberFormat;
        /** <p>Theme colour of the restart rules. */
        Color restartColor;
        /** <p>Date format for the legend and signature lines, UTC-aware when useUtc is set. */
        SimpleDateFormat legendSdf;
        /** <p>Date suffix for the legend/signature; " UTC" when rendering in UTC.
         * Derived from useUtc here so every path prints a consistent label,
         * never a literal "null".
         */
        String timeLabel;
        /** <p>Datasource id plotted as the primary series. */
        String plotName;
        /** <p>Legend description of the primary series. */
        String descr;
        /** <p>Path of the primary listener's RRD file. */
        String path;
        /** <p>The primary listener's datasource ids: index 0 is the stat, 1 the event count. */
        String[] dsNames;
        /** <p>Unused; the extra series of a combined graph are configured from {@link #extras}. */
        String plotName2;
        /** <p>Unused; the extra series take their legend description from their own listeners. */
        String descr2;
        /** <p>Unused; the extra series take their RRD path from their own listeners. */
        String path2;
        /** <p>Unused; the extra series read their datasource ids from their own listeners. */
        String[] dsNames2;
        /** <p>Unused; each series takes its stroke width from the theme at draw time. */
        int linewidth;
        /** <p>Smallest finite value in the plotted window, NaN until resolved. */
        double dataMin;
        /** <p>Largest finite value in the plotted window, NaN until resolved. */
        double dataMax;

        /**
         * <p>Builds the render configuration from its builder.
         *
         * @param b the builder holding the settings
         */
        private GraphRenderConfig(Builder b) {
            this.start = b.start;
            this.end = b.end;
            this.period = b.period;
            this.width = b.width;
            this.height = b.height;
            this.periodCount = b.periodCount;
            this.theme = b.theme;
            this.hideLegend = b.hideLegend;
            this.hideGrid = b.hideGrid;
            this.hideTitle = b.hideTitle;
            this.showEvents = b.showEvents;
            this.showCredit = b.showCredit;
            this.showRestarts = b.showRestarts;
            this.titleOverride = b.titleOverride;
            this.rate = b.rate;
            this.extras = b.extras;
            this.allLines = b.allLines;
            this.fillSeries = b.fillSeries;
            this.useUtc = b.useUtc;
            this.smooth = b.smooth;
            this.meta = b.meta;
            this.forceZero = b.forceZero;
            // Derived here so every legend/signature path prints a
            // consistent date suffix, never a literal "null"
            this.timeLabel = b.useUtc ? " UTC" : "";
            this.lang = b.lang;
            this.listener = b.listener;
        }

        /**
         * <p>Starts the configuration for one render pass.
         *
         * @return an empty builder
         */
        static Builder builder() {
            return new Builder();
        }

        /** <p>Mutable counterpart of {@link GraphRenderConfig}; every setter returns itself. */
        static final class Builder {
            /** <p>Obtained from {@link GraphRenderConfig#builder}, the only place one is made. */
            Builder() {}

            /** <p>Window start, in wall-clock ms. */
            long start;
            /** <p>Window end, in wall-clock ms. */
            long end;
            /** <p>The rate's period in ms, which is also the archive step. */
            long period;
            /** <p>Frame width in pixels. */
            int width;
            /** <p>Frame height in pixels. */
            int height;
            /** <p>Periods in the window. */
            int periodCount;
            /** <p>Console theme name every colour, font and width is read from. */
            String theme;
            /** <p>True to omit the legend, and with it the summary block and the restart markers. */
            boolean hideLegend;
            /** <p>True to omit the grid lines. */
            boolean hideGrid;
            /** <p>True to omit the title derived from the stat name. */
            boolean hideTitle;
            /** <p>True to plot the event count instead of the stat itself. */
            boolean showEvents;
            /** <p>True to keep rrd4j's signature line. */
            boolean showCredit;
            /** <p>True to rule off each router restart inside the window. */
            boolean showRestarts;
            /** <p>Title to draw, or null to derive one from the stat name. */
            String titleOverride;
            /** <p>The tracked rate, for its period, stat name and description. */
            Rate rate;
            /** <p>Extra series of a combined graph, in legend order. */
            List<GraphListener> extras;
            /** <p>True to draw the primary as a line rather than a filled area. */
            boolean allLines;
            /** <p>True to render every series as a filled path under a thin line. */
            boolean fillSeries;
            /** <p>True to label the axis and the dates in UTC. */
            boolean useUtc;
            /** <p>True to interpolate between samples instead of stepping. */
            boolean smooth;
            /** <p>Emit the plot geometry and series as JSON instead of drawing the image. */
            boolean meta;
            /** <p>True to keep the historical zero-floored y-axis. */
            boolean forceZero;
            /** <p>Active UI language code, which selects the fonts and the translated title. */
            String lang;
            /** <p>The listener holding the RRD: the datasource, the archive rows and the clock. */
            GraphListener listener;

            /**
             * <p>Sets when the plotted window begins.
             *
             * @param v window start, in wall-clock ms
             * @return this builder, for chaining calls
             */
            Builder start(long v) { start = v; return this; }

            /**
             * <p>Sets when the plotted window ends.
             *
             * @param v window end, in wall-clock ms
             * @return this builder, for chaining calls
             */
            Builder end(long v) { end = v; return this; }

            /**
             * <p>Sets the archive step the window is measured in.
             *
             * @param v the rate's period in ms, which is also the archive step
             * @return this builder, for chaining calls
             */
            Builder period(long v) { period = v; return this; }

            /**
             * <p>Sets the frame width.
             *
             * @param v frame width in pixels
             * @return this builder, for chaining calls
             */
            Builder width(int v) { width = v; return this; }

            /**
             * <p>Sets the frame height.
             *
             * @param v frame height in pixels
             * @return this builder, for chaining calls
             */
            Builder height(int v) { height = v; return this; }

            /**
             * <p>Sets how many periods the window covers.
             *
             * @param v periods in the window
             * @return this builder, for chaining calls
             */
            Builder periodCount(int v) { periodCount = v; return this; }

            /**
             * <p>Selects the theme the frame is drawn in.
             *
             * @param v console theme name every colour, font and width is read from
             * @return this builder, for chaining calls
             */
            Builder theme(String v) { theme = v; return this; }

            /**
             * <p>Chooses whether the legend, and everything drawn with it, is omitted.
             *
             * @param v true to omit the legend and everything drawn with it
             * @return this builder, for chaining calls
             */
            Builder hideLegend(boolean v) { hideLegend = v; return this; }

            /**
             * <p>Chooses whether the grid lines are omitted.
             *
             * @param v true to omit the grid lines
             * @return this builder, for chaining calls
             */
            Builder hideGrid(boolean v) { hideGrid = v; return this; }

            /**
             * <p>Chooses whether the title derived from the stat name is omitted.
             *
             * @param v true to omit the title derived from the stat name
             * @return this builder, for chaining calls
             */
            Builder hideTitle(boolean v) { hideTitle = v; return this; }

            /**
             * <p>Chooses whether the event count is plotted instead of the stat.
             *
             * @param v true to plot the event count instead of the stat itself
             * @return this builder, for chaining calls
             */
            Builder showEvents(boolean v) { showEvents = v; return this; }

            /**
             * <p>Chooses whether rrd4j's signature line is kept.
             *
             * @param v true to keep rrd4j's signature line
             * @return this builder, for chaining calls
             */
            Builder showCredit(boolean v) { showCredit = v; return this; }

            /**
             * <p>Chooses whether each router restart is ruled off.
             *
             * @param v true to rule off each router restart inside the window
             * @return this builder, for chaining calls
             */
            Builder showRestarts(boolean v) { showRestarts = v; return this; }

            /**
             * <p>Sets the title, replacing the one derived from the stat name.
             *
             * @param v title to draw, or null to derive one from the stat name
             * @return this builder, for chaining calls
             */
            Builder titleOverride(String v) { titleOverride = v; return this; }

            /**
             * <p>Sets the rate this pass plots.
             *
             * @param v the tracked rate, for its period, stat name and description
             * @return this builder, for chaining calls
             */
            Builder rate(Rate v) { rate = v; return this; }

            /**
             * <p>Plot a list of extra series alongside the primary.
             *
             * @param v extra series to plot on the same graph, or null/empty for none
             * @return this builder, for chaining calls
             * @since 0.9.71+
             */
            Builder extras(List<GraphListener> v) { extras = v; return this; }

            /**
             * <p>Draw the primary as a line rather than as a filled area.
             *
             * @param v true to draw the primary as a line instead of a filled area
             * @return this builder, for chaining calls
             * @since 0.9.71+
             */
            Builder allLines(boolean v) { allLines = v; return this; }

            /**
             * <p>Draw every series as a filled path under a thin line.
             *
             * @param v render every series as a filled path under a thin line
             * @return this builder, for chaining calls
             * @since 0.9.71+
             */
            Builder fillSeries(boolean v) { fillSeries = v; return this; }

            /**
             * <p>Plot one extra series alongside the primary, wrapped into the extras list.
             *
             * @param v single extra series to plot on the same graph, or null
             * @return this builder, for chaining calls
             */
            Builder lsnr2(GraphListener v) {
                extras = (v == null) ? null : java.util.Collections.singletonList(v);
                return this;
            }

            /**
             * <p>Label the axis and the dates in UTC.
             *
             * @param v true to label the axis and the dates in UTC
             * @return this builder, for chaining calls
             */
            Builder useUtc(boolean v) { useUtc = v; return this; }

            /**
             * <p>Interpolate between samples instead of stepping.
             *
             * @param v true to interpolate between samples instead of stepping
             * @return this builder, for chaining calls
             */
            Builder smooth(boolean v) { smooth = v; return this; }

            /**
             * <p>Ask for the plot metadata rather than a drawing.
             *
             * @param v true to emit JSON
             * @return this builder, for chaining calls
             */
            Builder meta(boolean v) { meta = v; return this; }

            /**
             * <p>Keep the historical zero-floored y-axis.
             *
             * @param v true to keep the historical zero-floored y-axis
             * @return this builder, for chaining calls
             */
            Builder forceZero(boolean v) { forceZero = v; return this; }

            /**
             * <p>Select the fonts and the translated title for one language.
             *
             * @param v active UI language code
             * @return this builder, for chaining calls
             */
            Builder lang(String v) { lang = v; return this; }

            /**
             * <p>Name the listener whose RRD this pass plots.
             *
             * @param v the listener holding the RRD to plot
             * @return this builder, for chaining calls
             */
            Builder listener(GraphListener v) { listener = v; return this; }

            /**
             * <p>Freeze what has been set so far.
             *
             * @return the immutable configuration this builder has accumulated
             */
            GraphRenderConfig build() {
                return new GraphRenderConfig(this);
            }
        }
    }

    /**
     * <p>Translate a string.
     *
     * @param s the message key to translate
     * @return the translated string; returned untranslated on Windows with a
     *         zh locale, whose RRD font lacks the CJK glyphs
     */
    private String _t(String s) {
        // the RRD font doesn't have zh chars, at least on my system
        // Works on 1.5.9 except on windows
        if (IS_WIN && "zh".equals(Messages.getLanguage(_context))) {
            return s;
        }
        return Messages.getString(s, _context);
    }

    /**
     * <p>Translate a string with a parameter.
     *
     * @param s the message key, with the value substituted for {0}
     * @param o the value replacing the {0} placeholder
     * @return the translated string; on Windows with a zh locale only the
     *         substitution is applied
     */
    private String _t(String s, String o) {
        // the RRD font doesn't have zh chars, at least on my system
        // Works on 1.5.9 except on windows
        if (IS_WIN && "zh".equals(Messages.getLanguage(_context))) {
            return s.replace("{0}", o);
        }
        return Messages.getString(s, o, _context);
    }
}
