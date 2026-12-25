package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Defines the message sent back in reply to a message when requested, containing
 * the private ack id.
 *
 */
public class DeliveryStatusMessage extends FastI2NPMessageImpl {
    /**
     * <p>I2NP message type number identifying a delivery status reply.
     */
    public final static int MESSAGE_TYPE = 10;
    /** <p>Message ID being reported on. */
    private long _id;
    /** <p>Time the message arrived at its destination. */
    private long _arrival;

    /** <p>4 bytes unsigned. */
    private static final long MAX_MSG_ID = (1L << 32) - 1;

    /**
     * <p>Create a delivery status message.
     * @param context the app context supplying the log, the clock that stamps the
                             expiry, and the random source that mints message ids
     */
    public DeliveryStatusMessage(I2PAppContext context) {
        super(context);
        _id = -1;
        _arrival = -1;
    }

    /**
     * <p>The message id being acknowledged.
     * @return the message id
     */
    public long getMessageId() { return _id; }

    /**
     * <p>Message ID for this delivery status.
     *
     * @param id 0 to (2**32) - 1
     * @throws IllegalStateException if id previously set, to protect saved checksum
     * @throws IllegalArgumentException if id is out of range
     */
    public void setMessageId(long id) {
        if (_id >= 0)
            throw new IllegalStateException();
        if (id < 0 || id > MAX_MSG_ID)
            throw new IllegalArgumentException();
        _id = id;
    }

    /**
     * <p>Misnamed, as it is generally (always?) set by the creator to the current time,
     * in some future usage it could be set on arrival.
     *
     * @return the arrival time
     */
    public long getArrival() { return _arrival; }

    /**
     * <p>Misnamed, as it is generally (always?) set by the creator to the current time,
     * in some future usage it could be set on arrival.
     *
     * @param arrival the arrival time
     */
    public void setArrival(long arrival) {
        // To accomodate setting on arrival,
        // invalidate the stored checksum instead of throwing ISE
        if (_arrival >= 0)
            _hasChecksum = false;
        _arrival = arrival;
    }

    /**
     * <p>Populate the message fields from the byte array, starting at the given offset.
     * <p>A zero, negative or unparseable arrival time is rejected rather than stored:
     * the writer below refuses to send one, and a reader that accepted it computed an
     * age of roughly "the epoch to now" from it - a tunnel test reply with an arrival of
     * zero reads as a test that succeeded 56 years ago.
     *
     * @throws I2NPMessageException if the type, the length, or the arrival time is wrong
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        if (dataSize != 12)
            throw new I2NPMessageException("bad len " + dataSize);
        int curIndex = offset;

        _id = DataHelper.fromLong(data, curIndex, 4);
        curIndex += 4;
        _arrival = DataHelper.fromLong8(data, curIndex);
        if (_arrival <= 0)
            throw new I2NPMessageException("Invalid delivery status arrival time");
    }

    /** <p>Calculate the message body's length (not including the header and footer). */
    protected int calculateWrittenLength() {
        return 4 + DataHelper.DATE_LENGTH; // id + arrival
    }

    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if ( (_id < 0) || (_arrival <= 0) ) throw new I2NPMessageException("Not enough data to write out");

        DataHelper.toLong(out, curIndex, 4, _id);
        curIndex += 4;
        DataHelper.toLong(out, curIndex, DataHelper.DATE_LENGTH, _arrival);
        curIndex += DataHelper.DATE_LENGTH;
        return curIndex;
    }

    /**
     * <p>The I2NP message type of a delivery status message.
     * @return the constant {@link #MESSAGE_TYPE} ({@code 10}), which is the
     *         wire type identifying this message as a delivery status message
     */
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Hash code combining the message id and arrival time.
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return (int)getMessageId() ^ (int)getArrival();
    }

    /**
     * <p>Compare the message id and arrival time for equality.
     */
    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof DeliveryStatusMessage) ) {
            DeliveryStatusMessage msg = (DeliveryStatusMessage)object;
            return _id == msg.getMessageId() &&
                   _arrival == msg.getArrival();
        } else {
            return false;
        }
    }

    /**
     * <p>String form for debugging, showing the message id and time since arrival.
     */
    @Override
    public String toString() {
        return " MsgID " + getMessageId() + " received " +
               DataHelper.formatDuration(_context.clock().now() - _arrival) + " ago";
    }
}
