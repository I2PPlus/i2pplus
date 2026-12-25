// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.i2p.data.DataHelper;

/**
 * <p>Manages an Object array with paging and sorting support.
 *
 * Create a folder, set contents with {@link #setElements}, add comparators with addSorter(),
 * select a sort method with {@link #setSortBy}, and retrieve the current page with
 * {@link #currentPageIterator()}.
 *
 * All public methods are synchronized.
 *
 * @param <O> type of objects stored in this folder
 */
public class Folder<O extends Object> {

    /** <p>Property key for page size configuration. */
    public static final String PAGESIZE = "pager.pagesize";
    /** <p>Default page size for folder display. */
    public static final int DEFAULT_PAGESIZE = 30;
    /**
     * <p>Smallest page size the folder uses. Below this the paging controls cost more
     * clicks than the messages they separate.
     */
    public static final int MIN_PAGESIZE = 5;
    /**
     * <p>Largest page size the folder uses. The list page renders a row per entry while
     * the session is locked, so an unbounded page size makes one request pay for the
     * whole folder, and a value written into the config file by an older release
     * stays in force across restarts.
     */
    public static final int MAX_PAGESIZE = 200;

    /**
     * <p>Enumeration defining sort direction for folder elements.
     */
    public enum SortOrder {
        /** <p>Lowest to highest. */
        DOWN,
        /** <p>Reverse sort, highest  to lowest. */
        UP;
    }

    /** <p>How many pages of messages the folder has. */
    private int pages;
    /** <p>Messages shown on one page. */
    private int pageSize;
    /** <p>The page currently being shown. */
    private int currentPage;
    /** <p>The elements in the folder, in the current sort order. */
    private O[] elements;
    /** <p>The available sorters, by id. */
    private final Map<String, Comparator<O>> sorter;
    /** <p>The direction elements are currently sorted in. */
    private SortOrder sortingDirection;
    /** <p>The sorter currently applied. */
    private Comparator<O> currentSorter;
    /** <p>Id of the sorter currently applied. */
    private String currentSortID;

    /** <p>Creates an empty folder. */
    public Folder() {
        pages = 1;
        currentPage = 1;
        sorter = new HashMap<>();
        sortingDirection = SortOrder.DOWN;
    }

    /**
     * <p>Returns the current page number.
     * Starts at 1, even if empty.
     *
     * @return the current page number
     */
    public synchronized int getCurrentPage() {
        return currentPage;
    }

    /**
     * <p>Set the current page number.
     * Starts at 1.
     *
     * @param currentPage the page number to set (1-based)
     */
    public synchronized void setCurrentPage(int currentPage) {
        if ( currentPage >= 1 && currentPage <= pages )
            this.currentPage = currentPage;
    }

    /**
     * <p>Returns the number of elements in the folder.
     *
     * @return the number of elements
     */
    public synchronized int getSize() {
        return elements != null ? elements.length : 0;
    }

    /**
     * <p>Returns the number of pages in the folder.
     * Minimum of 1 even if empty.
     *
     * @return the number of pages
     */
    public synchronized int getPages() {
        return pages;
    }

    /**
     * <p>Returns page size. If no page size has been set, returns the
     * {@link #PAGESIZE} property value, or {@link #DEFAULT_PAGESIZE}. The result is
     * always in [{@link #MIN_PAGESIZE}, {@link #MAX_PAGESIZE}], a value read from the
     * config file included, since an older release wrote whatever the console was
     * handed.
     *
     * @return the page size
     */
    public synchronized int getPageSize() {
        int size = pageSize > 0 ? pageSize : Config.getProperty( PAGESIZE, DEFAULT_PAGESIZE );
        return clampPageSize(size);
    }

    /**
     * <p>Set page size and recalculate page counts. A size outside
     * [{@link #MIN_PAGESIZE}, {@link #MAX_PAGESIZE}] is pulled into that range rather
     * than refused, so a POST from the console and a hand-edited config file are
     * treated the same way.
     *
     * @param pageSize the new page size, ignored unless positive
     */
    public synchronized void setPageSize(int pageSize) {
        if ( pageSize > 0 )
            this.pageSize = clampPageSize(pageSize);
        update();
    }

    /**
     * <p>Put a page size inside the range the folder will render, so the number that
     * feeds the list loop has both ends pinned wherever it comes from.
     *
     * @param pageSize the size asked for
     * @return that size, raised to {@link #MIN_PAGESIZE} or lowered to
     *         {@link #MAX_PAGESIZE} if it is outside the range
     * @since 0.9.72+
     */
    public static int clampPageSize(int pageSize) {
        return Math.min(MAX_PAGESIZE, Math.max(MIN_PAGESIZE, pageSize));
    }

