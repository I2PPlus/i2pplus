package net.i2p.router.util;

/*
 * Modified from:
 * http://www.lockergnome.com/awarberg/2007/04/22/random-iterator-in-java/
 * No license, free to use
 */

import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;
import net.i2p.util.RandomSource;
import net.i2p.util.SystemVersion;

/**
 * <p>Random iterator for efficient early-termination iteration over collections.
 * <p>
 * Provides random iteration over a list with the ability to stop
 * iteration early when a condition is met. This can provide
 * significant performance improvements over {@code Collections.shuffle()} when
 * the iteration process may terminate before processing all elements.
 * <p>
 * Uses BitSet for tracking served items and I2P RandomSource
 * for better randomness distribution. Includes Android compatibility
 * workarounds and proper bounds checking to prevent infinite loops.
 * <p>
 * Performance characteristics:
 * <ul>
 * <li>O(N) time complexity for iteration setup</li>
 * <li>O(1) average time for {@link #next()} calls</li>
 * <li>Memory efficient with minimal object allocation</li>
 * </ul>
 * <p>
 * <strong>Note:</strong> Not recommended for small lists or when iterating
 * through a large portion of a collection. Use {@code Collections.shuffle()}
 * for those cases instead.
 *
 * @param <E>  type of elements returned by this iterator
 */
public class RandomIterator<E> implements Iterator<E> {
    /**
     * <p>Mapping indicating which items were served (by index).
     * if served[i] then the item with index i in the list
     * has already been served.
     * <p>
     * Note it is possible to save memory here by using
     * BitSet rather than a boolean array, however it will
     * increase the running time slightly.
     */
    private final BitSet served;

    /** <p>The amount of items served so far. */
    private int servedCount;
    /** <p>The list being traversed in random order. */
    private final List<E> list;
    /** <p>Size of that list. */
    private final int LIST_SIZE;

    /**
     * <p>The random number generator has a great influence
     * on the running time of this iterator.
     * <p>
     * See, for instance,
     * <a href="https://web.archive.org/web/20080417004745/http://qbrundage.com/michaelb/pubs/essays/random_number_generation">Michael Brundage's random number generation essay</a>
     * for some implementations, which are faster than java.util.Random.
     * This is the shared Random; the JVM may substitute a faster
     * implementation on this platform.
     */
    private final Random rand = RandomSource.getInstance();

    /** <p>Used to narrow the range to take random indexes from. */
    private int lower;
    /** <p>How many of the remaining elements may still be picked. */
    private int upper;

    /** <p>True on the Android versions whose bit operations are broken. */
    private static final boolean HAS_ANDROID_BUG;
    static {
        if (SystemVersion.isAndroid()) {
            // only present on Gingerbread (API 11), but set if version check failed also
            int ver = SystemVersion.getAndroidVersion();
            HAS_ANDROID_BUG = ver == 11 || ver == 0;
            if (HAS_ANDROID_BUG)
                testAndroid();
        } else {
            HAS_ANDROID_BUG = false;
        }
    }

    /**
     * <p>Fixes the index range from the list size and marks nothing as served yet.
     * @param list the list to iterate over, whose size fixes the index range; it is not copied, so later changes to its size are not seen
     */
    public RandomIterator(List<E> list){
        this.list = list;
        LIST_SIZE = list.size();
        served = new BitSet(LIST_SIZE);
        upper = LIST_SIZE - 1;
    }

    /**
     * <p>Whether the next random element is present.
     *
     * @return whether next is present
     */
    public boolean hasNext() {
        return servedCount < LIST_SIZE;
    }

    /**
     * <p>Return the next random element.
     */
    public E next() {
        if (!hasNext())
            throw new NoSuchElementException();
        int range = upper - lower + 1;

        // This has unbounded behavior, even with lower/upper
        int start = lower + rand.nextInt(range);
        int index;
        if ((start % 2) == 0)  // coin flip
            index = served.nextClearBit(start);
        else
            index = previousClearBit(start);
        if (index < 0 || index >= LIST_SIZE)
            throw new NoSuchElementException("shouldn't happen");
        servedCount++;
        served.set(index);

        // check if the range from which random values
        // are taken can be reduced
        // I2P - ensure lower and upper are always clear
        if (hasNext()) {
            if (index == lower)
                // workaround for Android ICS bug - see below
                lower = HAS_ANDROID_BUG ? nextClearBit(index) : served.nextClearBit(index);
            else if (index == upper)
                upper = served.previousClearBit(index - 1);
        }
        return list.get(index);
    }

    /**
     * <p>Finds the last unset bit at or below a position.
     *
     * @param n the position to search down from
     * @return the highest unset bit at or below n
     */
    private int previousClearBit(int n) {
        return served.previousClearBit(n);
    }

    /**
     * <p>Workaround for bug in Android (ICS only?)
     * http://code.google.com/p/android/issues/detail?id=31036
     *
     * @param n the index to start searching from
     * @return the first unserved index at or after n, -1 if there is none
     * @since 0.9.2
     */
    private int nextClearBit(int n) {
        for (int i = n; i <= upper; i++) {
            if (!served.get(i)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * <p>Removal is not supported.
     *
     * @throws UnsupportedOperationException always, as this iterator is not mutable
     */
    public void remove() {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Test case from android ticket above.
     *
     * @since 0.9.2
     */
    private static void testAndroid() {
        System.out.println("Checking for Android BitSet bug"); // NOSONAR S106 test CLI output
        BitSet theBitSet = new BitSet(864);
        for (int exp =0; exp < 864; exp++) {
            int act = theBitSet.nextClearBit(0);
            if (exp != act) {
                System.err.println(String.format("Test failed for: exp=%d, act=%d", exp, act)); // NOSONAR S106 test CLI output
                System.err.println("Android BitSet bug detected, workaround implemented!"); // NOSONAR S106 test CLI output
                return;
            }
            theBitSet.set(exp);
        }
        System.err.println("Android BitSet bug NOT detected, no workaround needed!"); // NOSONAR S106 test CLI output
    }
}
