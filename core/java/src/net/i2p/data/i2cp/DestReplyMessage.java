package net.i2p.data.i2cp;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.ByteArrayStream;

import java.io.IOException;
import java.io.InputStream;

/**
 * <p>Response to DestLookupMessage.
 * As of 0.8.3, the response may include the hash from the request, indicating
 * a failure for a specific request.
 * Payload may be empty (failure), a Hash (failure), or a Destination.
 */
public class DestReplyMessage extends I2CPMessageImpl {
    /**
     * <p>I2CP message type number of a destination lookup reply.
     */
    public static final int MESSAGE_TYPE = 35;
    /** <p>The destination found for the name. */
    private Destination _dest;
    /** <p>Hash of the destination being reported. */
    private Hash _hash;

    /**
     * <p>Creates a reply carrying no destination, for a failed lookup.
     */
    public DestReplyMessage() {
        super();
    }

    /**
     * <p>Creates a reply naming the destination the lookup resolved to.
     * @param d the destination the lookup resolved to, or null if this reply reports a failure
     */
    public DestReplyMessage(Destination d) {
        _dest = d;
    }

    /**
     * <p>Non-null with non-null data.
     * @param h non-null with non-null data
     * @since 0.8.3
     */
    public DestReplyMessage(Hash h) {
        _hash = h;
    }

    /**
     * <p>Gets the destination this reply resolved to.
     * @return the full destination the lookup resolved to, or null if this reply carries
     *         only a hash or reports a failure with an empty payload
     */
    public Destination getDestination() {
        return _dest;
    }

    /**
     * <p>Gets the hash of the destination.
     *
     * @return the hash copied from the request, identifying which lookup failed, or null
     *         if this reply carries a full destination or an empty payload
     * @since 0.8.3
     */
    public Hash getHash() {
        return _hash;
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        if (size == 0) {
            _dest = null;
            _hash = null;
        } else {
            try {
                if (size == Hash.HASH_LENGTH) {
                    _hash = Hash.create(in);
                } else {
                    _dest = Destination.create(in);
                }
            } catch (DataFormatException dfe) {
                _dest = null;
                _hash = null;
            }
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_dest == null) {
            if (_hash == null) return new byte[0]; // null response allowed
            return _hash.getData();
        }
        ByteArrayStream os = new ByteArrayStream(_dest.size());
        try {
            _dest.writeBytes(os);
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the dest", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Reports this message as a destination lookup reply.
     * @return {@link #MESSAGE_TYPE}, the I2CP message type number of a lookup reply
     */
    @Override
    public int getType() {
        return MESSAGE_TYPE;
    }
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[DestReplyMessage: ");
        buf.append("\n\tDestination: ").append(_dest);
        buf.append("\n\tHash: ").append(_hash);
        buf.append("]");
        return buf.toString();
    }
}
