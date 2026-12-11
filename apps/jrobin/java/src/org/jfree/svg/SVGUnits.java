package org.jfree.svg;

/**
 * <p>An enumeration of the values for SVG units.
 *
 * @since 3.2
 */
public enum SVGUnits {

    /** <p>The font size. */
    EM("em"),

    /** <p>Height of character 'x'. */
    EX("ex"),

    /** <p>Pixels in user space coordinates. */
    PX("px"),

    /** <p>Points (1/72 inch). */
    PT("pt"),

    /** <p>Picas (1/6 inch). */
    PC("pc"),

    /** <p>Centimeter length unit. */
    CM("cm"),

    /** <p>Millimeter length unit. */
    MM("mm"),

    /** <p>Inch length unit. */
    IN("in");

    /** <p>The name used for this value in the SVG attribute. */
    private final String label;

    /**
     * <p>Creates a value with the name used in the attribute.
     *
     * @param label the attribute name
     */
    SVGUnits(String label) {
        this.label = label;
    }

    /**
     * <p>Returns the SVG unit identifier as a string.
     *
     * @return The unit identifier (e.g. "px", "em", "pt").
     */
    @Override
    public String toString() {
        return this.label;
    }
}
