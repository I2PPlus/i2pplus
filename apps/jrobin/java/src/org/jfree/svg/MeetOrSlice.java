package org.jfree.svg;

/**
 * <p>An enumeration of the values for the {@code meetOrSlice} attribute.
 *
 * @since 3.2
 */
public enum MeetOrSlice {

    /** <p>Value 'meet'. */
    MEET("meet"),

    /** <p>Value 'slice'. */
    SLICE("slice");

    /** <p>The name used for this value in the SVG attribute. */
    private final String label;

    /**
     * <p>Creates a value with the name used in the attribute.
     *
     * @param label the attribute name
     */
    MeetOrSlice(String label) {
        this.label = label;
    }

    /**
     * <p>Returns the SVG meetOrSlice attribute value as a string.
     *
     * @return The attribute value ("meet" or "slice").
     */
    @Override
    public String toString() {
        return this.label;
    }
}
