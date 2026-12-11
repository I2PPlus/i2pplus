package net.i2p.data.i2np;

import net.i2p.I2PAppContext;

/**
 * <p>Transmitted from the new outbound endpoint to the creator through a
 * reply tunnel.
 * Variable number of records.
 *
 * @since 0.7.12
 */
public class VariableTunnelBuildReplyMessage extends TunnelBuildReplyMessage {
    /** <p>Message type ID for this I2NP message. */
    public static final int MESSAGE_TYPE = 24;

    /**
     * <p>Zero record count, will be set with {@link #readMessage}.
     *
     * @param context the I2P app context used to read and write the message
     */
    public VariableTunnelBuildReplyMessage(I2PAppContext context) {
        super(context, 0);
    }
    /**
     * <p>Constructor with the given number of build reply records.
     *
     * @param context the I2P app context used to read and write the message
     * @param records how many encrypted build reply records to allocate
     */

    public VariableTunnelBuildReplyMessage(I2PAppContext context, int records) {
        super(context, records);
    }

    /**
     * <p>Length including record count byte plus all encrypted records.
     */
    @Override
    protected int calculateWrittenLength() { return 1 + super.calculateWrittenLength(); }

    /**
     * <p>I2NP message type 24 for variable-record tunnel build replies.
     * @return the message type constant, 24
     */
    @Override
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Parse record count from first byte, then delegate to parent for record data.
     */
    @Override
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        // message type will be checked in super()
        int r = data[offset] & 0xff;
        if (r <= 0 || r > MAX_RECORD_COUNT)
            throw new I2NPMessageException("Bad record count " + r);
        RECORD_COUNT = r;
        if (dataSize != calculateWrittenLength())
            throw new I2NPMessageException("Wrong length (expects " + calculateWrittenLength() + ", recv " + dataSize + ")");
        _records = new EncryptedBuildRecord[RECORD_COUNT];
        super.readMessage(data, offset + 1, dataSize, type);
    }

    /**
     * <p>Write record count byte followed by all encrypted build records.
     */
    @Override
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        int remaining = out.length - (curIndex + calculateWrittenLength());
        if (remaining < 0)
            throw new I2NPMessageException("Not large enough (too short by " + remaining + ")");
        if (RECORD_COUNT <= 0 || RECORD_COUNT > MAX_RECORD_COUNT)
            throw new I2NPMessageException("Bad record count " + RECORD_COUNT);
        out[curIndex++] = (byte) RECORD_COUNT;
        // can't call super, written length check will fail
        for (int i = 0; i < RECORD_COUNT; i++) {
            System.arraycopy(_records[i].getData(), 0, out, curIndex, RECORD_SIZE);
            curIndex += RECORD_SIZE;
        }
        return curIndex;
    }

    /**
     * <p>Label with unique ID and record count for logging.
     */
    @Override
    public String toString() {
        return "VariableTunnelBuildReplyMessage [ID: " + getUniqueId() + "] with " + getRecordCount() + " records";
    }
}
