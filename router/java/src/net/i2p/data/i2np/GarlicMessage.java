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
 * <p>Defines the wrapped garlic message.
 *
 */
public class GarlicMessage extends FastI2NPMessageImpl {
    /**
     * <p>I2NP message type code for a garlic message.
     */
    public final static int MESSAGE_TYPE = 11;
    /** <p>The clove data, already encrypted. */
    private byte[] _data;

    /**
     * <p>Creates an empty garlic message, to be filled in on read.
     * @param context the app context supplying the log, the clock that stamps the
                             expiry and the random source for message ids
     */
    public GarlicMessage(I2PAppContext context) {
        super(context);
    }

    /**
     * <p>The raw message data.
     * @return the raw garlic payload bytes, or null if never set
     */
    public byte[] getData() {
        return _data;
    }

    /**
     * <p>The raw message data.
     * @param data the complete garlic payload; settable only once, so the saved
     * @throws IllegalStateException if data previously set, to protect saved checksum
                           checksum cannot be invalidated
     */
    public void setData(byte[] data) {
        if (_data != null)
            throw new IllegalStateException();
        _data = data;
    }

    /**
     * <p>Read the message from a byte array.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;

        int len = (int) DataHelper.fromLong(data, curIndex, 4);
        curIndex += 4;
        if (len <= 0 || len > MAX_SIZE || len + 4 != dataSize) throw new I2NPMessageException("size="+len);
        _data = new byte[len];
        System.arraycopy(data, curIndex, _data, 0, len);
    }

    /** <p>Calculate the message body's length (not including the header and footer). */
    protected int calculateWrittenLength() {
        return 4 + _data.length;
    }
    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        DataHelper.toLong(out, curIndex, 4, _data.length);
        curIndex += 4;
        System.arraycopy(_data, 0, out, curIndex, _data.length);
        curIndex += _data.length;
        return curIndex;
    }

    /**
     * <p>The I2NP message type of a garlic message.
     * @return the I2NP message type number, for dispatch
     */
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Hash code based on the message data.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(getData());
    }

    /**
     * <p>Compare the message data for equality.
     */
    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof GarlicMessage) ) {
            GarlicMessage msg = (GarlicMessage)object;
            return DataHelper.eq(getData(),msg.getData());
        } else {
            return false;
        }
    }

    /**
     * <p>String form for debugging, showing the id and data length.
     */
    @Override
    public String toString() {
        return "GarlicMessage ID: " + getUniqueId() + " (" + getData().length + " bytes)";
    }
}
