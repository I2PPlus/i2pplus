package net.i2p.data.i2cp;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.MetaLeaseSet;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.util.ByteArrayStream;

/**
 * <p>Like CreateLeaseSetMessage, but supports both old and new
 * LeaseSet types, including LS2, Meta, and Encrypted.
 * Revocation keys are not present.
 * Multiple public/private encryption keys are possible.
 * <p>
 * For LS2:
 * Same as CreateLeaseSetMessage, but has a netdb type before
 * the LeaseSet. PrivateKeys are serialized after the LeaseSet,
 * not before, so we can infer the types from the LeaseSet.
 * <p>
 * For Meta LS:
 * PrivateKeys are not present.
 *
 * @since 0.9.38
 */
public class CreateLeaseSet2Message extends CreateLeaseSetMessage {
    /**
     * <p>NOTE: Preliminary format was type 40 in 0.9.38.
     * Format changed as of 0.9.39, changed type to 41.
     */
    public final static int MESSAGE_TYPE = 41;
    /** <p>The private keys, when the lease set is built from more than one. */
    private List<PrivateKey> _privateKeys; // only used if more than one key, otherwise null
    /**
     * <p>CreateLeaseSet2Message.
     */
    public CreateLeaseSet2Message() {super();}

    /**
     * <p>This returns all the keys. getPrivateKey() returns the first one.
     *
     * @return not a copy, do not modify, null if none
     */
    public List<PrivateKey> getPrivateKeys() {
        if (_privateKeys != null) {return _privateKeys;}
        PrivateKey pk = getPrivateKey();
        if (pk != null) {return Collections.singletonList(pk);}
        return Collections.emptyList();
    }

    /**
     * <p>Add a private key.
     * @param key the key to add; the first becomes the primary key and later ones accumulate into the list
     */
    public void addPrivateKey(PrivateKey key) {
        PrivateKey pk = getPrivateKey();
        if (pk == null) {setPrivateKey(key);}
        else {
            if (_privateKeys == null) {
                _privateKeys = new ArrayList<>(4);
                _privateKeys.add(pk);
            }
            _privateKeys.add(key);
        }
    }

    /**
     * <p>Read the message body from the input stream.
     */
    @Override
    protected void doReadMessage(InputStream in, int size) throws I2CPMessageException, IOException {
        try {
            _sessionId = new SessionId();
            _sessionId.readBytes(in);
            int type = in.read();
            if (type == DatabaseEntry.KEY_TYPE_LEASESET) {_leaseSet = new LeaseSet();}
            else if (type == DatabaseEntry.KEY_TYPE_LS2) {_leaseSet = new LeaseSet2();}
            else if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {_leaseSet = new EncryptedLeaseSet();}
            else if (type == DatabaseEntry.KEY_TYPE_META_LS2) {_leaseSet = new MetaLeaseSet();}
            else if (type == -1) {throw new EOFException("EOF reading LeaseSet type");}
            else {throw new I2CPMessageException("Unsupported LeaseSet type: " + type);}
            _leaseSet.readBytes(in);
            if (type != DatabaseEntry.KEY_TYPE_META_LS2) {
                /**
                 * <p>In CLSM this is the type of the dest, but revocation is unimplemented.
                 * In CLS2M this is the type of the signature (which may be different than the type
                 * of the dest if it's an offline signature) and is needed by the session tag manager.
                 */
                SigType stype = _leaseSet.getSignature().getType();
                if (stype == null) {throw new I2CPMessageException("Unsupported Signature Type");}
                if (type == DatabaseEntry.KEY_TYPE_LS2 || type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                    LeaseSet2 ls2 = (LeaseSet2) _leaseSet;
                    List<PublicKey> pks = ls2.getEncryptionKeys(); // get one PrivateKey for each PublicKey
                    int numkeys = in.read();
                    if (pks != null && numkeys != pks.size()) { // pks is null for encrypted LS2
                        throw new I2CPMessageException("Wrong number of privkeys");
                    }
                    for (int i = 0; i < numkeys; i++) {
                        int encType = (int) DataHelper.readLong(in, 2);
                        int encLen = (int) DataHelper.readLong(in, 2);
                        EncType etype;
                        if (pks != null) {
                            etype = pks.get(i).getType(); // standard LS2
                            if (etype == null) {throw new I2CPMessageException("Unsupported encryption type: " + encType);}
                            if (encType != etype.getCode()) {throw new I2CPMessageException("Encryption type mismatch");}
                            if (encLen != etype.getPrivkeyLen()) {throw new I2CPMessageException("Encryption type bad length");}
                        } else {
                            etype = EncType.getByCode(encType); // encrypted LS2
                            if (etype == null) {throw new I2CPMessageException("Unsupported encryption type: " + encType);}
                            if (encLen != etype.getPrivkeyLen()) {throw new I2CPMessageException("Encryption type bad length");}
                        }
                        PrivateKey priv = new PrivateKey(etype);
                        priv.readBytes(in);
                        addPrivateKey(priv);
                    }
                } else {
                    EncType etype = _leaseSet.getEncryptionKey().getType();
                    if (etype == null) {throw new I2CPMessageException("Unsupported encryption type");}
                    _privateKey = new PrivateKey(etype);
                    _privateKey.readBytes(in);
                }
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error reading the CreateLeaseSetMessage", dfe);
        }
    }

    /**
     * <p>Write the message body to the output stream.
     */
    @Override
    protected byte[] doWriteMessage() throws I2CPMessageException, IOException {
        if (_leaseSet == null) {
            throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        }
        int type = _leaseSet.getType();
        if (_sessionId == null || (type != DatabaseEntry.KEY_TYPE_META_LS2 && _privateKey == null)) {
            throw new I2CPMessageException("Unable to write out the message as there is not enough data");
        }
        int size = 4 // sessionId
                 + 1 // type
                 + _leaseSet.size();
        if (type != DatabaseEntry.KEY_TYPE_META_LS2) {
            for (PrivateKey pk : getPrivateKeys()) {size += pk.length();}
        }
        ByteArrayStream os = new ByteArrayStream(size);
        try {
            _sessionId.writeBytes(os);
            os.write(_leaseSet.getType());
            _leaseSet.writeBytes(os);
            if (type != DatabaseEntry.KEY_TYPE_META_LS2) {
                List<PrivateKey> pks = getPrivateKeys();
                os.write(pks.size());
                for (PrivateKey pk : pks) {
                    EncType etype = pk.getType();
                    DataHelper.writeLong(os, 2, etype.getCode());
                    DataHelper.writeLong(os, 2, pk.length());
                    pk.writeBytes(os);
                }
            }
        } catch (DataFormatException dfe) {
            throw new I2CPMessageException("Error writing out the message data", dfe);
        }
        return os.toByteArray();
    }

    /**
     * <p>Returns this message's I2CP type number.
     * @return the I2CP message type ID, {@link #MESSAGE_TYPE}
     */
    @Override
    public int getType() {return MESSAGE_TYPE;}
/** <p>Returns a string representation of this message. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        buf.append("CreateLeaseSet2Message: ").append("\n* LeaseSet: ").append(_leaseSet);
        int type = _leaseSet.getType();
        if (type != DatabaseEntry.KEY_TYPE_META_LS2 && type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            for (PrivateKey pk : getPrivateKeys()) {buf.append("\n* PrivateKey: ").append(pk);}
        }
        buf.append("\n* SessionId: ").append(getSessionId());
        return buf.toString();
    }

}
