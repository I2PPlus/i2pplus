package net.i2p;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

/**
 * <p>Base class of I2P exceptions
 * <p>
 * This was originally used to provide chained exceptions, but
 * those were added to Exception in Java 1.4, so this class provides nothing
 * extra at the moment.
 *
 */
public class I2PException extends Exception {

    /**
     * <p>Constructs an exception carrying no detail message.
     */
    public I2PException() {
        super();
    }

    /**
     * <p>Constructs an exception carrying the specified detail message.
     *
     * @param msg the detail message describing the failure
     */
    public I2PException(String msg) {
        super(msg);
    }

    /**
     * <p>Constructs an exception carrying the specified detail message and wrapping the
     * underlying failure.
     *
     * @param msg the detail message describing the failure
     * @param cause the underlying failure that triggered this exception
     */
    public I2PException(String msg, Throwable cause) {
        super(msg, cause);
    }

    /**
     * <p>Constructs an exception that wraps the underlying failure, deriving the detail
     * message from it.
     *
     * @param cause the underlying failure that triggered this exception
     * @since 0.8.2
     */
    public I2PException(Throwable cause) {
        super(cause);
    }

    /**
     * <p>Constructs an exception carrying the specified detail message, wrapping the
     * underlying failure, and deciding whether this exception captures a stack
     * trace of its own. A rejection raised in the normal course of handling input
     * from a peer names the reason in its message and is answered by the code that
     * catches it, so unwinding the frames to the throw site costs a walk of the
     * stack on every one of them and tells the reader nothing the message does not.
     * The cause keeps its own trace either way.
     *
     * @param msg the detail message describing the failure
     * @param cause the underlying failure that triggered this exception, or null
     *              when there is none
     * @param writableStackTrace false to leave this exception without a trace of
     *                           its own, true to capture one
     * @since 0.9.72+
     */
    protected I2PException(String msg, Throwable cause, boolean writableStackTrace) {
        super(msg, cause, true, writableStackTrace);
    }
}
