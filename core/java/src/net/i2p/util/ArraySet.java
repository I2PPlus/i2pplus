package net.i2p.util;

import java.io.Serializable;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * <p>A small, fast Set with a maximum size, backed by a fixed-size array.
 * Much more space-efficient than HashSet.
 * Unsynchronized, not thread-safe.
 * Null elements are not permitted.
 * <p>
 * Not appropriate for large Sets that are modified.
 * add(), {@link #remove}, and contains() are O(n).
 * Warning: addAll() and the Collection constructor are O(n**2).
 *
 * @param <E> type of elements in this set
 * @since 0.9.25, moved to net.i2p.util in 0.9.55
 */
public class ArraySet<E> extends AbstractSet<E> implements Set<E> {
    /** <p>The maximum capacity for this set. */
    public static final int MAX_CAPACITY = 32;

    /** <p>The underlying array of entries. */
    protected final Object[] _entries;

    /** <p>Whether to throw on overflow. */
    private final boolean _throwOnFull;

    /** <p>The current size of the set. */
    private int _size;

    /** <p>The overflow index for overwrite mode. */
    private int _overflowIndex;

    /** <p>The modification count for fail-fast iterators. */
    private transient int modCount;

    /**
     * <p>A fixed capacity of MAX_CAPACITY.
     * Adds over capacity will throw a SetFullException.
     */
    public ArraySet() {
        this(MAX_CAPACITY);
    }

    /**
     * <p>A fixed capacity of max(MAX_CAPACITY, c.{@link #size()})
     * Adds over capacity will throw a SetFullException.
     *
     * @param c the collection to copy
     * @since 0.9.55
     */
    public ArraySet(Set<? extends E> c) {
        this(c, MAX_CAPACITY);
    }

    /**
     * <p>A fixed capacity of max(capacity, c.size())
     * Adds over capacity will throw a SetFullException.
     *
     * @param c the collection to copy
     * @param capacity the maximum capacity
     * @since 0.9.55
     */
    public ArraySet(Set<? extends E> c, int capacity) {
        this(Math.max(capacity, c.size()));
        // we avoid the O(n**2) behavior of addAll()
        for (E e : c) {
            _entries[_size++] = e;
        }
    }

    /**
     * <p>A fixed capacity of max(MAX_CAPACITY, c.size()), which may be more than
     * the resulting set size if there are duplicates in c.
     * Adds over capacity will throw a SetFullException.
     * <p>
     * Warning: O(n**2).
     *
     * @param c the collection to copy
     */
    public ArraySet(Collection<? extends E> c) {
        this(c, MAX_CAPACITY);
    }

    /**
     * <p>A fixed capacity of max(capacity, c.size()), which may be more than
     * the resulting set size if there are duplicates in c.
     * Adds over capacity will throw a SetFullException.
     * <p>
     * Warning: O(n**2).
     *
     * @param c the collection to copy
     * @param capacity the maximum capacity
     * @since 0.9.55
     */
    public ArraySet(Collection<? extends E> c, int capacity) {
        this(Math.max(capacity, c.size()));
        addAll(c);
    }

    /**
     * <p>A fixed capacity of arr.length.
     * Adds over capacity will throw a SetFullException.
     * arr must not contain duplicates, no checks are done.
     * arr may contain nulls but they must be at the end.
     *
     * @param arr the array to copy
     * @since 0.9.58
     */
    public ArraySet(E[] arr) {
        _entries = arr;
        int i;
        for (i = 0; i < arr.length; i++) {
            if (arr[i] == null) break;
        }
        _size = i;
        _throwOnFull = true;
    }

    /**
     * <p>Adds over capacity will throw a SetFullException.
     *
     * @param capacity the maximum size
     * @throws IllegalArgumentException if capacity less than 1.
     */
    public ArraySet(int capacity) {
        this(capacity, true);
    }

    /**
     * <p>If throwOnFull is false,
     * adds over capacity will overwrite starting at slot zero.
     * This breaks the AbstractCollection invariant that
     * "a Collection will always contain the specified element after add() returns",
     * but it prevents unexpected exceptions.
     * If throwOnFull is true, adds over capacity will throw a SetFullException.
     *
     * @param capacity the maximum size
     * @param throwOnFull whether to throw on overflow
     * @throws IllegalArgumentException if capacity less than 1.
     */
    public ArraySet(int capacity, boolean throwOnFull) {
        if (capacity <= 0) throw new IllegalArgumentException("Bad capacity");
        _entries = new Object[capacity];
        _throwOnFull = throwOnFull;
    }

    /**
     * <p>Finds the index of the given object in the set.
     *
     * @param o the object to find the index of
     * @return -1 if not found or if o is null
     */
    protected int indexOf(Object o) {
        if (o != null) {
            for (int i = 0; i < _size; i++) {
                if (o.equals(_entries[i])) return i;
            }
        }
        return -1;
    }

    /**
     * <p>Add the element to the set.
     *
     * @param o the element to add
     * @throws SetFullException if throwOnFull was true in constructor
     * @throws NullPointerException if o is null
     */
    @Override
    public boolean add(E o) {
        if (o == null) throw new NullPointerException();
        int i = indexOf(o);
        if (i >= 0) {
            _entries[i] = o;
            return false;
        }
        addUnique(o);
        return true;
    }

    /**
     * <p>Unconditionally add o to the set.
     * This avoids the O(n) time of add(), but it's the caller's
     * responsibility to ensure that o is not a duplicate.
     * Any duplicate added will appear in the iterator.
     *
     * @param o non-null, NPE will not be thrown
     * @throws SetFullException if throwOnFull was true in constructor
     * @since 0.9.55
     */
    public void addUnique(E o) {
        int i;
        if (_size >= _entries.length) {
            if (_throwOnFull) throw new SetFullException();
            i = _overflowIndex++;
            if (i >= _entries.length) {
                i = 0;
                _overflowIndex = 0;
            }
        } else {
            modCount++;
            i = _size++;
        }
        _entries[i] = o;
    }

    @Override
    public void clear() {
        if (_size != 0) {
            modCount++;
            for (int i = 0; i < _size; i++) {
                _entries[i] = null;
            }
            _size = 0;
        }
    }

    @Override
    public boolean contains(Object o) {
        return indexOf(o) >= 0;
    }

    @Override
    public boolean isEmpty() {
        return _size <= 0;
    }

    @Override
    public boolean remove(Object o) {
        int i = indexOf(o);
        if (i < 0) return false;
        removeAt(i);
        return true;
    }

    /**
     * <p>Remove the entry at the given array index and shift the tail down.
     * Index must be in [0, _size).
     *
     * @param i index of the entry to remove
     * @since 0.9.71+
     */
    private void removeAt(int i) {
        modCount++;
        _size--;
        for (int j = i; j < _size; j++) {
            _entries[j] = _entries[j + 1];
        }
        _entries[_size] = null;
    }

    @Override
    public int size() {
        return _size;
    }

    /**
     * <p>Returns the element at the specified index.
     *
     * @param index the zero-based position to read
     * @return the element at the specified index
     * @throws IndexOutOfBoundsException if index is out of bounds
     * @since 0.9.58
     */
    @SuppressWarnings("unchecked")
    public E get(int index) {
        if (index < 0 || index > _size - 1) throw new IndexOutOfBoundsException();
        return (E) _entries[index];
    }

    /**
     * <p>Supports remove.
     * Supports comodification checks.
     *
     * @return an iterator over this set
     */
    @Override
    public Iterator<E> iterator() {
        return new ASIterator();
    }

    /**
     * <p>Exception thrown when attempting to add an element to a full ArraySet.
     * Only thrown when the ArraySet was configured to throw on overflow.
     */
    public static class SetFullException extends IllegalStateException {
        /** <p>The serial version UID. */
        private static final long serialVersionUID = 9087390587254111L;

        /**
         * <p>Creates an empty set.
         */
        public SetFullException() {
            super();
        }
    }

    /**
     * <p>Modified from CachedIteratorArrayList
     * Iterator implementation for ArraySet.
     */
    private class ASIterator implements Iterator<E>, Serializable {
        /** <p>Walks the set's elements. */
        private ASIterator() {}

        /**
         * <p>Index of element to be returned by subsequent call to next.
         */
        int cursor = 0;

        /**
         * <p>Index of element returned by most recent call to next or
         * previous.  Reset to -1 if this element is deleted by a call
         * to remove.
         */
        int lastRet = -1;

        /**
         * <p>The modCount value that the iterator believes that the backing
         * List should have.  If this expectation is violated, the iterator
         * has detected concurrent modification.
         */
        int expectedModCount = modCount;

        @Override
        public boolean hasNext() {
            return cursor != _size;
        }

        @SuppressWarnings("unchecked")
        @Override
        public E next() {
            checkForComodification();
            try {
                int i = cursor;
                E next = (E) _entries[i];
                lastRet = i;
                cursor = i + 1;
                return next;
            } catch (IndexOutOfBoundsException e) {
                checkForComodification();
                throw new NoSuchElementException();
            }
        }

        @Override
        public void remove() {
            if (lastRet < 0) throw new IllegalStateException();
            checkForComodification();

            try {
                // Must remove by index. remove(lastRet) boxed the int to
                // Integer and looked up that value as an element, so the
                // entry stayed put, _size never fell, and hasNext()
                // (cursor != _size) spun forever after a failed remove.
                ArraySet.this.removeAt(lastRet);
                if (lastRet < cursor) cursor--;
                lastRet = -1;
                expectedModCount = modCount;
            } catch (IndexOutOfBoundsException e) {
                throw new ConcurrentModificationException();
            }
        }

        /** <p>Throws if the set changed since the iterator was made. */
        final void checkForComodification() {
            if (modCount != expectedModCount) throw new ConcurrentModificationException();
        }
    }

    /**
     * <p>About 3x faster than HashSet.
     */

}
