package org.jfree.svg;

import static org.jfree.svg.util.RyuDouble.doubleToString;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Image;
import java.awt.LinearGradientPaint;
import java.awt.MultipleGradientPaint.CycleMethod;
import java.awt.Paint;
import java.awt.RadialGradientPaint;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.Stroke;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.GeneralPath;
import java.awt.geom.Line2D;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.BufferedImageOp;
import java.awt.image.ImageObserver;
import java.awt.image.RenderedImage;
import java.awt.image.renderable.RenderableImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.text.AttributedCharacterIterator;
import java.text.AttributedCharacterIterator.Attribute;
import java.text.AttributedString;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.jfree.svg.util.Args;
import org.jfree.svg.util.GradientPaintKey;
import org.jfree.svg.util.GraphicsUtils;
import org.jfree.svg.util.LinearGradientPaintKey;
import org.jfree.svg.util.RadialGradientPaintKey;

/**
 * <p>
 * A {@code Graphics2D} implementation that creates SVG output. After rendering the graphics via the
 * {@code SVGGraphics2D}, you can retrieve an SVG element (see {@link #getSVGElement}) or an SVG
 * document (see {@link #getSVGDocument}) containing your content. <b>Usage</b><br>
 *
 * <p>Using the {@code SVGGraphics2D} class is straightforward. First, create an instance specifying
 * the height and width of the SVG element that will be created. Then, use standard Java2D API calls
 * to draw content into the element. Finally, retrieve the SVG element that has been accumulated.
 * For example:
 *
 * <pre>{@code SVGGraphics2D g2 = new SVGGraphics2D(300, 200);
 * g2.setPaint(Color.RED);
 * g2.draw(new Rectangle(10, 10, 280, 180));
 * String svgElement = g2.getSVGElement();}</pre>
 *
 * <p>For the content generation step, you can make use of third party libraries, such as <a
 * href="http://www.jfree.org/jfreechart/">JFreeChart</a>, that render output using
 * standard Java2D API calls. <b>Rendering Hints</b><br>
 *
 * <p>The {@code SVGGraphics2D} supports a couple of custom rendering hints - for details, refer to
 * the {@link SVGHints} class documentation. <b>Other Notes</b><br>
 * Some additional notes:
 *
 * <ul>
 * <li>Images are supported, but for methods with an {@code ImageObserver} parameter note that the
 * observer is ignored completely. In any case, using images that are not fully loaded already
 * would not be a good idea in the context of generating SVG data/files;
 * <li>the {@link #getFontMetrics(java.awt.Font)} and {@link #getFontRenderContext} methods
 * return values that come from an internal {@code BufferedImage}, this is a short-cut and we
 * don't know if there are any negative consequences (if you know of any, please let us know
 * and we'll add the info here or find a way to fix it);
 * <li>there are settings to control the number of decimal places used to write the coordinates
 * for geometrical elements (default 2dp) and transform matrices (default 6dp). These defaults
 * may change in a future release.
 * <li>when an HTML page contains multiple SVG elements, the items within the DEFS element for
 * each SVG element must have IDs that are unique across <em>all</em> SVG elements in the
 * page. We auto-populate the {@code defsKeyPrefix} attribute to help ensure that unique IDs
 * are generated.
 * </ul>
 *
 * <p>For some demos showing how to use this class, look at the JFree-Demos project at GitHub:
 * https://github.com/jfree/jfree-demos.
 */
public final class SVGGraphics2D extends Graphics2D {

    /** <p>The prefix for keys used to identify clip paths. */
    private static final String CLIP_KEY_PREFIX = "clip-";

    /** <p>The width of the drawing area. */
    private final int width;

    /** <p>The height of the drawing area. */
    private final int height;

    /** <p>The units of the drawing area. */
    private final SVGUnits units;

    /**
     * <p>The shape rendering property to set for the SVG element. Permitted values are "auto",
     * "crispEdges", "geometricPrecision" and "optimizeSpeed".
     */
    private String shapeRendering = "crispEdges";

    /**
     * <p>The text rendering property for the SVG element. Permitted values are "auto",
     * "optimizeSpeed", "optimizeLegibility" and "geometricPrecision".
     */
    private String textRendering = "optimizeLegibility";

    /** <p>The font size units. */
    private SVGUnits fontSizeUnits = SVGUnits.PX;

    /** <p>Rendering hints (see SVGHints). */
    private final RenderingHints hints;

    /** <p>A flag that controls whether or not the KEY_STROKE_CONTROL hint is checked. */
    private boolean checkStrokeControlHint = true;

    /** <p>The number of decimal places to use when writing the matrix values for transformations. */
    // private int transformDP = 6;
    private int transformDP = 0;

    /** <p>The number of decimal places to use when writing coordinates for geometrical shapes. */
    // private int geometryDP = 4;
    private int geometryDP = 1;

    /** <p>The buffer that accumulates the SVG output. */
    private final StringBuilder sb;

    /**
     * <p>
     * A prefix for the keys used in the DEFS element. This can be used to ensure that the keys are
     * unique when creating more than one SVG element for a single HTML page.
     */
    private String defsKeyPrefix = "";

    /**
     * <p>
     * A map of all the gradients used, and the corresponding id. When generating the SVG file, all
     * the gradient paints used must be defined in the defs element.
     */
    private Map<GradientPaintKey, String> gradientPaints = new HashMap<>();

    /**
     * <p>A map of all the linear gradients used, and the corresponding id. When generating the SVG
     * file, all the linear gradient paints used must be defined in the defs element.
     */
    private Map<LinearGradientPaintKey, String> linearGradientPaints = new HashMap<>();

    /**
     * <p>A map of all the radial gradients used, and the corresponding id. When generating the SVG
     * file, all the radial gradient paints used must be defined in the defs element.
     */
    private Map<RadialGradientPaintKey, String> radialGradientPaints = new HashMap<>();

    /** <p>A list of the registered clip regions. These will be written to the DEFS element. */
    private List<String> clipPaths = new ArrayList<>();

    /**
     * <p>The filename prefix for images that are referenced rather than embedded but don't have an
     * {@code href} supplied via the {@link SVGHints#KEY_IMAGE_HREF} hint.
     */
    private String filePrefix = "image-";

    /**
     * <p>The filename suffix for images that are referenced rather than embedded but don't have an
     * {@code href} supplied via the {@link SVGHints#KEY_IMAGE_HREF} hint.
     */
    private String fileSuffix = ".png";

    /**
     * <p>
     * A list of images that are referenced but not embedded in the SVG. After the SVG is generated,
     * the caller can make use of this list to write PNG files if they don't already exist.
     */
    private List<ImageElement> imageElements;

    /** <p>The user clip (can be null). */
    private Shape clip;

    /** <p>The reference for the current clip. */
    private String clipRef;

    /** <p>The current transform. */
    private AffineTransform transform = new AffineTransform();

    /** <p>The paint used for filling. */
    private Paint paint = Color.BLACK;

    /** <p>The color used for drawing text. */
    private Color color = Color.BLACK;

