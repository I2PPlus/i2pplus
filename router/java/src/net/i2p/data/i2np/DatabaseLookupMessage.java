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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.TunnelId;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>Defines the message a router sends to another router to search for a
 * key in the network database.
 *
 */
public class DatabaseLookupMessage extends FastI2NPMessageImpl {
    /** <p>Logger for the lookup messages. */
    private final static Log _log = new Log(DatabaseLookupMessage.class);
    /**
     * <p>The I2NP message type number identifying a database lookup.
     */
    public final static int MESSAGE_TYPE = 2;
    /** <p>The hash being looked up. */
    private Hash _key;
    /** <p>The hash of the requester. */
    private Hash _fromHash;
    /** <p>Tunnel id to reply through. */
    private TunnelId _replyTunnel;
    /** <p>This must be kept as a list to preserve the order and not break the checksum. */
    private List<Hash> _dontIncludePeers;
    /** <p>Key to encrypt the reply with. */
    private SessionKey _replyKey;
    /** <p>Tag identifying the reply. */
    private SessionTag _replyTag;
    /** <p>Ratchet tag identifying the reply. */
    private RatchetSessionTag _ratchetReplyTag;
    /** <p>Ratchet key to encrypt the reply to. */
    private PublicKey _ratchetPubKey;
    /** <p>The record type the requester wants. */
    private Type _type;

    /**
     * <p>Whether a reply session may use ECIES X25519 keys, not just ElGamal.
     */
    public static final boolean USE_ECIES_FF = true;

    /** <p>Insanely big. Not much more than 1500 will fit in a message.
        Have to prevent a huge alloc on rcv of a malicious msg though. */
    private static final int MAX_NUM_PEERS = 512;

    /** <p>Flag that the reply goes through a tunnel. */
    private static final byte FLAG_TUNNEL = 0x01;
    /** <p>Flag that the reply is encrypted, unknown to old routers. */
    private static final byte FLAG_ENCRYPT = 0x02;
    /** <p>Mask of the record type bits. */
    private static final byte FLAG_TYPE_MASK = 0x0c;
    /** <p>Type bits asking for any record. */
    private static final byte FLAG_TYPE_ANY = 0;
    /** <p>Type bits asking for a lease set. */
    private static final byte FLAG_TYPE_LS = 0x04;
    /** <p>Type bits asking for a router info. */
    private static final byte FLAG_TYPE_RI = 0x08;
    /** <p>Type bits asking for an exploratory search. */
    private static final byte FLAG_TYPE_EXPL = 0x0c;
    /** <p>Flag that the reply uses a ratchet key, 0.9.46 or newer. */
    private static final byte FLAG_RATCHET = 0x10;

    /** <p>Database lookup type enumeration. @since 0.9.16. */
    public enum Type {
        /** <p>Default - LS or RI. */
        ANY,
        /** <p>Lease set only - reply with the matching lease set. */
        LS,
        /** <p>Router info only - reply with the matching router info. */
        RI,
        /** <p>Exploratory - return closest non-floodfill router infos. */
        EXPL
    }


    /**
     * <p>It's not supported until 0.9.7, but as of
     * 0.9.6 we can specify the bit in the flags without
     * the receiver rejecting the whole message as invalid.
     */
    private static final String MIN_ENCRYPTION_VERSION = "0.9.7";
    /** <p>Oldest version understanding ratchet replies. */
    private static final String MIN_RATCHET_VERSION = "0.9.46";

    /**
     * <p>Creates a database lookup message for the given context.
     * @param context the application context the message is created for
     */
    public DatabaseLookupMessage(I2PAppContext context) {
        this(context, false);
    }

    /**
     * <p>Lookup message for the given context.
     *
     * @param context the application context the message is created for
     * @param locallyCreated ignored; this constructor always behaves the same
     */
    public DatabaseLookupMessage(I2PAppContext context, boolean locallyCreated) {
        super(context);
        _type = Type.ANY;
    }

    /**
     * <p>Defines the key being searched for.
     * @return the search key
     */
    public Hash getSearchKey() { return _key; }

