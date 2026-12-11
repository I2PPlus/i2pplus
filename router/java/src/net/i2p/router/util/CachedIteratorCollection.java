// The Node class below is derived from Java's LinkedList.java
/*
 * Copyright (c) 1997, 2013, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package net.i2p.router.util;

import java.lang.ref.WeakReference;
import java.util.AbstractCollection;
import java.util.Collections;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * <p>Synchronized collection with per-thread cached iterators for efficient
 * element iteration.
 * <p>
 * Extends AbstractCollection to provide a collection that can be iterated
 * without creating new iterator objects per call. Uses a linked list
 * structure with per-thread cached iterator instances to minimize object
 * churn during frequent iteration operations.
 * <p>
 * All mutation and iteration methods are synchronized for thread safety.
 * Nested iteration from the same thread allocates a new iterator.
 *
 * @param <E>  type of elements in this collection
 * @since 0.9.36
 */

public class CachedIteratorCollection<E> extends AbstractCollection<E> {


    /**
     * <p>The per-thread cached iterators, weakly referenced so stale
     * thread local entries do not retain the collection and its
     * owning peer state after a clear.
     */
    private volatile ThreadLocal<CachedIterator<E>> _iterator = ThreadLocal.withInitial(() -> new CachedIterator<>(this));

    /**
     * <p>True after {@link #clear()} to signal iterator instances the
     * collection is gone. The thread local map entries of other
     * threads are cleaned lazily through the weak reference key.
     */
    volatile boolean _cleared;

    /** <p>Size of the collection. */
    int size;

    /**
     * <p>Node object that contains:
     * (1) Data object
     * (2) Link to previous Node object
     * (3) Link to next Node object.
     *
     * @param <E> the type of the element held in the node
     */
    private static class Node<E> {
        /** <p>The element held by the node. */
        E item;
        /** <p>The next node in the list. */
        Node<E> next;
        /** <p>The previous node in the list. */
        Node<E> prev;

        /**
         * <p>Links one node after another.
         *
         * @param prev the previous node
         * @param element the element to hold
         */
        Node(Node<E> prev, E element) {
            this.item = element;
            this.prev = prev;
            this.next = null;
        }
    }

    /** <p>First node in the linked list. */
    Node<E> first;

    /** <p>Last node in the linked list. */
    Node<E> last;

    /** <p>Constructs an empty collection. */
    public CachedIteratorCollection() {
        // Intentionally empty - default constructor
    }

    /**
     * <p>Adds a data object (element) as a Node and sets previous/next pointers accordingly.
     */
    @Override
    public synchronized boolean add(E element) {
        final Node<E> newNode = new Node<>(last, element);
        if (this.size == 0) {
            this.first = newNode;
        } else {
            this.last.next = newNode;
        }
        this.last = newNode;
        this.size++;
        return true;
    }

    /**
     * <p>Clears the collection, all pointers reset to 'null'.
     */
    @Override
    public synchronized void clear() {
        this.first = null;
        this.last = null;
        this.size = 0;
        this._cleared = true;
        if (_iterator != null) {
            _iterator.remove();
            _iterator = null;
        }
    }

