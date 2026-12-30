package net.i2p.data.i2np;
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
 * <p>Represent an error serializing or deserializing an APIMessage.
 *
 */
public class I2NPMessageException extends I2PException {

    /**
     * <p>Create an exception with a message and cause.
     *
     * @param message the detail message
     * @param parent the cause of the failure, may be null
     */
    public I2NPMessageException(String message, Throwable parent) {
        super(message, parent);
    }

    /**
     * <p>Create an exception with a message.
     *
     * @param message the detail message
     */
    public I2NPMessageException(String message) {
        super(message);
    }

    /**
     * <p>The message for a payload that cannot hold what its own header declares.
     * <p>Three numbers, each labelled with its unit: the size the header declares, the bytes
     * that were handed over, and the limit the read was allowed to reach. The form this
     * replaced ran them together as {@code [data.len=989maxLen=988 offset=1 cur=16
     * wanted=1243]} - two values pasted into one word, labels in a code style no log reader
     * searches for, and brackets squatting on the one form the console log viewer parses as
     * a hash.
     *
     * @param declared the body size the message header declares, in bytes
     * @param buffer the bytes available to read, in bytes
     * @param limit the read limit for this message, in bytes
     * @return the message, on one line, short enough to ride as an error segment
     * @since 0.9.72+
     */
    public static String shortPayloadMessage(int declared, int buffer, int limit) {
        return "Payload is too short" +
               " * Declared: " + declared + " bytes" +
               " * Buffer: " + buffer + " bytes" +
               " * Limit: " + limit + " bytes";
    }

    /**
     * <p>The message for a payload too small to hold even a header, where nothing has been
     * declared yet.
     *
     * @param available the bytes available to read, in bytes
     * @return the message, on one line
     * @since 0.9.72+
     */
    public static String tinyPayloadMessage(int available) {
        return "Payload is too short to hold a header * Size: " + available + " bytes";
    }

}
