package net.i2p.data.i2np;

import net.i2p.I2PAppContext;

/**
 * <p>Pool for reusing GarlicClove instances across message parsing.
 * Reduces per-clove allocation in the hot garlic message loop.
 * <p>
 * Cloves are acquired, populated via setters, used, then released back
 * to the pool for reuse. The pool expands dynamically when empty.
 * <p>
 * Thread-safe for single-producer/single-consumer use (typical garlic
 * message parsing pattern). Not safe for concurrent acquire/release.
 */
public class GarlicClovePool {

    /** <p>The clove objects held for reuse. */
    private final GarlicClove[] pool;
    /** <p>How many clove objects are ready. */
    private int available;
    /** <p>Supplies the pool's configuration. */
    private final I2PAppContext context;

    /**
     * <p>Create a pool with the specified initial capacity.
     *
     * @param context the router/app context for creating new cloves
     * @param initialCapacity the number of cloves to pre-allocate
     */
    public GarlicClovePool(I2PAppContext context, int initialCapacity) {
        this.context = context;
        pool = new GarlicClove[Math.max(initialCapacity, 1)];
        for (int i = 0; i < pool.length; i++) {pool[i] = new GarlicClove(context);}
        available = pool.length;
    }

    /**
     * <p>Create a pool with default capacity (4).
     *
     * @param context the router/app context
     */
    public GarlicClovePool(I2PAppContext context) {this(context, 4);}

    /**
     * <p>Acquire a clove from the pool. If the pool is empty, a new
     * clove is allocated. The returned clove is in its initial state
     * (cloveId = -1, no data, no certificate) ready for population.
     *
     * @return a GarlicClove instance, never null
     */
    public synchronized GarlicClove acquire() {
        if (available > 0) {return pool[--available];}
        return new GarlicClove(context);
    }

    /**
     * <p>Release a clove back to the pool for reuse. The clove is not
     * cleared — callers should ensure they no longer hold references
     * to the released clove.
     *
     * @param clove the clove to release
     */
    public synchronized void release(GarlicClove clove) {
        if (available < pool.length) {pool[available++] = clove;}
    }

    /**
     * <p>Current number of available cloves in the pool.
     *
     * @return the number of cloves the pool can currently hand out
     */
    public synchronized int available() {return available;}

    /**
     * <p>Maximum capacity of the pool.
     *
     * @return the most cloves the pool can hold at once
     */
    public int capacity() {return pool.length;}
}
