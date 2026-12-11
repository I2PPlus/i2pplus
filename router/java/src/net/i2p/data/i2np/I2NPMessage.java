package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */


/**
 * <p>Base interface for all I2NP messages
 * <p>
 * Note: No longer extends DataStructure as of 0.9.48.
 *
 */
public interface I2NPMessage {

    /** <p>4 bytes unsigned. */
    public static final long MAX_ID_VALUE = (1L << 32) - 1L;

    /**
     * <p>Nominal limit, actual max is much less.
     * See website docs for further restrictions due to
     * various overhead and limitations in encryption,
     * fragmentation, and the transports.
     */
    public static final int MAX_SIZE = 64*1024;

    /**
     * <p>Read the body into the data structures, after the initial type byte, using
     * the current class's format as defined by the I2NP specification.
     *
     * @param data the full serialized message, header included
     * @param type I2NP message type. If less than zero, read the type from data
     * @param offset where to start
     * starting at type if type is &lt; 0 (16 byte header)
     * starting at ID if type is &gt;= 0 (15 byte header)
     * @return size of the message read (including headers)
     * @throws I2NPMessageException if there is no valid message
     */
    public int readBytes(byte[] data, int type, int offset) throws I2NPMessageException;

    /**
     * <p>Read the body into the data structures, after the initial type byte, using
     * the current class's format as defined by the I2NP specification.
     *
     * @param data the data, may or may not include the type
     * @param type I2NP message type. If less than zero, read the type from data
     * @param offset where to start
     * starting at type if type is &lt; 0 (16 byte header)
     * starting at ID if type is &gt;= 0 (15 byte header)
     * @param maxLen read no more than this many bytes from data starting at offset, even if it is longer
     * This includes the type byte only if type &lt; 0
     * @return size of the message read (including headers)
     * @throws I2NPMessageException if there is no valid message
     * @since 0.8.12
     */
    public int readBytes(byte[] data, int type, int offset, int maxLen) throws I2NPMessageException;

    /**
     * <p>Read the body into the data structures, after the initial type byte and
     * the uniqueId / expiration, using the current class's format as defined by
     * the I2NP specification.
     * <p>
     * Implementations must not read more than dataSize,
     * or throw I2NPMessageException or IndexOutOfBoundsException if they do.
     *
     * @param data data to read from
     * @param offset where to start in the data array
     * @param dataSize how long into the data to read
     * @param type I2NP message type
     * @throws I2NPMessageException if the stream doesn't contain a valid message
     * that this class can read.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException;
    /**
     * <p>Read the message fields from the byte array, dispatching them to the
     * given handler. The base implementation ignores the handler and behaves as
     * {@link #readMessage(byte[], int, int, int)}; subclasses that deliver the
     * message asynchronously override this.
     *
     * @param data the buffer holding the message, header included
     * @param offset where to start in the data array
     * @param dataSize how long into the data to read
     * @param type I2NP message type
     * @param handler the target for the message the buffer contains
     * @throws I2NPMessageException if the stream doesn't contain a valid message
     *                              that this class can read.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type, I2NPMessageHandler handler) throws I2NPMessageException;

    /**
     * <p>Return the unique identifier for this type of I2NP message, as defined in
     * the I2NP spec.
     * @return the message type number, as defined in the I2NP spec
     */
    public int getType();

    /**
     * <p>The message type as the name of what it carries, for a reader who does
     * not have the spec or the source open. A bare type number in a log line
     * says nothing; the number is still worth printing beside this, as it is
     * what the wire and the stat names use.
     *
     * @param type message type, as returned by {@link #getType()}
     * @return the message's name, e.g. {@code TunnelData}, or {@code Unknown}
     *         for a type this release does not define
     * @since 0.9.72+
     */
    public static String typeName(int type) {
        switch (type) {
            case DatabaseStoreMessage.MESSAGE_TYPE:               return "DatabaseStore";
            case DatabaseLookupMessage.MESSAGE_TYPE:              return "DatabaseLookup";
            case DatabaseSearchReplyMessage.MESSAGE_TYPE:         return "DatabaseSearchReply";
            case DeliveryStatusMessage.MESSAGE_TYPE:              return "DeliveryStatus";
            case GarlicMessage.MESSAGE_TYPE:                      return "Garlic";
            case TunnelBuildMessage.MESSAGE_TYPE:                 return "TunnelBuild";
            case TunnelBuildReplyMessage.MESSAGE_TYPE:            return "TunnelBuildReply";
            case VariableTunnelBuildMessage.MESSAGE_TYPE:         return "VariableTunnelBuild";
            case VariableTunnelBuildReplyMessage.MESSAGE_TYPE:    return "VariableTunnelBuildReply";
            case ShortTunnelBuildMessage.MESSAGE_TYPE:            return "ShortTunnelBuild";
            case ShortTunnelBuildReplyMessage.MESSAGE_TYPE:       return "ShortTunnelBuildReply";
            case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:    return "OutboundTunnelBuildReply";
            case TunnelDataMessage.MESSAGE_TYPE:                  return "TunnelData";
            case TunnelGatewayMessage.MESSAGE_TYPE:               return "TunnelGateway";
            case DataMessage.MESSAGE_TYPE:                        return "Data";
            default:                                              return "Unknown";
        }
    }

