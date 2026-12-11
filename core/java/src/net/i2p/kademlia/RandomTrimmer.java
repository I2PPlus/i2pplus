package net.i2p.kademlia;

import net.i2p.I2PAppContext;
import net.i2p.data.SimpleDataStructure;

import java.util.ArrayList;
import java.util.List;

/**
 * <p>Removes a random element. Not resistant to flooding.
 *
 * @param <T> type of SimpleDataStructure objects in the bucket
 * @since 0.9.2 in i2psnark, moved to core in 0.9.10
 */
public class RandomTrimmer<T extends SimpleDataStructure> implements KBucketTrimmer<T> {
    /** <p>The app context, used for its random() source. */
    protected final I2PAppContext _ctx;
    /** <p>Entries kept before the oldest are trimmed away. */
    private final int _max;

    /**
     * <p>Retains the context and the bucket size limit.
     * @param ctx the context, used for its {@code random()} source when picking an entry to drop
     * @param max the max entries
     */
    public RandomTrimmer(I2PAppContext ctx, int max) {
        _ctx = ctx;
        _max = max;
    }

    @Override
    public boolean trim(KBucket<T> kbucket, T toAdd) {
        List<T> e = new ArrayList<>(kbucket.getEntries());
        int sz = e.size();
        // concurrency
        if (sz < _max) return true;
        T toRemove = e.get(_ctx.random().nextInt(sz));
        kbucket.remove(toRemove);
        return true;
    }
}
