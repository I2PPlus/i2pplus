package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Date;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.MetaLeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.router.RouterInfo;

// TODO: Don't decompress and recompress RouterInfos at the OBEP and IBGW.
/**
 * <p>Defines the message a router sends to another router to test the network
 * database reachability, as well as the reply message sent back.
 * <p>
 * Could this even change the message length or corrupt things?
*/
public class DatabaseStoreMessage extends FastI2NPMessageImpl {
    /**
     * <p>I2NP message type ID for a database store request.
     */
    public final static int MESSAGE_TYPE = 1;
    /** <p>The key being stored. */
    private Hash _key;
    /** <p>The entry being stored. */
    private DatabaseEntry _dbEntry;
    /** <p>Cached serialization of the message. */
    private byte[] _byteCache;
    /** <p>Token identifying the reply to send back. */
    private long _replyToken;
    /** <p>Tunnel the reply should go back through. */
    private TunnelId _replyTunnel;
    /** <p>Gateway the reply should go back to. */
    private Hash _replyGateway;
    /** <p>True if this message arrived as someone's reply. */
    private boolean _receivedAsReply;

    /**
     * <p>Creates a new DatabaseStoreMessage.
     *
     * @param context the I2P app context
     */
    public DatabaseStoreMessage(I2PAppContext context) {
        super(context);
    }

    /**
     * <p>Defines the key in the network database being stored.
     *
     * @return the key, or null if not set
     */
    public Hash getKey() {
        if (_key != null) {return _key;} // receive
        if (_dbEntry != null) {return _dbEntry.getHash();} // create
        return null;
    }

    /**
     * <p>Defines the entry in the network database being stored.
     *
     * @return the database entry
     */
    public DatabaseEntry getEntry() {return _dbEntry;}

    /**
     * <p>This also sets the key.
     *
     * @param entry the entry to store
     * @throws IllegalStateException if data previously set, to protect saved checksum
     */
    public void setEntry(DatabaseEntry entry) {
        if (_dbEntry != null) {throw new IllegalStateException();}
        _dbEntry = entry;
    }

    /**
     * <p>If a reply is desired, this token specifies the message ID that should
     * be used for a DeliveryStatusMessage to be sent to the reply tunnel on the
     * reply gateway.
     *
     * @return positive reply token ID, or 0 if no reply is necessary.
     */
    public long getReplyToken() {return _replyToken;}

    /**
     * <p>Update the reply token.
     *
     * @param token message ID to correlate a DeliveryStatusMessage with, 0 if no reply is needed
     * @throws IllegalArgumentException if the token is out of range (min=0, max=I2NPMessage.MAX_ID_VALUE)
     */
    public void setReplyToken(long token) throws IllegalArgumentException {
        if (token > I2NPMessage.MAX_ID_VALUE) {
            throw new IllegalArgumentException("Token too large: " + token + " (max=" + I2NPMessage.MAX_ID_VALUE + ")");
        } else if (token < 0) {throw new IllegalArgumentException("Token too small: " + token);}
        _replyToken = token;
    }

    /**
     * <p>The tunnel to send the reply through, or null if no reply is requested.
     *
     * @return the reply tunnel, or null
     */
    public TunnelId getReplyTunnel() {return _replyTunnel;}
    /**
     * <p>Assigns the tunnel to send the reply through.
     *
     * @param id the reply tunnel
     */
    public void setReplyTunnel(TunnelId id) {_replyTunnel = id;}
    /**
     * <p>The gateway to send the reply to, or null if no reply is requested.
     *
     * @return the reply gateway, or null
     */
    public Hash getReplyGateway() {return _replyGateway;}
    /**
     * <p>Assigns the gateway to send the reply to.
     *
     * @param peer the reply gateway
     */
    public void setReplyGateway(Hash peer) {_replyGateway = peer;}

    /**
     * <p>If true, we received this by searching for it.
     * Note that searches may query multiple peers in parallel;
     * only the first reply may have this set, and a reply
     * received after the reply job times out will not have this set.
     * Default false.
     *
     * @return the received as reply
     * @since 0.9.58
     */
    public boolean getReceivedAsReply() {return _receivedAsReply;}