    /**
     * <p>Assigns the key being searched for.
     *
     * @param key the key to look up, which may be set only once
     * @throws IllegalStateException if key previously set, to protect saved checksum
     */
    public void setSearchKey(Hash key) {
        if (_key != null)
            throw new IllegalStateException();
        _key = key;
    }

    /**
     * <p>Defines the type of data being searched for.
     * Default ANY.
     *
     * @return non-null
     * @since 0.9.16
     */
    public Type getSearchType() { return _type; }

    /**
     * <p>Defines the type of data being searched for.
     * Default ANY.
     * Must be ANY for queried routers 0.9.5 or lower, but there are few if
     * any floodfills that old left, so not even worth checking.
     *
     * @param type non-null
     * @since 0.9.16
     */
    public void setSearchType(Type type) {
        if (type == null)
            throw new IllegalArgumentException();
        _type = type;
    }

    /**
     * <p>Contains the router who requested this lookup.
     *
     * @return the hash of the router that requested this lookup
     */
    public Hash getFrom() { return _fromHash; }

    /**
     * <p>Assigns the router who requested this lookup.
     *
     * @param from the requesting router, recorded once so a reply can be routed back to it
     * @throws IllegalStateException if from previously set, to protect saved checksum
     */
    public void setFrom(Hash from) {
        if (_fromHash != null)
            throw new IllegalStateException();
        _fromHash = from;
    }

    /**
     * <p>Contains the tunnel ID a reply should be sent to.
     *
     * @return the reply tunnel
     */
    public TunnelId getReplyTunnel() { return _replyTunnel; }

    /**
     * <p>Assigns the tunnel a reply should be sent to.
     *
     * @param replyTunnel the tunnel any reply to this lookup should be sent through
     * @throws IllegalStateException if tunnel previously set, to protect saved checksum
     */
    public void setReplyTunnel(TunnelId replyTunnel) {
        if (_replyTunnel != null)
            throw new IllegalStateException();
        _replyTunnel = replyTunnel;
    }

    /**
     * <p>Does this router support encrypted replies?
     *
     * @param to null OK returns true as of 0.9.69
     * @return true if the router is new enough and its public key type can encrypt replies
     * @since 0.9.7
     */
    public static boolean supportsEncryptedReplies(RouterInfo to) {
        if (to == null)
            return true;
        String v = to.getVersion();
        if (VersionComparator.comp(v, MIN_ENCRYPTION_VERSION) < 0)
            return false;
        RouterIdentity ident = to.getIdentity();
        EncType type = ident.getPublicKey().getType();
        if (USE_ECIES_FF)
            return LeaseSetKeys.SET_BOTH.contains(type);
        return type == EncType.ELGAMAL_2048;
    }

    /**
     * <p>Does this router support ratchet replies?
     *
     * @param to null OK returns true as of 0.9.69
     * @return true if the router is new enough and its public key type supports ratchets
     * @since 0.9.46
     */
    public static boolean supportsRatchetReplies(RouterInfo to) {
        // needed for ISJ where we may be querying peers we only have the hash for.
        // there's almost no peers older than MIN_RATCHET_VERSION anyway
        if (to == null)
            return true;
        String v = to.getVersion();
        if (VersionComparator.comp(v, MIN_RATCHET_VERSION) < 0)
            return false;
        RouterIdentity ident = to.getIdentity();
        EncType type = ident.getPublicKey().getType();
        if (USE_ECIES_FF)
            return LeaseSetKeys.SET_BOTH.contains(type);
        return type == EncType.ELGAMAL_2048;
    }

    /**
     * <p>The included session key or null if unset.
     * If non-null, either {@link #getReplyTag()} or getRatchetReplyTag() is non-null.
     *
     * @return the reply key
     * @since 0.9.7
     */
    public SessionKey getReplyKey() { return _replyKey; }

    /**
     * <p>The included session tag or null if unset.
     *
     * @return the reply tag
     * @since 0.9.7
     */
    public SessionTag getReplyTag() { return _replyTag; }

