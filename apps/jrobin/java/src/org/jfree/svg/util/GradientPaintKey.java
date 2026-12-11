/* ===================================================
 * JFreeSVG : an SVG library for the Java(tm) platform
 * ===================================================
 *
 * (C)opyright 2013-2020, by Object Refinery Limited.  All rights reserved.
 *
 * Project Info:  http://www.jfree.org/jfreesvg/index.html
 *
 * Licensed under the GPL version 3 or later.
 *
 * If you do not wish to be bound by the terms of the GPL, an alternative
 * commercial license can be purchased.  For details, please see visit the
 * JFreeSVG home page:
 *
 * http://www.jfree.org/jfreesvg
 *
 */

package org.jfree.svg.util;

import java.awt.GradientPaint;

/**
 * <p>
 * A wrapper for a {@code GradientPaint} that can be used as the key for a {@code Map} (including a
 * {@code HashMap}). This class is used internally by {@code SVGGraphics2D} to track and re-use
 * gradient definitions. {@code GradientPaint} itself does not implement the equals() and hashCode()
 * methods, so it doesn't make a good key for a {@code Map}.
 */
public final class GradientPaintKey {

    /** <p>The paint this instance is a cache key for. */
    private final GradientPaint paint;

    /**
     * <p>Creates a new instance based on the specified {@code paint}.
     *
     * @param paint the paint ({@code null} not permitted).
     */
    public GradientPaintKey(GradientPaint paint) {
        Args.nullNotPermitted(paint, "paint");
        this.paint = paint;
    }

    /**
     * <p>Returns the {@code GradientPaint} that was supplied to the constructor.
     *
     * @return The {@code GradientPaint} (never {@code null}).
     */
    public GradientPaint getPaint() {
        return this.paint;
    }

    /**
     * <p>Checks this instance for equality with an arbitrary object.
     *
     * @param obj the object to test against ({@code null} permitted).
     * @return {@code true} if {@code obj} is this instance or another
     *         {@code GradientPaintKey} whose paint matches on both colors, both
     *         points, transparency and cycleness.
     */
    @Override
    public boolean equals(Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof GradientPaintKey)) {
            return false;
        }
        GradientPaintKey that = (GradientPaintKey) obj;
        GradientPaint thisGP = this.paint;
        GradientPaint thatGP = that.getPaint();
        if (!thisGP.getColor1().equals(thatGP.getColor1())) {
            return false;
        }
        if (!thisGP.getColor2().equals(thatGP.getColor2())) {
            return false;
        }
        if (!thisGP.getPoint1().equals(thatGP.getPoint1())) {
            return false;
        }
        if (!thisGP.getPoint2().equals(thatGP.getPoint2())) {
            return false;
        }
        if (thisGP.getTransparency() != thatGP.getTransparency()) {
            return false;
        }
        if (thisGP.isCyclic() != thatGP.isCyclic()) {
            return false;
        }
        return true;
    }

    /**
     * <p>Returns a hash code for this instance.
     *
     * @return A hash code.
     */
    @Override
    public int hashCode() {
        int hash = 5;
        hash = 47 * hash + this.paint.getPoint1().hashCode();
        hash = 47 * hash + this.paint.getPoint2().hashCode();
        hash = 47 * hash + this.paint.getColor1().hashCode();
        hash = 47 * hash + this.paint.getColor2().hashCode();
        return hash;
    }
}
