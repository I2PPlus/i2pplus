package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;

/**
 * <p>Defines a message containing arbitrary bytes of data.
 * This is what goes in a GarlicClove.
 *
 */
public class DataMessage extends FastI2NPMessageImpl {
    /** <p>The message type identifier. */
    public final static int MESSAGE_TYPE = 20;
    /** <p>The opaque payload. */
    private byte[] _data;

    /**
     * <p>Create a new DataMessage.
     *
     * @param context the router context
     */
    public DataMessage(I2PAppContext context) {
        super(context);
    }

    /**
     * <p>Payload data.
     *
     * @return the payload bytes, or null if no payload was set
     */
    public byte[] getData() {
        return _data;
    }

    /**
     * <p>The data payload, settable only once so the saved checksum stays valid.
     *
     * @param data the payload this message will carry to the far endpoint
     * @throws IllegalStateException if data previously set, to protect saved checksum
     */
    public void setData(byte[] data) {
        if (_data != null)
            throw new IllegalStateException();
        _data = data;
    }

    /**
     * <p>Payload size in bytes.
     *
     * @return the data size
     */
    public int getSize() {
        return _data.length;
    }

    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;
        int size = (int) DataHelper.fromLong(data, curIndex, 4);
        curIndex += 4;
        if (size <= 0 || size > MAX_SIZE || size + 4 != dataSize)
            throw new I2NPMessageException("too large msg, size=" + size);
        _data = new byte[size];
        System.arraycopy(data, curIndex, _data, 0, size);
    }

    /** <p>Calculate the message body's length, not including the header and footer. */
    protected int calculateWrittenLength() {
        if (_data == null)
            return 4;
        else
            return 4 + _data.length;
    }

    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) {
        if (_data == null) {
            out[curIndex++] = 0x0;
            out[curIndex++] = 0x0;
            out[curIndex++] = 0x0;
            out[curIndex++] = 0x0;
        } else {
            DataHelper.toLong(out, curIndex, 4, _data.length);
            curIndex += 4;
            System.arraycopy(_data, 0, out, curIndex, _data.length);
            curIndex += _data.length;
        }
        return curIndex;
    }

    public int getType() { return MESSAGE_TYPE; }

    @Override
    public int hashCode() {
        return DataHelper.hashCode(_data);
    }

    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof DataMessage) ) {
            DataMessage msg = (DataMessage)object;
            return DataHelper.eq(_data, msg._data);
        } else {
            return false;
        }
    }

    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("DataMessage");
        buf.append("\n* Data: ");
        if (_data != null) {
            buf.append(_data.length).append(" bytes");
            if (_data.length <= 64)
                buf.append("\n* Payload: ").append(Base64.encode(_data));
        } else {
            buf.append("null");
        }
        return buf.toString();
    }
}