    /**
     * <p>Recalculates variables.
     */
    private void update() {
        if (elements != null) {
            pages = elements.length / getPageSize();
            if (pages * getPageSize() < elements.length) {pages++;}
            if (pages < 1) {pages = 1;}
            if (currentPage > pages) {currentPage = pages;}
        } else {
            pages = 1;
            currentPage = 1;
        }
    }

    /**
     * <p>Sorts the elements according to the order given by {@link #addSorter(String, Comparator)}
     * and {@link #setSortBy(String, SortOrder)}.
     *
     * @since 0.9.33
     */
    public synchronized void sort() {
        if (currentSorter != null && elements != null && elements.length > 1)
            DataHelper.sort(elements, currentSorter);
    }

    /**
     * <p>Set the array of objects the folder should manage.
     * Does NOT copy the array.
     * Sorts the array if a sorter set.
     *
     * @param elements Array of Os.
     */
    public synchronized void setElements( O[] elements ) {
        if (elements.length > 0) {
            this.elements = elements;
            sort();
        } else {
            this.elements = null;
        }
        update();
    }

    /**
     * <p>Remove an element from the folder.
     *
     * @param element the entry to drop, matched with equals()
     */
    public void removeElement(O element) {
        removeElements(Collections.singleton(element));
    }

    /**
     * <p>Remove elements from the folder.
     *
     * @param elems the collection of elements to remove
     */
    public synchronized void removeElements(Collection<O> elems) {
        if (elements != null) {
            List<O> list = new ArrayList<>(Arrays.asList(elements));
            boolean shouldUpdate = false;
            for (O e : elems) {
                if (list.remove(e))
                    shouldUpdate = true;
            }
            if (shouldUpdate) {
                elements = (O[]) list.toArray(new Object[list.size()]);
                update();  // will still be sorted
            }
        }
    }

    /**
     * <p>Add an element only if it does not already exist.
     *
     * @param element the entry to insert unless an equal one is already present
     * @return true if added
     */
    public boolean addElement(O element) {
        return addElements(Collections.singletonList(element)) > 0;
    }

    /**
     * <p>Add elements only if they do not already exist.
     * Re-sorts the array if a sorter is set and any elements are actually added.
     *
     * @param elems the list of elements to add
     * @return number of elements added
     */
    public synchronized int addElements(List<O> elems) {
        int added = 0;
        if (elements != null) {
            // delay copy until required
            List<O> list = null;
            for (O e : elems) {
                boolean found = false;
                for (int i = 0; i < elements.length; i++) {
                    if (e.equals(elements[i])) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    if (list == null) {
                        list = new ArrayList<>(Arrays.asList(elements));
                    }
                    list.add(e);
                }
            }
            if (list != null) {
                added = list.size() - elements.length;
                setElements((O[]) list.toArray(new Object[list.size()]));
            }
        } else if (!elems.isEmpty()) {
            added = elems.size();
            setElements((O[]) (elems.toArray(new Object[added])));
        }
        return added;
    }

    /**
     * <p>Returns an iterator containing the elements on the current page.
     * This iterator is over a copy of the current page, and so
     * is thread safe w.r.t. other operations on this folder,
     * but will not reflect subsequent changes, and iter.remove()
     * will not change the folder.
     *
     * @return Iterator containing the elements on the current page.
     */
    public synchronized Iterator<O> currentPageIterator() {
        ArrayList<O> list = new ArrayList<>();
        if ( elements != null ) {
            int pageSize = getPageSize();
            int offset = ( currentPage - 1 ) * pageSize;
            for( int i = 0; i < pageSize && offset >= 0 && offset < elements.length; i++ ) {
                list.add( elements[offset] );
                offset++;
            }
        }
        return list.iterator();
    }

    /**
     * <p>Turns folder to next page.
     */
    public synchronized void nextPage() {
        currentPage++;
        if ( currentPage > pages )
            currentPage = pages;
    }

    /**
     * <p>Turns folder to previous page.
     */
    public synchronized void previousPage() {
        currentPage--;
        if ( currentPage < 1 )
            currentPage = 1;
    }

    /**
     * <p>Sets folder to display first page.
     */
    public synchronized void firstPage() {
        currentPage = 1;
    }

    /**
     * <p>Sets folder to display last page.
     */
    public synchronized void lastPage() {
        currentPage = pages;
    }

    /**
     * <p>Adds a new sorter to the folder. You can sort the folder by
     * calling {@link #setSortBy(String, SortOrder)} with the given id.
     *
     * @param id identifier for this comparator, used with {@link #setSortBy(String, SortOrder)}
     * @param sorter a Comparator to sort the elements
     */
    public synchronized void addSorter( String id, Comparator<O> sorter ) {
        this.sorter.put( id, sorter );
    }

