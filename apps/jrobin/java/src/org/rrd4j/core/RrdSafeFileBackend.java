package org.rrd4j.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <p>Backend which is used to store RRD data to ordinary files on the disk, using locking. This
 * backend is SAFE: it locks the underlying RRD file during update/fetch operations, and caches only
 * static parts of a RRD file in memory. Therefore, this backend is safe to be used when RRD files
 * should be shared between several JVMs at the same time. However, this backend is a little bit
 * slow since it does not use fast java.nio.* package (it's still based on the RandomAccessFile
 * class).
 */
public class RrdSafeFileBackend extends RrdRandomAccessFileBackend {
    /** <p>Lock counts shared by every backend. */
    private static final Counters counters = new Counters();

    /** <p>The lock held on the file, null when unlocked. */
    private FileLock lock;

    /**
     * <p>Creates RrdFileBackend object for the given file path, backed by RandomAccessFile object.
     *
     * @param path Path to a file
     * @param lockWaitTime lock waiting time in milliseconds.
     * @param lockRetryPeriod lock retry period in milliseconds.
     * @throws java.io.IOException Thrown in case of I/O error.
     */
    public RrdSafeFileBackend(String path, long lockWaitTime, long lockRetryPeriod)
            throws IOException {
        super(path, false);
        try {
            lockFile(lockWaitTime, lockRetryPeriod);
        } catch (IOException ioe) {
            super.close();
            throw ioe;
        }
    }

    /**
     * <p>Takes an exclusive lock, retrying until the wait ends.
     *
     * @param lockWaitTime ms to keep retrying
     * @param lockRetryPeriod ms between attempts
     * @throws IOException if the lock cannot be taken
     */
    private void lockFile(long lockWaitTime, long lockRetryPeriod) throws IOException {
        long entryTime = System.currentTimeMillis();
        FileChannel channel = rafile.getChannel();
        lock = channel.tryLock(0, Long.MAX_VALUE, false);
        if (lock != null) {
            counters.registerQuickLock();
            return;
        }
        do {
            try {
                Thread.sleep(lockRetryPeriod);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // NOP
            }
            lock = channel.tryLock(0, Long.MAX_VALUE, false);
            if (lock != null) {
                counters.registerDelayedLock();
                return;
            }
        } while (System.currentTimeMillis() - entryTime <= lockWaitTime);
        counters.registerError();
        throw new RrdBackendException(
                "Could not obtain exclusive lock on file: "
                        + getPath()
                        + "] after "
                        + lockWaitTime
                        + " milliseconds");
    }

    /**
     * <p>Releases the exclusive file lock, if held, then closes the underlying file.
     *
     * @throws java.io.IOException if the lock cannot be released or the file cannot be closed.
     */
    @Override
    public void close() throws IOException {
        try {
            if (lock != null) {
                lock.release();
                lock = null;
                counters.registerUnlock();
            }
        } finally {
            super.close();
        }
    }

    /**
     * <p>Returns a human readable summary of the file locking counters.
     *
     * @return a {@link java.lang.String} object.
     */
    public static String getLockInfo() {
        return counters.getInfo();
    }

    /**
     * <p>Internal counters for tracking file locking operations.
     *
     * <p>This class maintains statistics about file locking operations including total locks, quick
     * locks, unlocks, currently locked files, and errors. These counters are used for monitoring
     * and debugging the file locking behavior.
     */
    static class Counters {
        /** <p>Lock count */
        final AtomicLong locks = new AtomicLong(0);
        /** <p>Quick lock count */
        final AtomicLong quickLocks = new AtomicLong(0);
        /** <p>Unlock count */
        final AtomicLong unlocks = new AtomicLong(0);
        /** <p>Locked count */
        final AtomicLong locked = new AtomicLong(0);
        /** <p>Error count */
        final AtomicLong errors = new AtomicLong(0);

        /**
         * <p>All five counters start at zero and are raised only by the register methods
         * below, so a fresh set describes an idle backend.
         */
        Counters() {}

        /** <p>Registers a quick lock operation. */
        void registerQuickLock() {
            locks.getAndIncrement();
            quickLocks.getAndIncrement();
            locked.getAndIncrement();
        }

        /** <p>Registers a delayed lock operation. */
        void registerDelayedLock() {
            locks.getAndIncrement();
            locked.getAndIncrement();
        }

        /** <p>Registers an unlock operation. */
        void registerUnlock() {
            unlocks.getAndIncrement();
            locked.getAndDecrement();
        }

        /** <p>Registers an error operation. */
        void registerError() {
            errors.getAndIncrement();
        }

        /**
         * <p>Gets formatted information about the counters.
         *
         * @return a formatted string with counter statistics
         */
        String getInfo() {
            return "LOCKS="
                    + locks
                    + ", "
                    + "UNLOCKS="
                    + unlocks
                    + ", "
                    + "DELAYED_LOCKS="
                    + (locks.get() - quickLocks.get())
                    + ", "
                    + "LOCKED="
                    + locked
                    + ", "
                    + "ERRORS="
                    + errors;
        }
    }
}
