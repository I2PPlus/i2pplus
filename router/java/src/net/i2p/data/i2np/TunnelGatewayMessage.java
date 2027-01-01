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
import net.i2p.data.TunnelId;
import net.i2p.util.Log;

/**
 * <p>Defines the message sent between one tunnel's endpoint and another's gateway.
 * format: { tunnelId, sizeof(i2npMessage.toByteArray()), i2npMessage.toByteArray() }.
 */
public class TunnelGatewayMessage extends FastI2NPMessageImpl {
    /** <p>The tunnel this message enters. */
    private TunnelId _tunnelId;
    /** <p>The message carried inside. */
    private I2NPMessage _msg;
    /** <p>The carried message, as bytes. */
    private byte[] _msgData;
    /** <p>Message type ID for this I2NP message. */

    public final static int MESSAGE_TYPE = 19;
    /** <p>If we can't deliver a tunnel message in 10s, forget it. */
    private static final int EXPIRATION_PERIOD = 10*1000;
    /**
     * <p>Constructor with 10-second message expiration from context clock.
     * @param context the router context whose clock timestamps this message's expiration
     */

    public TunnelGatewayMessage(I2PAppContext context) {
        super(context);
        setMessageExpiration(context.clock().now() + EXPIRATION_PERIOD);
    }
    /**
     * <p>Return the tunnel to deliver this message to.
     * @return the ID of the tunnel to deliver to, null until setTunnelId has been called
     */

    public TunnelId getTunnelId() {return _tunnelId;}

    /**
     * <p>Tunnel ID for this message; may only be set once.
     * @param id the ID of the tunnel that must deliver this message to the far endpoint
     * @throws IllegalStateException if id previously set, to protect saved checksum
     */
    public void setTunnelId(TunnelId id) {
        if (_tunnelId != null) {throw new IllegalStateException();}
        _tunnelId = id;
    }

    /**
     * <p>Warning, at the IBGW, where the message was read in,
     * this will be an UnknownI2NPMessage.
     * If you need a real message class, use {@link net.i2p.data.i2np.UnknownI2NPMessage#convert}.
     * <p>
     * Warning, will be null after message has been written.
     * <p>
     * Note that if you change the expiration on the embedded message it will
     * mess up the checksum of this message, so don't do that.
     * @return the message carried onward through the tunnel, held as an
     * {@link UnknownI2NPMessage} when this instance was read at the
     * IBGW, or null once this message has been written out
     */
    public I2NPMessage getMessage() {return _msg;}

    /**
     * <p>Embedded message; may only be set once.
     * @param msg the message to carry onward through the tunnel, which must not be null
     * @throws IllegalStateException if msg previously set, to protect saved checksum
     */
    public void setMessage(I2NPMessage msg) {
        if (_msg != null) {throw new IllegalStateException();}
        if (msg == null) {throw new IllegalArgumentException("Don't set me to null!");}
        _msg = msg;
    }
    /** <p>Calculate the serialized length of this message. */

    protected int calculateWrittenLength() {
        int rv = 4 + 2;
        synchronized (this) {
            if (_msg != null) {rv += _msg.getMessageSize();}
            else if (_msgData != null) {rv += _msgData.length;}
            else {throw new IllegalStateException();}
        }
        return rv;
    }

    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if ((_tunnelId == null) || ((_msg == null) && (_msgData == null)) ) {
            _log.log(Log.CRIT, "failing to write out gateway message");
            throw new I2NPMessageException("Not enough data to write out (id=" + _tunnelId + " data=" + _msg + ")");
        }

        DataHelper.toLong(out, curIndex, 4, _tunnelId.getTunnelId());
        curIndex += 4;
        synchronized (this) {
            if (_msgData == null) {
                _msgData = _msg.toByteArray();
                _msg = null;
            }
        }
        DataHelper.toLong(out, curIndex, 2, _msgData.length);
        curIndex += 2;
        // where is this coming from?
        if (curIndex + _msgData.length > out.length) {
            String txt = "output buffer too small idx: " + curIndex + " len: " + _msgData.length + " outlen: " + out.length;
            _log.error(txt);
            throw new I2NPMessageException(txt);
        }
        System.arraycopy(_msgData, 0, out, curIndex, _msgData.length);
        curIndex += _msgData.length;
        return curIndex;
    }

    /**
     * <p>Read and parse the message from raw data into fields.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        //I2NPMessageHandler h = new I2NPMessageHandler(_context);
        //readMessage(data, offset, dataSize, type, h);
        readMessage(data, offset, dataSize, type, null);
    }

    /**
     * <p>Note that for efficiency at the IBGW, this does not fully deserialize the included
     * I2NP Message. It just puts it in an UnknownI2NPMessage.
     *
     * @param handler unused, may be null
     */
    @Override
    public void readMessage(byte[] data, int offset, int dataSize, int type, I2NPMessageHandler handler) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;

        _tunnelId = new TunnelId(DataHelper.fromLong(data, curIndex, 4));
        curIndex += 4;

        if (_tunnelId.getTunnelId() <= 0) {
            throw new I2NPMessageException("Invalid tunnel Id " + _tunnelId);
        }

        int len = (int) DataHelper.fromLong(data, curIndex, 2);
        curIndex += 2;
        if (len <= 1 || curIndex + len > data.length || len > dataSize - 6) {
            throw new I2NPMessageException("I2NP length in TGM: " + len +
                                           " but remaining bytes: " + Math.min(data.length - curIndex, dataSize - 6));
        }

        // The embedded I2NP message is held as an UnknownI2NPMessage rather
        // than parsed into its concrete class. At the IBGW this saves a lot of
        // object churn and processing, primarily for the unencrypted messages
        // that arrive in bulk: (V)TBRM, DatabaseStoreMessage, and DSRMs.
        // DatabaseStoreMessage is the worst case, because readBytes() has to
        // decompress the RouterInfo.
        //
        // A zero-hop IB tunnel is the exception: it does need the real message,
        // and TunnelGatewayZeroHop converts this UnknownI2NPMessage in place
        // with UnknownI2NPMessage.convert().
        //
        // The message checksum is not verified here either, because the
        // enclosing TunnelGatewayMessage checksum already covers it. For a
        // zero-hop tunnel, convert() performs that verification.
        int utype = data[curIndex++] & 0xff;
        UnknownI2NPMessage umsg = new UnknownI2NPMessage(_context, utype);
        umsg.readBytes(data, utype, curIndex);
        _msg = umsg;
    }
    /** <p>Return the type. */

    public int getType() {return MESSAGE_TYPE;}

    /**
     * <p>Hash based on tunnel ID and embedded message.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(getTunnelId()) +
               DataHelper.hashCode(_msg);
    }

    /**
     * <p>Two TunnelGatewayMessages are equal if they have the same tunnel ID and message content.
     */
    @Override
    public boolean equals(Object object) {
        if ((object != null) && (object instanceof TunnelGatewayMessage)) {
            TunnelGatewayMessage msg = (TunnelGatewayMessage)object;
            return DataHelper.eq(getTunnelId(),msg.getTunnelId()) &&
                   DataHelper.eq(_msgData, msg._msgData) &&
                   DataHelper.eq(getMessage(), msg.getMessage());
        } else {return false;}
    }

    /**
     * <p>Label with message ID, tunnel ID, and embedded message for logging.
     */
    @Override
    public String toString() {
        return "\n* TunnelGatewayMessage: MessageID: " + getUniqueId() + " * TunnelID: " + getTunnelId() + "\n* Message: " + _msg;
    }

}
