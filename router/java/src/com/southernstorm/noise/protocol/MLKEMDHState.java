package com.southernstorm.noise.protocol;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyFactory;
import net.i2p.crypto.KeyPair;
import net.i2p.router.crypto.pqc.MLKEM;

/**
 * <p>Implementation of the MLKEM algorithm for the Noise protocol.
 *
 * @since 0.9.67
 */
class MLKEMDHState implements DHState, Cloneable {

    /** <p>The KEM variant in use. */
    private final EncType type;
    /** <p>The public key for the current mode. */
    private final byte[] publicKey;
    /** <p>The private key for the current mode. */
    private final byte[] privateKey;
    /** <p>Whether this side holds a key pair or not. */
    private int mode;
    /** <p>The HDHG factory that mixes the shared secret. */
    private final KeyFactory _hdh;

    /**
     * <p>Bob local/remote or Alice remote side, do not call generateKeyPair()
     * @param isAlice true for Bob remote side, false for Bob local side and Alice remote side
     * @param patternId the handshake pattern selecting the ML-KEM parameter set
     */
    public MLKEMDHState(boolean isAlice, NoiseInit.PatternID patternId)
    {
        this(isAlice, null, patternId);
    }

    /**
     * <p>Alice local side
     * @param hdh the key factory used to generate and load this side's key pair
     * @param patternId the handshake pattern selecting the ML-KEM parameter set
     */
    public MLKEMDHState(KeyFactory hdh, NoiseInit.PatternID patternId)
    {
        this(true, hdh, patternId);
    }

    /**
     * <p>
     * Selects the ML-KEM parameter set from the handshake pattern and allocates the key buffers.
     *
     * @param isAlice true for the initiator
     * @param hdh the key factory to clone
     * @param patternId the handshake pattern selecting the set
     */
    private MLKEMDHState(boolean isAlice, KeyFactory hdh, NoiseInit.PatternID patternId)
    {
        switch (patternId) {
            case IKHFS_512:
            case XKHFS_512:
            case XKHFS_512_SSU2:
            type = isAlice ? EncType.MLKEM512_X25519_INT : EncType.MLKEM512_X25519_CT;
            break;

            case IKHFS_768:
            case XKHFS_768:
            case XKHFS_768_SSU2:
            type = isAlice ? EncType.MLKEM768_X25519_INT : EncType.MLKEM768_X25519_CT;
            break;

            case IKHFS_1024:
            case XKHFS_1024:
            type = isAlice ? EncType.MLKEM1024_X25519_INT : EncType.MLKEM1024_X25519_CT;
            break;

            default:
            throw new IllegalArgumentException("Handshake pattern is not recognized");
        }
        publicKey = new byte [type.getPubkeyLen()];
        privateKey = isAlice ? new byte [type.getPrivkeyLen()] : null;
        mode = 0;
        _hdh = hdh;
    }

    /**
     * <p>Allocates the key buffers of a clone, with the parameter set and the
     * role of the state being cloned.
     *
     * @param isAlice true if the state being cloned holds a private key
     * @param typ the parameter set of the state being cloned
     * @param hdh the key factory to clone
     * @since 0.9.72+
     */
    private MLKEMDHState(boolean isAlice, EncType typ, KeyFactory hdh)
    {
        type = typ;
        publicKey = new byte [type.getPubkeyLen()];
        privateKey = isAlice ? new byte [type.getPrivkeyLen()] : null;
        mode = 0;
        _hdh = hdh;
    }

    @Override
    public void destroy() {
        clearKey();
    }

    @Override
    public String getDHName() {
        return "MLKEM";
    }

    /**
     * <p>Note: Alice/Bob sizes are different
     */
    @Override
    public int getPublicKeyLength() {
        return type.getPubkeyLen();
    }

    /**
     * <p>Note: Alice/Bob sizes are different
     * @return 0 for Bob
     * @deprecated
     */
    @Deprecated
    @Override
    public int getPrivateKeyLength() {
        return type.getPrivkeyLen();
    }

    @Override
    public int getSharedKeyLength() {
        return 32;
    }

    /**
     * <p>Alice local side ONLY
     */
    @Override
    public void generateKeyPair() {
        if (_hdh == null)
            throw new IllegalStateException("Don't keygen PQ on Bob side");
        KeyPair kp = _hdh.getKeys();
        System.arraycopy(kp.getPrivate().getData(), 0, privateKey, 0, type.getPrivkeyLen());
        System.arraycopy(kp.getPublic().getData(), 0, publicKey, 0, type.getPubkeyLen());
        mode = 0x03;
    }

