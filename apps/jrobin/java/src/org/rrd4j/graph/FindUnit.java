package org.rrd4j.graph;

/**
 * <p>
 * Utility class for resolving unit symbols based on magnitude. Provides SI unit symbol resolution
 * for value scaling in RRD graphs.
 */
class FindUnit {

    /** <p>Marks a unit that was not recognised. */
    private static final char UNIT_UNKNOWN = '?';
    /** <p>Unit symbols, ordered by magnitude. */
    private static final char[] UNIT_SYMBOLS = {
        'y', 'z', 'a', 'f', 'p', 'n', 'µ', 'm', ' ', 'K', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y'
    };
    /** <p>Index of the base unit in the symbol table. */
    private static final int SYMBOLS_CENTER = 8;

    /** <p>Utility class, not intended for instantiation. */
    private FindUnit() {}

    /**
     * <p>Resolves the appropriate SI unit symbol for the given magnitude.
     *
     * @param digits the magnitude index for unit selection
     * @return the unit symbol character, or '?' if unknown
     */
    public static char resolveSymbol(double digits) {
        if (Double.isNaN(digits)) {
            return UNIT_UNKNOWN;
        } else {
            if (((digits + SYMBOLS_CENTER) < UNIT_SYMBOLS.length)
                    && ((digits + SYMBOLS_CENTER) >= 0)) {
                return UNIT_SYMBOLS[(int) digits + SYMBOLS_CENTER];
            } else {
                return UNIT_UNKNOWN;
            }
        }
    }
}
