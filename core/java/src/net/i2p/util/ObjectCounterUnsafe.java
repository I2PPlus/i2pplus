package net.i2p.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/**
 * <p>Non-thread-safe counter for tracking occurrences of objects.
 * <p>This class provides a lightweight alternative to ObjectCounter for
 * single-threaded scenarios. It offers better performance with reduced
 * object churn by using primitive integers instead of AtomicInteger.</p>
 * <p><strong>Key differences from {@link ObjectCounter}:</strong></p>
 * <ul>
 * <li>NOT thread-safe - use only in single-threaded contexts</li>
 * <li>Lower memory overhead and better performance</li>
 * <li>Additional add() method for incrementing by arbitrary values</li>
 * <li>{@link #sortedObjects()} method for retrieving objects by count</li>
 * </ul>
 * <p>Typical use cases include UI components and Sybil attack detection
 * where thread safety is not required.</p>
 *
 * @param <K> type of objects being counted
 * @since 0.9.58
 */
public class ObjectCounterUnsafe<K> {
    /** <p>Counts by key. */
    private final HashMap<K, Int> map = new HashMap<>();

    /**
     * <p>A counter holding no entries; the backing map starts empty and is filled only
     * by {@link #increment(Object)} and {@link #add(Object, int)}.
     */
    public ObjectCounterUnsafe() {}

    /**
     * <p>Add one.
     *
     * @param h the object whose count is raised by one
     * @return count after increment
     */
    public int increment(K h) {
        Int i = map.get(h);
        if (i != null) {
            return ++(i.c);
        }
        map.put(h, new Int(1));
        return 1;
    }

    /**
     * <p>Add a value.
     *
     * @param h the object whose count is raised
     * @param val the number to add, which may be negative
     * @return count after adding
     */
    public int add(K h, int val) {
        Int i = map.get(h);
        if (i != null) {
            i.c += val;
            return i.c;
        }
        map.put(h, new Int(val));
        return val;
    }

    /**
     * <p>Look up the current count for one key.
     *
     * @param h the object whose count is looked up
     * @return the count recorded for the key, or 0 if it has never been added
     */
    public int count(K h) {
        Int i = map.get(h);
        if (i != null) return i.c;
        return 0;
    }

    /**
     * <p>The tracked keys, in no particular order.
     *
     * @return set of objects with counts &gt; 0
     */
    public Set<K> objects() {
        return map.keySet();
    }

    /**
     * <p>The tracked keys ordered by descending count, so the most-used come first.
     *
     * @return list of objects reverse sorted by count, highest to lowest
     */
    public List<K> sortedObjects() {
        List<K> rv = new ArrayList<>(map.keySet());
        Collections.sort(rv, new ObjComparator());
        return rv;
    }

    /**
     * <p>Start over. Reset the count for all keys to zero.
     */
    public void clear() {
        map.clear();
    }

    /**
     * <p>Reset the count for this key to zero.
     * @param h the object to drop from the map
     */
    public void clear(K h) {
        map.remove(h);
    }

    /**
     * <p>Modifiable integer.
     */
    private static class Int {
        /** <p>How many times the key was seen. */
        int c;

        /**
         * <p>Starts the count at a given value.
         *
         * @param i the initial count
         */
        public Int(int i) {
            c = i;
        }
    }

    /**
     * <p>Reverse sort.
     */
    private class ObjComparator implements Comparator<K> {
        /** <p>Orders keys by how often they were seen. */
        private ObjComparator() {}
        @Override
        public int compare(K l, K r) {
            int rv = map.get(r).c - map.get(l).c;
            if (rv != 0) return rv;
            return l.toString().compareTo(r.toString());
        }
    }
}
