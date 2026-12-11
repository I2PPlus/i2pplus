package org.bouncycastle.pqc.crypto.mlkem;

/**
 * <p>Extractor for ML-KEM private key operations.
 * Provides functionality to extract shared secrets from encapsulated data using private keys.
 */
public class MLKEMExtractor
{
    /** <p>The private key decapsulating the secret. */
    private final MLKEMPrivateKeyParameters privateKey;
    /** <p>The ML-KEM engine doing the work. */
    private final MLKEMEngine engine;

    /**
     * <p>Creates a new MLKEMExtractor instance.
     *
     * @param privateKey the private key to use for decapsulation
     */
    public MLKEMExtractor(MLKEMPrivateKeyParameters privateKey)
    {
        if (privateKey == null)
        {
            throw new NullPointerException("'privateKey' cannot be null");
        }

        this.privateKey = privateKey;
        this.engine = privateKey.getParameters().getEngine();
    }

    /**
     * <p>Extract the shared secret from the encapsulated data.
     *
     * @param encapsulation the encapsulated data
     * @return the shared secret
     */
    public byte[] extractSecret(byte[] encapsulation)
    {
        return engine.kemDecrypt(privateKey.getEncoded(), encapsulation);
    }

    /**
     * <p>Get the encapsulation length.
     *
     * @return the encapsulation length in bytes
     */
    public int getEncapsulationLength()
    {
        return engine.getCryptoCipherTextBytes();
    }
}
