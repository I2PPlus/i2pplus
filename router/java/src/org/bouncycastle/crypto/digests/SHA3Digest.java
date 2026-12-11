package org.bouncycastle.crypto.digests;


import org.bouncycastle.crypto.CryptoServicePurpose;

/**
 * <p>
 * Implementation of SHA-3 based on following KeccakNISTInterface.c from <a href="https://keccak.team/">keccak.team</a>
 * <p>
 * Following the naming conventions used in the C source code to enable easy review of the implementation.
 */
public class SHA3Digest
    extends KeccakDigest
{
    /**
     * <p>Rejects a bit length that is not a multiple of 8.
     *
     * @param bitLength the length to check
     * @return the length, if valid
     */
    private static int checkBitLength(int bitLength)
    {
        switch (bitLength)
        {
        case 224:
        case 256:
        case 384:
        case 512:
            return bitLength;
        default:
            throw new IllegalArgumentException("'bitLength' " + bitLength + " not supported for SHA-3");
        }
    }

    /**
     * <p>SHA3Digest.
     */
    public SHA3Digest()
    {
        this(256, CryptoServicePurpose.ANY);
    }

    /**
     * <p>SHA3Digest.
     *
     * @param purpose the intended use of this digest, carried to the crypto
     *                services registrar when the digest is registered
     */
    public SHA3Digest(CryptoServicePurpose purpose)
    {
        this(256, purpose);
    }

    /**
     * <p>SHA3Digest.
     *
     * @param bitLength the digest size in bits, one of 224, 256, 384 or 512
     */
    public SHA3Digest(int bitLength)
    {
        super(checkBitLength(bitLength), CryptoServicePurpose.ANY);
    }

    /**
     * <p>SHA3Digest.
     *
     * @param bitLength the digest size in bits, one of 224, 256, 384 or 512
     * @param purpose the intended use of this digest, carried to the crypto
     *                services registrar when the digest is registered
     */
    public SHA3Digest(int bitLength, CryptoServicePurpose purpose)
    {
        super(checkBitLength(bitLength), purpose);
    }

    /**
     * <p>SHA3Digest.
     *
     * @param source the digest to copy the sponge state from, so a partially
     *               absorbed message can be continued in the new instance
     */
    public SHA3Digest(SHA3Digest source)
    {
        super(source);
    }

    /**
     * <p>Names the digest by family and output size, e.g. "SHA3-256".
     */
    public String getAlgorithmName()
    {
        return "SHA3-" + fixedOutputLength;
    }

    /**
     * <p>Pad the sponge and squeeze out the digest.
     */
    public int doFinal(byte[] out, int outOff)
    {
        absorbBits(0x02, 2);

        return super.doFinal(out,  outOff);
    }

    /*
     * TODO Possible API change to support partial-byte suffixes.
     */
    /**
     * <p>Pad and squeeze out the digest for a message ending mid-byte.
     */
    protected int doFinal(byte[] out, int outOff, byte partialByte, int partialBits)
    {
        if (partialBits < 0 || partialBits > 7)
        {
            throw new IllegalArgumentException("'partialBits' must be in the range [0,7]");
        }

        int finalInput = (partialByte & ((1 << partialBits) - 1)) | (0x02 << partialBits);
        int finalBits = partialBits + 2;

        if (finalBits >= 8)
        {
            absorb((byte)finalInput);
            finalBits -= 8;
            finalInput >>>= 8;
        }

        return super.doFinal(out, outOff, (byte)finalInput, finalBits);
    }
}