    /**
     * <p>Replay resistant message ID
     * optionally, the caller may pass a msgIDBloomXor value, and the
     * return value will be Xor'ed with that value. Passing a msgIDBloomXor
     * value of 0 will result in the original ID being returned, instead of
     * passing 0 use the no-arg version.
     * @param msgIDBloomXor value to XOR the id with, or 0 for the id unchanged
     * @return the unique id
     */
    public long getUniqueId(long msgIDBloomXor);
    /**
     * <p>Unique message id, optionally XORed with the given value.
     * @return the unique id
     */
    public long getUniqueId();
    /**
     * <p>Unique id for this message, assigned when written.
     *
     * @param id the unique id to attach to this message
     */
    public void setUniqueId(long id);

    /**
     * <p>Date after which the message should be dropped (and the associated uniqueId forgotten).
     *
     * @return the message expiration
     */
    public long getMessageExpiration();
    /**
     * <p>Expiration for this message, assigned when written.
     *
     * @param exp the expiration as milliseconds since the epoch, which is also
     *            when the peer should stop forwarding the message
     */
    public void setMessageExpiration(long exp);


    /**
     * <p>How large the message is, including any checksums, i.e. full 16 byte header.
     *
     * @return the size in bytes of the message with the full NTCP 1 header
     */
    public int getMessageSize();

    /**
     * <p>How large the raw message is with the short 5 byte header.
     *
     * @return the size in bytes of the message with the short SSU header
     */
    public int getRawMessageSize();

    /**
     * <p>Serialize the message, header included, into a new array.
     *
     * @return a new array holding the whole message, full 16 byte header included
     * @since 0.9.48 from DataStructure
     */
    public byte[] toByteArray();

    /**
     * <p>Write the message to the buffer, returning the new offset (NOT the length).
     * the data is formatted so as to be self contained, with the type, size,
     * expiration, unique id, as well as a checksum bundled along.
     * Full 16 byte header for NTCP 1.
     *
     * @param buffer the destination array, which must have room for
     * {@link #getMessageSize} bytes
     * @return the new offset (NOT the length)
     */
    public int toByteArray(byte[] buffer);

    /**
     * <p>Write the message to the buffer, returning the new offset (NOT the length).
     * the data is formatted so as to be self contained, with the type, size,
     * expiration, unique id, as well as a checksum bundled along.
     * Full 16 byte header for NTCP 1.
     *
     * @param buffer the destination array, which must have room for
     * {@link #getMessageSize} bytes from {@code off} on
     * @param off the offset to start writing at
     * @return the new offset (NOT the length)
     * @since 0.9.36
     */
    public int toByteArray(byte[] buffer, int off);

    /**
     * <p>Write the message to the buffer, returning the new offset (NOT the length).
     * the data is is not self contained - it does not include the size,
     * unique id, or any checksum, but does include the type and expiration.
     * Short 5 byte header for SSU.
     *
     * @param buffer the destination array, written from index 0, which must have
     * room for {@link #getRawMessageSize} bytes
     * @return the length written
     */
    public int toRawByteArray(byte[] buffer);

    /**
     * <p>Write the message to the buffer, returning the new offset (NOT the length).
     * the data is is not self contained - it does not include the size,
     * unique id, or any checksum, but does include the type and expiration.
     * Short 9 byte header for NTCP 2.
     *
     * @param buffer the destination array, which must have room for
     * {@link #getRawMessageSize} bytes from {@code off} on
     * @param off the offset to start writing at
     * @return the new offset (NOT the length)
     * @since 0.9.36
     */
    public int toRawByteArrayNTCP2(byte[] buffer, int off);
}
