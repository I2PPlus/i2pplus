package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>Factory class which creates actual {@link org.rrd4j.core.RrdSafeFileBackend} objects.
 *
 * <p>Because of locking, each RrdDb can be open only once even from within the JVM. So usage of the
 * {@link org.rrd4j.core.RrdDbPool} is mandatory with this backend.
 */
@RrdBackendAnnotation(name = "SAFE", shouldValidateHeader = true, cachingAllowed = false)
public class RrdSafeFileBackendFactory extends RrdRandomAccessFileBackendFactory {

    /** <p>Default time (in milliseconds) this backend will wait for a file lock. */
    public static final long LOCK_WAIT_TIME = 3000L;

    /** <p>How long a lock is retried, in ms. */
    private static long defaultLockWaitTime = LOCK_WAIT_TIME;

    /** <p>Default time between two consecutive file locking attempts. */
    public static final long LOCK_RETRY_PERIOD = 50L;

    /** <p>Pause between lock attempts, in ms. */
    private static long defaultLockRetryPeriod = LOCK_RETRY_PERIOD;

    /** <p>Wait time this factory hands to its backends. */
    private final long lockWaitTime;
    /** <p>Retry period this factory hands to its backends. */
    private final long lockRetryPeriod;

    /** <p>Generate a factory using the default system wide lock settings */
    public RrdSafeFileBackendFactory() {
        lockWaitTime = defaultLockWaitTime;
        lockRetryPeriod = defaultLockRetryPeriod;
    }

    /**
     * <p>Generate a factory with custom lock settings
     *
     * @param lockWaitTime wait time in ms
     * @param lockRetryPeriod retry period in ms
     */
    public RrdSafeFileBackendFactory(long lockWaitTime, long lockRetryPeriod) {
        this.lockWaitTime = lockWaitTime;
        this.lockRetryPeriod = lockRetryPeriod;
    }

    /**
     * <p>{@inheritDoc}
     *
     * <p>Creates RrdSafeFileBackend object for the given file path.
     */
    @Override
    protected RrdBackend open(String path, boolean readOnly) throws IOException {
        return new RrdSafeFileBackend(path, lockWaitTime, lockRetryPeriod);
    }

    /**
     * <p>Returns time this backend will wait for a file lock.
     *
     * @return Time (in milliseconds) this backend will wait for a file lock.
     */
    public static long getLockWaitTime() {
        return defaultLockWaitTime;
    }

    /**
     * <p>Sets time this backend will wait for a file lock.
     *
     * @param lockWaitTime Maximum lock wait time (in milliseconds)
     */
    public static void setLockWaitTime(long lockWaitTime) {
        RrdSafeFileBackendFactory.defaultLockWaitTime = lockWaitTime;
    }

    /**
     * <p>Returns time between two consecutive file locking attempts.
     *
     * @return Time (im milliseconds) between two consecutive file locking attempts.
     */
    public static long getLockRetryPeriod() {
        return defaultLockRetryPeriod;
    }

    /**
     * <p>Sets time between two consecutive file locking attempts.
     *
     * @param lockRetryPeriod time (in milliseconds) between two consecutive file locking attempts.
     */
    public static void setLockRetryPeriod(long lockRetryPeriod) {
        RrdSafeFileBackendFactory.defaultLockRetryPeriod = lockRetryPeriod;
    }
}
