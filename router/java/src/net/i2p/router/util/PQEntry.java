package net.i2p.router.util;

/**
 * <p>Interface for priority queue entries with sequence tracking.
 * <p>
 * Defines the contract for elements stored in priority-based
 * blocking queues. Provides methods for accessing priority
 * levels and sequence numbers to ensure proper FIFO ordering
 * within same priority levels.
 * <p>
 * Used by {@link PriBlockingQueue} and CoDelPriorityBlockingQueue
 * to maintain insertion order while supporting priority-based
 * selection and removal operations.
 *
 * @since 0.9.3
 */
public interface PQEntry {

    /**
     * <p>Higher is higher priority.
     *
     * @return the priority value
     */
    public int getPriority();

    /**
     * <p>Set the sequence number for FIFO ordering.
     *
     * @param num the sequence number
     */
    public void setSeqNum(long num);

    /**
     * <p>Needed to ensure FIFO ordering within a single priority.
     *
     * @return the sequence number
     */
    public long getSeqNum();
}
