package net.i2p.data.router;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import net.i2p.data.DataStructure;

/**
 * <p>Utility class for sorting DataStructure objects by their hash.
 * Provides consistent network-wide sorting of RouterInfo addresses.
 *
 * @since 0.9.16 moved from DataHelper
 */
class SortHelper {

    /** <p>Utility class holding only static methods. */
    SortHelper() {}

    /**
     * <p>Sort based on the Hash of the DataStructure.
     * Warning - relatively slow.
     * WARNING - this sort order must be consistent network-wide, so while the order is arbitrary,
     * it cannot be changed.
     * Why? Just because it has to be consistent so signing will work.
     * DEPRECATED - Only used by {@link RouterInfo}.
     *
     * @param <T> the DataStructure subtype being ordered
     * @param dataStructures the structures to order, or null to get an empty result
     * @return a new list
     */
    public static <T extends DataStructure> List<T> sortStructures(Collection<T> dataStructures) {
        if (dataStructures == null) return Collections.emptyList();

        // Sort by Hash.toBase64(). Never sort by Hash.toString(): a change to
        // toString() would then change the network's notion of node ordering.
        // Note that the Base64 sort order is NOT the same as the raw byte sort
        // order, despite what you may read elsewhere.

        ArrayList<T> rv = new ArrayList<>(dataStructures);
        sortStructureList(rv);
        return rv;
    }

    /**
     * <p>See above.
     * DEPRECATED - Only used by RouterInfo.
     *
     * @param dataStructures the list to reorder in place by hash
     */
    static void sortStructureList(List<? extends DataStructure> dataStructures) {
        Collections.sort(dataStructures, new DataStructureComparator());
    }

    /**
     * <p>See {@link #sortStructures} comments.
     * @since 0.8.3
     */
    private static class DataStructureComparator implements Comparator<DataStructure>, Serializable {
        /** <p>Orders data structures by their bytes. */
        private DataStructureComparator() {}
        public int compare(DataStructure l, DataStructure r) {
            return l.calculateHash().toBase64().compareTo(r.calculateHash().toBase64());
        }
    }
}