    /**
     * <p>Activates sorting by the chosen Comparator. The id must
     * match the one stored with {@link #addSorter(String, Comparator)}.
     * Set the sorting direction of the folder.
     *
     * Warning: this does not do the actual sort, only {@link #addElements} and setElements() do.
     *
     * @param id identifier for the Comparator
     * @param direction UP or DOWN. UP is reverse sort.
     */
    public synchronized void setSortBy(String id, SortOrder direction) {
        sortingDirection = direction;
        currentSorter = sorter.get( id );
        if (currentSorter != null) {
            if (sortingDirection == SortOrder.UP)
                currentSorter = Collections.reverseOrder(currentSorter);
            currentSortID = id;
        } else {
            currentSortID = null;
        }
    }

    /**
     * <p>Get the ID of the current sort comparator.
     *
     * @return the current sort ID, or null if none
     * @since 0.9.13
     */
    public synchronized String getCurrentSortBy() {
        return currentSortID;
    }

    /**
     * <p>Get the current sorting direction.
     *
     * @return the current SortOrder (UP or DOWN)
     * @since 0.9.13
     */
    public synchronized SortOrder getCurrentSortingDirection() {
        return sortingDirection;
    }

    /**
     * <p>Returns the first element of the sorted folder.
     *
     * @return the first element in sort order, or null if the folder is empty
     */
    public synchronized O getFirstElement() {
        return elements == null ? null : getElement( 0 );
    }

    /**
     * <p>Returns the last element of the sorted folder.
     *
     * @return the last element in sort order, or null if the folder is empty
     */
    public synchronized O getLastElement() {
        return elements == null ? null : getElement(  elements.length - 1 );
    }

    /**
     * <p>Gets index of an element in the array regardless of sorting direction.
     *
     * @param element the entry to locate, compared with equals()
     * @return the index, or -1 if not found
     */
    private int getIndexOf( O element ) {
        if ( elements != null ) {
            for( int i = 0; i < elements.length; i++ )
                if ( elements[i].equals( element ) )
                    return i;
        }
        return -1;
    }

    /**
     * <p>Retrieves the next element in the sorted array.
     *
     * @param element the current element
     * @return the next element, or null if this is the last
     */
    public synchronized O getNextElement( O element ) {
        O result = null;

        int i = getIndexOf( element );

        if ( i != -1 && elements != null ) {
            i++;
            if ( i >= 0 && i < elements.length )
                result = elements[i];
        }
        return result;
    }

    /**
     * <p>Retrieves the previous element in the sorted array.
     *
     * @param element the current element
     * @return the previous element, or null if this is the first
     */
    public synchronized O getPreviousElement( O element ) {
        O result = null;

        int i = getIndexOf( element );

        if ( i != -1 && elements != null ) {
            i--;
            if ( i >= 0 && i < elements.length )
                result = elements[i];
        }
        return result;
    }
    /**
     * <p>Retrieves element at index i.
     *
     * @param i the index into the backing array, counting from zero
     * @return the element, or null if empty
     */
    private O getElement( int i ) {
        O result = null;

        if ( elements != null ) {
            result = elements[i];
        }
        return result;
    }

    /**
     * <p>Returns true if the current page is the last page.
     *
     * @return true if on the last page
     */
    public synchronized boolean isLastPage() {
        return currentPage == pages;
    }

    /**
     * <p>Returns true if the current page is the first page.
     *
     * @return true if on the first page
     */
    public synchronized boolean isFirstPage() {
        return currentPage == 1;
    }

    /**
     * <p>Returns true if the element is the last in the sorted array.
     *
     * @param element the entry to compare against the last one
     * @return true if the element is the last
     */
    public synchronized boolean isLastElement( O element ) {
        if ( elements == null )
            return false;
        return elements[elements.length - 1].equals( element );
    }

    /**
     * <p>Returns true if the element is the first in the sorted array.
     *
     * @param element the entry to compare against the first one
     * @return true if the element is the first
     */
    public synchronized boolean isFirstElement( O element ) {
        if ( elements == null )
            return false;
        return elements[0].equals( element );
    }

    /**
     * <p>Returns the page this element is on, using the current sort, or 1 if not found.
     *
     * @param element the entry whose page is wanted
     * @return the page number (1-based)
     * @since 0.9.33
     */
    public synchronized int getPageOf(O element) {
        if (pages <= 1)
            return 1;
        if (elements == null)
            return 1;
        int i = getIndexOf(element);
        if (i < 0)
            return 1;
        return 1 + (i / getPageSize());
    }
}
