package org.jfree.svg;

/**
 * <p>Represents a view box in SVG.
 *
 * @since 3.2
 */
public class ViewBox {

    /** <p>Left edge of the viewBox. */
    private final int minX;

    /** <p>Top edge of the viewBox. */
    private final int minY;

    /** <p>Width of the viewBox. */
    private final int width;

    /** <p>Height of the viewBox. */
    private final int height;

    /**
     * <p>Creates a new instance with the specified dimensions.
     *
     * @param minX the x coordinate.
     * @param minY the y coordinate.
     * @param width the width of the viewBox
     * @param height the height of the viewBox
     */
    public ViewBox(int minX, int minY, int width, int height) {
        this.minX = minX;
        this.minY = minY;
        this.width = width;
        this.height = height;
    }

    /**
     * <p>Returns a string containing the view box coordinates and dimensions.
     *
     * @return A string containing the view box coordinates and dimensions.
     */
    public String valueStr() {
        return new StringBuilder()
                .append(this.minX)
                .append(" ")
                .append(this.minY)
                .append(" ")
                .append(this.width)
                .append(" ")
                .append(this.height)
                .toString();
    }
}
