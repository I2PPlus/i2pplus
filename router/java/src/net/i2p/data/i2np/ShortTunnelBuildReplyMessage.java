package net.i2p.data.i2np;

import net.i2p.I2PAppContext;

/**
 * <p>Internal use only, to convert an inbound STBM to a reply.
 * Never serialized/deserialized/sent/received.
 * See BuildHandler and BuildReplyHandler.
 *
 * @since 0.9.51
 */
public class ShortTunnelBuildReplyMessage extends TunnelBuildReplyMessage {
    /**
     * <p>Impossible value, more than 1 byte.
     */
    public static final int MESSAGE_TYPE = 999;
    /**
     * <p>Byte length every short build record in this reply must have.
     */
    public static final int SHORT_RECORD_SIZE = ShortTunnelBuildMessage.SHORT_RECORD_SIZE;

    /**
     * <p>Creates a reply with preallocated slots for the given number of records.
     *
     * @param context the context owning the reply's random source and clock
     * @param records number of short build records to preallocate slots for
     */
    public ShortTunnelBuildReplyMessage(I2PAppContext context, int records) {
        super(context, records);
    }

    /**
     * <p>Store a build record, checking its length.
     * @param record must be ShortEncryptedBuildRecord or null
     */
    @Override
    public void setRecord(int index, EncryptedBuildRecord record) {
        if (record != null && record.length() != SHORT_RECORD_SIZE)
            throw new IllegalArgumentException();
        super.setRecord(index, record);
    }

    /**
     * <p>Written length of the message body, zero since never serialized.
     */
    @Override
    protected int calculateWrittenLength() { return 0; }

    /**
     * <p>I2NP message type of a short tunnel build reply, never sent.
     * @return {@link #MESSAGE_TYPE}, 999
     */
    @Override
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Unsupported; the reply is never deserialized.
     * @throws UnsupportedOperationException always, nothing constructs this from wire data
     */
    @Override
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Unsupported; the reply is never serialized.
     * @throws UnsupportedOperationException always, nothing puts this type on the wire
     */
    @Override
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>String form for debugging, showing the id and record count.
     */
    @Override
    public String toString() {
        return "[ShortTunnelBuildReplyMessage: " +
               "\n\tID: " + getUniqueId() +
               "\n\tRecords: " + getRecordCount() +
               ']';
    }
}