    /**
     * <p>Records that this message was received by searching for it.
     *
     * @since 0.9.58
     */
    public void setReceivedAsReply() {_receivedAsReply = true;}

    /**
     * <p>Reads the message fields from the byte array.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;

        _key = Hash.create(data, curIndex);
        // i2pd bug? Generally followed by corrupt gzipped content.
        // Fast-fail here to save resources.
        if (_key.equals(Hash.FAKE_HASH)) {
            _context.statManager().addRateData("netDb.DSMAllZeros", 1); // createRateStat in KNDF
            throw new I2NPMessageException("DSM all zeros");
        }
        curIndex += Hash.HASH_LENGTH;

        // as of 0.9.18, ignore other 7 bits of the type byte, in preparation for future options
        // as of 0.9.38, ignore other 4 bits of the type byte, in preparation for future options
        int dbType = data[curIndex] & 0x0f;
        curIndex++;

        _replyToken = DataHelper.fromLong(data, curIndex, 4);
        curIndex += 4;

        if (_replyToken > 0) {
            long tunnel = DataHelper.fromLong(data, curIndex, 4);
            if (tunnel > 0) {_replyTunnel = new TunnelId(tunnel);}
            curIndex += 4;
            _replyGateway = Hash.create(data, curIndex);
            curIndex += Hash.HASH_LENGTH;
        } else {
            _replyTunnel = null;
            _replyGateway = null;
        }

        if (DatabaseEntry.isLeaseSet(dbType)) {
            if (dbType == DatabaseEntry.KEY_TYPE_LEASESET) {_dbEntry = new LeaseSet();}
            else if (dbType == DatabaseEntry.KEY_TYPE_LS2) {_dbEntry = new LeaseSet2();}
            else if (dbType == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {_dbEntry = new EncryptedLeaseSet();}
            else {_dbEntry = new MetaLeaseSet();}
            try {_dbEntry.readBytes(new ByteArrayInputStream(data, curIndex, dataSize - (curIndex - offset)));}
            catch (DataFormatException dfe) {throw new I2NPMessageException("Error reading the LeaseSet", dfe);}
            catch (IOException ioe) {throw new I2NPMessageException("Error reading the LeaseSet", ioe);}
        } else if ((dbType & 0x01) == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            _dbEntry = new RouterInfo();
            int compressedSize = (int)DataHelper.fromLong(data, curIndex, 2);
            curIndex += 2;
            if (compressedSize <= 0 || curIndex + compressedSize > data.length || curIndex + compressedSize > dataSize + offset) {
                throw new I2NPMessageException("Compressed RouterInfo length: " + compressedSize + " but remaining bytes: " +
                                               Math.min(data.length - curIndex, dataSize + offset -curIndex));
            }
            try {
                // TODO: We could delay decompression, just copy to a new byte array and store in _byteCache
                // May not be necessary since the IBGW now uses UnknownI2NPMessage.
                // DSMs at the OBEP are generally garlic wrapped, so the OBEP won't see it.
                // If we do delay it, getEntry() will have to check if _dbEntry is null and _byteCache
                // is non-null, and then decompress.
                byte[] decompressed = DataHelper.decompress(data, curIndex, compressedSize);
                if (decompressed.length > RouterInfo.MAX_UNCOMPRESSED_SIZE) {
                    throw new I2NPMessageException("RouterInfo too big: " + decompressed.length);
                }
                _dbEntry.readBytes(new ByteArrayInputStream(decompressed));
            } catch (DataFormatException dfe) {throw new I2NPMessageException("Decompression failed reading the RouterInfo", dfe);}
            catch (IOException ioe) {throw new I2NPMessageException("Corrupt compressed RouterInfo size = " + compressedSize, ioe);}
        } else {throw new I2NPMessageException("Unknown type " + dbType);}
    }

    /**
     * <p>Calculate the message body's length (not including the header and footer).
     *
     * @return the length of the message body
     * @throws IllegalStateException if the entry is not set
     */
    protected int calculateWrittenLength() {
        // TODO if _byteCache is non-null, don't check _dbEntry
        if (_dbEntry == null) {throw new IllegalStateException("Missing entry");}
        int len = Hash.HASH_LENGTH + 1 + 4; // key+type+replyToken
        if (_replyToken > 0) {len += 4 + Hash.HASH_LENGTH;} // replyTunnel+replyGateway
        int type = _dbEntry.getType();
        if (_dbEntry.isLeaseSet()) {
            if (_byteCache == null) {_byteCache = _dbEntry.toByteArray();}
        } else if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            // only decompress once
            if (_byteCache == null) {
                byte[] uncompressed = _dbEntry.toByteArray();
                _byteCache = DataHelper.compress(uncompressed);
            }
            len += 2;
        } else {throw new IllegalStateException("Invalid key type " + type);}
        len += _byteCache.length;
        return len;
    }

    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if (_dbEntry == null) {throw new I2NPMessageException("Missing entry");}
        int type = _dbEntry.getType();
        if (type != DatabaseEntry.KEY_TYPE_ROUTERINFO && !_dbEntry.isLeaseSet()) {
            throw new I2NPMessageException("Invalid key type " + type);
        }

        // Use the hash of the DatabaseEntry
        System.arraycopy(getKey().getData(), 0, out, curIndex, Hash.HASH_LENGTH);
        curIndex += Hash.HASH_LENGTH;
        out[curIndex++] = (byte) type;
        DataHelper.toLong(out, curIndex, 4, _replyToken);
        curIndex += 4;

        if (_replyToken > 0) {
            long replyTunnel = 0;
            if (_replyTunnel != null) {replyTunnel = _replyTunnel.getTunnelId();}
            DataHelper.toLong(out, curIndex, 4, replyTunnel);
            curIndex += 4;
            System.arraycopy(_replyGateway.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
            curIndex += Hash.HASH_LENGTH;
        }

        // _byteCache initialized in calculateWrittenLength
        if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            DataHelper.toLong(out, curIndex, 2, _byteCache.length);
            curIndex += 2;
        }
        System.arraycopy(_byteCache, 0, out, curIndex, _byteCache.length);
        curIndex += _byteCache.length;
        return curIndex;
    }

    /**
     * <p>The message type.
     *
     * @return the I2NP message type ID, {@link #MESSAGE_TYPE}
     */
    public int getType() {return MESSAGE_TYPE;}

    /**
     * <p>Hash code calculated from the message fields.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(getKey()) +
               DataHelper.hashCode(_dbEntry) +
               (int) _replyToken +
               DataHelper.hashCode(_replyTunnel) +
               DataHelper.hashCode(_replyGateway);
    }

    /**
     * <p>Compares this message to another for equality of all fields.
     */
    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof DatabaseStoreMessage) ) {
            DatabaseStoreMessage msg = (DatabaseStoreMessage)object;
            return DataHelper.eq(getKey(),msg.getKey()) &&
                   DataHelper.eq(_dbEntry,msg.getEntry()) &&
                   _replyToken == msg._replyToken &&
                   DataHelper.eq(_replyTunnel, msg._replyTunnel) &&
                   DataHelper.eq(_replyGateway, msg._replyGateway);
        } else {return false;}
    }

    /**
     * <p>String form of the message, suitable for debugging.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("\n* DatabaseStore Message")
           .append(" * Unique ID: ").append(getUniqueId())
           .append(" * Expiration: ").append(new Date(_expiration));
        if (_log.shouldInfo()) {
            if (_replyToken != 0) {
                buf.append("\n* Reply token: ").append(_replyToken)
                   .append(" * Reply tunnel: ").append(_replyTunnel)
                   .append(" * Reply gateway: ").append(_replyGateway);
            }
            if (_dbEntry.getType() != DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                buf.append("\n* Key: ").append(getKey().toBase32());
            }
            if (_dbEntry != null) {buf.append("\n* Entry: ").append(_dbEntry);}
        }
        return buf.toString();
    }

}