    /**
     * <p>Only worthwhile if sending reply via tunnel.
     *
     * @param encryptKey non-null
     * @param encryptTag non-null
     * @throws IllegalStateException if key or tag previously set, to protect saved checksum
     * @since 0.9.7
     */
    public void setReplySession(SessionKey encryptKey, SessionTag encryptTag) {
        if (_replyKey != null || _replyTag != null ||
            _ratchetReplyTag != null || _ratchetPubKey != null)
            throw new IllegalStateException();
        _replyKey = encryptKey;
        _replyTag = encryptTag;
    }

    /**
     * <p>The included session tag or null if unset.
     *
     * @return the ratchet reply tag
     * @since 0.9.46
     */
    public RatchetSessionTag getRatchetReplyTag() { return _ratchetReplyTag; }

    /**
     * <p>Sets the reply session for ratchet encryption; only once per message.
     *
     * @param encryptKey non-null
     * @param encryptTag non-null
     * @throws IllegalStateException if key or tag previously set, to protect saved checksum
     * @since 0.9.46
     */
    public void setReplySession(SessionKey encryptKey, RatchetSessionTag encryptTag) {
        if (_replyKey != null || _replyTag != null ||
            _ratchetReplyTag != null || _ratchetPubKey != null)
            throw new IllegalStateException();
        _replyKey = encryptKey;
        _ratchetReplyTag = encryptTag;
    }

    /**
     * <p>The included session key or null if unset.
     * Preliminary, not fully supported, see proposal 154.
     *
     * @return the ratchet public key
     * @since 0.9.46
     */
    public PublicKey getRatchetPublicKey() { return _ratchetPubKey; }

    /**
     * <p>Sets the reply session's ratchet public key.
     * Preliminary, not fully supported, see proposal 154.
     *
     * @param pubKey non-null
     * @throws IllegalStateException if key or tag previously set, to protect saved checksum
     * @since 0.9.46
     */
    public void setReplySession(PublicKey pubKey) {
        _ratchetPubKey = pubKey;
    }

    /**
     * <p>Collection of peers that a lookup reply should NOT include.
     * WARNING - returns a copy.
     *
     * @return Set of Hash objects, each of which is the H(routerIdentity) to skip, or null
     */
    public Set<Hash> getDontIncludePeers() {
        if (_dontIncludePeers == null)
            return null;
        return new HashSet<>(_dontIncludePeers);
    }

    /**
     * <p>Replace the dontInclude set with this set.
     * WARNING - makes a copy.
     * Invalidates the checksum.
     *
     * @param peers may be null
     */
    public void setDontIncludePeers(Collection<Hash> peers) {
        _hasChecksum = false;
        if (peers != null)
            _dontIncludePeers = new ArrayList<>(peers);
        else
            _dontIncludePeers = null;
    }

    /**
     * <p>Add to the set.
     * Invalidates the checksum.
     *
     * @param peer non-null
     * @since 0.8.12
     */
    public void addDontIncludePeer(Hash peer) {
        if (_dontIncludePeers == null)
            _dontIncludePeers = new ArrayList<>();
        else if (_dontIncludePeers.contains(peer))
            return;
        _hasChecksum = false;
        _dontIncludePeers.add(peer);
    }

    /**
     * <p>Add to the set.
     * Invalidates the checksum.
     *
     * @param peers non-null
     * @since 0.8.12
     */
    public void addDontIncludePeers(Collection<Hash> peers) {
        _hasChecksum = false;
        if (_dontIncludePeers == null) {
            _dontIncludePeers = new ArrayList<>(peers);
        } else {
            for (Hash peer : peers) {
                if (!_dontIncludePeers.contains(peer))
                    _dontIncludePeers.add(peer);
            }
        }
    }

