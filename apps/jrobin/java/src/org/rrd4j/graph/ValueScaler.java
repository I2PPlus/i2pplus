package org.rrd4j.graph;

/**
 * <p>Utility class for scaling values with appropriate units in RRD graphs. Handles automatic unit
 * selection and value scaling for optimal display.
 */
class ValueScaler {
    /** <p>Values are scaled to multiples of this. */
    private final double base;
    /** <p>The scale factor applied, -1 before the first scaling. */
    private double magfact = -1; // nothing scaled before, rescale
    /** <p>Unit suffix chosen by the scaling. */
    private String unit;

    /**
     * <p>Creates a new value scaler with the specified base.
     *
     * @param base the base for unit scaling (typically 1000 for SI units)
     */
    ValueScaler(double base) {
        this.base = base;
    }

    /**
     * <p>Scales a value with appropriate unit selection.
     *
     * @param value the value to scale
     * @param mustRescale if true, forces recalculation of scaling factors
     * @return scaled value with unit
     */
    Scaled scale(double value, boolean mustRescale) {
        // I2P avoid NaN in legend
        if (Double.isNaN(value)) {
            value = 0.0;
        }
        Scaled scaled;
        if (mustRescale) {
            scaled = rescale(value);
        } else if (magfact >= 0) {
            // already scaled, need not rescale
            scaled = new Scaled(value / magfact, unit);
        } else {
            // scaling not requested, but never scaled before - must rescale anyway
            scaled = rescale(value);
            // if zero, scale again on the next try
            if (scaled.value == 0.0 || Double.isNaN(scaled.value)) {
                magfact = -1.0;
            }
        }
        return scaled;
    }
    /**
     * <p>Picks a scale that keeps the value readable.
     *
     * @param value the value to scale
     * @return the scaled value and its unit
     */
    private Scaled rescale(double value) {
        int sindex;
        if (value == 0.0 || Double.isNaN(value)) {
            sindex = 0;
            magfact = 1.0;
        } else {
            sindex = (int) (Math.floor(Math.log(Math.abs(value)) / Math.log(base)));
            magfact = Math.pow(base, sindex);
        }
        unit = String.valueOf(FindUnit.resolveSymbol(sindex));
        // I2P show 0.xxx instead of xxx m
        if (unit.equals("m")) {
            unit = "";
            magfact *= 1000;
        }
        return new Scaled(value / magfact, unit);
    }

    /** <p>Represents a scaled value with its corresponding unit. */
    static class Scaled {
        /** <p>The scaled value */
        final double value;
        /** <p>The unit */
        final String unit;

        /**
         * <p>Stores an already-scaled value together with the unit it was scaled into.
         *
         * @param value the value after division by the chosen scaling factor
         * @param unit resolved unit symbol, empty when a milli prefix was folded into the factor
         */
        public Scaled(double value, String unit) {
            this.value = value;
            this.unit = unit;
        }
        /** <p>Output internal state for debugging */
        void dump() {
            System.out.println("[" + value + unit + "]");
        }
    }
}
