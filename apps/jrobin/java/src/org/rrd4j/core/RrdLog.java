package org.rrd4j.core;

/**
 * <p>Logging hook for the vendored rrd4j tree.
 *
 * <p>This library is built standalone (see {@code apps/jrobin/java/build.xml},
 * which compiles with no classpath), so it cannot reference I2P's LogManager
 * directly. Instead the embedder installs a delegate at startup and the library
 * routes its diagnostics through it. With no delegate installed every call is a
 * no-op, which is the correct default for standalone use.
 *
 * <p>Added because rrd4j runs scheduled work whose failure mode is invisible:
 * {@link java.util.concurrent.ScheduledExecutorService#scheduleWithFixedDelay}
 * cancels all future executions when the task throws, so a single failed flush
 * silently ends all later ones. Without a log line there is no way to tell that
 * from "nothing to write".
 */
public final class RrdLog {

    /** <p>Sink for rrd4j diagnostics. */
    public interface Delegate {
        /**
         * <p>Hand one diagnostic to the installed sink.
         *
         * @param severity one of "debug", "warn", "error"
         * @param message the diagnostic text handed to the sink
         * @param cause the exception behind the diagnostic, or null if there is none
         */
        void log(String severity, String message, Throwable cause);
    }

    /** <p>Where the messages go, installed once. */
    private static volatile Delegate _delegate;

    /** <p>Utility class, not intended for instantiation. */
    private RrdLog() {}

    /**
     * <p>Install the sink for rrd4j diagnostics.
     *
     * @param delegate the sink, or null to silence rrd4j again
     */
    public static void setDelegate(Delegate delegate) {
        _delegate = delegate;
    }

    /**
     * <p>Return the currently installed sink.
     *
     * @return the installed sink, or null if none
     */
    public static Delegate getDelegate() {
        return _delegate;
    }

    /**
     * <p>Log at debug severity.
     *
     * @param message the debug text passed to the installed delegate
     */
    public static void debug(String message) {
        log("debug", message, null);
    }

    /**
     * <p>Log at warning severity.
     *
     * @param message the warning text passed to the installed delegate
     * @param cause the exception being warned about, or null if there is none
     */
    public static void warn(String message, Throwable cause) {
        log("warn", message, cause);
    }

    /**
     * <p>Log at error severity.
     *
     * @param message the error text passed to the installed delegate
     * @param cause the exception being reported, or null if there is none
     */
    public static void error(String message, Throwable cause) {
        log("error", message, cause);
    }

    /**
     * <p>Passes one message to the installed delegate.
     *
     * @param severity the level name
     * @param message the text to log
     * @param cause the exception, or null
     */
    private static void log(String severity, String message, Throwable cause) {
        Delegate d = _delegate;
        if (d == null) {
            return;
        }
        try {
            d.log(severity, message, cause);
        } catch (Throwable ignored) {
            // A broken delegate must never break the caller, which in this
            // library is often a scheduled task whose failure is unrecoverable.
        }
    }
}
