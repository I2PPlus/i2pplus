package net.i2p.util;

import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.SortedSet;

/**
 * <p>Efficient implementation of a SortedSet stored in a fixed-size array.
 * Much more space-efficient than TreeSet.
 * Doesn't do copying like CopyOnWriteArraySet.
 * Unmodifiable, thread-safe.
 * Null elements are not permitted.
 * <p>
 * The Collection constructors are not recommended for large sets
 * as duplicate check is O(n**2).
 *
 * @param <E> type of elements in this set
 * @since 0.9.55
 */
public class UnmodifiableSortedSet<E> extends ArraySet<E> implements SortedSet<E> {

    /** <p>The order the set is kept in. */
    private final Comparator<? super E> comp;
    /** <p>True once the set being wrapped has been supplied */
    private final boolean initialized;

    /**
     * <p>Copy of the given sorted set.
     *
     * @param c sorted set to copy, must already be sorted
     */
    public UnmodifiableSortedSet(SortedSet<? extends E> c) {
        this(c, null);
    }

    /**
     * <p>Copy of the given sorted set with the given comparator.
     *
     * @param c sorted set to copy, must already be sorted
     * @param comparator comparator for ordering
     */
    public UnmodifiableSortedSet(SortedSet<? extends E> c, Comparator<? super E> comparator) {
        super(c, c.size());
        comp = comparator;
        // no sort required
        initialized = true;
    }

    /**
     * <p>Copy of the given set, sorted.
     *
     * @param c set to copy and sort
     */
    public UnmodifiableSortedSet(Set<? extends E> c) {
        this(c, null);
    }

    /**
     * <p>Copy of the given set, sorted with the given comparator.
     *
     * @param c set to copy and sort
     * @param comparator comparator for ordering
     */
    @SuppressWarnings("unchecked")
    public UnmodifiableSortedSet(Set<? extends E> c, Comparator<? super E> comparator) {
        super(c, c.size());
        comp = comparator;
        int sz = size();
        if (sz > 1) Arrays.sort((E[]) _entries, 0, sz, comp);
        initialized = true;
    }

    /**
     * <p>Warning: O(n**2).
     *
     * @param c collection to copy and sort
     */
    public UnmodifiableSortedSet(Collection<? extends E> c) {
        this(c, null);
    }

    /**
     * <p>Warning: O(n**2).
     *
     * @param c collection to copy and sort
     * @param comparator comparator for ordering
     */
    @SuppressWarnings("unchecked")
    public UnmodifiableSortedSet(Collection<? extends E> c, Comparator<? super E> comparator) {
        super(c, c.size());
        comp = comparator;
        int sz = size();
        if (sz > 1) Arrays.sort((E[]) _entries, 0, sz, comp);
        initialized = true;
    }

    /**
     * <p>Comparator used for ordering, or null.
     */
    @Override
    public Comparator<? super E> comparator() {
        return comp;
    }

    /**
     * <p>First (lowest) element.
     */
    @Override
    @SuppressWarnings("unchecked")
    public E first() {
        if (isEmpty()) throw new NoSuchElementException();
        return (E) _entries[0];
    }

    /**
     * <p>Last (highest) element.
     */
    @Override
    @SuppressWarnings("unchecked")
    public E last() {
        int sz = size();
        if (sz <= 0) throw new NoSuchElementException();
        return (E) _entries[sz - 1];
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException always, as view creation is not supported
     */
    @Override
    public SortedSet<E> headSet(E toElement) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException always, as view creation is not supported
     */
    @Override
    public SortedSet<E> subSet(E fromElement, E toElement) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException always, as view creation is not supported
     */
    @Override
    public SortedSet<E> tailSet(E fromElement) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException if the set has finished initializing;
     * before that the call is allowed so the Collection constructor can populate it
     */
    @Override
    public boolean add(E o) {
        if (initialized) throw new UnsupportedOperationException();
        // for Collection constructor via addAll()
        return super.add(o);
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException if the set has finished initializing;
     * before that the call is allowed so the Collection constructor can populate it
     */
    @Override
    public void addUnique(E o) {
        if (initialized) throw new UnsupportedOperationException();
        // for Collection constructor via addAll()
        super.addUnique(o);
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException always, as the set cannot be emptied
     */
    @Override
    public void clear() {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Throws, the set is unmodifiable.
     *
     * @throws UnsupportedOperationException always, as no element can be removed
     */
    @Override
    public boolean remove(Object o) {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Overridden to do binary search.
     */
    @Override
    @SuppressWarnings("unchecked")
    protected int indexOf(Object o) {
        // don't do this if comp is not initialized and array is not sorted
        if (!initialized) return super.indexOf(o);
        if (o != null) {
            int rv = Arrays.binarySearch((E[]) _entries, 0, size(), (E) o, comp);
            if (rv >= 0) return rv;
        }
        return -1;
    }

}
