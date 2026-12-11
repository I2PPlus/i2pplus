/*
     Copyright 2010 Tom Gibara
*
 * Licensed under the Apache License, Version 2.0 (the "License");
  * you may not use this file except in compliance with the License.
   * You may obtain a copy of the License at
*
 *     http://www.apache.org/licenses/LICENSE-2.0

  * Unless required by applicable law or agreed to in writing, software
   * distributed under the License is distributed on an "AS IS" BASIS,
    * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
     * See the License for the specific language governing permissions and
      * limitations under the License.
*
*/
package com.tomgibara.crinch.hashing;

import java.math.BigInteger;

/**
 * <p>Records the range of values that a hash value may take. Both range values are inclusive.
 *
 */
public class HashRange {


    /** <p>Smallest value that fits in an int. */
    private static final BigInteger INT_MINIMUM = BigInteger.valueOf(Integer.MIN_VALUE);
    /** <p>Largest value that fits in an int. */
    private static final BigInteger INT_MAXIMUM = BigInteger.valueOf(Integer.MAX_VALUE);
    /** <p>Smallest value that fits in a long. */
    private static final BigInteger LONG_MINIMUM = BigInteger.valueOf(Long.MIN_VALUE);
    /** <p>Largest value that fits in a long. */
    private static final BigInteger LONG_MAXIMUM = BigInteger.valueOf(Long.MAX_VALUE);

    /** <p>Full int range from Integer.MIN_VALUE to Integer.MAX_VALUE */
    public static final HashRange FULL_INT_RANGE = new HashRange(INT_MINIMUM, INT_MAXIMUM);
    /** <p>Positive int range from 1 to Integer.MAX_VALUE */
    public static final HashRange POSITIVE_INT_RANGE = new HashRange(BigInteger.ONE, INT_MAXIMUM);
    /** <p>Full long range from Long.MIN_VALUE to Long.MAX_VALUE */
    public static final HashRange FULL_LONG_RANGE = new HashRange(LONG_MINIMUM, LONG_MAXIMUM);
    /** <p>Positive long range from 1 to Long.MAX_VALUE */
    public static final HashRange POSITIVE_LONG_RANGE = new HashRange(BigInteger.ONE, LONG_MAXIMUM);


    /** <p>Smallest value in the range, included. */
    private final BigInteger minimum;
    /** <p>Largest value in the range, excluded. */
    private final BigInteger maximum;
    /** <p>True if the bounds fit in an int. */
    private final boolean intBounded;
    /** <p>True if the bounds fit in a long. */
    private final boolean longBounded;
    /** <p>Cached count of values in the range. */
    private BigInteger size = null;
    /** <p>Cached flag if the size fits an int. */
    private Boolean intSized = null;
    /** <p>Cached flag if the size fits a long. */
    private Boolean longSized = null;


    /**
     * <p>Construct a HashRange with BigInteger bounds.
     *
     * @param minimum the minimum value (inclusive)
     * @param maximum the maximum value (inclusive)
     */
    public HashRange(BigInteger minimum, BigInteger maximum) {
        if (minimum == null) throw new IllegalArgumentException();
        if (maximum == null) throw new IllegalArgumentException();
        if (minimum.compareTo(maximum) > 0) throw new IllegalArgumentException();
        this.minimum = minimum;
        this.maximum = maximum;
        intBounded = minimum.compareTo(INT_MINIMUM) >= 0 && maximum.compareTo(INT_MAXIMUM) <= 0;
        longBounded = minimum.compareTo(LONG_MINIMUM) >= 0 && maximum.compareTo(LONG_MAXIMUM) <= 0;
        // defer size related work - don't want to mem alloc in constructor
    }

    /**
     * <p>Construct a HashRange with int bounds.
     *
     * @param minimum the minimum value (inclusive)
     * @param maximum the maximum value (inclusive)
     */
    public HashRange(int minimum, int maximum) {
        this(BigInteger.valueOf(minimum), BigInteger.valueOf(maximum));
    }

    /**
     * <p>Construct a HashRange with long bounds.
     *
     * @param minimum the minimum value (inclusive)
     * @param maximum the maximum value (inclusive)
     */
    public HashRange(long minimum, long maximum) {
        this(BigInteger.valueOf(minimum), BigInteger.valueOf(maximum));
    }


    /**
     * <p>Checks whether this range starts at zero.
     * @return true if the minimum value is zero
     */
    public boolean isZeroBased() {
        return minimum.signum() == 0;
    }

    /**
     * <p>Checks whether both endpoints fit within the range of an int.
     * @return true if the range fits within int bounds
     */
    public boolean isIntBounded() {
        return intBounded;
    }

    /**
     * <p>Checks whether both endpoints fit within the range of a long.
     * @return true if the range fits within long bounds
     */
    public boolean isLongBounded() {
        return longBounded;
    }

    /**
     * <p>The lower bound of this range, inclusive.
     * @return the minimum value
     */
    public BigInteger getMinimum() {
        return minimum;
    }

    /**
     * <p>The upper bound of this range, inclusive.
     * @return the maximum value
     */
    public BigInteger getMaximum() {
        return maximum;
    }

    /**
     * <p>The number of values this range spans, the maximum less the minimum plus one.
     * @return the size of the range
     */
    public BigInteger getSize() {
        return size == null ? size = maximum.subtract(minimum).add(BigInteger.ONE) : size;
    }

    /**
     * <p>Checks whether the size of this range fits within an int.
     * @return true if the size fits within int range
     */
    public boolean isIntSized() {
        if (intSized == null) intSized = getSize().compareTo(INT_MAXIMUM) <= 0;
        return intSized;
    }

    /**
     * <p>Checks whether the size of this range fits within a long.
     * @return true if the size fits within long range
     */
    public boolean isLongSized() {
        if (longSized == null) longSized = getSize().compareTo(LONG_MAXIMUM) <= 0;
        return longSized;
    }


    /**
     * <p>Creates an equivalent range whose minimum is zero.
     * @return a zero-based version of this range
     */
    public HashRange zeroBased() {
        return isZeroBased() ? this : new HashRange(BigInteger.ZERO, maximum.subtract(minimum));
    }

    // object methods

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (!(obj instanceof HashRange)) return false;
        HashRange that = (HashRange) obj;
        return this.minimum.equals(that.minimum) && this.maximum.equals(that.maximum);
    }

    @Override
    public int hashCode() {
        return minimum.hashCode() ^ 7 * maximum.hashCode();
    }

    @Override
    public String toString() {
        return "[" + minimum + ", " + maximum + "]";
    }
}
