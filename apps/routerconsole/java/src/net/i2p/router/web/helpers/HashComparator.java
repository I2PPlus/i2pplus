package net.i2p.router.web.helpers;

import java.io.Serializable;
import java.util.Comparator;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

/**
 * <p>Sorts in true binary order, not Base64 string order.
 * A-Z a-z 0-9 -~.
 *
 * @since 0.9.64 moved from {@link BanlistRenderer}
 */
class HashComparator implements Comparator<Hash>, Serializable {
    /**
     * <p>Constructor. The ordering is fixed by the hash byte layout, so an instance
     * holds no state and the shared _instance below is used instead.
     */
    HashComparator() {}

    /**
     * <p>Shared stateless instance of the comparator.
     */
    public static final HashComparator _instance = new HashComparator();

    /**
     * <p>Thread safe, no state.
     * @return the shared comparator, which holds no state
     */
    public static HashComparator getInstance() { return _instance; }

    /**
     * <p>Orders two hashes by their raw data bytes.
     */
    @Override
    public int compare(Hash l, Hash r) {
        return DataHelper.compareTo(l.getData(), r.getData());
    }

    /**
     * <p>Orders two hashes by their raw data bytes, statically.
     * @param l left-hand Hash, compared through its raw data bytes
     * @param r right-hand Hash, compared through its raw data bytes
     * @return negative, zero or positive as l's bytes are less than, equal to, or greater than r's
     */
    public static int comp(Hash l, Hash r) {
        return DataHelper.compareTo(l.getData(), r.getData());
    }
}
