package net.i2p.client.streaming.impl;

import net.i2p.I2PException;

/**
 * <p>We attempted to have more open streams than we are willing to put up with.
 *
 */
public class TooManyStreamsException extends I2PException {
    /**
     * <p>Creates a new TooManyStreamsException with a message and a cause.
     *
     * @param message the detail message
     * @param parent the underlying failure that led to the stream limit being hit
     */
    public TooManyStreamsException(String message, Throwable parent) {
        super(message, parent);
    }

    /**
     * <p>Creates a new TooManyStreamsException with a message.
     *
     * @param message the detail message
     */
    public TooManyStreamsException(String message) {
        super(message);
    }

    /**
     * <p>Creates an exception with no detail message.
     */
    public TooManyStreamsException() {
        super();
    }
}
