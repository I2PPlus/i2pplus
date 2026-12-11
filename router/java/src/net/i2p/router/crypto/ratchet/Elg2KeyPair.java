package net.i2p.router.crypto.ratchet;

import net.i2p.crypto.KeyPair;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;

/**
 * <p>X25519 key pair with pre-calculated Elligator2-encoded public key.
 *
 * @since 0.9.44
 */
public class Elg2KeyPair extends KeyPair {

    /** <p>The key in its encoded form. */
    private final byte[] encoded;

    /**
     * <p>Key pair from the given keys and the pre-encoded public key.
     *
     * @param publicKey the public key
     * @param privateKey the private key
     * @param enc the encoded Elligator2 public key
     */
    public Elg2KeyPair(PublicKey publicKey, PrivateKey privateKey, byte[] enc) {
        super(publicKey, privateKey);
        encoded = enc;
    }

    /**
     * <p>The pre-calculated Elligator2-encoded public key.
     *
     * @return the encoded Elligator2 public key
     */
    public byte[] getEncoded() {
        return encoded;
    }
}
