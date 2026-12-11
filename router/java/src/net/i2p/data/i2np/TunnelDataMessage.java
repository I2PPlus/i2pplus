package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.TunnelId;
import net.i2p.util.ByteCache;

/**
 * <p>Defines the message sent between routers as part of the tunnel delivery
 * <p>
 * The tunnel ID is changed in-place by {@code TunnelParticipant.send()}, so
 * we can't reuse the checksum on output, but we still subclass
 * FastI2NPMessageImpl so we don't verify the checksum on input...
 * because this is a high-usage class.
 */
public class TunnelDataMessage extends FastI2NPMessageImpl {
    /** <p>The tunnel this message is routed on. */
    private long _tunnelId;
    /** <p>The tunnel id in object form. */
    private TunnelId _tunnelIdObj;
    /** <p>The message's payload bytes. */
    private byte[] _data;
    /** <p>The payload as a buffer, for reuse. */
    private ByteArray _dataBuf;
    /** <p>Message type ID for this I2NP message. */

    public final static int MESSAGE_TYPE = 18;
    /** <p>Size of the data payload in bytes. */
    public static final int DATA_SIZE = 1024;
    /** <p>If we can't deliver a tunnel message in 10s, forget it. */
    private static final int EXPIRATION_PERIOD = 10*1000;

    /** <p>Pooled buffers for message payloads. */
    private static final ByteCache _cache;
    /**
     * <p>When true, this tunnelDataMessage is used as part of a tunnel processing
     * pipeline. The byte array is acquired during the TunnelDataMessage's
     * creation (per readMessage), held onto through several transitions
     * (updating and moving that array between different TunnelDataMessage
     * instances or the fragment handler's cache, etc.), until it is finally
     * released back into the cache when written to the next peer (or
     * explicitly by the fragment handler's completion). Setting this to false
     * just increases memory churn.
     * <p>
     * This is tricky to get right and avoid data corruption.
     */
    private static final boolean PIPELINED_CACHE = true;

    static {
        if (PIPELINED_CACHE) {_cache = ByteCache.getInstance(512, DATA_SIZE);}
        else {_cache = null;}
    }

    /** <p>For use-after-free checks. Always false if PIPELINED_CACHE is false. */
    private boolean _hadCache;
    /**
     * <p>Constructor with 10-second message expiration from context clock.
     *
     * @param context the context whose clock supplies the expiration stamp
     */

    public TunnelDataMessage(I2PAppContext context) {
        super(context);
        setMessageExpiration(context.clock().now() + EXPIRATION_PERIOD);
    }
    /**
     * <p>Numeric form of the tunnel ID, for callers that cannot use a {@link TunnelId}.
     *
     * @return the tunnel this data message is addressed to
     */

    public long getTunnelId() {return _tunnelId;}

    /**
     * <p>(correctly) Invalidates stored checksum.
     *
     * @param id the tunnel to address; assigning it invalidates the cached checksum
     */
    public void setTunnelId(long id) {
        _hasChecksum = false;
        _tunnelId = id;
    }
    /**
     * <p>The {@link TunnelId} form of the tunnel ID, built once and then cached.
     *
     * @return the cached TunnelId object for this message's tunnel
     */

    public TunnelId getTunnelIdObj() {
        if (_tunnelIdObj == null) {_tunnelIdObj = new TunnelId(_tunnelId);} // not thread safe, but immutable, so who cares
        return _tunnelIdObj;
    }

    /**
     * <p>(correctly) Invalidates stored checksum.
     *
     * @param id the tunnel to address; assigning it invalidates the cached checksum
     */
    public void setTunnelId(TunnelId id) {
        _hasChecksum = false;
        _tunnelIdObj = id;
        _tunnelId = id.getTunnelId();
    }
    /**
     * <p>The payload this message carries, for a message already read or written.
     *
     * @return the tunnel payload bytes
     */

