package org.rrd4j.graph;

/**
 * <p>Enumeration of text alignment and formatting markers used in RRD graph legends. Provides
 * constants for text positioning and spacing within legend elements.
 */
/**
 * <p>Enumeration of text alignment and formatting markers used in RRD graph legends. Provides
 * constants for text positioning and spacing within legend elements.
 */
enum Markers {
    /** <p>Constant to represent left alignment marker */
    ALIGN_LEFT_MARKER("\\l"),
    /** <p>Constant to represent left alignment marker, without new line */
    ALIGN_LEFTNONL_MARKER("\\L"),
    /** <p>Constant to represent centered alignment marker */
    ALIGN_CENTER_MARKER("\\c"),
    /** <p>Constant to represent right alignment marker */
    ALIGN_RIGHT_MARKER("\\r"),
    /** <p>Constant to represent justified alignment marker */
    ALIGN_JUSTIFIED_MARKER("\\j"),
    /** <p>Constant to represent "glue" marker */
    GLUE_MARKER("\\g"),
    /** <p>Constant to represent vertical spacing marker */
    VERTICAL_SPACING_MARKER("\\s"),
    /** <p>Constant to represent no justification markers */
    NO_JUSTIFICATION_MARKER("\\J");

    /** <p>The marker string value */
    final String marker;

    /**
     * <p>Creates a marker with the specified string value.
     *
     * @param marker the marker string
     */
    Markers(String marker) {
        this.marker = marker;
    }

    /**
     * <p>Checks if this marker matches the specified string.
     *
     * @param mark the string to check against
     * @return true if the marker matches, false otherwise
     */
    boolean check(String mark) {
        return marker.equals(mark);
    }
}
