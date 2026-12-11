package org.rrd4j.graph;

import java.util.function.DoubleUnaryOperator;

/**
 * <p>
 * Container for image rendering parameters in RRD graphs. Stores dimensions, value ranges, scaling
 * factors, and other rendering configuration.
 */
class ImageParameters {
    /**
     * <p>Constructor. A blank parameter set, ready for the image renderer to fill
     * in the time range, value bounds and unit scaling before drawing.
     */
    ImageParameters() {}

    /** <p>Start and end timestamps for graph range */
    long start, end;

    /** <p>Minimum and maximum values for y-axis range */
    double minval, maxval;

    /** <p>Unit exponent for SI unit scaling */
    int unitsexponent;

    /** <p>Base for unit scaling calculations */
    double base;

    /** <p>Magnitude factor for unit scaling */
    double magfact;

    /** <p>SI unit symbol character */
    char symbol;

    /** <p>Step size for y-axis grid lines */
    double ygridstep;

    /** <p>Label factor for y-axis */
    int ylabfact;

    /** <p>Number of decimal places for formatting */
    double decimals;

    /** <p>Quadrant for MRTG-style scaling */
    int quadrant;

    /** <p>Scaled step size for axis calculations */
    double scaledstep;

    /** <p>Graph dimensions */
    int xsize, ysize;

    /** <p>Origin coordinates for graph plotting area */
    int xorigin, yorigin;

    /** <p>Length available for unit labels */
    int unitslength;

    /** <p>Total image dimensions */
    int xgif, ygif;

    /** <p>Logarithmic function for log-scale graphs */
    DoubleUnaryOperator log;
}