    /**
     * <p>Reads the message fields from the byte array.
     */
    public void readMessage(byte[] data, int offset, int dataSize, int type) throws I2NPMessageException {
        if (type != MESSAGE_TYPE) throw new I2NPMessageException("Message type is incorrect for this message");
        int curIndex = offset;
        // Validate we have enough data for minimum required fields
        // (2 Hash + flags + numPeers)
        if (dataSize < 2*Hash.HASH_LENGTH + 1 + 2)
            throw new I2NPMessageException("Data too short for DatabaseLookupMessage");
        int endIndex = offset + dataSize;

        //byte[] keyData = new byte[Hash.HASH_LENGTH];
        //System.arraycopy(data, curIndex, keyData, 0, Hash.HASH_LENGTH);
        _key = Hash.create(data, curIndex);
        curIndex += Hash.HASH_LENGTH;

        //byte[] fromData = new byte[Hash.HASH_LENGTH];
        //System.arraycopy(data, curIndex, fromData, 0, Hash.HASH_LENGTH);
        _fromHash = Hash.create(data, curIndex);
        curIndex += Hash.HASH_LENGTH;
        //_fromHash = new Hash(fromData);

        // as of 0.9.6, ignore other 7 bits of the flag byte
        // TODO store the whole flag byte
        boolean tunnelSpecified = (data[curIndex] & FLAG_TUNNEL) != 0;
        boolean replyKeySpecified = (data[curIndex] & FLAG_ENCRYPT) != 0;
        boolean ratchetSpecified = (data[curIndex] & FLAG_RATCHET) != 0;
        switch (data[curIndex] & FLAG_TYPE_MASK) {
            case FLAG_TYPE_LS:
                _type = Type.LS;
                break;
            case FLAG_TYPE_RI:
                _type = Type.RI;
                break;
            case FLAG_TYPE_EXPL:
                _type = Type.EXPL;
                break;
            case FLAG_TYPE_ANY:
            default:
                _type = Type.ANY;
                break;
        }
        curIndex++;

        if (tunnelSpecified) {
            if (curIndex + 4 > endIndex)
                throw new I2NPMessageException("Data too short for tunnel ID");
            _replyTunnel = new TunnelId(DataHelper.fromLong(data, curIndex, 4));
            curIndex += 4;
        }

        if (curIndex + 2 > endIndex)
            throw new I2NPMessageException("Data too short for peer count");
        int numPeers = (int)DataHelper.fromLong(data, curIndex, 2);
        curIndex += 2;

        if ( (numPeers < 0) || (numPeers > MAX_NUM_PEERS) )
            throw new I2NPMessageException("Invalid number of peers - " + numPeers);
        // Check bounds before reading peers
        if (numPeers > 0 && curIndex + numPeers * Hash.HASH_LENGTH > endIndex)
            throw new I2NPMessageException("Data too short for peer list");
        List<Hash> peers = numPeers > 0 ? new ArrayList<>(numPeers) : null;
        for (int i = 0; i < numPeers; i++) {
            //byte[] peer = new byte[Hash.HASH_LENGTH];
            //System.arraycopy(data, curIndex, peer, 0, Hash.HASH_LENGTH);
            Hash p = Hash.create(data, curIndex);
            curIndex += Hash.HASH_LENGTH;
            if (peers != null) peers.add(p);
        }
        _dontIncludePeers = peers;
        if (replyKeySpecified || ratchetSpecified) {
            // Check we have enough data for the key
            if (curIndex + SessionKey.KEYSIZE_BYTES > endIndex)
                throw new I2NPMessageException("Data too short for reply key");
            // all 3 flavors are 32 bytes
            byte[] rk = new byte[SessionKey.KEYSIZE_BYTES];
            System.arraycopy(data, curIndex, rk, 0, SessionKey.KEYSIZE_BYTES);
            if (replyKeySpecified && ratchetSpecified)
                _ratchetPubKey = new PublicKey(EncType.ECIES_X25519, rk);
            else
                _replyKey = new SessionKey(rk);
            curIndex += SessionKey.KEYSIZE_BYTES;
            if (!(replyKeySpecified && ratchetSpecified)) {
                // number of tags, assume always 1 for now
                if (curIndex + 1 > endIndex)
                    throw new I2NPMessageException("Data too short for tag count");
                curIndex++;
                if (replyKeySpecified) {
                    if (curIndex + SessionTag.BYTE_LENGTH > endIndex)
                        throw new I2NPMessageException("Data too short for reply tag");
                    byte[] rt = new byte[SessionTag.BYTE_LENGTH];
                    System.arraycopy(data, curIndex, rt, 0, SessionTag.BYTE_LENGTH);
                    _replyTag = new SessionTag(rt);
                    curIndex += SessionTag.BYTE_LENGTH;
                } else {
                    if (curIndex + RatchetSessionTag.LENGTH > endIndex)
                        throw new I2NPMessageException("Data too short for ratchet tag");
                    byte[] rt = new byte[RatchetSessionTag.LENGTH];
                    System.arraycopy(data, curIndex, rt, 0, RatchetSessionTag.LENGTH);
                    _ratchetReplyTag = new RatchetSessionTag(rt);
                    curIndex += RatchetSessionTag.LENGTH;
                }
            }
        }
        if (curIndex - offset > dataSize)
            throw new I2NPMessageException("buffer overrun");
    }

