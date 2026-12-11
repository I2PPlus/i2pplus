package org.jfree.svg;

/**
 * <p>An enumeration of the values for the {@code preserveAspectRatio} attribute.
 *
 * @since 3.2
 */
public enum PreserveAspectRatio {

    /** <p>Value 'none'. */
    NONE("none"),

    /** <p>Value 'xMinYMin'. */
    XMIN_YMIN("xMinYMin"),

    /** <p>Value 'xMinYMid'. */
    XMIN_YMID("xMinYMid"),

    /** <p>Value 'xMinYMax'. */
    XMIN_YMAX("xMinYMax"),

    /** <p>Value 'xMidYMin'. */
    XMID_YMIN("xMidYMin"),

    /** <p>Value 'xMidYMid'. */
    XMID_YMID("xMidYMid"),

    /** <p>Value 'xMidYMax'. */
    XMID_YMAX("xMidYMax"),

    /** <p>Value 'xMaxYMin'. */
    XMAX_YMIN("xMaxYMin"),

    /** <p>Value 'xMaxYMid'. */
    XMAX_YMID("xMaxYMid"),

    /** <p>Value 'xMaxYMax'. */
    XMAX_YMAX("xMaxYMax");

    /** <p>The name used for this value in the SVG attribute. */
    private final String label;

    /**
     * <p>Creates a value with the name used in the attribute.
     *
     * @param label the attribute name
     */
    PreserveAspectRatio(String label) {
        this.label = label;
    }

    /**
     * <p>Returns the SVG preserveAspectRatio attribute value as a string.
     *
     * @return The attribute value (e.g. "xMidYMid", "none").
     */
    @Override
    public String toString() {
        return this.label;
    }
}