    public byte[] getData() {
        if (_hadCache && _dataBuf == null) {
            RuntimeException e = new RuntimeException("TDM data buf use after free");
            _log.error("Reading the tunnel payload failed -> Buffer released", e);
            throw e;
        }
        return _data;
    }

    /**
     * <p>Tunnel payload; may only be set once.
     *
     * @param data the payload to carry; must be non-empty and may only be assigned once
     * @throws IllegalStateException if data previously set, to protect saved checksum
     */
    public void setData(byte[] data) {
        if (_data != null) {throw new IllegalStateException();}
        if ((data == null) || (data.length <= 0)) {throw new IllegalArgumentException("Empty tunnel payload?");}
        _data = data;
    }
    /** <p>Read and parse the message from raw data into fields. */

    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        if (dataSize != 1028)
            throw new I2NPMessageException("bad len " + dataSize);
        int curIndex = offset;
        _tunnelId = DataHelper.fromLong(data, curIndex, 4);
        curIndex += 4;
        if (_tunnelId <= 0) {throw new I2NPMessageException("Invalid tunnel Id " + _tunnelId);}

        /**
         * <p>We can't cache it in trivial form, as other components (e.g. HopProcessor)
         * call {@link #getData()} and use it as the buffer to write with.  It is then used
         * again to pass to the 'receiver', which may even cache it in a FragmentMessage.
         */
        if (PIPELINED_CACHE) {
            _dataBuf = _cache.acquire();
            _data = _dataBuf.getData();
            _hadCache = true;
        } else {_data = new byte[DATA_SIZE];}
        System.arraycopy(data, curIndex, _data, 0, DATA_SIZE);
    }

    /** <p>Calculate the message body's length (not including the header and footer). */
    protected int calculateWrittenLength() {return 4 + DATA_SIZE;}
    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if ((_tunnelId <= 0) || (_data == null)) {
            throw new I2NPMessageException("Not enough data to write out (id=" + _tunnelId + ")");
        }
        if (_data.length <= 0) {
            throw new I2NPMessageException("Not enough data to write out (data.length=" + _data.length + ")");
        }
        if (_hadCache && _dataBuf == null) {
            I2NPMessageException e = new I2NPMessageException("TDM data buf use after free");
            _log.error("Writing the tunnel message failed -> Buffer released", e);
            throw e;
        }

        DataHelper.toLong(out, curIndex, 4, _tunnelId);
        curIndex += 4;
        System.arraycopy(_data, 0, out, curIndex, DATA_SIZE);
        curIndex += _data.length;

        // We can use from the cache, we just can't release to the cache, due to the bug
        // noted above. In effect, this means that transmitted TDMs don't get their
        // dataBufs released - but received TDMs do (via FragmentHandler)
        return curIndex;
    }
    /** <p>Return the type. */

    public int getType() {return MESSAGE_TYPE;}

    /**
     * <p>Hash based on tunnel ID and data payload.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {return (int)_tunnelId +DataHelper.hashCode(_data);}

    /**
     * <p>Two TunnelDataMessages are equal if they have the same tunnel ID and data.
     */
    @Override
    public boolean equals(Object object) {
        if ((object != null) && (object instanceof TunnelDataMessage)) {
            TunnelDataMessage msg = (TunnelDataMessage)object;
            return _tunnelId == msg.getTunnelId() && DataHelper.eq(getData(),msg.getData());
        } else {return false;}
    }

    /**
     * <p>Serialized message bytes with header and footer.
     */
    @Override
    public byte[] toByteArray() {
        byte[] rv = super.toByteArray();
        if (rv == null) {throw new RuntimeException("unable to toByteArray(): " + toString());}
        return rv;
    }

    /**
     * <p>Label with unique ID for logging.
     */
    @Override
    public String toString() {
        long uid = getUniqueId();
        String paddedUid = String.format("%010d", uid);
        return "TunnelDataMessage [" + paddedUid + "]";
    }

}