    /**
     * <p>Remove the first element matching by identity (==).
     * Used by {@code PeerState.acked()} to avoid iterating with early-exit break.
     *
     * @return true if removed
     * @since 0.9.70+
     */
    public synchronized boolean remove(Object o) {
        for (Node<E> x = first; x != null; x = x.next) {
            if (x.item == o) {
                unlink(x);
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Unlink a node from the doubly-linked list.
     *
     * @param x the node to unlink
     */
    private void unlink(Node<E> x) {
        Node<E> prev = x.prev;
        Node<E> next = x.next;
        if (prev == null) {
            first = next;
        } else {
            prev.next = next;
            x.prev = null;
        }
        if (next == null) {
            last = prev;
        } else {
            next.prev = prev;
            x.next = null;
        }
        x.item = null;
        size--;
    }

    /**
     * <p>Reset the current thread's cached iterator so it is no longer
     * considered "in use".  Call this before any early return from an
     * iteration loop that may not exhaust the iterator.
     *
     * @since 0.9.70+
     */
    public void releaseCurrentThreadIterator() {
        ThreadLocal<CachedIterator<E>> tl = _iterator;
        if (tl == null)
            return;
        CachedIterator<E> it = tl.get();
        it.itrIndexNode = null;
    }

    /**
     * <p>Returns a cached iterator over the elements in this collection.
     * <p>
     * Each thread gets its own iterator instance that is reused and reset on each call.
     * If the current thread's cached iterator is still in use (hasNext() not yet exhausted),
     * a new iterator is allocated to allow safe nested iteration.
     *
     * @return a {@link CachedIterator} instance, reset to the beginning
     */
    @Override
    public synchronized Iterator<E> iterator() {
        ThreadLocal<CachedIterator<E>> tl = _iterator;
        if (tl == null)
            return Collections.emptyIterator();
        CachedIterator<E> it = tl.get();
        if (it.inUse()) {
            CachedIterator<E> nested = new CachedIterator<>(this);
            nested.reset();
            return nested;
        }
        it.reset();
        return it;
    }

    /**
     * <p>Static inner CachedIterator class - implements hasNext(), {@link #next()} &amp; remove()
     * <p>
     * Static to avoid holding an implicit {@code this$0} reference to the enclosing
     * collection, which would prevent GC of the collection (and its owning PeerState)
     * when held in another thread's ThreadLocal after {@link CachedIteratorCollection#clear} is called.
     *
     * @param <E> the type of elements in this iterator
     */
    @SuppressWarnings("ReferenceEquality")
    public static class CachedIterator<E> implements Iterator<E> {

        /** <p>Weak link to the iterated collection. */
        private final WeakReference<CachedIteratorCollection<E>> collRef;
        /** <p>True once next was called. */
        private boolean nextCalled;

        /** <p>The node at the current index. */
        private Node<E> itrIndexNode;

        /**
         * <p>Create a new CachedIterator.
         *
         * @param coll the owning collection
         */
        CachedIterator(CachedIteratorCollection<E> coll) {
            this.collRef = new WeakReference<>(coll);
        }

        /**
         * <p>Reset iteration.
         */
        private void reset() {
            CachedIteratorCollection<E> c = collRef.get();
            itrIndexNode = (c != null) ? c.first : null;
            nextCalled = false;
        }

        /**
         * <p>Whether this iterator is in the middle of an iteration.
         *
         * @return true if this iterator is in the middle of an iteration
         */
        private boolean inUse() {
            return itrIndexNode != null;
        }

        /**
         * <p>If nextCalled is true (i.e. next() has been called at least once),
         * {@link #remove()} will remove the last returned Node.
         */
        @Override
        public void remove() {
            CachedIteratorCollection<E> c = collRef.get();
            if (c == null || c._cleared)
                throw new IllegalStateException();
            if (nextCalled) {
                // Are we at the end of the collection? If so itrIndexNode will
                // be null
                if (itrIndexNode != null) {
                    // The Node we are trying to remove is itrIndexNode.prev
                    // Is there a Node before itrIndexNode.prev?
                    if (itrIndexNode != c.first.next) {
                        // Set current itrIndexNode's prev to Node N-2
                        itrIndexNode.prev = itrIndexNode.prev.prev;
                        // Then set Node N-2's next to current itrIndexNode,
                        // this drops all references to the Node being removed
                        itrIndexNode.prev.next = itrIndexNode;
                    } else {
                        // There is no N-2 Node, we are removing the first Node
                        // in the collection
                        itrIndexNode.prev = null;
                        c.first = itrIndexNode;
                    }
                } else {
                    // itrIndexNode is null, we are at the end of the collection
                    // Are there any items before the Node that is being removed?
                    if (c.last.prev != null) {
                        c.last.prev.next = null;
                        c.last = c.last.prev;
                    } else {
                        // There are no more items, clear() the collection
                        nextCalled = false;
                        c.clear();
                        return;
                    }
                }
                c.size--;
                nextCalled = false;
            } else {
                throw new IllegalStateException();
            }
        }

        /**
         * <p>Returns true as long as current Iteration Index Node (itrIndexNode)
         * is non-null.
         *
         * @return whether next is present
         */
        @Override
        public boolean hasNext() {
            CachedIteratorCollection<E> c = collRef.get();
            if (c == null || c._cleared)
                return false;
            return itrIndexNode != null;
        }

        /**
         * <p>The next element in the iteration.
         *
         * @throws NoSuchElementException if the collection was cleared or the
         * iteration is finished
         */
        @Override
        public E next() {
            CachedIteratorCollection<E> c = collRef.get();
            if (c == null || c._cleared)
                throw new NoSuchElementException();
            if (this.hasNext()) {
                Node<E> node = itrIndexNode;
                itrIndexNode = itrIndexNode.next;
                nextCalled = true;
                return node.item;
            } else {
                throw new NoSuchElementException();
            }
        }
    }

    /**
     * <p>Return size of current collection.
     */
    @Override
    public synchronized int size() {
        return this.size;
    }
}
