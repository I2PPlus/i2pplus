package net.i2p.kademlia;

import net.i2p.data.SimpleDataStructure;

/**
 * <p>Removes nothing and always rejects the add. Flood resistant..
 *
 * @param <T> type of SimpleDataStructure objects in the bucket
 * @since 0.9.2 in i2psnark, moved to core in 0.9.10
 */
public class RejectTrimmer<T extends SimpleDataStructure> implements KBucketTrimmer<T> {
    /**
     * <p>A bare instance is enough: {@link #trim} reads no field, so every instance behaves
     * the same way and refuses the add.
     */
    public RejectTrimmer() {}

    @Override
    public boolean trim(KBucket<T> kbucket, T toAdd) {
        return false;
    }
}