    @Override
    public void getPublicKey(byte[] key, int offset) {
        System.arraycopy(publicKey, 0, key, offset, type.getPubkeyLen());
    }

    @Override
    public void setPublicKey(byte[] key, int offset) {
        System.arraycopy(key, offset, publicKey, 0, type.getPubkeyLen());
        if (privateKey != null)
            Arrays.fill(privateKey, (byte)0);
        mode = 0x01;
    }

    /**
     * <p>Not supported by this state, always throws.
     *
     * @deprecated
     */
    @Deprecated
    @Override
    public void getPrivateKey(byte[] key, int offset) {
            throw new UnsupportedOperationException();
    }

    /**
     * <p>Not supported by this state, always throws.
     *
     * @deprecated
     */
    @Deprecated
    @Override
    public void setKeys(byte[] privkey, int privoffset, byte[] pubkey, int puboffset) {
            throw new UnsupportedOperationException();
    }

    @Override
    public void setToNullPublicKey() {
        Arrays.fill(publicKey, (byte)0);
        if (privateKey != null)
            Arrays.fill(privateKey, (byte)0);
        mode = 0x01;
    }

    @Override
    public void clearKey() {
        Noise.destroy(publicKey);
        if (privateKey != null)
            Noise.destroy(privateKey);
        mode = 0;
    }

    @Override
    public boolean hasPublicKey() {
        return (mode & 0x01) != 0;
    }

    @Override
    public boolean hasPrivateKey() {
        return (mode & 0x02) != 0;
    }

    @Override
    public boolean isNullPublicKey() {
        if ((mode & 0x01) == 0)
            return false;
        int temp = 0;
        for (int index = 0; index < publicKey.length; ++index)
            temp |= publicKey[index];
        return temp == 0;
    }

    // I2P
    @Override
    public boolean hasEncodedPublicKey() {
        return false;
    }

    /**
     * <p>Not supported by this state, always throws.
     *
     * @deprecated
     */
    @Deprecated
    @Override
    public void getEncodedPublicKey(byte[] key, int offset) {
            throw new UnsupportedOperationException();
    }

    /**
     * <p>Side effect: If we are Bob, copies the ciphertext to our public key
     * so it may be written out in the message.
     *
     * @throws IllegalArgumentException on bad public key modulus
     */
    @Override
    public void calculate(byte[] sharedKey, int offset, DHState publicDH) {
        if (!(publicDH instanceof MLKEMDHState))
            throw new IllegalArgumentException("Incompatible DH algorithms");
        try {
            if (hasPrivateKey()) {
                // we are Alice
                byte[] sk = MLKEM.decaps(type, ((MLKEMDHState)publicDH).publicKey, privateKey);
                System.arraycopy(sk, 0, sharedKey, offset, sk.length);
            } else if (!hasPublicKey()) {
                // we are Bob
                byte[][] rv = MLKEM.encaps(type, ((MLKEMDHState)publicDH).publicKey);
                byte[] ct = rv[0];
                byte[] sk = rv[1];
                System.arraycopy(sk, 0, sharedKey, offset, sk.length);
                setPublicKey(ct, 0);
            } else {
                throw new IllegalStateException();
            }
        } catch (GeneralSecurityException gse) {
            throw new IllegalArgumentException(gse);
        }
    }

    @Override
    public void copyFrom(DHState other) {
        if (!(other instanceof MLKEMDHState))
            throw new IllegalStateException("Mismatched DH key objects");
        if (other == this)
            return;
        MLKEMDHState dh = (MLKEMDHState)other;
        if (dh.privateKey != null)
            System.arraycopy(dh.privateKey, 0, privateKey, 0, type.getPrivkeyLen());
        System.arraycopy(dh.publicKey, 0, publicKey, 0, type.getPubkeyLen());
        mode = dh.mode;
    }

    /**
     * <p>Copies the key material rather than the fields, so the clone owns
     * its own key arrays. A shallow clone shared the arrays with the state it
     * was made from, and either one clearing or overwriting a key changed the
     * other.
     * <p>I2P
     */
    @Override
    public MLKEMDHState clone() {
        MLKEMDHState rv = new MLKEMDHState(privateKey != null, type, _hdh);
        rv.copyFrom(this);
        return rv;
    }
}
