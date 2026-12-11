package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.I2PException;

/**
 * <p>Thrown when the data was not available to read or write a DataStructure.
 *
 */
public class DataFormatException extends I2PException {

    /**
     * <p>Detail message.
     * @param msg the detail message
     * @param t the cause, retrievable with {@link #getCause}
     */
    public DataFormatException(String msg, Throwable t) {
        super(msg, t);
    }

    /**
     * <p>Detail message.
     * @param msg the detail message
     */
    public DataFormatException(String msg) {
        super(msg);
    }

    /**
     * <p>Detail message, deciding whether this exception captures a stack
     * trace of its own - see
     * {@link I2PException#I2PException(String, Throwable, boolean)}.
     *
     * @param msg the detail message
     * @param t the cause, retrievable with {@link #getCause}, or null when
     *          there is none
     * @param writableStackTrace false to leave this exception without a
     *                           trace of its own, true to capture one
     * @since 0.9.72+
     */
    protected DataFormatException(String msg, Throwable t,
                                  boolean writableStackTrace) {
        super(msg, t, writableStackTrace);
    }
}
