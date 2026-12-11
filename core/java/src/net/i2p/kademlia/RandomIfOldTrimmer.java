package net.i2p.kademlia;

import net.i2p.I2PAppContext;
import net.i2p.data.SimpleDataStructure;

/**
 * <p>Removes a random element, but only if the bucket hasn't changed in 5 minutes.
 *
 * @param <T> type of SimpleDataStructure objects in the bucket
 * @since 0.9.2 in i2psnark, moved to core in 0.9.10
 */
public class RandomIfOldTrimmer<T extends SimpleDataStructure> extends RandomTrimmer<T> {

    /**
     * <p>Create a trimmer that only trims a bucket that hasn't changed in 5 minutes.
     *
     * @param ctx the application context, supplying the clock used to decide staleness
     * @param max maximum bucket size
     */
    public RandomIfOldTrimmer(I2PAppContext ctx, int max) {
        super(ctx, max);
    }

    @Override
    public boolean trim(KBucket<T> kbucket, T toAdd) {
        if (kbucket.getLastChanged() > _ctx.clock().now() - 5 * 60 * 1000) return false;
        return super.trim(kbucket, toAdd);
    }
}
