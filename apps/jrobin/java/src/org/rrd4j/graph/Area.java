package org.rrd4j.graph;

import java.awt.*;

/**
 * <p>Represents an area plot element in RRD graphs. An area is filled with the specified color and
 * extends from the x-axis to the data values. Areas are typically used to show cumulative data or
 * to highlight regions below data lines.
 */
class Area extends SourcedPlotElement {
    /**
     * <p>Create a new Area plot element.
     * @param srcName the source name
     * @param color the fill color
     * @param parent the parent plot element
     */
    Area(String srcName, Paint color, SourcedPlotElement parent) {
        super(srcName, color, parent);
    }
}