    /**
     * <p>Calculates the length of the message body.
     */
    protected int calculateWrittenLength() {
        int totalLength = 0;
        totalLength += Hash.HASH_LENGTH*2; // key+fromHash
        totalLength += 1; // hasTunnel?
        if (_replyTunnel != null)
            totalLength += 4;
        totalLength += 2; // numPeers
        if (_dontIncludePeers != null)
            totalLength += Hash.HASH_LENGTH * _dontIncludePeers.size();
        if (_replyKey != null) {
            // number of tags, assume always 1 for now
            totalLength += SessionKey.KEYSIZE_BYTES + 1;
            if (_ratchetReplyTag != null)
                totalLength += RatchetSessionTag.LENGTH;
            else
                totalLength += SessionTag.BYTE_LENGTH;
        } else if (_ratchetPubKey != null) {
            totalLength += 32;
            // no tags
        }
        return totalLength;
    }

    /**
     * <p>Writes the message body to the output array, returning the new index.
     */
    protected int writeMessageBody(byte[] out, int curIndex) throws I2NPMessageException {
        if (_key == null) throw new I2NPMessageException("Key being searched for not specified");
        if (_fromHash == null) throw new I2NPMessageException("From address not specified");

        System.arraycopy(_key.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
        curIndex += Hash.HASH_LENGTH;
        System.arraycopy(_fromHash.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
        curIndex += Hash.HASH_LENGTH;
        // Generate the flag byte
        byte flag;
        if (_replyTag != null)
            flag = FLAG_ENCRYPT;
        else if (_ratchetReplyTag != null)
            flag = FLAG_RATCHET;
        else if (_ratchetPubKey != null)
            flag = FLAG_RATCHET | FLAG_ENCRYPT;
        else
            flag = 0;
        switch (_type) {
            case LS:
                flag |= FLAG_TYPE_LS;
                break;
            case RI:
                flag |= FLAG_TYPE_RI;
                break;
            case EXPL:
                flag |= FLAG_TYPE_EXPL;
                break;
            case ANY:
            default:
                // lookup type bits are 0
                break;
        }
        if (_replyTunnel != null) {
            flag |= FLAG_TUNNEL;
            out[curIndex++] = flag;
            DataHelper.toLong(out, curIndex, 4, _replyTunnel.getTunnelId());
            curIndex += 4;
        } else {
            out[curIndex++] = flag;
        }
        if ( (_dontIncludePeers == null) || (_dontIncludePeers.isEmpty()) ) {
            out[curIndex++] = 0x0;
            out[curIndex++] = 0x0;
        } else {
            int size = _dontIncludePeers.size();
            if (size > MAX_NUM_PEERS)
                throw new I2NPMessageException("Too many peers: " + size);
            DataHelper.toLong(out, curIndex, 2, size);
            curIndex += 2;
            for (Hash peer : _dontIncludePeers) {
                System.arraycopy(peer.getData(), 0, out, curIndex, Hash.HASH_LENGTH);
                curIndex += Hash.HASH_LENGTH;
            }
        }
        if (_replyKey != null) {
            System.arraycopy(_replyKey.getData(), 0, out, curIndex, SessionKey.KEYSIZE_BYTES);
            curIndex += SessionKey.KEYSIZE_BYTES;
            // number of tags, always 1 for now
            out[curIndex++] = 1;
            if (_replyTag != null) {
                System.arraycopy(_replyTag.getData(), 0, out, curIndex, SessionTag.BYTE_LENGTH);
                curIndex += SessionTag.BYTE_LENGTH;
            } else if (_ratchetReplyTag != null) {
                System.arraycopy(_ratchetReplyTag.getData(), 0, out, curIndex, RatchetSessionTag.LENGTH);
                curIndex += RatchetSessionTag.LENGTH;
            }
        } else if (_ratchetPubKey != null) {
            System.arraycopy(_ratchetPubKey.getData(), 0, out, curIndex, _ratchetPubKey.length());
            curIndex += _ratchetPubKey.length();
            // no tags
        }
        return curIndex;
    }

    /**
     * <p>The message type.
     *
     * @return the DatabaseLookupMessage message type constant
     */
    public int getType() { return MESSAGE_TYPE; }

    /**
     * <p>Hash code calculated from the message fields.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_key) +
               DataHelper.hashCode(_fromHash) +
               DataHelper.hashCode(_replyTunnel) +
               DataHelper.hashCode(_dontIncludePeers);
    }

    /**
     * <p>Compares this message to another for equality of all fields.
     */
    @Override
    public boolean equals(Object object) {
        if ( (object != null) && (object instanceof DatabaseLookupMessage) ) {
            DatabaseLookupMessage msg = (DatabaseLookupMessage)object;
            return DataHelper.eq(_key, msg._key) &&
                   DataHelper.eq(_fromHash, msg._fromHash) &&
                   DataHelper.eq(_replyTunnel, msg._replyTunnel) &&
                   DataHelper.eq(_dontIncludePeers, msg._dontIncludePeers);
        } else {
            return false;
        }
    }

    /**
     * <p>String form of the message, suitable for debugging. The INFO form masks
     * every hash to the house truncation and carries no key material; the full
     * keys are DEBUG-only, as in {@link BuildRequestRecord#toKeyString()}.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        String msgType = "ANY";
        if (_type == Type.LS) {msgType = "LeaseSet";}
        else if (_type == Type.RI) {msgType = "RouterInfo";}
        else if (_type == Type.EXPL) {msgType = "Exploratory";}

        if (_log.shouldInfo()) {
            buf.append("\n* Search type: ").append(_type);
            buf.append("\n* Search key: ").append(shortKey(_type, _key));
            buf.append(_replyTunnel != null ? "\n* Reply Gateway: " : "\n* From: ");
            buf.append('[').append(_fromHash.toBase64(), 0, 6).append(']');
            if (_replyTunnel != null)
                buf.append("\n* Reply Tunnel: ").append(_replyTunnel);
            if (_dontIncludePeers != null)
                buf.append("\n* Excluded peers: ").append(_dontIncludePeers.size());
            if (_log.shouldDebug())
                buf.append(toKeyString());
        } else if (_log.shouldWarn()) {
            buf.append(msgType);
            if (_key != null)
                buf.append(' ').append(shortKey(_type, _key));
        }
        return buf.toString();
    }

    /**
     * <p>The search key as the house truncation - 8 base32 characters for a lease
     * set, 6 base64 for anything else - bracketed so the console links it.
     *
     * @param type what is being searched for, deciding the encoding used
     * @param key the search key to truncate
     * @return the bracketed truncation, never null
     */
    static String shortKey(Type type, Hash key) {
        return type == Type.LS ? '[' + key.toShortBase32() + ']'
                               : '[' + key.toShortBase64() + ']';
    }

    /**
     * <p>Key material for lookup interop debugging only.
     * Never log this at INFO or above.
     * Starts with a newline and an asterisk for multi-line log entries.
     *
     * @return the key material dump, never null
     * @since 0.9.72+
     */
    public String toKeyString() {
        StringBuilder buf = new StringBuilder(128);
        if (_key != null) {
            buf.append("\n* Full search key: ")
               .append(_type == Type.LS ? _key.toBase32() : _key.toBase64());
        }
        if (_replyKey != null)
            buf.append("\n* Reply Key: ").append(_replyKey);
        if (_replyTag != null)
            buf.append("\n* Reply Tag: ").append(_replyTag);
        else if (_ratchetReplyTag != null)
            buf.append("\n* Ratchet Reply Tag: ").append(_ratchetReplyTag);
        return buf.toString();
    }

}
