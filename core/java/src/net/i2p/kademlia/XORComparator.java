package net.i2p.kademlia;

import net.i2p.data.SimpleDataStructure;

import java.io.Serializable;
import java.util.Comparator;

/**
 * <p>Help sort Hashes in relation to a base key using the XOR metric.
 *
 * @param <T> type of SimpleDataStructure objects being compared
 * @since 0.9.2 in i2psnark, moved to core in 0.9.10
 */
public class XORComparator<T extends SimpleDataStructure> implements Comparator<T>, Serializable {
    /** <p>Key to compare distances with. */
    private final byte[] _base;

    /**
     * <p>Create a comparator with the given target key.
     *
     * @param target key to compare distances with
     */
    public XORComparator(T target) {
        _base = target.getData();
    }

    /**
     * <p>Compare two entries by XOR distance to the base key.
     */
    @Override
    public int compare(T lhs, T rhs) {
        // same as DataHelper.xor() + compareTo() but byte-by-byte for efficiency
        byte[] lhsb = lhs.getData();
        byte[] rhsb = rhs.getData();
        for (int i = 0; i < _base.length; i++) {
            int ld = (lhsb[i] ^ _base[i]) & 0xff;
            int rd = (rhsb[i] ^ _base[i]) & 0xff;
            if (ld < rd) return -1;
            if (ld > rd) return 1;
        }
        return 0;
    }
}
