// License: Apache 2.0. See docs/LICENSES.md
package net.i2p.router.crypto.ratchet;

/**
 * <p>Binary search utilities for array operations without argument validation overhead.
 */
class ContainerHelpers {

    /** <p>Utility class, not intended for instantiation. */
    private ContainerHelpers() {}

    /**
     * <p>This is {@code Arrays.binarySearch()}, but doesn't do any argument validation.
     *
     * @param array the sorted array; only the first size entries are examined
     * @param size how many leading elements of array are sorted and searchable
     * @param value the character to look for
     * @return the index of value, or -(insertion point) - 1 when it is absent
     */
    static int binarySearch(char[] array, int size, char value) {
        int lo = 0;
        int hi = size - 1;

        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            final char midVal = array[mid];

            if (midVal < value) {
                lo = mid + 1;
            } else if (midVal > value) {
                hi = mid - 1;
            } else {
                return mid;  // value found
            }
        }
        return ~lo;  // value not present
    }
}