    /** <p>The alpha composite applied to the draws. */
    private Composite composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 1.0f);

    /** <p>The current stroke. */
    private Stroke stroke = new BasicStroke(1.0f);

    /** <p>Cached strokeStyle() result, invalidated on setStroke/setPaint/setComposite. */
    private String strokeStyleCache;
    /** <p>True while the cached stroke style is current. */
    private boolean strokeStyleCacheValid;

    /** <p>Cached getSVGFillStyle() result, invalidated on setPaint/setComposite. */
    private String fillStyleCache;
    /** <p>True while the cached fill style is current. */
    private boolean fillStyleCacheValid;

    /** <p>When true, the next draw(Path2D) emits a glow-filtered path before the original. */
    private boolean glowEnabled;

    /**
     * <p>Enables or disables the glow effect for subsequent draw(Path2D) calls.
     * When enabled, a filtered copy of the path is emitted before the original,
     * creating a soft glow behind stroked lines.
     *
     * @param enabled true to enable glow path emission
     */
    public void setGlowEnabled(boolean enabled) {
        this.glowEnabled = enabled;
    }

    /**
     * <p>When true, plot paths hold curves rather than axis-aligned segments, so the global
     * {@code shape-rendering:crispEdges} rule is overridden for them. Curves drawn with
     * crisp edges render aliased, which defeats the point of smoothing them.
     *
     * <p>Only paths are affected. In a graph body the grid and axes are emitted as {@code <line>}
     * elements and the background as {@code <rect>}, so a path in the body is always plot data;
     * paths inside {@code <clipPath>} are unaffected because shape rendering does not apply to
     * clipping.
     */
    private boolean smoothingEnabled;

    /**
     * <p>Enables or disables smoothing antialiasing for plot paths.
     *
     * @param enabled true when the plot paths contain curves
     * @since 0.9.71
     */
    public void setSmoothingEnabled(boolean enabled) {
        this.smoothingEnabled = enabled;
    }

    /**
     * <p>
     * The width of the SVG stroke to use when the user supplies a BasicStroke with a width of 0.0
     * (in this case the Java specification says "If width is set to 0.0f, the stroke is rendered as
     * the thinnest possible line for the target device and the antialias hint setting.")
     */
    private double zeroStrokeWidth;

    /** <p>The last font that was set. */
    private Font font = new Font("SansSerif", Font.PLAIN, 12);

    /**
     * <p>The font render context. The fractional metrics flag solves the glyph positioning issue
     * identified by Christoph Nahr:
     * http://news.kynosarges.org/2014/06/28/glyph-positioning-in-jfreesvg-orsonpdf/
     */
    private final FontRenderContext fontRenderContext = new FontRenderContext(null, false, true);

    /** <p>Maps font family names to alternates (or leaves them unchanged). */
    private FontMapper fontMapper;

    /** <p>The background color, used by clearRect(). */
    private Color background = Color.BLACK;

    /** <p>A hidden image used for font metrics. */
    private BufferedImage fmImage;

    /** <p>Graphics of the cached font metric image. */
    private Graphics2D fmImageG2D;

    /**
     * <p>An instance that is lazily instantiated in drawLine and then subsequently reused to avoid
     * creating a lot of garbage.
     */
    private Line2D line;

    /**
     * <p>An instance that is lazily instantiated in fillRect and then subsequently reused to avoid
     * creating a lot of garbage.
     */
    Rectangle2D rect;

    /**
     * <p>
     * An instance that is lazily instantiated in draw/fillRoundRect and then subsequently reused to
     * avoid creating a lot of garbage.
     */
    private RoundRectangle2D roundRect;

    /**
     * <p>An instance that is lazily instantiated in draw/fillOval and then subsequently reused to
     * avoid creating a lot of garbage.
     */
    private Ellipse2D oval;

    /**
     * <p>
     * An instance that is lazily instantiated in draw/fillArc and then subsequently reused to avoid
     * creating a lot of garbage.
     */
    private Arc2D arc;

    /**
     * <p>If the current paint is an instance of {@link GradientPaint}, this field will contain the
     * reference id that is used in the DEFS element for that linear gradient.
     */
    private String gradientPaintRef = null;

    /**
     * <p>The device configuration (this is lazily instantiated in the getDeviceConfiguration()
     * method).
     */
    private GraphicsConfiguration deviceConfiguration;

    /** <p>A set of element IDs. */
    private final Set<String> elementIDs;

    /**
     * <p>Creates a new instance with the specified width and height.
     *
     * @param width the width of the SVG element.
     * @param height the height of the SVG element.
     */
    public SVGGraphics2D(int width, int height) {
        this(width, height, null, new StringBuilder());
    }

    /**
     * <p>Creates a new instance with the specified width and height in the given units.
     *
     * @param width the width of the SVG element.
     * @param height the height of the SVG element.
     * @param units the units for the width and height.
     * @since 3.2
     */
    public SVGGraphics2D(int width, int height, SVGUnits units) {
        this(width, height, units, new StringBuilder());
    }

    /**
     * <p>Creates a new instance with the specified width and height that will populate the supplied
     * StringBuilder instance. This constructor is used by the {@link #create} method, but won't
     * normally be called directly by user code.
     *
     * @param width the width of the SVG element.
     * @param height the height of the SVG element.
     * @param sb the string builder ({@code null} not permitted).
     * @since 2.0
     */
    public SVGGraphics2D(int width, int height, StringBuilder sb) {
        this(width, height, null, sb);
    }

    /**
     * <p>Creates a new instance with the specified width and height that will populate the supplied
     * StringBuilder instance. This constructor is used by the {@link #create} method, but won't
     * normally be called directly by user code.
     *
     * @param width the width of the SVG element.
     * @param height the height of the SVG element.
     * @param units the units for the width and height above ({@code null} permitted).
     * @param sb the string builder ({@code null} not permitted).
     * @since 3.2
     */
    public SVGGraphics2D(int width, int height, SVGUnits units, StringBuilder sb) {
        this.width = width;
        this.height = height;
        this.units = units;
        this.imageElements = new ArrayList<>();
        this.fontMapper = new StandardFontMapper();
        this.zeroStrokeWidth = 0.1;
        this.sb = sb;
        this.hints =
                new RenderingHints(
                        SVGHints.KEY_IMAGE_HANDLING, SVGHints.VALUE_IMAGE_HANDLING_EMBED);
        this.elementIDs = new HashSet<>();
    }

    /**
     * <p>Creates a new instance that is a child of the supplied parent.
     *
     * @param parent the parent ({@code null} not permitted).
     */
    private SVGGraphics2D(final SVGGraphics2D parent) {
        this(parent.width, parent.height, parent.units, parent.sb);
        this.shapeRendering = parent.shapeRendering;
        this.textRendering = parent.textRendering;
        this.fontMapper = parent.fontMapper;
        getRenderingHints().add(parent.hints);
        this.checkStrokeControlHint = parent.checkStrokeControlHint;
        setTransformDP(parent.transformDP);
        setGeometryDP(parent.geometryDP);
        this.defsKeyPrefix = parent.defsKeyPrefix;
        this.gradientPaints = parent.gradientPaints;
        this.linearGradientPaints = parent.linearGradientPaints;
        this.radialGradientPaints = parent.radialGradientPaints;
        this.clipPaths = parent.clipPaths;
        this.filePrefix = parent.filePrefix;
        this.fileSuffix = parent.fileSuffix;
        this.imageElements = parent.imageElements;
        this.zeroStrokeWidth = parent.zeroStrokeWidth;
        // Without this a copy falls back to sniffing the SVG for a background colour to
        // guess the theme, and a line-only graph has no fill to sniff: it was detected as
        // CLASSIC and rendered with the wrong text and series colours. create() copies
        // through here, so the theme has to travel with every field it travels with.
        this.themeName = parent.themeName;
    }

    /**
     * <p>Returns the width for the SVG element, specified in the constructor. This value will be
     * written to the SVG element returned by the {@link #getSVGElement} method.
     *
     * @return The width for the SVG element.
     */
    public int getWidth() {
        return this.width;
    }

    /**
     * <p>Returns the height for the SVG element, specified in the constructor. This value will be
     * written to the SVG element returned by the {@link #getSVGElement} method.
     *
     * @return The height for the SVG element.
     */
    public int getHeight() {
        return this.height;
    }

    /**
     * <p>
     * Returns the units for the width and height of the SVG element's viewport, as specified in the
     * constructor. The default value is {@code null}).
     *
     * @return The units (possibly {@code null}).
     * @since 3.2
     */
    public SVGUnits getUnits() {
        return this.units;
    }

    /**
     * <p>
     * Returns the value of the 'shape-rendering' property that will be written to the SVG element.
     * The default value is "auto".
     *
     * @return The shape rendering property.
     * @since 2.0
     */
    public String getShapeRendering() {
        return this.shapeRendering;
    }

    /**
     * <p>Sets the value of the 'shape-rendering' property that will be written to the SVG element.
     * Permitted values are "auto", "crispEdges", "geometricPrecision", "inherit" and
     * "optimizeSpeed".
     *
     * @param value the new value.
     * @since 2.0
     */
    public void setShapeRendering(String value) {
        if (!value.equals("auto")
                && !value.equals("crispEdges")
                && !value.equals("geometricPrecision")
                && !value.equals("optimizeSpeed")) {
            throw new IllegalArgumentException("Unrecognised value: " + value);
        }
        this.shapeRendering = value;
        this.strokeStyleCacheValid = false;
    }

    /**
     * <p>
     * Returns the value of the 'text-rendering' property that will be written to the SVG element.
     * The default value is "auto".
     *
     * @return The text rendering property.
     * @since 2.0
     */
    public String getTextRendering() {
        return this.textRendering;
    }

    /**
     * <p>Sets the value of the 'text-rendering' property that will be written to the SVG element.
     * Permitted values are "auto", "optimizeSpeed", "optimizeLegibility" and "geometricPrecision".
     *
     * @param value the new value.
     * @since 2.0
     */
    public void setTextRendering(String value) {
        if (!value.equals("auto")
                && !value.equals("optimizeSpeed")
                && !value.equals("optimizeLegibility")
                && !value.equals("geometricPrecision")) {
            throw new IllegalArgumentException("Unrecognised value: " + value);
        }
        this.textRendering = value;
    }

    /**
     * <p>Returns the flag that controls whether or not this object will observe the {@code
     * KEY_STROKE_CONTROL} rendering hint. The default value is {@code true}.
     *
     * @return {@code true} if the {@code KEY_STROKE_CONTROL} rendering hint is
     *         honoured, which it is by default.
     * @see #setCheckStrokeControlHint(boolean)
     * @since 2.0
     */
    public boolean getCheckStrokeControlHint() {
        return this.checkStrokeControlHint;
    }

    /**
     * <p>Sets the flag that controls whether or not this object will observe the {@code
     * KEY_STROKE_CONTROL} rendering hint. When enabled (the default), a hint to normalise strokes
     * will write a {@code stroke-style} attribute with the value {@code crispEdges}.
     *
     * @param check the new flag value.
     * @see #getCheckStrokeControlHint()
     * @since 2.0
     */
    public void setCheckStrokeControlHint(boolean check) {
        this.checkStrokeControlHint = check;
        this.strokeStyleCacheValid = false;
    }

    /**
     * <p>Returns the prefix used for all keys in the DEFS element. The default value is {@code "_"+
     * String.valueOf(System.nanoTime())}.
     *
     * @return The prefix string (never {@code null}).
     * @since 1.9
     */
    public String getDefsKeyPrefix() {
        return this.defsKeyPrefix;
    }

    /**
     * <p>
     * Sets the prefix that will be used for all keys in the DEFS element. If required, this must be
     * set immediately after construction (before any content generation methods have been called).
     *
     * @param prefix the prefix ({@code null} not permitted).
     * @since 1.9
     */
    public void setDefsKeyPrefix(String prefix) {
        Args.nullNotPermitted(prefix, "prefix");
        this.defsKeyPrefix = prefix;
    }

    /**
     * <p>Returns the number of decimal places used to write the transformation matrices in the SVG
     * output. The default value is 6.
     *
     * <p>Note that there is a separate attribute to control the number of decimal places for
     * geometrical elements in the output (see {@link #getGeometryDP}).
     *
     * @return The number of decimal places.
     * @see #setTransformDP(int)
     */
    public int getTransformDP() {
        return this.transformDP;
    }

    /**
     * <p>Sets the number of decimal places used to write the transformation matrices in the SVG
     * output. Values in the range 1 to 10 will be used to configure a formatter to that number of
     * decimal places, for all other values we revert to the normal {@code String} conversion of
     * {@code double} primitives (approximately 16 decimals places).
     *
     * <p>Note that there is a separate attribute to control the number of decimal places for
     * geometrical elements in the output (see {@link #setGeometryDP(int)}).
     *
     * @param dp the number of decimal places (normally 1 to 10).
     * @see #getTransformDP()
     */
    public void setTransformDP(final int dp) {
        this.transformDP = dp;
    }

    /**
     * <p>
     * Returns the number of decimal places used to write the coordinates of geometrical shapes. The
     * default value is 2.
     *
     * <p>Note that there is a separate attribute to control the number of decimal places for
     * transform matrices in the output (see {@link #getTransformDP}).
     *
     * @return The number of decimal places.
     */
    public int getGeometryDP() {
        return this.geometryDP;
    }

    /**
     * <p>
     * Sets the number of decimal places used to write the coordinates of geometrical shapes in the
     * SVG output. Values in the range 1 to 10 will be used to configure a formatter to that number
     * of decimal places, for all other values we revert to the normal String conversion of double
     * primitives (approximately 16 decimals places).
     *
     * <p>Note that there is a separate attribute to control the number of decimal places for
     * transform matrices in the output (see {@link #setTransformDP(int)}).
     *
     * @param dp the number of decimal places (normally 1 to 10).
     */
    public void setGeometryDP(final int dp) {
        this.geometryDP = dp;
    }

    /**
     * <p>
     * Returns the prefix used to generate a filename for an image that is referenced from, rather
     * than embedded in, the SVG element.
     *
     * @return The file prefix (never {@code null}).
     * @since 1.5
     */
    public String getFilePrefix() {
        return this.filePrefix;
    }

    /**
     * <p>Sets the prefix used to generate a filename for any image that is referenced from the SVG
     * element.
     *
     * @param prefix the new prefix ({@code null} not permitted).
     * @since 1.5
     */
    public void setFilePrefix(String prefix) {
        Args.nullNotPermitted(prefix, "prefix");
        this.filePrefix = prefix;
    }

    /**
     * <p>
     * Returns the suffix used to generate a filename for an image that is referenced from, rather
     * than embedded in, the SVG element.
     *
     * @return The file suffix (never {@code null}).
     * @since 1.5
     */
    public String getFileSuffix() {
        return this.fileSuffix;
    }

    /**
     * <p>Sets the suffix used to generate a filename for any image that is referenced from the SVG
     * element.
     *
     * @param suffix the new prefix ({@code null} not permitted).
     * @since 1.5
     */
    public void setFileSuffix(String suffix) {
        Args.nullNotPermitted(suffix, "suffix");
        this.fileSuffix = suffix;
    }

    /**
     * <p>Returns the width to use for the SVG stroke when the AWT stroke specified has a zero width
     * (the default value is {@code 0.1}). In the Java specification for {@code BasicStroke} it
     * states "If width is set to 0.0f, the stroke is rendered as the thinnest possible line for the
     * target device and the antialias hint setting." We don't have a means to implement that
     * accurately since we must specify a fixed width.
     *
     * @return the stroke width, in user units, used when the AWT stroke has zero width
     * @since 1.9
     */
    public double getZeroStrokeWidth() {
        return this.zeroStrokeWidth;
    }

    /**
     * <p>Sets the width to use for the SVG stroke when the current AWT stroke has a width of 0.0.
     *
     * @param width the new width (must be 0 or greater).
     * @since 1.9
     */
    public void setZeroStrokeWidth(double width) {
        if (width < 0.0) {
            throw new IllegalArgumentException("Width cannot be negative.");
        }
        this.zeroStrokeWidth = width;
    }

    /**
     * <p>Returns the device configuration associated with this {@code Graphics2D}.
     *
     * @return The graphics configuration.
     */
    @Override
    public GraphicsConfiguration getDeviceConfiguration() {
        if (this.deviceConfiguration == null) {
            this.deviceConfiguration = new SVGGraphicsConfiguration(this.width, this.height);
        }
        return this.deviceConfiguration;
    }

    /**
     * <p>
     * Creates a new graphics object that is a copy of this graphics object (except that it has not
     * accumulated the drawing operations). Not sure yet when or why this would be useful when
     * creating SVG output. Note that the {@code fontMapper} object ({@link #getFontMapper}) is
     * shared between the existing instance and the new one.
     *
     * @return A new graphics object.
     */
    @Override
    public Graphics create() {
        SVGGraphics2D copy = new SVGGraphics2D(this);
        copy.themeName = this.themeName;
        copy.setRenderingHints(getRenderingHints());
        copy.setTransform(getTransform());
        copy.setClip(getClip());
        copy.setPaint(getPaint());
        copy.setColor(getColor());
        copy.setComposite(getComposite());
        copy.setStroke(getStroke());
        copy.setFont(getFont());
        copy.setBackground(getBackground());
        copy.setFilePrefix(getFilePrefix());
        copy.setFileSuffix(getFileSuffix());
        return copy;
    }

    /**
     * <p>Returns the paint used to draw or fill shapes (or text). The default value is {@link
     * Color#BLACK}.
     *
     * @return The paint (never {@code null}).
     * @see #setPaint(java.awt.Paint)
     */
    @Override
    public Paint getPaint() {
        return this.paint;
    }

    /**
     * <p>Sets the paint used to draw or fill shapes (or text). If {@code paint} is an instance of
     * {@code Color}, this method will also update the current color attribute (see {@link
     * #getColor()}). If you pass {@code null} to this method, it does nothing (in accordance with
     * the JDK specification).
     *
     * @param paint the paint ({@code null} is permitted but ignored).
     * @see #getPaint()
     */
    @Override
    public void setPaint(Paint paint) {
        if (paint == null) {
            return;
        }
        this.paint = paint;
        this.strokeStyleCacheValid = false;
        this.fillStyleCacheValid = false;
        this.gradientPaintRef = null;
        if (paint instanceof Color) {
            setColor((Color) paint);
        } else if (paint instanceof GradientPaint) {
            GradientPaint gp = (GradientPaint) paint;
            GradientPaintKey key = new GradientPaintKey(gp);
            String ref = this.gradientPaints.get(key);
            if (ref == null) {
                int count = this.gradientPaints.keySet().size();
                String id = this.defsKeyPrefix + "gp" + count;
                this.elementIDs.add(id);
                this.gradientPaints.put(key, id);
                this.gradientPaintRef = id;
            } else {
                this.gradientPaintRef = ref;
            }
        } else if (paint instanceof LinearGradientPaint) {
            LinearGradientPaint lgp = (LinearGradientPaint) paint;
            LinearGradientPaintKey key = new LinearGradientPaintKey(lgp);
            String ref = this.linearGradientPaints.get(key);
            if (ref == null) {
                int count = this.linearGradientPaints.keySet().size();
                ref = this.defsKeyPrefix + "lgp" + count;
                this.elementIDs.add(ref);
                this.linearGradientPaints.put(key, ref);
            }
            this.gradientPaintRef = ref;
        } else if (paint instanceof RadialGradientPaint) {
            RadialGradientPaint rgp = (RadialGradientPaint) paint;
            RadialGradientPaintKey key = new RadialGradientPaintKey(rgp);
            String ref = this.radialGradientPaints.get(key);
            if (ref == null) {
                int count = this.radialGradientPaints.keySet().size();
                ref = this.defsKeyPrefix + "rgp" + count;
                this.elementIDs.add(ref);
                this.radialGradientPaints.put(key, ref);
            }
            this.gradientPaintRef = ref;
        }
    }

    /**
     * <p>Returns the foreground color. This method exists for backwards compatibility in AWT, you
     * should use the {@link #getPaint} method.
     *
     * @return The foreground color (never {@code null}).
     * @see #getPaint()
     */
    @Override
    public Color getColor() {
        return this.color;
    }

    /**
     * <p>
     * Sets the foreground color. This method exists for backwards compatibility in AWT, you should
     * use the {@link #setPaint(java.awt.Paint)} method.
     *
     * @param c the color ({@code null} permitted but ignored).
     * @see #setPaint(java.awt.Paint)
     */
    @Override
    public void setColor(Color c) {
        if (c == null) {
            return;
        }
        this.color = c;
        this.paint = c;
    }

    /**
     * <p>
     * Returns the background color. The default value is {@link Color#BLACK}. This is used by the
     * {@link #clearRect(int, int, int, int)} method.
     *
     * @return The background color (possibly {@code null}).
     * @see #setBackground(java.awt.Color)
     */
    @Override
    public Color getBackground() {
        return this.background;
    }

    /**
     * <p>
     * Sets the background color. This is used by the {@link #clearRect(int, int, int, int)} method.
     * The reference implementation allows {@code null} for the background color so we allow that
     * too (but for that case, the clearRect method will do nothing).
     *
     * @param color the color ({@code null} permitted).
     * @see #getBackground()
     */
    @Override
    public void setBackground(Color color) {
        this.background = color;
    }

    /**
     * <p>Returns the current composite.
     *
     * @return The current composite (never {@code null}).
     * @see #setComposite(java.awt.Composite)
     */
    @Override
    public Composite getComposite() {
        return this.composite;
    }

    /**
     * <p>Sets the composite (only {@code AlphaComposite} is handled).
     *
     * @param comp the composite ({@code null} not permitted).
     * @see #getComposite()
     */
    @Override
    public void setComposite(Composite comp) {
        if (comp == null) {
            throw new IllegalArgumentException("Null 'comp' argument.");
        }
        this.composite = comp;
        this.strokeStyleCacheValid = false;
        this.fillStyleCacheValid = false;
    }

    /**
     * <p>Returns the current stroke (used when drawing shapes).
     *
     * @return The current stroke (never {@code null}).
     * @see #setStroke(java.awt.Stroke)
     */
    @Override
    public Stroke getStroke() {
        return this.stroke;
    }

    /**
     * <p>Sets the stroke that will be used to draw shapes.
     *
     * @param s the stroke ({@code null} not permitted).
     * @see #getStroke()
     */
    @Override
    public void setStroke(Stroke s) {
        if (s == null) {
            throw new IllegalArgumentException("Null 's' argument.");
        }
        this.stroke = s;
        this.strokeStyleCacheValid = false;
    }

    /**
     * <p>Returns the current value for the specified hint. See the {@link SVGHints} class for
     * information about the hints that can be used with {@code SVGGraphics2D}.
     *
     * @param hintKey the hint key ({@code null} permitted, but the result will be {@code null}
     *                also).
     * @return The current value for the specified hint (possibly {@code null}).
     * @see #setRenderingHint(java.awt.RenderingHints.Key, java.lang.Object)
     */
    @Override
    public Object getRenderingHint(RenderingHints.Key hintKey) {
        return this.hints.get(hintKey);
    }

    /**
     * <p>Sets the value for a hint. See the {@link SVGHints} class for information about the hints
     * that can be used with this implementation.
     *
     * @param hintKey the hint key ({@code null} not permitted).
     * @param hintValue the hint value.
     * @see #getRenderingHint(java.awt.RenderingHints.Key)
     */
    @Override
    public void setRenderingHint(RenderingHints.Key hintKey, Object hintValue) {
        if (hintKey == null) {
            throw new NullPointerException("Null 'hintKey' not permitted.");
        }
        // KEY_BEGIN_GROUP and KEY_END_GROUP are handled as special cases that
        // never get stored in the hints map...
        if (SVGHints.isBeginGroupKey(hintKey)) {
            String groupId = null;
            String ref = null;
            List<Entry> otherKeysAndValues = null;
            if (hintValue instanceof String) {
                groupId = (String) hintValue;
            } else if (hintValue instanceof Map) {
                Map hintValueMap = (Map) hintValue;
                groupId = (String) hintValueMap.get("id");
                ref = (String) hintValueMap.get("ref");
                for (final Object obj : hintValueMap.entrySet()) {
                    final Entry e = (Entry) obj;
                    final Object key = e.getKey();
                    if ("id".equals(key) || "ref".equals(key)) {
                        continue;
                    }
                    if (otherKeysAndValues == null) {
                        otherKeysAndValues = new ArrayList<>();
                    }
                    otherKeysAndValues.add(e);
                }
            }
            this.sb.append("<g");
            if (groupId != null) {
                if (this.elementIDs.contains(groupId)) {
                    throw new IllegalArgumentException(
                            "The group id (" + groupId + ") is not unique.");
                } else {
                    this.sb.append(" id=\"").append(groupId).append("\"");
                    this.elementIDs.add(groupId);
                }
            }
            if (ref != null) {
                this.sb.append(" jfreesvg:ref=\"");
                this.sb.append(SVGUtils.escapeForXML(ref)).append("\"");
            }
            if (otherKeysAndValues != null) {
                for (final Entry e : otherKeysAndValues) {
                    this.sb
                        .append(" ")
                        .append(e.getKey())
                        .append("=\"")
                        .append(SVGUtils.escapeForXML(String.valueOf(e.getValue())))
                        .append("\"");
                }
            }
            this.sb.append(">");
        } else if (SVGHints.isEndGroupKey(hintKey)) {
            this.sb.append("</g>\n");
        } else if (SVGHints.isElementTitleKey(hintKey) && (hintValue != null)) {
            this.sb
                .append("<title>")
                .append(SVGUtils.escapeForXML(String.valueOf(hintValue)))
                .append("</title>");
        } else {
            this.hints.put(hintKey, hintValue);
            if (RenderingHints.KEY_STROKE_CONTROL.equals(hintKey)) {
                this.strokeStyleCacheValid = false;
            }
        }
    }

    /**
     * <p>
     * Returns a copy of the rendering hints. Modifying the returned copy will have no impact on the
     * state of this {@code Graphics2D} instance.
     *
     * @return The rendering hints (never {@code null}).
     * @see #setRenderingHints(java.util.Map)
     */
    @Override
    public RenderingHints getRenderingHints() {
        return (RenderingHints) this.hints.clone();
    }

    /**
     * <p>Sets the rendering hints to the specified collection.
     *
     * @param hints the new set of hints ({@code null} not permitted).
     * @see #getRenderingHints()
     */
    @Override
    public void setRenderingHints(Map<?, ?> hints) {
        this.hints.clear();
        addRenderingHints(hints);
        this.strokeStyleCacheValid = false;
    }

    /**
     * <p>Adds all the supplied rendering hints.
     *
     * @param hints the hints ({@code null} not permitted).
     */
    @Override
    public void addRenderingHints(Map<?, ?> hints) {
        this.hints.putAll(hints);
        if (hints.containsKey(RenderingHints.KEY_STROKE_CONTROL)) {
            this.strokeStyleCacheValid = false;
        }
    }

    /**
     * <p>A utility method that appends an optional element id if one is specified via the rendering
     * hints.
     *
     * @param sb the string builder ({@code null} not permitted).
     */
    private void appendOptionalElementIDFromHint(StringBuilder sb) {
        String elementID = (String) this.hints.get(SVGHints.KEY_ELEMENT_ID);
        if (elementID != null) {
            this.hints.put(SVGHints.KEY_ELEMENT_ID, null); // clear it
            if (this.elementIDs.contains(elementID)) {
                throw new IllegalStateException(
                        "The element id " + elementID + " is already used.");
            } else {
                this.elementIDs.add(elementID);
            }
            this.sb.append("id=\"").append(elementID).append("\" ");
        }
    }

    /**
     * <p>
     * Draws the specified shape with the current {@code paint} and {@code stroke}. There is direct
     * handling for {@code Line2D}, {@code Rectangle2D}, {@code Ellipse2D} and {@code Path2D}. All
     * other shapes are mapped to a {@code GeneralPath} and then drawn (effectively as {@code
     * Path2D} objects).
     *
     * @param s the shape ({@code null} not permitted).
     * @see #fill(java.awt.Shape)
     */
    @Override
    public void draw(Shape s) {
        // if the current stroke is not a BasicStroke then it is handled as
        // a special case
        if (!(this.stroke instanceof BasicStroke)) {
            fill(this.stroke.createStrokedShape(s));
            return;
        }
        if (s instanceof Line2D) {
            Line2D l = (Line2D) s;
            String x1 = geomDP(l.getX1());
            String x2 = geomDP(l.getX2());
            String y1 = geomDP(l.getY1());
            String y2 = geomDP(l.getY2());
            String style = strokeStyle();
            if (!style.contains("stroke-opacity:0;")
                    && !style.contains("stroke-width:0.1;")) {
                this.sb.append("<line ");
                appendOptionalElementIDFromHint(this.sb);
                this.sb
                    .append("x1=\"")
                    .append(x1)
                    .append("\" y1=\"")
                    .append(y1)
                    .append("\" x2=\"")
                    .append(x2)
                    .append("\" y2=\"")
                    .append(y2)
                    .append("\" style=\"")
                    .append(style)
                    .append("\" ");
                if (!this.transform.isIdentity()) {
                    this.sb
                            .append("transform=\"")
                            .append(getSVGTransform(this.transform))
                            .append("\" ");
                }
                this.sb.append(getClipPathRef()).append("/>");
            }
        } else if (s instanceof Rectangle2D) {
            Rectangle2D r = (Rectangle2D) s;
            String style = strokeStyle();
            if (!style.contains("fill-opacity:0\"")) {
                this.sb.append("<rect ");
                appendOptionalElementIDFromHint(this.sb);
                this.sb
                    .append("x=\"")
                    .append(geomDP(r.getX()))
                    .append("\" y=\"")
                    .append(geomDP(r.getY()))
                    .append("\" width=\"")
                    .append(geomDP(r.getWidth()))
                    .append("\" height=\"")
                    .append(geomDP(r.getHeight()))
                    .append("\" ")
                    .append("style=\"")
                    .append(style)
                    .append("fill:none")
                    .append("\" ");
                if (!this.transform.isIdentity()) {
                    this.sb
                        .append("transform=\"")
                        .append(getSVGTransform(this.transform))
                        .append("\" ");
                }
                this.sb.append(getClipPathRef());
                this.sb.append("/>");
            }
        } else if (s instanceof Ellipse2D) {
            Ellipse2D e = (Ellipse2D) s;
            this.sb.append("<ellipse ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("cx=\"")
                .append(geomDP(e.getCenterX()))
                .append("\" cy=\"")
                .append(geomDP(e.getCenterY()))
                .append("\" rx=\"")
                .append(geomDP(e.getWidth() / 2.0))
                .append("\" ry=\"")
                .append(geomDP(e.getHeight() / 2.0))
                .append("\" ")
                .append("style=\"")
                .append(strokeStyle())
                .append("fill:none")
                .append("\" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb.append(getClipPathRef())
                   .append("/>");
        } else if (s instanceof Path2D) {
            Path2D path = (Path2D) s;
            String style = strokeStyle();
            if (this.glowEnabled) {
                this.sb.append("<path filter=\"url(#glow)\" fill=\"none\" style=\"")
                       .append(style)
                       .append("fill:none\" ")
                       .append(getClipPathRef())
                       .append(" ")
                       .append(getSVGPathData(path))
                       .append("/>");
            }
            this.sb.append("<g fill=\"none\" ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb.append("style=\"").append(style).append("fill:none").append("\" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb
                .append(getClipPathRef())
                .append(">")
                .append("<path ")
                .append(getSVGPathData(path))
                .append("/>")
                .append("</g>");
        } else {
            draw(new GeneralPath(s)); // handled as a Path2D next time through
        }
    }

    /**
     * <p>
     * Fills the specified shape with the current {@code paint}. There is direct handling for {@code
     * Rectangle2D}, {@code Ellipse2D} and {@code Path2D}. All other shapes are mapped to a {@code
     * GeneralPath} and then filled.
     *
     * @param s the shape ({@code null} not permitted).
     * @see #draw(java.awt.Shape)
     */
    @Override
    public void fill(Shape s) {
        if (s instanceof Rectangle2D) {
            Rectangle2D r = (Rectangle2D) s;
            if (r.isEmpty()) {
                return;
            }
            this.sb.append("<rect ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("x=\"")
                .append(geomDP(r.getX()))
                .append("\" y=\"")
                .append(geomDP(r.getY()))
                .append("\" width=\"")
                .append(geomDP(r.getWidth()))
                .append("\" height=\"")
                .append(geomDP(r.getHeight()))
                .append("\" ");
            this.sb.append("style=\"").append(getSVGFillStyle()).append("\" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb.append(getClipPathRef()).append("/>");
        } else if (s instanceof Ellipse2D) {
            Ellipse2D e = (Ellipse2D) s;
            this.sb.append("<ellipse ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("cx=\"")
                .append(geomDP(e.getCenterX()))
                .append("\" cy=\"")
                .append(geomDP(e.getCenterY()))
                .append("\" rx=\"")
                .append(geomDP(e.getWidth() / 2.0))
                .append("\" ry=\"")
                .append(geomDP(e.getHeight() / 2.0))
                .append("\" ")
                .append("style=\"")
                .append(getSVGFillStyle())
                .append("\" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb.append(getClipPathRef()).append("/>");
        } else if (s instanceof Path2D) {
            Path2D path = (Path2D) s;
            this.sb.append("<g ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("style=\"")
                .append(getSVGFillStyle())
                .append(";stroke:none")
                .append("\" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb
                .append(getClipPathRef())
                .append(">")
                .append("<path ")
                .append(getSVGPathData(path))
                .append("/>")
                .append("</g>");
        } else {
            fill(new GeneralPath(s)); // handled as a Path2D next time through
        }
    }

    /**
     * <p>Creates an SVG path string for the supplied Java2D path.
     *
     * @param path the path ({@code null} not permitted).
     * @return An SVG path string.
     */
    private String getSVGPathData(Path2D path) {
        return getSVGPathDataRaw(path);
    }

    /**
     * <p>Convert a Path2D to SVG path data without smoothing (original behavior).
     *
     * @param path the path to convert
     * @return the s v g path data raw
     */
    private String getSVGPathDataRaw(Path2D path) {
        StringBuilder b = new StringBuilder("d=\"");
        float[] coords = new float[6];
        boolean first = true;
        float prevX = 0;
        float prevY = 0;
        PathIterator iterator = path.getPathIterator(null);
        while (!iterator.isDone()) {
            int type = iterator.currentSegment(coords);
            switch (type) {
                case (PathIterator.SEG_MOVETO):
                    if (first) {
                        b.append("M").append((int) coords[0]).append(" ").append((int) coords[1]);
                        prevX = coords[0];
                        prevY = coords[1];
                        first = false;
                    } else {
                        b.append("m")
                         .append((int) (coords[0] - prevX))
                         .append(" ")
                         .append((int) (coords[1] - prevY));
                        prevX = coords[0];
                        prevY = coords[1];
                    }
                    break;
                case (PathIterator.SEG_LINETO):
                    b.append("l")
                     .append((int) (coords[0] - prevX))
                     .append(" ")
                     .append((int) (coords[1] - prevY));
                    prevX = coords[0];
                    prevY = coords[1];
                    break;
                case (PathIterator.SEG_QUADTO):
                    // Every pair is relative to the current point, not to the previous
                    // pair (SVG 1.1 8.3.1). Deriving the control point from the
                    // already-relative first pair puts it somewhere else entirely.
                    b.append("q")
                     .append((int) (coords[0] - prevX))
                     .append(" ")
                     .append((int) (coords[1] - prevY))
                     .append(" ")
                     .append((int) (coords[2] - prevX))
                     .append(" ")
                     .append((int) (coords[3] - prevY));
                    prevX = coords[2];
                    prevY = coords[3];
                    break;
                case (PathIterator.SEG_CUBICTO):
                    // All three pairs are relative to the current point (SVG 1.1 8.3.1).
                    // Chaining them off the previous pair shifted the control points and
                    // desynchronised the running endpoint, so the error accumulated along
                    // the whole curve: the trace came out short and never reached the far
                    // edge of the plot. Line and curve commands share the relative form,
                    // so only the curves were affected.
                    b.append("c")
                     .append((int) (coords[0] - prevX))
                     .append(" ")
                     .append((int) (coords[1] - prevY))
                     .append(" ")
                     .append((int) (coords[2] - prevX))
                     .append(" ")
                     .append((int) (coords[3] - prevY))
                     .append(" ")
                     .append((int) (coords[4] - prevX))
                     .append(" ")
                     .append((int) (coords[5] - prevY));
                    prevX = coords[4];
                    prevY = coords[5];
                    break;
                case (PathIterator.SEG_CLOSE):
                    b.append("Z");
                    break;
                default:
                    break;
            }
            iterator.next();
        }
        return b.append("\"").toString();
    }

    /**
     * <p>
     * Returns the current alpha (transparency) in the range 0.0 to 1.0. If the current composite is
     * an {@link AlphaComposite} we read the alpha value from there, otherwise this method returns
     * 1.0.
     *
     * @return The current alpha (transparency) in the range 0.0 to 1.0.
     */
    private float getAlpha() {
        float alpha = 1.0f;
        if (this.composite instanceof AlphaComposite) {
            AlphaComposite ac = (AlphaComposite) this.composite;
            alpha = ac.getAlpha();
        }
        return alpha;
    }

    /**
     * <p>Returns an SVG color string based on the current paint. To handle {@code GradientPaint} we
     * rely on the {@code setPaint()} method having set the {@code gradientPaintRef} attribute.
     *
     * @return An SVG color string.
     */
    private String svgColorStr() {
        String result = "black;";
        if (this.paint instanceof Color) {
            return rgbColorStr((Color) this.paint);
        } else if (this.paint instanceof GradientPaint
                || this.paint instanceof LinearGradientPaint
                || this.paint instanceof RadialGradientPaint) {
            return "url(#" + this.gradientPaintRef + ")";
        }
        return result;
    }

    /**
     * <p>Returns the SVG RGB color string for the specified color.
     *
     * @param c the color ({@code null} not permitted).
     * @return The SVG RGB color string.
     */
    private String rgbColorStr(Color c) {
        StringBuilder b = new StringBuilder("rgb(");
        b.append(c.getRed())
         .append(",")
         .append(c.getGreen())
         .append(",")
         .append(c.getBlue())
         .append(")");
        return b.toString();
    }

    /** <p>SVG name of the default stroke cap. */
    private static final String DEFAULT_STROKE_CAP = "butt";
    /** <p>SVG name of the default stroke join. */
    private static final String DEFAULT_STROKE_JOIN = "miter";

    /**
     * <p>Returns a stroke style string based on the current stroke and alpha settings.
     *
     * @return A stroke style string.
     */
    private String strokeStyle() {
        if (this.strokeStyleCacheValid) {
            return this.strokeStyleCache;
        }
        double strokeWidth = 1.0f;
        String strokeCap = DEFAULT_STROKE_CAP;
        String strokeJoin = DEFAULT_STROKE_JOIN;
        float[] dashArray = new float[0];
        DecimalFormat df = new DecimalFormat("#.##");
        if (this.stroke instanceof BasicStroke) {
            BasicStroke bs = (BasicStroke) this.stroke;
            strokeWidth = bs.getLineWidth() > 0.0 ? bs.getLineWidth() : this.zeroStrokeWidth;
            switch (bs.getEndCap()) {
                case BasicStroke.CAP_ROUND:
                    strokeCap = "round";
                    break;
                case BasicStroke.CAP_SQUARE:
                    strokeCap = "square";
                    break;
                case BasicStroke.CAP_BUTT:
                default:
                    // already set to "butt"
            }
            switch (bs.getLineJoin()) {
                case BasicStroke.JOIN_BEVEL:
                    strokeJoin = "bevel";
                    break;
                case BasicStroke.JOIN_ROUND:
                    strokeJoin = "round";
                    break;
                case BasicStroke.JOIN_MITER:
                default:
                    // already set to "miter"
            }
            dashArray = bs.getDashArray();
        }
        StringBuilder b = new StringBuilder();
        if (strokeWidth != 1.0f) {
            b.append("stroke-width:").append(strokeWidth).append(";");
        }
        if (!(this.getPaint() instanceof Color
                && ((Color) this.getPaint()).getRGB() == Color.BLACK.getRGB())) {
            b.append("stroke:").append(svgColorStr()).append(";");
        }
        if (!df.format(getColorAlpha() * getAlpha()).equals("1")) {
            b.append("stroke-opacity:").append(df.format(getColorAlpha() * getAlpha())).append(";");
        }
        if (!strokeCap.equals(DEFAULT_STROKE_CAP)) {
            b.append("stroke-linecap:").append(strokeCap).append(";");
        }
        if (!strokeJoin.equals(DEFAULT_STROKE_JOIN)) {
            b.append("stroke-linejoin:").append(strokeJoin).append(";");
        }
        if (dashArray != null && dashArray.length != 0) {
            b.append("stroke-dasharray:");
            for (int i = 0; i < dashArray.length; i++) {
                if (i != 0) b.append(",");
                b.append(dashArray[i]);
            }
            b.append(";");
        }
        if (this.checkStrokeControlHint) {
            Object hint = getRenderingHint(RenderingHints.KEY_STROKE_CONTROL);
            if (RenderingHints.VALUE_STROKE_NORMALIZE.equals(hint)
                    && !this.shapeRendering.equals("crispEdges")) {
                b.append("shape-rendering:crispEdges;");
            }
            if (RenderingHints.VALUE_STROKE_PURE.equals(hint)
                    && !this.shapeRendering.equals("geometricPrecision")) {
                b.append("shape-rendering:geometricPrecision;");
            }
        }
        this.strokeStyleCache = b.toString();
        this.strokeStyleCacheValid = true;
        return this.strokeStyleCache;
    }

    /**
     * <p>Returns the alpha value of the current {@code paint}, or {@code 1.0f} if it is not an
     * instance of {@code Color}.
     *
     * @return The alpha value (in the range {@code 0.0} to {@code 1.0}.
     */
    private float getColorAlpha() {
        if (this.paint instanceof Color) {
            Color c = (Color) this.paint;
            return c.getAlpha() / 255.0f;
        }
        return 1f;
    }

    /**
     * <p>Returns a fill style string based on the current paint and alpha settings.
     *
     * @return A fill style string.
     */
    private String getSVGFillStyle() {
        if (this.fillStyleCacheValid) {
            return this.fillStyleCache;
        }
        DecimalFormat df = new DecimalFormat("#.##");
        StringBuilder b = new StringBuilder();
        b.append("fill:").append(svgColorStr()).append(";");
        b.append("fill-opacity:").append(df.format(getColorAlpha() * getAlpha()));
        this.fillStyleCache = b.toString();
        this.fillStyleCacheValid = true;
        return this.fillStyleCache;
    }

    /**
     * <p>Returns the current font used for drawing text.
     *
     * @return The current font (never {@code null}).
     * @see #setFont(java.awt.Font)
     */
    @Override
    public Font getFont() {
        return this.font;
    }

    /**
     * <p>Sets the font to be used for drawing text.
     *
     * @param font the font ({@code null} is permitted but ignored).
     * @see #getFont()
     */
    @Override
    public void setFont(Font font) {
        if (font == null) {
            return;
        }
        this.font = font;
    }

    /**
     * <p>
     * Returns the font mapper (an object that optionally maps font family names to alternates). The
     * default mapper will convert Java logical font names to the equivalent SVG generic font name,
     * and leave all other font names unchanged.
     *
     * @return The font mapper (never {@code null}).
     * @see #setFontMapper(org.jfree.svg.FontMapper)
     * @since 1.5
     */
    public FontMapper getFontMapper() {
        return this.fontMapper;
    }

    /**
     * <p>Sets the font mapper.
     *
     * @param mapper the font mapper ({@code null} not permitted).
     * @since 1.5
     */
    public void setFontMapper(FontMapper mapper) {
        Args.nullNotPermitted(mapper, "mapper");
        this.fontMapper = mapper;
    }

    /**
     * <p>Returns the font size units. The default value is {@code SVGUnits.PX}.
     *
     * @return The font size units.
     * @since 3.4
     */
    public SVGUnits getFontSizeUnits() {
        return this.fontSizeUnits;
    }

    /**
     * <p>
     * Sets the font size units. In general, if this method is used it should be called immediately
     * after the {@code SVGGraphics2D} instance is created and before any content is generated.
     *
     * @param fontSizeUnits the font size units ({@code null} not permitted).
     * @since 3.4
     */
    public void setFontSizeUnits(SVGUnits fontSizeUnits) {
        Args.nullNotPermitted(fontSizeUnits, "fontSizeUnits");
        this.fontSizeUnits = fontSizeUnits;
    }

    /**
     * <p>Returns a string containing font style info.
     *
     * @return A string containing font style info.
     */
    private String getSVGFontStyle() {
        DecimalFormat df = new DecimalFormat("#.##");
        StringBuilder b = new StringBuilder();
        b.append("fill:").append(svgColorStr()).append(";");
        b.append("fill-opacity:").append(df.format(getColorAlpha() * getAlpha())).append(";");
        String fontFamily = this.fontMapper.mapFont(this.font.getFamily());
        b.append("font-family:").append(fontFamily).append(";");
        b.append("font-size:").append(this.font.getSize()).append(this.fontSizeUnits).append(";");
        if (this.font.isBold()) {
            b.append(" font-weight:bold;");
        }
        if (this.font.isItalic()) {
            b.append(" font-style:italic;");
        }
        return b.toString();
    }

    /**
     * <p>Returns the font metrics for the specified font.
     *
     * @param f the font to measure; the metrics come from an offscreen 10x10 image.
     * @return The font metrics.
     */
    @Override
    public FontMetrics getFontMetrics(Font f) {
        if (this.fmImage == null) {
            this.fmImage = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
            this.fmImageG2D = this.fmImage.createGraphics();
            this.fmImageG2D.setRenderingHint(
                    RenderingHints.KEY_FRACTIONALMETRICS,
                    RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        }
        return this.fmImageG2D.getFontMetrics(f);
    }

    /**
     * <p>Returns the font render context.
     *
     * @return The font render context (never {@code null}).
     */
    @Override
    public FontRenderContext getFontRenderContext() {
        return this.fontRenderContext;
    }

    /**
     * <p>
     * Draws a string at {@code (x, y)}. The start of the text at the baseline level will be aligned
     * with the {@code (x, y)} point. <br>
     * <br>
     * Note that you can make use of the {@link SVGHints#KEY_TEXT_RENDERING} hint when drawing
     * strings (this is completely optional though).
     *
     * @param str the string ({@code null} not permitted).
     * @param x the user-space x-coordinate of the text baseline origin.
     * @param y the user-space y-coordinate of the text baseline origin.
     * @see #drawString(java.lang.String, float, float)
     */
    @Override
    public void drawString(String str, int x, int y) {
        drawString(str, (float) x, (float) y);
    }

    /**
     * <p>
     * Draws a string at {@code (x, y)}. The start of the text at the baseline level will be aligned
     * with the {@code (x, y)} point. <br>
     * <br>
     * Note that you can make use of the {@link SVGHints#KEY_TEXT_RENDERING} hint when drawing
     * strings (this is completely optional though).
     *
     * @param str the string ({@code null} not permitted).
     * @param x the user-space x-coordinate of the text baseline origin.
     * @param y the user-space y-coordinate of the text baseline origin.
     */
    @Override
    public void drawString(String str, float x, float y) {
        if (str == null) {
            throw new NullPointerException("Null 'str' argument.");
        }
        if (str.isEmpty()) {
            return;
        }
        if (!SVGHints.VALUE_DRAW_STRING_TYPE_VECTOR.equals(
                this.hints.get(SVGHints.KEY_DRAW_STRING_TYPE))) {
            this.sb.append("<g ");
            appendOptionalElementIDFromHint(this.sb);
            if (!this.transform.isIdentity()) {
                this.sb.append("transform=\"").append(getSVGTransform(this.transform)).append("\"");
            }
            this.sb
                .append("style=\"")
                .append(getSVGFontStyle())
                .append("\"")
                .append(" ")
                .append(getClipPathRef())
                .append(">")
                .append("<text ");
            if (str.endsWith("UTC")) {
                this.sb.append("id=\"date\" ");
            }
            this.sb
                .append("x=\"")
                .append(geomDP(x))
                .append("\" y=\"")
                .append(geomDP(y))
                .append("\">")
                .append(SVGUtils.escapeForXML(str)
                .replace("Min:", "<tspan class=\"bold\">Min:</tspan>")
                .replace("Avg:", "<tspan class=\"bold\">Avg:</tspan>")
                .replace("Max:", "<tspan class=\"bold\">Max:</tspan>")
                .replace("Now:", "<tspan class=\"bold\">Now:</tspan>"));
            this.sb.append("</text>").append("</g>");
        } else {
            AttributedString as = new AttributedString(str, this.font.getAttributes());
            drawString(as.getIterator(), x, y);
        }
    }

    /**
     * <p>Draws a string of attributed characters at {@code (x, y)}. The call is delegated to {@link
     * #drawString(AttributedCharacterIterator, float, float)}.
     *
     * @param iterator an iterator for the characters.
     * @param x the user-space x-coordinate of the text baseline origin.
     * @param y the user-space y-coordinate of the text baseline origin.
     */
    @Override
    public void drawString(AttributedCharacterIterator iterator, int x, int y) {
        drawString(iterator, (float) x, (float) y);
    }

    /**
     * <p>Draws a string of attributed characters at {@code (x, y)}.
     *
     * @param iterator an iterator over the characters ({@code null} not permitted).
     * @param x the user-space x-coordinate of the text baseline origin.
     * @param y the user-space y-coordinate of the text baseline origin.
     */
    @Override
    public void drawString(AttributedCharacterIterator iterator, float x, float y) {
        Set<Attribute> s = iterator.getAllAttributeKeys();
        if (!s.isEmpty()) {
            TextLayout layout = new TextLayout(iterator, getFontRenderContext());
            layout.draw(this, x, y);
        } else {
            StringBuilder strb = new StringBuilder();
            iterator.first();
            for (int i = iterator.getBeginIndex(); i < iterator.getEndIndex(); i++) {
                strb.append(iterator.current());
                iterator.next();
            }
            drawString(strb.toString(), x, y);
        }
    }

    /**
     * <p>Draws the specified glyph vector at the location {@code (x, y)}.
     *
     * @param g the glyph vector ({@code null} not permitted).
     * @param x the user-space x-coordinate at which to place the glyph outline origin.
     * @param y the user-space y-coordinate at which to place the glyph outline origin.
     */
    @Override
    public void drawGlyphVector(GlyphVector g, float x, float y) {
        fill(g.getOutline(x, y));
    }

    /**
     * <p>
     * Applies the translation {@code (tx, ty)}. This call is delegated to {@link #translate(double,
     * double)}.
     *
     * @param tx the horizontal translation in user units, applied to later drawing.
     * @param ty the vertical translation in user units, applied to later drawing.
     * @see #translate(double, double)
     */
    @Override
    public void translate(int tx, int ty) {
        translate((double) tx, (double) ty);
    }

    /**
     * <p>Applies the translation {@code (tx, ty)}.
     *
     * @param tx the horizontal translation in user units, applied to later drawing.
     * @param ty the vertical translation in user units, applied to later drawing.
     */
    @Override
    public void translate(double tx, double ty) {
        AffineTransform t = getTransform();
        t.translate(tx, ty);
        setTransform(t);
    }

    /**
     * <p>Applies a rotation (anti-clockwise) about {@code (0, 0)}.
     *
     * @param theta the rotation angle (in radians).
     */
    @Override
    public void rotate(double theta) {
        AffineTransform t = getTransform();
        t.rotate(theta);
        setTransform(t);
    }

    /**
     * <p>Applies a rotation (anti-clockwise) about {@code (x, y)}.
     *
     * @param theta the rotation angle (in radians).
     * @param x the user-space x-coordinate of the centre of rotation.
     * @param y the user-space y-coordinate of the centre of rotation.
     */
    @Override
    public void rotate(double theta, double x, double y) {
        translate(x, y);
        rotate(theta);
        translate(-x, -y);
    }

    /**
     * <p>Applies a scale transformation.
     *
     * @param sx the x-scaling factor.
     * @param sy the y-scaling factor.
     */
    @Override
    public void scale(double sx, double sy) {
        AffineTransform t = getTransform();
        t.scale(sx, sy);
        setTransform(t);
    }

    /**
     * <p>Applies a shear transformation. This is equivalent to the following call to the {@code
     * transform} method: <br>
     * <br>
     *
     * <ul>
     *   <li>{@code transform(AffineTransform.getShearInstance(shx, shy));}
     * </ul>
     *
     * @param shx the x-shear factor.
     * @param shy the y-shear factor.
     */
    @Override
    public void shear(double shx, double shy) {
        transform(AffineTransform.getShearInstance(shx, shy));
    }

    /**
     * <p>Applies this transform to the existing transform by concatenating it.
     *
     * @param t the transform ({@code null} not permitted).
     */
    @Override
    public void transform(AffineTransform t) {
        AffineTransform tx = getTransform();
        tx.concatenate(t);
        setTransform(tx);
    }

    /**
     * <p>Returns a copy of the current transform.
     *
     * @return A copy of the current transform (never {@code null}).
     * @see #setTransform(java.awt.geom.AffineTransform)
     */
    @Override
    public AffineTransform getTransform() {
        return (AffineTransform) this.transform.clone();
    }

    /**
     * <p>Sets the transform.
     *
     * @param t the new transform ({@code null} permitted, resets to the identity transform).
     * @see #getTransform()
     */
    @Override
    public void setTransform(AffineTransform t) {
        if (t == null) {
            this.transform = new AffineTransform();
        } else {
            this.transform = new AffineTransform(t);
        }
        this.clipRef = null;
    }

    /**
     * <p>Returns {@code true} if the rectangle (in device space) intersects with the shape (the
     * interior, if {@code onStroke} is {@code false}, otherwise the stroked outline of the shape).
     *
     * @param rect a rectangle (in device space).
     * @param s the shape to test; the current transform is applied to it first.
     * @param onStroke test the stroked outline only?
     * @return {@code true} if the rectangle intersects the transformed shape,
     *         testing the stroked outline when {@code onStroke} is {@code true}
     *         and the interior otherwise.
     */
    @Override
    public boolean hit(Rectangle rect, Shape s, boolean onStroke) {
        Shape ts;
        if (onStroke) {
            ts = this.transform.createTransformedShape(this.stroke.createStrokedShape(s));
        } else {
            ts = this.transform.createTransformedShape(s);
        }
        if (!rect.getBounds2D().intersects(ts.getBounds2D())) {
            return false;
        }
        Area a1 = new Area(rect);
        Area a2 = new Area(ts);
        a1.intersect(a2);
        return !a1.isEmpty();
    }

    /** <p>Does nothing in this {@code SVGGraphics2D} implementation. */
    @Override
    public void setPaintMode() {
        // do nothing
    }

    /**
     * <p>Does nothing in this {@code SVGGraphics2D} implementation.
     *
     * @param c the colour to XOR with - ignored, SVG output has no XOR mode
     */
    @Override
    public void setXORMode(Color c) {
        // do nothing
    }

    /**
     * <p>Returns the bounds of the user clipping region.
     *
     * @return The clip bounds (possibly {@code null}).
     * @see #getClip()
     */
    @Override
    public Rectangle getClipBounds() {
        if (this.clip == null) {
            return null;
        }
        return getClip().getBounds();
    }

    /**
     * <p>Returns the user clipping region. The initial default value is {@code null}.
     *
     * @return The user clipping region (possibly {@code null}).
     * @see #setClip(java.awt.Shape)
     */
    @Override
    public Shape getClip() {
        if (this.clip == null) {
            return null;
        }
        AffineTransform inv;
        try {
            inv = this.transform.createInverse();
            return inv.createTransformedShape(this.clip);
        } catch (NoninvertibleTransformException ex) {
            return null;
        }
    }

    /**
     * <p>Sets the user clipping region.
     *
     * @param shape the new user clipping region ({@code null} permitted).
     * @see #getClip()
     */
    @Override
    public void setClip(Shape shape) {
        // null is handled fine here...
        this.clip = this.transform.createTransformedShape(shape);
        this.clipRef = null;
    }

    /**
     * <p>Registers the clip so that we can later write out all the clip definitions in the DEFS
     * element.
     *
     * @param clip the clip (ignored if {@code null})
     * @return the clip's reference key, or null if there is no clip
     */
    private String registerClip(Shape clip) {
        if (clip == null) {
            this.clipRef = null;
            return null;
        }
        // generate the path
        String pathStr = getSVGPathData(new Path2D.Double(clip));
        int index = this.clipPaths.indexOf(pathStr);
        if (index < 0) {
            this.clipPaths.add(pathStr);
            index = this.clipPaths.size() - 1;
        }
        // return this.defsKeyPrefix + CLIP_KEY_PREFIX + index;
        return CLIP_KEY_PREFIX + index;
    }

    /**
     * <p>Formats a number for a transform value.
     *
     * @param d the value to format
     * @return the formatted text
     */
    private String transformDP(final double d) {
        return doubleToString(d, transformDP);
    }

    /**
     * <p>The {@code stop-opacity} for a gradient stop, or null when the stop is opaque.
     *
     * <p>Deliberately not {@link #transformDP(double)}: that rounds to {@link #transformDP}
     * decimal places, which is zero by default because it is a <em>coordinate</em> setting.
     * Alpha needs three places - a theme's fills run from #08 to #c0, i.e. 0.03 to 0.75, and
     * rounding those to whole numbers wrote {@code stop-opacity="0."}, which is not a valid
     * number and renders the stop as fully transparent. Every translucent gradient stop
     * therefore vanished while a flat fill of the same colour, which goes through the separate
     * opacity formatter, came out correctly.
     *
     * <p>Formatted in {@link Locale#US} so a locale with a comma decimal separator cannot
     * produce an unparseable attribute, and trailing zeroes are trimmed so a fully opaque stop
     * written by a caller that did not guard would still read as {@code 1}.
     *
     * @param color the stop's colour
     * @return the opacity as a decimal string, or null when the colour is fully opaque
     */
    private static String stopOpacity(Color color) {
        if (color.getAlpha() >= 255) {return null;}
        String value = String.format(Locale.US, "%.3f", color.getAlpha() / 255.0);
        // Strip trailing zeroes so 0.500 does not go out as such, and 1.000 cannot occur since
        // the only fully opaque value short-circuits above.
        return value.contains(".") ? value.replaceAll("0+$", "").replaceAll("\\.$", "") : value;
    }

    /**
     * <p>Formats a number for a geometry value.
     *
     * @param d the value to format
     * @return the formatted text
     */
    private String geomDP(final double d) {
        return doubleToString(d, geometryDP);
    }

    /**
     * <p>Converts a transform to its SVG text.
     *
     * @param t the transform to convert
     * @return the SVG transform text
     */
    private String getSVGTransform(AffineTransform t) {
        StringBuilder b = new StringBuilder("matrix(");
        b.append(transformDP(t.getScaleX()))
         .append(",")
         .append(transformDP(t.getShearY()))
         .append(",")
         .append(transformDP(t.getShearX()))
         .append(",")
         .append(transformDP(t.getScaleY()))
         .append(",")
         .append(transformDP(t.getTranslateX()))
         .append(",")
         .append(transformDP(t.getTranslateY()))
         .append(")");
        return b.toString();
    }

    /**
     * <p>Clips to the intersection of the current clipping region and the specified shape.
     *
     * <p>The pre-JDK 17 API specification said this method accepts a {@code null}
     * argument; <a href="https://bugs.openjdk.org/browse/JDK-6206189">JDK-6206189</a>
     * corrected the spec — a null argument throws NPE.
     *
     * @param s the clip shape ({@code null} not permitted).
     */
    @Override
    public void clip(Shape s) {
        if (s instanceof Line2D) {
            s = s.getBounds2D();
        }
        if (this.clip == null) {
            setClip(s);
            return;
        }
        Shape ts = this.transform.createTransformedShape(s);
        if (!ts.intersects(this.clip.getBounds2D())) {
            setClip(new Rectangle2D.Double());
        } else {
            Area a1 = new Area(ts);
            Area a2 = new Area(this.clip);
            a1.intersect(a2);
            this.clip = new Path2D.Double(a1);
        }
        this.clipRef = null;
    }

    /**
     * <p>Clips to the intersection of the current clipping region and the specified rectangle.
     *
     * @param x the user-space x-coordinate of the left edge of the rectangle.
     * @param y the user-space y-coordinate of the top edge of the rectangle.
     * @param width the horizontal extent of the rectangle to intersect with the current clip.
     * @param height the vertical extent of that rectangle.
     */
    @Override
    public void clipRect(int x, int y, int width, int height) {
        setRect(x, y, width, height);
        clip(this.rect);
    }

    /**
     * <p>Sets the user clipping region to the specified rectangle.
     *
     * @param x the user-space x-coordinate of the left edge of the new clip region.
     * @param y the user-space y-coordinate of the top edge of the new clip region.
     * @param width the horizontal extent of the new user clip.
     * @param height the vertical extent of that rectangle.
     * @see #getClip()
     */
    @Override
    public void setClip(int x, int y, int width, int height) {
        setRect(x, y, width, height);
        setClip(this.rect);
    }

    /**
     * <p>Draws a line from {@code (x1, y1)} to {@code (x2, y2)} using the current {@code paint} and
     * {@code stroke}.
     *
     * @param x1 the x-coordinate of the start point.
     * @param y1 the y-coordinate of the start point.
     * @param x2 the x-coordinate of the end point.
     * @param y2 the x-coordinate of the end point.
     */
    @Override
    public void drawLine(int x1, int y1, int x2, int y2) {
        if (this.line == null) {
            this.line = new Line2D.Double(x1, y1, x2, y2);
        } else {
            this.line.setLine(x1, y1, x2, y2);
        }
        draw(this.line);
    }

    /**
     * <p>Fills the specified rectangle with the current {@code paint}.
     *
     * @param x the user-space x-coordinate of the left edge of the rectangle.
     * @param y the user-space y-coordinate of the top edge of the rectangle.
     * @param width the rectangle width.
     * @param height the rectangle height.
     */
    @Override
    public void fillRect(int x, int y, int width, int height) {
        setRect(x, y, width, height);
        fill(this.rect);
    }

    /**
     * <p>Clears the specified rectangle by filling it with the current background color. If the
     * background color is {@code null}, this method will do nothing.
     *
     * @param x the user-space x-coordinate of the left edge of the region.
     * @param y the user-space y-coordinate of the top edge of the region.
     * @param width the horizontal extent of the region to clear with the background color.
     * @param height the vertical extent of that region.
     * @see #getBackground()
     */
    @Override
    public void clearRect(int x, int y, int width, int height) {
        if (getBackground() == null) {
            return; // we can't do anything
        }
        Paint saved = getPaint();
        setPaint(getBackground());
        fillRect(x, y, width, height);
        setPaint(saved);
    }

    /**
     * <p>Draws a rectangle with rounded corners using the current {@code paint} and {@code stroke}.
     *
     * @param x the user-space x-coordinate of the left edge of the bounding rectangle.
     * @param y the user-space y-coordinate of the top edge of the bounding rectangle.
     * @param width the horizontal extent of the bounding rectangle, the rounded corners included.
     * @param height the vertical extent of that bounding rectangle.
     * @param arcWidth the horizontal diameter of each corner arc, not its radius.
     * @param arcHeight the vertical diameter of each corner arc, not its radius.
     * @see #fillRoundRect(int, int, int, int, int, int)
     */
    @Override
    public void drawRoundRect(int x, int y, int width, int height, int arcWidth, int arcHeight) {
        setRoundRect(x, y, width, height, arcWidth, arcHeight);
        draw(this.roundRect);
    }

    /**
     * <p>Fills a rectangle with rounded corners using the current {@code paint}.
     *
     * @param x the user-space x-coordinate of the left edge of the bounding rectangle.
     * @param y the user-space y-coordinate of the top edge of the bounding rectangle.
     * @param width the horizontal extent of the bounding rectangle, the rounded corners included.
     * @param height the vertical extent of that bounding rectangle.
     * @param arcWidth the horizontal diameter of each corner arc, not its radius.
     * @param arcHeight the vertical diameter of each corner arc, not its radius.
     * @see #drawRoundRect(int, int, int, int, int, int)
     */
    @Override
    public void fillRoundRect(int x, int y, int width, int height, int arcWidth, int arcHeight) {
        setRoundRect(x, y, width, height, arcWidth, arcHeight);
        fill(this.roundRect);
    }

    /**
     * <p>
     * Draws an oval framed by the rectangle {@code (x, y, width, height)} using the current {@code
     * paint} and {@code stroke}.
     *
     * @param x the user-space x-coordinate of the left edge of the oval's frame.
     * @param y the user-space y-coordinate of the top edge of the oval's frame.
     * @param width the horizontal extent of the frame the oval is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     * @see #fillOval(int, int, int, int)
     */
    @Override
    public void drawOval(int x, int y, int width, int height) {
        setOval(x, y, width, height);
        draw(this.oval);
    }

    /**
     * <p>Fills an oval framed by the rectangle {@code (x, y, width, height)}.
     *
     * @param x the user-space x-coordinate of the left edge of the oval's frame.
     * @param y the user-space y-coordinate of the top edge of the oval's frame.
     * @param width the horizontal extent of the frame the oval is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     * @see #drawOval(int, int, int, int)
     */
    @Override
    public void fillOval(int x, int y, int width, int height) {
        setOval(x, y, width, height);
        fill(this.oval);
    }

    /**
     * <p>
     * Draws an arc contained within the rectangle {@code (x, y, width, height)}, starting at {@code
     * startAngle} and continuing through {@code arcAngle} degrees using the current {@code paint}
     * and {@code stroke}.
     *
     * @param x the user-space x-coordinate of the left edge of the arc's frame.
     * @param y the user-space y-coordinate of the top edge of the arc's frame.
     * @param width the horizontal extent of the frame the arc is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     * @param startAngle the start angle in degrees, 0 = 3 o'clock.
     * @param arcAngle the angle (anticlockwise) in degrees.
     * @see #fillArc(int, int, int, int, int, int)
     */
    @Override
    public void drawArc(int x, int y, int width, int height, int startAngle, int arcAngle) {
        setArc(x, y, width, height, startAngle, arcAngle);
        draw(this.arc);
    }

    /**
     * <p>
     * Fills an arc contained within the rectangle {@code (x, y, width, height)}, starting at {@code
     * startAngle} and continuing through {@code arcAngle} degrees, using the current {@code paint}.
     *
     * @param x the user-space x-coordinate of the left edge of the arc's frame.
     * @param y the user-space y-coordinate of the top edge of the arc's frame.
     * @param width the horizontal extent of the frame the arc is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     * @param startAngle the start angle in degrees, 0 = 3 o'clock.
     * @param arcAngle the angle (anticlockwise) in degrees.
     * @see #drawArc(int, int, int, int, int, int)
     */
    @Override
    public void fillArc(int x, int y, int width, int height, int startAngle, int arcAngle) {
        setArc(x, y, width, height, startAngle, arcAngle);
        fill(this.arc);
    }

    /**
     * <p>Draws the specified multi-segment line using the current {@code paint} and {@code stroke}.
     *
     * @param xPoints the user-space x-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param yPoints the user-space y-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param nPoints the number of points to use for the polyline.
     */
    @Override
    public void drawPolyline(int[] xPoints, int[] yPoints, int nPoints) {
        GeneralPath p = GraphicsUtils.createPolygon(xPoints, yPoints, nPoints, false);
        draw(p);
    }

    /**
     * <p>Draws the specified polygon using the current {@code paint} and {@code stroke}.
     *
     * @param xPoints the user-space x-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param yPoints the user-space y-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param nPoints the number of points to use for the polygon.
     * @see #fillPolygon(int[], int[], int)
     */
    @Override
    public void drawPolygon(int[] xPoints, int[] yPoints, int nPoints) {
        GeneralPath p = GraphicsUtils.createPolygon(xPoints, yPoints, nPoints, true);
        draw(p);
    }

    /**
     * <p>Fills the specified polygon using the current {@code paint}.
     *
     * @param xPoints the user-space x-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param yPoints the user-space y-coordinates of the vertices; only the first
     *                {@code nPoints} entries are read
     * @param nPoints the number of points to use for the polygon.
     * @see #drawPolygon(int[], int[], int)
     */
    @Override
    public void fillPolygon(int[] xPoints, int[] yPoints, int nPoints) {
        GeneralPath p = GraphicsUtils.createPolygon(xPoints, yPoints, nPoints, true);
        fill(p);
    }

    /**
     * <p>Returns the bytes representing a PNG format image.
     *
     * @param img the image to encode ({@code null} not permitted).
     * @return The bytes representing a PNG format image.
     */
    private byte[] getPNGBytes(Image img) {
        Args.nullNotPermitted(img, "img");
        RenderedImage ri;
        if (img instanceof RenderedImage) {
            ri = (RenderedImage) img;
        } else {
            BufferedImage bi =
                    new BufferedImage(
                            img.getWidth(null), img.getHeight(null), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = bi.createGraphics();
            g2.drawImage(img, 0, 0, null);
            ri = bi;
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            ImageIO.write(ri, "png", baos);
        } catch (IOException ex) {
            System.err.println("IOException while writing PNG data (" + ex.getMessage() + ")");
        }
        return baos.toByteArray();
    }

    /**
     * <p>Draws an image at the location {@code (x, y)}. Note that the {@code observer} is ignored.
     *
     * @param img the image ({@code null} permitted...method will do nothing).
     * @param x the user-space x-coordinate of the top left corner of the image.
     * @param y the user-space y-coordinate of the top left corner of the image.
     * @param observer an ImageObserver; SVG output is synchronous, so it is never notified.
     * @return {@code true} if there is no more drawing to be done.
     */
    @Override
    public boolean drawImage(Image img, int x, int y, ImageObserver observer) {
        if (img == null) {
            return true;
        }
        int w = img.getWidth(observer);
        if (w < 0) {
            return false;
        }
        int h = img.getHeight(observer);
        if (h < 0) {
            return false;
        }
        return drawImage(img, x, y, w, h, observer);
    }

    /**
     * <p>Draws the image into the rectangle defined by {@code (x, y, w, h)}. Note that the {@code
     * observer} is ignored (it is not useful in this context).
     *
     * @param img the image ({@code null} permitted...draws nothing).
     * @param x the user-space x-coordinate of the left edge of the target rectangle.
     * @param y the user-space y-coordinate of the top edge of the target rectangle.
     * @param w the width of the target rectangle, which the image is scaled to fit.
     * @param h the height of the target rectangle, which the image is scaled to fit.
     * @param observer an ImageObserver; SVG output is synchronous, so it is never notified.
     * @return {@code true} if there is no more drawing to be done.
     */
    @Override
    public boolean drawImage(Image img, int x, int y, int w, int h, ImageObserver observer) {
        if (img == null) {
            return true;
        }
        // the rendering hints control whether the image is embedded or
        // referenced...
        Object hint = getRenderingHint(SVGHints.KEY_IMAGE_HANDLING);
        if (SVGHints.VALUE_IMAGE_HANDLING_EMBED.equals(hint)) {
            this.sb.append("<image ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("preserveAspectRatio=\"none\" ")
                .append("href=\"data:image/png;base64,")
                .append(Base64.getEncoder().encodeToString(getPNGBytes(img)))
                .append("\" ")
                .append(getClipPathRef())
                .append(" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb
                .append("x=\"")
                .append(geomDP(x))
                .append("\" y=\"")
                .append(geomDP(y))
                .append("\" ")
                .append("width=\"")
                .append(geomDP(w))
                .append("\" height=\"")
                .append(geomDP(h))
                .append("\"/>\n");
            return true;
        } else { // here for SVGHints.VALUE_IMAGE_HANDLING_REFERENCE
            int count = this.imageElements.size();
            String href = (String) this.hints.get(SVGHints.KEY_IMAGE_HREF);
            if (href == null) {
                href = this.filePrefix + count + this.fileSuffix;
            } else {
                this.hints.put(SVGHints.KEY_IMAGE_HREF, null);
            } // KEY_IMAGE_HREF value is for a single use...
            ImageElement imageElement = new ImageElement(href, img);
            this.imageElements.add(imageElement);
            // write an SVG element for the img
            this.sb.append("<image ");
            appendOptionalElementIDFromHint(this.sb);
            this.sb
                .append("href=\"")
                .append(href)
                .append("\" ")
                .append(getClipPathRef())
                .append(" ");
            if (!this.transform.isIdentity()) {
                this.sb
                    .append("transform=\"")
                    .append(getSVGTransform(this.transform))
                    .append("\" ");
            }
            this.sb
                .append("x=\"")
                .append(geomDP(x))
                .append("\" y=\"")
                .append(geomDP(y))
                .append("\" ")
                .append("width=\"")
                .append(geomDP(w))
                .append("\" height=\"")
                .append(geomDP(h))
                .append("\"/>\n");
            return true;
        }
    }

    /**
     * <p>Draws an image at the location {@code (x, y)}. Note that the {@code observer} is ignored.
     *
     * @param img the image ({@code null} permitted...draws nothing).
     * @param x the user-space x-coordinate of the top left corner of the image.
     * @param y the user-space y-coordinate of the top left corner of the image.
     * @param bgcolor the background color ({@code null} permitted).
     * @param observer an ImageObserver; SVG output is synchronous, so it is never notified.
     * @return {@code true} if there is no more drawing to be done.
     */
    @Override
    public boolean drawImage(Image img, int x, int y, Color bgcolor, ImageObserver observer) {
        if (img == null) {
            return true;
        }
        int w = img.getWidth(null);
        if (w < 0) {
            return false;
        }
        int h = img.getHeight(null);
        if (h < 0) {
            return false;
        }
        return drawImage(img, x, y, w, h, bgcolor, observer);
    }

    /**
     * <p>
     * Draws an image to the rectangle {@code (x, y, w, h)} (scaling it if required), first filling
     * the background with the specified color. Note that the {@code observer} is ignored.
     *
     * @param img the image to scale into the target rectangle.
     * @param x the user-space x-coordinate of the left edge of the target rectangle.
     * @param y the user-space y-coordinate of the top edge of the target rectangle.
     * @param w the width of the target rectangle, which the image is scaled to fit.
     * @param h the height of the target rectangle, which the image is scaled to fit.
     * @param bgcolor the background color ({@code null} permitted).
     * @param observer an ImageObserver; SVG output is synchronous, so it is never notified.
     * @return {@code true} if the image is drawn.
     */
    @Override
    public boolean drawImage(
            Image img, int x, int y, int w, int h, Color bgcolor, ImageObserver observer) {
        Paint saved = getPaint();
        setPaint(bgcolor);
        fillRect(x, y, w, h);
        setPaint(saved);
        return drawImage(img, x, y, w, h, observer);
    }

    /**
     * <p>Draws part of an image (defined by the source rectangle {@code (sx1, sy1, sx2, sy2)}) into
     * the destination rectangle {@code (dx1, dy1, dx2, dy2)}. Note that the {@code observer} is
     * ignored.
     *
     * @param img the image the source rectangle is read from.
     * @param dx1 the x-coordinate for the top left of the destination.
     * @param dy1 the y-coordinate for the top left of the destination.
     * @param dx2 the x-coordinate for the bottom right of the destination.
     * @param dy2 the y-coordinate for the bottom right of the destination.
     * @param sx1 the x-coordinate for the top left of the source.
     * @param sy1 the y-coordinate for the top left of the source.
     * @param sx2 the x-coordinate for the bottom right of the source.
     * @param sy2 the y-coordinate for the bottom right of the source.
     * @return {@code true} if the image is drawn.
     */
    @Override
    public boolean drawImage(
            Image img,
            int dx1,
            int dy1,
            int dx2,
            int dy2,
            int sx1,
            int sy1,
            int sx2,
            int sy2,
            ImageObserver observer) {
        int w = dx2 - dx1;
        int h = dy2 - dy1;
        BufferedImage img2 = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img2.createGraphics();
        g2.drawImage(img, 0, 0, w, h, sx1, sy1, sx2, sy2, null);
        return drawImage(img2, dx1, dy1, null);
    }

    /**
     * <p>Draws part of an image (defined by the source rectangle {@code (sx1, sy1, sx2, sy2)}) into
     * the destination rectangle {@code (dx1, dy1, dx2, dy2)}. The destination rectangle is first
     * cleared by filling it with the specified {@code bgcolor}. Note that the {@code observer} is
     * ignored.
     *
     * @param img the image the source rectangle is read from.
     * @param dx1 the x-coordinate for the top left of the destination.
     * @param dy1 the y-coordinate for the top left of the destination.
     * @param dx2 the x-coordinate for the bottom right of the destination.
     * @param dy2 the y-coordinate for the bottom right of the destination.
     * @param sx1 the x-coordinate for the top left of the source.
     * @param sy1 the y-coordinate for the top left of the source.
     * @param sx2 the x-coordinate for the bottom right of the source.
     * @param sy2 the y-coordinate for the bottom right of the source.
     * @param bgcolor the background color ({@code null} permitted).
     * @param observer an ImageObserver; SVG output is synchronous, so it is never notified.
     * @return {@code true} if the image is drawn.
     */
    @Override
    public boolean drawImage(
            Image img,
            int dx1,
            int dy1,
            int dx2,
            int dy2,
            int sx1,
            int sy1,
            int sx2,
            int sy2,
            Color bgcolor,
            ImageObserver observer) {
        Paint saved = getPaint();
        setPaint(bgcolor);
        fillRect(dx1, dy1, dx2 - dx1, dy2 - dy1);
        setPaint(saved);
        return drawImage(img, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, observer);
    }

    /**
     * <p>Draws the rendered image. If {@code img} is {@code null} this method does nothing.
     *
     * @param img the image ({@code null} permitted).
     * @param xform the transform mapping image space to user space ({@code null} permitted).
     */
    @Override
    public void drawRenderedImage(RenderedImage img, AffineTransform xform) {
        if (img == null) {
            return;
        }
        BufferedImage bi = GraphicsUtils.convertRenderedImage(img);
        drawImage(bi, xform, null);
    }

    /**
     * <p>Draws the renderable image.
     *
     * @param img the renderable image.
     * @param xform the transform mapping image space to user space ({@code null} permitted).
     */
    @Override
    public void drawRenderableImage(RenderableImage img, AffineTransform xform) {
        RenderedImage ri = img.createDefaultRendering();
        drawRenderedImage(ri, xform);
    }

    /**
     * <p>Draws an image with the specified transform. Note that the {@code observer} is ignored.
     *
     * @param img the image to draw ({@code null} permitted...draws nothing).
     * @param xform the transform ({@code null} permitted).
     * @param obs the image observer (ignored).
     * @return {@code true} if the image is drawn.
     */
    @Override
    public boolean drawImage(Image img, AffineTransform xform, ImageObserver obs) {
        AffineTransform savedTransform = getTransform();
        if (xform != null) {
            transform(xform);
        }
        boolean result = drawImage(img, 0, 0, obs);
        if (xform != null) {
            setTransform(savedTransform);
        }
        return result;
    }

    /**
     * <p>
     * Draws the image resulting from applying the {@code BufferedImageOp} to the specified image at
     * the location {@code (x, y)}.
     *
     * @param img the image to filter and draw.
     * @param op the operation ({@code null} permitted).
     * @param x the user-space x-coordinate of the top left corner of the filtered image.
     * @param y the user-space y-coordinate of the top left corner of the filtered image.
     */
    @Override
    public void drawImage(BufferedImage img, BufferedImageOp op, int x, int y) {
        BufferedImage imageToDraw = img;
        if (op != null) {
            imageToDraw = op.filter(img, null);
        }
        drawImage(imageToDraw, new AffineTransform(1f, 0f, 0f, 1f, x, y), null);
    }

    /**
     * <p>
     * This method does nothing. The operation assumes that the output is in bitmap form, which is
     * not the case for SVG, so we silently ignore this method call.
     *
     * @param x ignored; SVG output has no raster buffer to copy from.
     * @param y ignored; SVG output has no raster buffer to copy from.
     * @param width the width of the area.
     * @param height the height of the area.
     * @param dx the delta x.
     * @param dy the delta y.
     */
    @Override
    public void copyArea(int x, int y, int width, int height, int dx, int dy) {
        // do nothing, this operation is silently ignored.
    }

    /** <p>This method does nothing, there are no resources to dispose. */
    @Override
    public void dispose() {
        // nothing to do
    }

    /**
     * <p>Identifies the I2P console theme for SVG post-processing. Each theme requires different
     * gradient fills, stroke colors, and CSS class overrides in the generated SVG output.
     */
    private enum Theme {
        /** <p>Dark theme — green gradient fill, yellow-green axis/stroke colors. */
        DARK,
        /** <p>Light theme — blue gradient fill, dark gray axis/stroke colors. */
        LIGHT,
        /** <p>Midnight theme — blue gradient fill, lavender axis/stroke colors. */
        MIDNIGHT,
        /** <p>Classic theme — no gradient fill (uses inline RGB), dark gray axis/stroke colors. */
        CLASSIC
    }

    /**
     * <p>Regex pattern for extracting {@code font-family} and {@code font-size} from inline
     * {@code style} attributes and converting them to shorthand CSS classes. Matches any
     * {@code style} attribute containing {@code font-family:(monospace|sans-serif)} and
     * {@code font-size:(\\d+)px} in any order relative to other properties, and captures
     * the font family group (1) and size (2).
     */
    private static final Pattern FONT_CLASS_PATTERN =
            Pattern.compile(
                    "style=\"[^\"]*font-family:(monospace|sans-serif);" +
                    "[^\"]*?font-size:(\\d+)px[^\"]*\"");

    /**
     * <p>Matches one group boundary where the group before it ends with a {@code <text>}
     * and the group after it opens with one - the boundary {@link #mergeAdjacentTexts(String)}
     * considers collapsing. Group 1 is the second group's attributes.
     */
    private static final Pattern TEXT_MERGE_PATTERN =
            Pattern.compile("</text></g><g([^>]*)><text");

    /**
     * <p>
     * Detects the I2P console theme from the SVG content by matching background color RGB values.
     *
     * @param svg the SVG content to scan.
     * @return the detected {@link Theme}.
     */
    /**
     * <p>Console theme supplied by the caller, or null to infer it from the SVG.
     *
     * <p>The inference reads the area fill colour, which only a filled-area graph emits, so
     * a line-only graph (a combined multi-series plot) has nothing to read and used to be
     * detected as CLASSIC, losing its gradient and themed text. The caller already knows
     * the theme, so it is passed rather than guessed.
     */
    private String themeName;

    /**
     * <p>Set the console theme, overriding inference from the SVG content.
     *
     * @param name one of DARK, LIGHT, MIDNIGHT or CLASSIC; null restores inference
     */
    public void setThemeName(String name) {
        this.themeName = name;
    }

    /**
     * <p>Detects the theme used in the SVG text.
     *
     * @param svg the SVG text to inspect
     * @return the theme found
     */
    private Theme detectTheme(String svg) {
        if (themeName != null) {
            for (Theme t : Theme.values()) {
                if (t.name().equalsIgnoreCase(themeName)) {
                    return t;
                }
            }
        }
        // Fall back to sniffing when the caller did not say. This only works when the graph
        // draws a filled area, so a line-only graph (a combined multi-series plot) used to be
        // misdetected as CLASSIC and lost its gradient and themed text. Nothing is written
        // into the SVG to carry the theme: an earlier attempt embedded it as a comment and
        // it showed up in the legend, and injecting it into the finished markup is too late
        // because this runs while the SVG is being built.
        if (svg.indexOf("rgb(0,72,8)") != -1) {
            return Theme.DARK;
        } else if (svg.indexOf("rgb(100,160,200)") != -1) {
            return Theme.LIGHT;
        } else if (svg.indexOf("rgb(0,72,160)") != -1) {
            return Theme.MIDNIGHT;
        }
        return Theme.CLASSIC;
    }

    /**
     * <p>Appends theme-specific linear gradient definitions to the SVG defs block.
     * Classic theme has no gradient fill (uses inline RGB colors).
     *
     * @param theme the detected theme.
     * @param defs  the defs StringBuilder to append to.
     */
    private void appendThemeDefs(Theme theme, StringBuilder defs) {
        switch (theme) {
            case DARK:
                defs.append("<linearGradient id=\"dark\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"100%\">")
                        .append("<stop offset=\"0\" style=\"stop-color:#00660add\"/>")
                        .append("<stop offset=\"100%\" style=\"stop-color:#003d06dd\"/>")
                        .append("</linearGradient>");
                break;
            case LIGHT:
                defs.append("<linearGradient id=\"light\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"100%\">")
                        .append("<stop offset=\"0\" style=\"stop-color:#a1c5ded0\"/>")
                        .append("<stop offset=\"100%\" style=\"stop-color:#7baed1d0\"/>")
                        .append("</linearGradient>");
                break;
            case MIDNIGHT:
                defs.append(
                                "<linearGradient id=\"midnight\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"100%\">")
                        .append("<stop offset=\"0\" style=\"stop-color:#338fffd0\"/>")
                        .append("<stop offset=\"100%\" style=\"stop-color:#0050b3d0\"/>")
                        .append("</linearGradient>");
                break;
            default:
                break;
        }
    }

    /**
     * <p>Appends theme-specific CSS rule overrides (major/minor grid colors, graph stroke)
     * to the defs block. These are appended inside the {@code <style>} element.
     *
     * @param theme the detected theme.
     * @param defs  the defs StringBuilder containing the base {@code <style>} block.
     */
    private void appendThemeCSSDefs(Theme theme, StringBuilder defs) {
        switch (theme) {
            case DARK:
                defs.append(".major{stroke:#f4f4be30}").append(".minor{stroke:#c8c80028}");
                break;
            case MIDNIGHT:
                defs.append(".major{stroke:#d260bf30}")
                        .append(".minor{stroke:#c9ceff28}")
                        .append("#graph{stroke:#1a81ffbb}");
                break;
            default:
                break;
        }
    }

    /**
     * <p>Post-processes the raw SVG output by normalizing values, assigning CSS classes,
     * merging adjacent text elements, and applying theme-specific color overrides.
     * <p>
     * The replacements are ordered to preserve element structure: common normalizations
     * first, then theme gradient/stroke rewrites, class assignments, font class extraction,
     * text merging, and finally theme-specific CSS class overrides. All original replacements
     * are preserved with identical output.
     *
     * @param svgRaw the raw SVG string from the rendering pipeline.
     * @return the fully post-processed SVG string.
     */

    /**
     * <p>Retag the axis container lines so the theme's {@code .axis} rule supplies their stroke.
     *
     * <p>Package-visible and static so the rule can be tested against the exact markup the
     * serialiser produces, at every position the stroke width can occupy. Three separate
     * defects lived in this one line: it was written for a {@code <g>} when the axis arrives
     * as a bare {@code <line>}; it assumed the width led the style attribute; and its
     * terminator consumed the closing quote when the width came last.
     *
     * @param svg the generated SVG
     * @return the SVG with the axis lines tagged
     */
    static String tagAxis(String svg) {
        // The width may appear anywhere in the style, first or last. Only a zero fractional
        // tail belongs to the marker: 5 and 5.0 are it, while 50 and 5.5 are different
        // widths and must not be tagged.
        return svg.replaceAll(
                "<line ([^>]*?)style=\"[^\"]*stroke-width:5(?:\\.0+)?(?![0-9.])[^\"]*\"",
                "<line $1class=\"axis\"");
    }

    /**
     * <p>Cleans up the generated SVG text.
     *
     * @param svgRaw the SVG text as generated
     * @return the text ready to write
     */
    private String postProcessSvg(String svgRaw) {
        Theme theme = detectTheme(svgRaw);

        // --- Axis tagging, first, before anything destructive runs ---
        // The axis container lines are identified by stroke-width:5 and re-tagged as
        // class="axis", where the theme's .axis rule supplies the real stroke. This has to
        // happen before the structural normalisation below: that step collapses adjacent
        // stroke groups with a regex that deletes everything between them, and it keys on
        // style="stroke:". While the axis still carries a stroke style it is a candidate for
        // being deleted, so whether it survived depended on what the neighbouring groups
        // happened to look like - the axis appeared on some graphs and not others with
        // identical settings. Tagged first, it carries no stroke style and is untouchable.
        //
        // The axis arrives as a BARE <line> element carrying the marker width in its own
        // style attribute, not wrapped in a <g>:
        //     <line x1=".." y1=".." x2=".." y2=".." style="stroke-width:5.0;stroke:rgb(..)"/>
        // so the pattern has to match that element. An earlier version of this matched
        // <g style="...stroke-width:5...">, which never occurs - it silently tagged nothing
        // and left every axis drawn at the full 5px marker width.
        //
        // The width may sit anywhere in the style attribute, first or last, and may carry a
        // fractional tail. Only a lookahead pins the value: an earlier version required a
        // [;"] terminator, which consumed the closing quote when the width was the last
        // property in the style and then failed to find the quote it still expected. The
        // axis went untagged whenever the surrounding style happened to serialise that way,
        // which is why it tracked graph size rather than anything about the axis.
        //
        // Only a zero fractional tail belongs to the marker: 5 and 5.0 are it, while 50 and
        // 5.5 are different widths. Only the axis is drawn at this width; gridlines and
        // rules are 1px and ticks are 0.
        String s = tagAxis(svgRaw);

        // --- Common value normalizations ---
        s = s
                .replace(";fill-opacity:1", "")
                        .replace("stroke-dasharray:1.0,1.0", "stroke-dasharray:1,1")
                        .replace("stroke-dasharray:1.0,3.0", "stroke-dasharray:1,3")
                        .replace("<g >", "<g>")
                        .replace(":0.", ":.")
                        .replace(";\"", "\"")
                        .replace(".0 ", " ")
                        .replace(".0\"", "\"")
                        .replace(
                                ";stroke-opacity:.2;stroke-linecap:round;stroke-linejoin:round" +
                                ";stroke-dasharray:1,1\"",
                                "\" class=\"dash\"")
                        .replace(";stroke-opacity:.2;stroke-linecap:square\"", "\" class=\"line\"")
                        .replace(
                                "fill-opacity:0\" /><g style=\"fill",
                                "fill-opacity:0\"/><g id=\"graph\" style=\"fill");

        // --- Theme gradient fill and stroke color rewrites ---
        switch (theme) {
            case DARK:
                s = s.replace(
                                "style=\"fill:rgb(0,72,8);fill-opacity:.86;stroke:none\"",
                                "fill=\"url(#dark)\"")
                        .replace("stroke:rgb(0,72,8)", "stroke:#00800da0;fill:none");
                break;
            case LIGHT:
                s = s.replace(
                        "style=\"fill:rgb(100,160,200);fill-opacity:.78;stroke:none\"",
                        "fill=\"url(#light)\"");
                break;
            case MIDNIGHT:
                s = s.replace(
                                "style=\"fill:rgb(0,72,160);fill-opacity:.78;stroke:none\"",
                                "fill=\"url(#midnight)\"")
                        .replace("stroke:rgb(0,30,110)", "stroke:#003de6a0;fill:none")
                        .replace(
                                "stroke:rgb(100,160,200);stroke-opacity:.78;",
                                "stroke:#4da3cb99;");
                break;
            default:
                break;
        }

        // --- Common class assignments and structural normalizations ---
        // --- Common class assignments and structural normalizations ---
        s = s.replaceAll("/></g><g (style=\"stroke:.*?\").*?</g>", " $1/></g>")
                .replace("stroke-linecap:square;fill:none", "stroke-linecap:square")
                .replace("stroke-opacity:.86;stroke-linecap:square", "stroke-linecap:square")
                .replace(");stroke-linecap:square", ");stroke-linecap:square;fill:none")
                .replace("stroke-width:3.0", "stroke-width:3;fill:none")
                .replace(
                        "stroke:rgb(100,200,160);stroke-linecap:square",
                        "stroke:#64c8a0cc;stroke-linecap:square;fill:none")
                .replace(
                        "stroke:#00800da0;stroke-linecap:square\" /></g><g" +
                        " style=\"stroke-width:3",
                        "stroke:none;stroke-linecap:square\"/></g><g" +
                        " style=\"stroke-width:3")
                .replace(
                        "<rect x=\"0\" y=\"0\" width=\"250\" height=\"50\"" +
                        " style=\"fill:rgb(0,0,0);fill-opacity:0\" />",
                        "")
                .replace(";stroke-linecap:square", "")
                .replace("fill:rgb(0,0,0);fill-opacity:0;stroke:none", "opacity:0")
                .replace("fill:none;fill:none", "fill:none")
                .replace(" style=\"stroke:rgb(0,0,0);stroke-opacity:0\"", "")
                .replace(
                        ";stroke-linecap:round;stroke-linejoin:round;stroke-dasharray:1,1\"",
                        "\" class=\"dash\"")
                // Multi-series lines carry their own colour and alpha, so they must not be
                // folded into .dash, which forces opacity to .2. This class carries only the
                // cap, join and spacing, leaving the inline stroke-opacity in place.
                .replace(
                        ";stroke-linecap:round;stroke-linejoin:round;stroke-dasharray:1,3;fill:none\"",
                        "\" class=\"dmulti\"")
                .replace("style=\"stroke:rgb(220,16,48);fill:none\"", "class=\"restart\"")
                .replace(" L ", "L");

        // --- Font class extraction (mono/sans-serif inline styles → CSS classes) ---
        if (s.indexOf("font-family:") != -1) {
            Matcher m = FONT_CLASS_PATTERN.matcher(s);
            StringBuffer buf = new StringBuffer();
            while (m.find()) {
                String family = "monospace".equals(m.group(1)) ? "mono" : "sans";
                m.appendReplacement(buf, " class=\"" + family + " s" + m.group(2) + "\"");
            }
            m.appendTail(buf);
            s = buf.toString();
        }
        s = s.replace(" style=\"\"", "")
                .replace("  class=", " class=");

        // --- Merge adjacent text elements within clip groups ---
        s = mergeAdjacentTexts(s);

        // --- Theme-specific CSS class overrides ---
        switch (theme) {
            case LIGHT:
            case CLASSIC:
                s = s.replace(".axis{", ".axis{stroke:#33333f;")
                        .replace(".dash{", ".dash{stroke:#444;")
                        .replace(".line{", ".line{stroke:#444;")
                        .replace("text{", "text{fill:#33333f;")
                        .replace("style=\"stroke:rgb(80,80,80)\" ", "")
                        .replace("fill:rgb(51,51,63);", "");
                break;
            case DARK:
                s = s.replace(".axis{", ".axis{stroke:#f4f4be;")
                        .replace(".dash{", ".dash{stroke:#f4f4be;")
                        .replace(".line{", ".line{stroke:#f4f4be;")
                        .replace("text{", "text{fill:#f4f4be;")
                        .replace("style=\"stroke:rgb(244,244,190)\" ", "")
                        .replace("fill:rgb(244,244,190);", "")
                        .replaceAll("<g style=\"opacity:0\".*?</g>", "")
                        .replace(" clip-path=\"url(#clip-1)\"", "")
                        .replace(
                                " style=\"stroke:rgb(244,244,190);stroke-opacity:.12\"" +
                                " class=\"dash\"",
                                " class=\"dash minor\"")
                        .replace(
                                " style=\"stroke:rgb(200,200,0)\" class=\"dash\"",
                                " class=\"dash major\"")
                        .replace("fill:rgb(0,0,0);fill-opacity:0\"", "opacity:0\"")
                        .replace("style=\"fill:rgb(0,0,0);fill-opacity:.75\"", "class=\"bg\"")
                                .replace("stroke:#f4f4be;stroke-opacity:.2", "stroke:#f4f4be30");
                break;
            case MIDNIGHT:
                // Midnight's series inks and gridlines come from its stylesheet, so there is
                // nothing left to restate here beyond the text and axis colours, which the
                // renderer sets from the same variables.
                s = s.replace(".axis{", ".axis{stroke:#c9ceff;")
                        .replace("text{", "text{fill:#c9ceff;");
                break;
            default:
                break;
        }
        return consolidateSvgGroups(s);
    }

    /**
     * <p>Collapses a group boundary between two adjacent text elements when doing so
     * cannot change how either one renders.
     *
     * <p>The font-class step leaves each text in a group of its own, so a run of axis
     * labels serialises as one group per label. Co-locating them is the size reduction;
     * the boundary may only go when both groups carry the same attributes, because the
     * group is what supplies the font class and the clip path. Dropping a second group
     * that differs restyles the text inside it, and dropping its clip path lets text the
     * plot clips escape the plot - the previous step did exactly that, unconditionally,
     * while also moving any later children of the second group into the first.
     *
     * <p>Measured on a rendered graph before this change: the step never fired at all.
     * Its pattern pinned the clip reference to {@code #clip-2} while the text groups
     * carry {@code #clip-1}, so the reduction it claimed was not happening and the
     * restyling risk was latent rather than live. Both halves are pinned by tests.
     *
     * @param svg the document to rewrite
     * @return the document with safe boundaries collapsed; every text element of the
     *         input survives, and no attribute is dropped from a group that keeps one
     */
    static String mergeAdjacentTexts(String svg) {
        Matcher m = TEXT_MERGE_PATTERN.matcher(svg);
        StringBuffer out = new StringBuffer(svg.length());
        while (m.find()) {
            String nextAttrs = m.group(1);
            int open = svg.lastIndexOf("<g", m.start());
            int openEnd = open < 0 ? -1 : svg.indexOf('>', open);
            String currentAttrs = openEnd < 0 ? null : svg.substring(open + 2, openEnd);
            String replacement = currentAttrs != null && currentAttrs.equals(nextAttrs)
                                 ? "</text><text" : m.group(0);
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * <p>Consolidates consecutive SVG {@code <line>} elements that share a CSS class into a shared
     * {@code <g>} group. For example, 47 consecutive {@code <line class="dash minor"/>} elements
     * become a single {@code <g class="dash minor">} wrapper. Text consolidation is handled by
     * the existing font class extraction and text merge steps in {@code postProcessSvg}.
     *
     * <p>Each run is split wherever the class changes, so a line never inherits a class it was
     * not drawn with. See {@link #groupLineRun(String)} for why that matters.
     *
     * @param svg the post-processed SVG content.
     * @return the SVG with consolidated line groups.
     */
    private String consolidateSvgGroups(String svg) {
        Matcher m = LINE_RUN_PATTERN.matcher(svg);
        StringBuffer out = new StringBuffer(svg.length());
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(groupLineRun(m.group(0))));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * <p>Groups one run of consecutive self-closing {@code <line>} elements, breaking the run into
     * sub-runs at every class change and wrapping each classed sub-run in a {@code <g>} of that
     * class. Sub-runs carrying no class are emitted unchanged.
     *
     * <p>This used to take the <em>first</em> class in the run, strip every line's own class and
     * wrap the whole run in it. The axis container lines are tagged {@code class="axis"} by
     * {@link #tagAxis(String)} and drawn straight after the value-axis gridlines, so a classed
     * gridline landing in front of them with no intervening {@code <text>} - which is what the
     * MRTG-style value axis does, since it draws each label and its gridline together - handed
     * the whole run to the gridline's class, and the axis was restyled as a dashed gridline
     * instead of the solid bounding box. Splitting at the class boundary keeps each line's own
     * class, so the outcome no longer depends on the order elements happen to serialise in.
     *
     * @param run a run of one or more adjacent {@code <line .../>} elements
     * @return the run with same-class groups collapsed; never null
     * @since 0.9.71+
     */
    static String groupLineRun(String run) {
        Matcher lm = LINE_ELEMENT_PATTERN.matcher(run);
        StringBuilder out = new StringBuilder(run.length() + 32);
        StringBuilder sub = new StringBuilder();
        String subClass = null;
        while (lm.find()) {
            String line = lm.group();
            Matcher cm = LINE_CLASS_PATTERN.matcher(line);
            String cls = cm.find() ? cm.group(1) : null;
            if (sub.length() > 0 && (subClass == null ? cls != null : !subClass.equals(cls))) {
                out.append(wrapLineSubrun(subClass, sub));
                sub.setLength(0);
            }
            subClass = cls;
            sub.append(line);
        }
        if (sub.length() > 0) {
            out.append(wrapLineSubrun(subClass, sub));
        }
        return out.toString();
    }

    /**
     * <p>Wraps one same-class sub-run in a group of that class, or emits it untouched when it
     * carries no class - an unclassed sub-run would gain nothing from an empty wrapper.
     *
     * @param cssClass the class shared by every line in {@code lines}, or null for none
     * @param lines the sub-run's lines, in document order
     * @return the wrapped or unchanged sub-run; never null
     * @since 0.9.71+
     */
    private static String wrapLineSubrun(String cssClass, CharSequence lines) {
        if (cssClass == null) {
            return lines.toString();
        }
        String stripped = LINE_CLASS_PATTERN.matcher(lines).replaceAll("");
        return "<g class=\"" + cssClass + "\">" + stripped + "</g>";
    }

    /**
     * <p>Matches a single self-closing {@code <line>} element with its trailing whitespace. The
     * building block of {@link #LINE_RUN_PATTERN}; splitting a run needs the elements one by one
     * so each one's class can be read.
     */
    private static final String LINE_ELEMENT_REGEX = "<line[^/]*/>\\s*";

    /**
     * <p>Matches one self-closing {@code <line>} element, used to walk a run element by element.
     */
    private static final Pattern LINE_ELEMENT_PATTERN = Pattern.compile(LINE_ELEMENT_REGEX);

    /**
     * <p>Matches consecutive runs of self-closing {@code <line>} elements. A run is one or more
     * {@code <line .../>} elements with no other element types between them.
     */
    private static final Pattern LINE_RUN_PATTERN =
            Pattern.compile("(?:" + LINE_ELEMENT_REGEX + ")+");

    /**
     * <p>Extracts the CSS class name from a {@code class="..."} attribute within a line run.
     */
    private static final Pattern LINE_CLASS_PATTERN =
            Pattern.compile("class=\"([^\"]+)\"");

    /**
     * <p>Returns the SVG element that has been generated by calls to this {@code Graphics2D}
     * implementation.
     *
     * @return The SVG element.
     */
    public String getSVGElement() {
        return getSVGElement(null);
    }

    /**
     * <p>Returns the SVG element that has been generated by calls to this {@code Graphics2D}
     * implementation, giving it the specified {@code id}. If {@code id} is {@code null}, the
     * element will have no {@code id} attribute.
     *
     * @param id the element id ({@code null} permitted).
     * @return A string containing the SVG element.
     * @since 1.8
     */
    public String getSVGElement(String id) {
        return getSVGElement(id, true, null, null, null);
    }

    /**
     * <p>Returns the SVG element that has been generated by calls to this {@code Graphics2D}
     * implementation, giving it the specified {@code id}. If {@code id} is {@code null}, the
     * element will have no {@code id} attribute. This method also allows for a {@code viewBox} to
     * be defined, along with the settings that handle scaling.
     *
     * @param id the element id ({@code null} permitted).
     * @param includeDimensions include the width and height attributes?
     * @param viewBox the view box specification (if {@code null} then no {@code viewBox} attribute
     *                will be defined).
     * @param preserveAspectRatio the value of the {@code preserveAspectRatio} attribute (if {@code
     *                            null} then not attribute will be defined).
     * @param meetOrSlice the value of the meetOrSlice attribute.
     * @return A string containing the SVG element.
     * @since 3.2
     */
    public String getSVGElement(
            String id,
            boolean includeDimensions,
            ViewBox viewBox,
            PreserveAspectRatio preserveAspectRatio,
            MeetOrSlice meetOrSlice) {
        StringBuilder svg = new StringBuilder("<svg ");
        String unitStr = this.units != null ? this.units.toString() : "";
        svg.append("xmlns=\"http://www.w3.org/2000/svg\" ");
        boolean isLarge = false;
        if (this.width >= 600 && this.height >= 200) {
            isLarge = true;
        }
        int axisStrokeWidth = isLarge ? 2 : 1;
        if (includeDimensions) {
            svg.append("width=\"")
                    .append(this.width)
                    .append(unitStr)
                    .append("\" height=\"")
                    .append(this.height)
                    .append(unitStr)
                    .append("\" ")
                    .append("viewBox=\"0 0 ") // let's put the viewBox here
                    .append(this.width)
                    .append(" ")
                    .append(this.height)
                    .append("\"");
        }
        svg.append(">");

        StringBuilder defs = new StringBuilder("<defs>");
        for (int i = 0; i < this.clipPaths.size(); i++) {
            if (i != 1) { // skip clip-1 (entire graph, not needed)
                StringBuilder b =
                        new StringBuilder("<clipPath id=\"")
                                .append(CLIP_KEY_PREFIX)
                                .append(i)
                                .append("\">");
                String pathData = this.clipPaths.get(i);
                b.append("<path ").append(pathData).append("/>").append("</clipPath>");
                defs.append(b.toString());
            }
        }

        Theme theme = detectTheme(this.sb.toString());
        appendThemeDefs(theme, defs);

        if (this.glowEnabled) {
            defs.append("<filter id=\"glow\" x=\"-40%\" y=\"-40%\" width=\"180%\" height=\"180%\" ")
                .append("color-interpolation-filters=\"sRGB\">")
                // Blur SourceGraphic, not SourceAlpha: the halo has to carry the stroke's
                // own colour. SourceAlpha is the alpha channel alone, so blurring it throws
                // the colour away and the halo comes out black - which reads as a drop
                // shadow against a light background rather than a glow, and as a muddy
                // smudge even on the dark themes. Mirroring the line colour keeps it a
                // halo of the line on every theme.
                .append("<feGaussianBlur in=\"SourceGraphic\" stdDeviation=\"3\" result=\"blur\"/>")
                .append("<feComponentTransfer in=\"blur\" result=\"fadedBlur\">")
                .append("<feFuncA type=\"linear\" slope=\"0.7\"/>")
                .append("</feComponentTransfer>")
                .append("<feMerge>")
                .append("<feMergeNode in=\"fadedBlur\"/>")
                .append("<feMergeNode in=\"SourceGraphic\"/>")
                .append("</feMerge></filter>");
        }

        defs.append(
                "<link xmlns=\"http://www.w3.org/1999/xhtml\" rel=\"stylesheet\" type=\"text/css\"" +
                " href=\"/themes/fonts/OpenSans.css\"/>");
        defs.append(
                "<link xmlns=\"http://www.w3.org/1999/xhtml\" rel=\"stylesheet\" type=\"text/css\"" +
                " href=\"/themes/fonts/FiraCode.css\"/>");
        defs.append(
                        "<style>text{font-weight:600;text-rendering:optimizeLegibility;white-space:pre}")
                .append(
                        "line,path,rect{shape-rendering:crispEdges;vector-effect:non-scaling-stroke}")
                // Solid, deliberately: the axis lines are the graph's bounding box, so a
                // translucent rule reads as a smudge rather than an edge. The colours
                // injected per theme above carry no alpha for the same reason.
                .append(".axis{stroke-width:")
                .append(axisStrokeWidth)
                .append(";stroke-linecap:round}")
                .append(".bg{fill:#000b}")
                .append(".bold,.sans.s12 text,.sans.s13 text,.sans.s14 text{font-weight:700}")
                .append(
                        ".dash{stroke-opacity:.2;stroke-linecap:round;stroke-linejoin:round;stroke-dasharray:1,1}")
                .append(".dmulti{stroke-linecap:round;stroke-linejoin:round;stroke-dasharray:1,3}")
                .append(".line{stroke-opacity:.2;stroke-linecap:square}")
                // The families come from the console's own font stylesheet, which this
                // document links just above, so a graph matches the page it sits on and
                // picking a different font set for the console moves the graphs too. The
                // literals in var()'s second argument are for a document that failed to load
                // that stylesheet: the graph still draws, in a generic face.
                .append(".mono{font-family:var(--monospaced,monospace);font-weight:500}")
                .append(".restart{stroke:#dc1030}")
                .append(".sans{font-family:var(--bodyfont,sans-serif)}")
                .append(".s10{font-size:10px}")
                .append(".s11{font-size:11px}")
                .append(".s12{font-size:12px}")
                .append(".s13{font-size:13px}")
                .append(".s14{font-size:14px}")
                .append("#date{font-style:italic}");
        if (this.smoothingEnabled) {
            // Same specificity as the line,path,rect rule above, so source order decides.
            defs.append("path{shape-rendering:geometricPrecision}");
        }
        appendThemeCSSDefs(theme, defs);
        defs.append("</style>");
        // The gradient definitions the elements above point at. These were being registered and
        // referenced but never written, so any plot filled with a gradient emitted
        // fill="url(#gp0)" with no matching element in the document and simply did not draw.
        for (Map.Entry<GradientPaintKey, String> entry : this.gradientPaints.entrySet()) {
            defs.append(getLinearGradientElement(entry.getValue(), entry.getKey().getPaint()));
        }
        for (Map.Entry<LinearGradientPaintKey, String> entry
                : this.linearGradientPaints.entrySet()) {
            defs.append(getLinearGradientElement(entry.getValue(), entry.getKey().getPaint()));
        }
        for (Map.Entry<RadialGradientPaintKey, String> entry
                : this.radialGradientPaints.entrySet()) {
            defs.append(getRadialGradientElement(entry.getValue(), entry.getKey().getPaint()));
        }
        defs.append("</defs>");
        svg.append(defs);
        svg.append(this.sb);
        svg.append("</svg>");
        return postProcessSvg(svg.toString());
    }

    /**
     * <p>Returns an SVG document (this contains the content returned by the {@link #getSVGElement}
     * method, prepended with the required document header).
     *
     * @return An SVG document.
     */
    public String getSVGDocument() {
        StringBuilder b = new StringBuilder();
        b.append(getSVGElement());
        return b.append("\n").toString();
    }

    /**
     * <p>Returns the list of image elements that have been referenced in the SVG output but not
     * embedded. If the image files don't already exist, you can use this list as the basis for
     * creating the image files.
     *
     * @return The list of image elements.
     * @see SVGHints#KEY_IMAGE_HANDLING
     */
    public List<ImageElement> getSVGImages() {
        return this.imageElements;
    }

    /**
     * <p>Returns a new set containing the element IDs that have been used in output so far.
     *
     * @return The element IDs.
     * @since 1.5
     */
    public Set<String> getElementIDs() {
        return new HashSet<>(this.elementIDs);
    }

    /**
     * <p>
     * Returns an element to represent a linear gradient. All the linear gradients that are used get
     * written to the DEFS element in the SVG.
     *
     * @param id the reference id.
     * @param paint the {@link GradientPaint} supplying the two points, stops and fractions.
     * @return The SVG element.
     */
    private String getLinearGradientElement(String id, GradientPaint paint) {
        StringBuilder b = new StringBuilder("<linearGradient id=\"").append(id).append("\" ");
        Point2D p1 = paint.getPoint1();
        Point2D p2 = paint.getPoint2();
        b.append("x1=\"")
                .append(geomDP(p1.getX()))
                .append("\" ")
                .append("y1=\"")
                .append(geomDP(p1.getY()))
                .append("\" ")
                .append("x2=\"")
                .append(geomDP(p2.getX()))
                .append("\" ")
                .append("y2=\"")
                .append(geomDP(p2.getY()))
                .append("\" ")
                .append("gradientUnits=\"userSpaceOnUse\">");
        Color c1 = paint.getColor1();
        b.append("<stop offset=\"0%\" stop-color=\"").append(rgbColorStr(c1)).append("\"");
        if (c1.getAlpha() < 255) {
            b.append(" stop-opacity=\"").append(stopOpacity(c1)).append("\"");
        }
        b.append("/>");
        Color c2 = paint.getColor2();
        b.append("<stop offset=\"100%\" stop-color=\"").append(rgbColorStr(c2)).append("\"");
        if (c2.getAlpha() < 255) {
            b.append(" stop-opacity=\"").append(stopOpacity(c2)).append("\"");
        }
        b.append("/>");
        return b.append("</linearGradient>").toString();
    }

    /**
     * <p>
     * Returns an element to represent a linear gradient. All the linear gradients that are used get
     * written to the DEFS element in the SVG.
     *
     * @param id the reference id.
     * @param paint the {@link LinearGradientPaint} supplying the two points, stops and fractions.
     * @return The SVG element.
     */
    private String getLinearGradientElement(String id, LinearGradientPaint paint) {
        StringBuilder b = new StringBuilder("<linearGradient id=\"").append(id).append("\" ");
        Point2D p1 = paint.getStartPoint();
        Point2D p2 = paint.getEndPoint();
        b.append("x1=\"").append(geomDP(p1.getX())).append("\" ");
        b.append("y1=\"").append(geomDP(p1.getY())).append("\" ");
        b.append("x2=\"").append(geomDP(p2.getX())).append("\" ");
        b.append("y2=\"").append(geomDP(p2.getY())).append("\" ");
        if (!paint.getCycleMethod().equals(CycleMethod.NO_CYCLE)) {
            String sm = paint.getCycleMethod().equals(CycleMethod.REFLECT) ? "reflect" : "repeat";
            b.append("spreadMethod=\"").append(sm).append("\" ");
        }
        b.append("gradientUnits=\"userSpaceOnUse\">");
        for (int i = 0; i < paint.getFractions().length; i++) {
            Color c = paint.getColors()[i];
            float fraction = paint.getFractions()[i];
            b.append("<stop offset=\"")
                    .append(geomDP(fraction * 100))
                    .append("%\" stop-color=\"")
                    .append(rgbColorStr(c))
                    .append("\"");
            if (c.getAlpha() < 255) {
                b.append(" stop-opacity=\"").append(stopOpacity(c)).append("\"");
            }
            b.append("/>");
        }
        return b.append("</linearGradient>").toString();
    }

    /**
     * <p>
     * Returns an element to represent a radial gradient. All the radial gradients that are used get
     * written to the DEFS element in the SVG.
     *
     * @param id the reference id.
     * @param rgp the radial gradient.
     * @return The SVG element.
     */
    private String getRadialGradientElement(String id, RadialGradientPaint rgp) {
        StringBuilder b =
                new StringBuilder("<radialGradient id=\"")
                        .append(id)
                        .append("\" gradientUnits=\"userSpaceOnUse\" ");
        Point2D center = rgp.getCenterPoint();
        Point2D focus = rgp.getFocusPoint();
        float radius = rgp.getRadius();
        b.append("cx=\"")
                .append(geomDP(center.getX()))
                .append("\" ")
                .append("cy=\"")
                .append(geomDP(center.getY()))
                .append("\" ")
                .append("r=\"")
                .append(geomDP(radius))
                .append("\" ")
                .append("fx=\"")
                .append(geomDP(focus.getX()))
                .append("\" ")
                .append("fy=\"")
                .append(geomDP(focus.getY()))
                .append("\">");

        Color[] colors = rgp.getColors();
        float[] fractions = rgp.getFractions();
        for (int i = 0; i < colors.length; i++) {
            Color c = colors[i];
            float f = fractions[i];
            b.append("<stop offset=\"")
                    .append(geomDP(f * 100))
                    .append("%\" ")
                    .append("stop-color=\"")
                    .append(rgbColorStr(c))
                    .append("\"");
            if (c.getAlpha() < 255) {
                b.append(" stop-opacity=\"").append(stopOpacity(c)).append("\"");
            }
            b.append("/>");
        }
        return b.append("</radialGradient>").toString();
    }

    /**
     * <p>Returns a clip path reference for the current user clip. This is written out on all SVG
     * elements that draw or fill shapes or text.
     *
     * @return A clip path reference.
     */
    private String getClipPathRef() {
        if (this.clip == null) {
            return "";
        }
        if (this.clipRef == null) {
            this.clipRef = registerClip(getClip());
        }
        if ("clip-2".equals(this.clipRef)) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        b.append("clip-path=\"url(#").append(this.clipRef).append(")\"");
        return b.toString();
    }

    /**
     * <p>Sets the attributes of the reusable {@link Rectangle2D} object that is used by the {@link
     * SVGGraphics2D#drawRect(int, int, int, int)} and {@link SVGGraphics2D#fillRect(int, int, int,
     * int)} methods.
     *
     * @param x the user-space x-coordinate of the left edge of the rectangle.
     * @param y the user-space y-coordinate of the top edge of the rectangle.
     * @param width the horizontal extent to store in the reusable rectangle.
     * @param height the vertical extent to store in the reusable rectangle.
     */
    private void setRect(int x, int y, int width, int height) {
        if (this.rect == null) {
            this.rect = new Rectangle2D.Double(x, y, width, height);
        } else {
            this.rect.setRect(x, y, width, height);
        }
    }

    /**
     * <p>Sets the attributes of the reusable {@link RoundRectangle2D} object that is used by the
     * {@link #drawRoundRect(int, int, int, int, int, int)} and {@link #fillRoundRect(int, int, int,
     * int, int, int)} methods.
     *
     * @param x the user-space x-coordinate of the left edge of the bounding rectangle.
     * @param y the user-space y-coordinate of the top edge of the bounding rectangle.
     * @param width the horizontal extent of the bounding rectangle, the rounded corners included.
     * @param height the vertical extent of that bounding rectangle.
     * @param arcWidth the arc width.
     * @param arcHeight the arc height.
     */
    private void setRoundRect(int x, int y, int width, int height, int arcWidth, int arcHeight) {
        if (this.roundRect == null) {
            this.roundRect = new RoundRectangle2D.Double(x, y, width, height, arcWidth, arcHeight);
        } else {
            this.roundRect.setRoundRect(x, y, width, height, arcWidth, arcHeight);
        }
    }

    /**
     * <p>
     * Sets the attributes of the reusable {@link Arc2D} object that is used by {@link #drawArc(int,
     * int, int, int, int, int)} and {@link #fillArc(int, int, int, int, int, int)} methods.
     *
     * @param x the user-space x-coordinate of the left edge of the arc's frame.
     * @param y the user-space y-coordinate of the top edge of the arc's frame.
     * @param width the horizontal extent of the frame the arc is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     * @param startAngle the start angle in degrees, 0 = 3 o'clock.
     * @param arcAngle the angle (anticlockwise) in degrees.
     */
    private void setArc(int x, int y, int width, int height, int startAngle, int arcAngle) {
        if (this.arc == null) {
            this.arc = new Arc2D.Double(x, y, width, height, startAngle, arcAngle, Arc2D.PIE);
        } else {
            this.arc.setArc(x, y, width, height, startAngle, arcAngle, Arc2D.PIE);
        }
    }

    /**
     * <p>Sets the attributes of the reusable {@link Ellipse2D} object that is used by the {@link
     * #drawOval(int, int, int, int)} and {@link #fillOval(int, int, int, int)} methods.
     *
     * @param x the user-space x-coordinate of the left edge of the oval's frame.
     * @param y the user-space y-coordinate of the top edge of the oval's frame.
     * @param width the horizontal extent of the frame the oval is inscribed in, not a radius.
     * @param height the vertical extent of that frame.
     */
    private void setOval(int x, int y, int width, int height) {
        if (this.oval == null) {
            this.oval = new Ellipse2D.Double(x, y, width, height);
        } else {
            this.oval.setFrame(x, y, width, height);
        }
    }
}
