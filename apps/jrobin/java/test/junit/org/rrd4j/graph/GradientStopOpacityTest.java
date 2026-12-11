package org.rrd4j.graph;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.LinearGradientPaint;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jfree.svg.SVGGraphics2D;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Tests that a gradient stop's alpha reaches the SVG as a usable number.
 *
 * <p>The stop opacity was written through {@code transformDP}, which is a coordinate setting
 * and rounds to whole numbers by default. Every alpha a theme actually uses is below one -
 * the plot fills run from #08 to #c0, that is 0.03 to 0.75 - so they all rounded to
 * {@code "0."}. That is not a valid number, and a renderer that cannot parse it treats the stop
 * as fully transparent, so a translucent gradient did not draw at all.
 *
 * <p>Nothing caught it because no test looked at the attribute, and a flat fill of the same
 * colour was fine: that goes through a separate opacity formatter and was already correct. The
 * two paths disagreeing is what made this hard to see.
 *
 * @since 0.9.71+
 */
public class GradientStopOpacityTest {

    /** <p>Matches one stop-opacity value so its parseability can be checked directly. */
    private static final Pattern STOP_OPACITY =
        Pattern.compile("stop-opacity=\"([^\"]*)\"");

    /**
     * <p>A two-stop gradient must keep both alphas.
     *
     * <p>Checked by parsing each value rather than by matching text, because the failure was a
     * malformed number: "0." looks plausible in a diff and is not a number at all.
     *
     * @throws Exception not expected; the SVG writer used here declares no checked exceptions
     */
    @Test
    public void aTwoStopGradientKeepsBothAlphas() throws Exception {
        String gradient = gradientDef(new GradientPaint(
                new Point2D.Double(0, 0), new Color(0x2e, 0xc2, 0x3e, 0x40),
                new Point2D.Double(0, 200), new Color(0xf0, 0x00, 0x00, 0x08)));
        assertEquals("a stop lost its opacity: " + gradient, 2, countStops(gradient));
        assertAlphasParseable(gradient, 0.251d, 0.031d);
    }

    /**
     * <p>Three stops is the case that only became reachable with multi-stop gradients.
     *
     * @throws Exception not expected; the SVG writer used here declares no checked exceptions
     */
    @Test
    public void aThreeStopGradientKeepsEveryAlpha() throws Exception {
        String gradient = gradientDef(new LinearGradientPaint(
                new Point2D.Double(0, 0), new Point2D.Double(0, 200),
                new float[] { 0f, 0.5f, 1f },
                new Color[] { new Color(0x2e, 0xc2, 0x3e, 0x40), new Color(0xf0, 0, 0, 0x08),
                              new Color(0xd0, 0, 0, 0x08) }));
        assertEquals("a stop lost its opacity: " + gradient, 3, countStops(gradient));
        assertAlphasParseable(gradient, 0.251d, 0.031d, 0.031d);
    }

    /**
     * <p>An opaque stop needs no attribute at all, which is how the writer has always done it.
     *
     * @throws Exception not expected; the SVG writer used here declares no checked exceptions
     */
    @Test
    public void anOpaqueStopCarriesNoOpacityAttribute() throws Exception {
        String gradient = gradientDef(new GradientPaint(
                new Point2D.Double(0, 0), new Color(0x2e, 0xc2, 0x3e, 0xff),
                new Point2D.Double(0, 200), Color.RED));
        assertFalse("an opaque stop wrote an opacity: " + gradient,
                    STOP_OPACITY.matcher(gradient).find());
    }

