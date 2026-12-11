package net.i2p.kademlia;

import net.i2p.data.SimpleDataStructure;

/**
 * <p>Called when a kbucket can no longer be split and is too big.
 *
 * @param <K> type of SimpleDataStructure objects in the bucket
 * @since 0.9.2 in i2psnark, moved to core in 0.9.10
 */
public interface KBucketTrimmer<K extends SimpleDataStructure> {
    /**
     * <p>Called from add() just before adding the entry.
     * You may call getEntries() and/or remove() from here.
     * Do NOT call add().
     * To always discard a newer entry, always return false.
     *
     * @param kbucket the kbucket that is now too big
     * @param toAdd the entry the bucket is about to accept
     * @return true to actually add the entry.
     */
    public boolean trim(KBucket<K> kbucket, K toAdd);
}
