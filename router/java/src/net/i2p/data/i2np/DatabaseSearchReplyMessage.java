package net.i2p.data.i2np;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;

/**
 * <p>Defines the message a router sends to another router in response to a
 * search (DatabaseFindNearest or DatabaseLookup) when it doesn't have the value,
 * specifying what routers it would search.
 *
 */
public class DatabaseSearchReplyMessage extends FastI2NPMessageImpl {
    /**
     * <p>I2NP message type ID written to the wire header.
     */
    public final static int MESSAGE_TYPE = 3;
    /** <p>The hash that was looked up. */
    private Hash _key;
    /** <p>The peers found, closest first. */
    private final List<Hash> _peerHashes;
    /** <p>The router sending the reply. */
    private Hash _from;

    /**
     * <p>Builds a reply carrying no peers yet, with the list ready to fill.
     *
     * @param context the context to use for the message
     */
    public DatabaseSearchReplyMessage(I2PAppContext context) {
        super(context);
        // do this in netdb if we need it
        _peerHashes = new ArrayList<>(3);
    }

    /**
     * <p>Defines the key being searched for.
     * @return the search key
     */
    public Hash getSearchKey() { return _key; }

    /**
     * <p>Assigns the key being searched for.
     *
     * @param key the hash being searched for; it may only be assigned once
     * @throws IllegalStateException if key previously set, to protect saved checksum
     */
    public void setSearchKey(Hash key) {
        if (_key != null)
            throw new IllegalStateException();
        _key = key;
    }

    /**
     * <p>The number of peer hashes included in the reply.
     *
     * @return the num replies
     */
    public int getNumReplies() { return _peerHashes.size(); }
    /**
     * <p>The peer hash at the given index.
     *
     * @param index the position of the wanted peer hash in the reply list
     * @return the router hash found at that index in the reply list
     */
    public Hash getReply(int index) { return _peerHashes.get(index); }
    /**
     * <p>Adds a peer hash to the reply.
     *
     * @param peer the hash of the router answering the search, appended to the reply list
     */
    public void addReply(Hash peer) { _peerHashes.add(peer); }

    /**
     * <p>The router that sent this reply.
     *
     * @return the from hash
     */
    public Hash getFromHash() { return _from; }
    /**
     * <p>Assigns the router that sent this reply.
     *
     * @param from the hash of the router whose database was searched
     */
    public void setFromHash(Hash from) { _from = from; }

    /**
     * <p>Reads the message fields from the byte array.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;

        //byte[] keyData = new byte[Hash.HASH_LENGTH];
        //System.arraycopy(data, curIndex, keyData, 0, Hash.HASH_LENGTH);
        _key = Hash.create(data, curIndex);
        curIndex += Hash.HASH_LENGTH;

        int num = data[curIndex] & 0xff;
        curIndex++;

        _peerHashes.clear();
        for (int i = 0; i < num; i++) {
            //byte[] peer = new byte[Hash.HASH_LENGTH];
            //System.arraycopy(data, curIndex, peer, 0, Hash.HASH_LENGTH);
            Hash p = Hash.create(data, curIndex);
            curIndex += Hash.HASH_LENGTH;
            addReply(p);
        }

        //byte[] from = new byte[Hash.HASH_LENGTH];
        //System.arraycopy(data, curIndex, from, 0, Hash.HASH_LENGTH);
                _from = Hash.create(data, curIndex);
        curIndex += Hash.HASH_LENGTH;

        if (curIndex - offset > dataSize)
            throw new I2NPMessageException("buffer overrun");
    }

    /** <p>Calculate the message body's length (not including the header and footer). */
    protected int calculateWrittenLength() {
        return Hash.HASH_LENGTH + 1 + getNumReplies()*Hash.HASH_LENGTH + Hash.HASH_LENGTH;
    }

    /** <p>Write the message body to the output array, starting at the given index. */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if (_key == null)
            throw new I2NPMessageException("Key in reply to not specified");
        if (_from == null)
            throw new I2NPMessageException("No 'from' address specified!");

        System.arraycopy(_key.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
        curIndex += Hash.HASH_LENGTH;
        out[curIndex++] = (byte) _peerHashes.size();
        for (int i = 0; i < getNumReplies(); i++) {
            System.arraycopy(getReply(i).getData(), 0, out, curIndex, Hash.HASH_LENGTH);
            curIndex += Hash.HASH_LENGTH;
        }
        System.arraycopy(_from.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
        curIndex += Hash.HASH_LENGTH;
        return curIndex;
    }

    /**
     * <p>The message type.
     *
     * @return the I2NP message type ID, always {@link #MESSAGE_TYPE}
     */
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Compares this message to another for equality of all fields.
     */
    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof DatabaseSearchReplyMessage) ) {
            DatabaseSearchReplyMessage msg = (DatabaseSearchReplyMessage)object;
            return DataHelper.eq(_key,msg._key) &&
            DataHelper.eq(_from,msg._from) &&
            DataHelper.eq(_peerHashes,msg._peerHashes);
        } else {
            return false;
        }
    }

    /**
     * <p>Hash code calculated from the message fields.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_key) +
        DataHelper.hashCode(_from) +
        DataHelper.hashCode(_peerHashes);
    }

    /**
     * <p>String form of the message, suitable for debugging.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("from [").append(_from.toShortBase64()).append("]");
        buf.append(" for key [").append(_key.toShortBase64()).append("]");
        if (getNumReplies() > 0) {
            buf.append("\n* Replies (").append(getNumReplies()).append("):");
            for (int i = 0; i < getNumReplies(); i++) {
                buf.append(" [").append(getReply(i).toShortBase64()).append("]");
            }
        }
        return buf.toString();
    }
}
