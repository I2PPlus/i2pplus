// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.dns;

import java.io.Serializable;
import java.util.Comparator;

/**
 * <p>Comparator for sorting AddressBean by name alphabetically.
 */
public class AddressByNameSorter implements Comparator<AddressBean>, Serializable {
    /** <p>Creates a name-order comparator. */
    public AddressByNameSorter() {
        super();
    }

    /**
     * <p>Compare two AddressBeans alphabetically by display name.
     *
     * @param a the first AddressBean
     * @param b the second AddressBean
     * @return comparison of display names (case-insensitive)
     */
    public int compare(AddressBean a, AddressBean b) {
        return a.getDisplayName().compareToIgnoreCase(b.getDisplayName());
    }
}