    /**
     * <p>The thinnest alpha a theme can write must still be a usable number.
     *
     * <p>#08 is the floor in every shipped fill, and it is the value that rounded away. A
     * regression to whole-number rounding would fail here rather than at the first translucent
     * gradient somebody themes.
     *
     * @throws Exception not expected; the SVG writer used here declares no checked exceptions
     */
    @Test
    public void theThinnestThemeAlphaIsNotRoundedAway() throws Exception {
        String gradient = gradientDef(new GradientPaint(
                new Point2D.Double(0, 0), Color.RED,
                new Point2D.Double(0, 200), new Color(0, 0, 0, 0x08)));
        java.util.List<String> written = new java.util.ArrayList<>();
        Matcher m = STOP_OPACITY.matcher(gradient);
        while (m.find()) {
            written.add(m.group(1));
        }
        assertEquals("no stop opacity was written: " + gradient, 1, written.size());
        double opacity = Double.parseDouble(written.get(0));
        assertTrue("alpha 8/255 was written as " + opacity + ", which draws nothing",
                   opacity > 0d && opacity < 0.05d);
    }

    /**
     * <p>A flat fill of the same colour is unaffected, which is the asymmetry that hid this.
     *
     * @throws Exception not expected; drawing a flat fill and reading the SVG back throws
     *                   nothing checked
     */
    @Test
    public void aFlatFillStillWritesItsOwnAlpha() throws Exception {
        StringBuilder sb = new StringBuilder();
        SVGGraphics2D g = new SVGGraphics2D(400, 200, sb);
        g.setPaint(new Color(0xf0, 0, 0, 0x08));
        g.fill(new Rectangle2D.Double(0, 0, 400, 200));
        g.dispose();
        String svg = g.getSVGElement();
        assertTrue("a flat fill lost its alpha: " + svg, svg.contains("fill-opacity:.03"));
    }

    /**
     * <p>Assert each written opacity parses and matches the expected fraction, in order.
     *
     * @param gradient the gradient definition whose stop-opacity attributes are checked
     * @param expected the opacity each stop must write, as a fraction of 1 in stop order; its
     *                 length is also how many opacities the definition must contain
     */
    private static void assertAlphasParseable(String gradient, double... expected) {
        Matcher m = STOP_OPACITY.matcher(gradient);
        int i = 0;
        while (m.find()) {
            assertTrue("stop " + i + " wrote '" + m.group(1) + "', which is not a number: "
                       + gradient, isNumber(m.group(1)));
            assertEquals("stop " + i + " has the wrong opacity",
                         expected[i], Double.parseDouble(m.group(1)), 0.002d);
            i++;
        }
        assertEquals("fewer stop opacities were written than expected: " + gradient,
                     expected.length, i);
    }

    /**
     * <p>Whether the text is a number a renderer will accept.
     *
     * @param text the stop-opacity attribute value as written, for example ".03" or the
     *             malformed "0." this test exists to catch
     * @return true when the text parses as a fraction between 0 and 1 inclusive, false when it
     *         does not parse at all
     */
    private static boolean isNumber(String text) {
        try {
            double d = Double.parseDouble(text);
            return d >= 0d && d <= 1d;
        } catch (NumberFormatException nfe) {
            return false;
        }
    }

    /**
     * <p>Count the stop elements the writer emitted inside one gradient definition.
     *
     * @param gradient the gradient definition to count the stops of
     * @return how many stop elements the definition contains, zero when the gradient has none
     */
    private static int countStops(String gradient) {
        return gradient.split("<stop ").length - 1;
    }

    /**
     * <p>Render one filled shape and return just its gradient definition.
     *
     * @param paint the paint to fill the shape with, either a gradient or a flat colour
     * @return the text between the opening {@code <linearGradient} tag and its closing tag, so
     *         the stop attributes can be inspected on their own
     * @throws Exception not expected; the SVG writer used here declares no checked exceptions
     */
    private static String gradientDef(java.awt.Paint paint) throws Exception {
        StringBuilder sb = new StringBuilder();
        SVGGraphics2D g = new SVGGraphics2D(400, 200, sb);
        g.setPaint(paint);
        g.fill(new Rectangle2D.Double(0, 0, 400, 200));
        g.dispose();
        String svg = g.getSVGElement();
        int from = svg.indexOf("<linearGradient");
        assertTrue("no gradient definition was emitted:\n" + svg, from >= 0);
        return svg.substring(from, svg.indexOf("</linearGradient>", from));
    }
}
