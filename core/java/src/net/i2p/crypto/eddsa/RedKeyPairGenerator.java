package net.i2p.crypto.eddsa;

import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec;
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec;
import net.i2p.util.RandomSource;

import java.security.KeyPair;

/**
 * <p>Default keysize is 256 (Ed25519).
 *
 * @since 0.9.39
 */
public final class RedKeyPairGenerator extends KeyPairGenerator {

    /**
     * <p>An uninitialised generator; {@link #generateKeyPair()} falls back to the default key
     * size and the global RandomSource if the caller has not called initialize().
     */
    public RedKeyPairGenerator() {}

    @Override
    public KeyPair generateKeyPair() {
        if (!initialized) initialize(DEFAULT_KEYSIZE, RandomSource.getInstance());

        // 64 bytes
        byte[] seed = new byte[edParams.getCurve().getField().getb() / 4];
        random.nextBytes(seed);
        byte[] b = EdDSABlinding.reduce(seed);

        EdDSAPrivateKeySpec privKey = new EdDSAPrivateKeySpec(b, null, edParams);
        EdDSAPublicKeySpec pubKey = new EdDSAPublicKeySpec(privKey.getA(), edParams);

        return new KeyPair(new EdDSAPublicKey(pubKey), new EdDSAPrivateKey(privKey));
    }
}
