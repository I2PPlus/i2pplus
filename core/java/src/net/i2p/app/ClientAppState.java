package net.i2p.app;

/**
 * <p>Status of a client application.
 * {@link net.i2p.app.ClientAppManager#notify} must be called on all state transitions except
 * from UNINITIALIZED to INITIALIZED.
 *
 * @since 0.9.4
 */
public enum ClientAppState {
    /** <p>Initial value. */
    UNINITIALIZED,
    /** <p>After constructor is complete. */
    INITIALIZED,
    /** <p>Starting up. */
    STARTING,
    /** <p>Startup failed. */
    START_FAILED,
    /** <p>Running. */
    RUNNING,
    /** <p>Stopping. */
    STOPPING,
    /** <p>Stopped normally. */
    STOPPED,
    /** <p>Stopped abnormally. */
    CRASHED,
    /** <p>Forked as a new process, status unknown from now on. */
    FORKED
}
