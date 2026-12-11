package net.i2p.crypto;

import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;

/**
 * <p>A pair of I2P cryptographic keys consisting of a public key and corresponding private key.
 * <p>
 * This class provides a type-safe container for I2P key pairs, similar to
 * {@link java.security.KeyPair} but specifically designed for I2P's cryptographic
 * operations including encryption, decryption, and digital signatures within the I2P network.
 * <p>The public key is used for encryption and signature verification,
 * while the private key is used for decryption and signing operations.</p>
 *
 * @since 0.9.38
 */
public class KeyPair {

    /** <p>The public half of the pair. */
    private final PublicKey pub;
    /** <p>The private half of the pair. */
    private final PrivateKey priv;

    /**
     * <p>Non-null, same EncType as privateKey.
     * @param publicKey non-null, same EncType as privateKey
     * @param privateKey non-null, same EncType as publicKey
     */
    public KeyPair(PublicKey publicKey, PrivateKey privateKey) {
        pub = publicKey;
        priv = privateKey;
        if (pub.getType() != priv.getType()) throw new IllegalArgumentException();
    }


    /**
     * <p>Public key of this keypair.
     * @return the public key
     */
    public PublicKey getPublic() {
        return pub;
    }


    /**
     * <p>Private key of this keypair.
     * @return the private key
     */
    public PrivateKey getPrivate() {
        return priv;
    }
}
