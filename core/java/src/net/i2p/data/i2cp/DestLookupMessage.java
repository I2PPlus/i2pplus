package net.i2p.data.i2cp;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.data.Hash;

import java.io.IOException;
import java.io.InputStream;

/**
 * <p>Request the router look up the dest for a hash.
 */
public class DestLookupMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type code for a destination lookup request.
     */
    public static final int MESSAGE_TYPE = 34;
    /** <p>The destination being looked up. */
    private Hash _hash;

    /**
     * <p>Creates an empty message, to be filled in from the stream on read.
     */
    public DestLookupMessage() {
        super();
    }

    /**
     * <p>Creates a message asking the router to resolve a destination hash.
     * @param h the destination hash the router is asked to look up
     */
    public DestLookupMessage(Hash h) {
        _hash = h;
    }

    /**
     * <p>Returns the destination hash the router is asked to resolve.
     * @return the 32-byte destination hash the router is asked to resolve
     */
    public Hash getHash() {
        return _hash;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _hash = Hash.create(in);
        } catch (IllegalArgumentException dfe) {
            throw new I2CPMessageException("Unable to load the hash", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_hash == null) throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        return _hash.getData();
    }

    /**
     * <p>Returns the I2CP message type code for this message.
     * @return DestLookupMessage's I2CP type code, for dispatch
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[DestLookupMessage: ");
        buf.append("\n\tHash: ").append(_hash);
        buf.append("]");
        return buf.toString();
    }
}
