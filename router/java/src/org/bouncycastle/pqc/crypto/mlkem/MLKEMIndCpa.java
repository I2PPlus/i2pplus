package org.bouncycastle.pqc.crypto.mlkem;

import java.util.Arrays;
import org.bouncycastle.util.Util;

/**
 * <p>Indistinguishability under Chosen Plaintext Attack (IND-CPA) security for ML-KEM.
 * Provides key generation operations with IND-CPA security guarantees.
 */
class MLKEMIndCpa
{
    /** <p>The engine providing the primitives. */
    private MLKEMEngine engine;
    /** <p>The dimension K of the parameter set. */
    private int kyberK;
    /** <p>Public key size of the IND-CPA scheme. */
    private int indCpaPublicKeyBytes;
    /** <p>Size of an uncompressed polynomial vector. */
    private int polyVecBytes;
    /** <p>Ciphertext size of the IND-CPA scheme. */
    private int indCpaBytes;
    /** <p>Size of a compressed polynomial vector. */
    private int polyVecCompressedBytes;
    /** <p>Size of a compressed polynomial. */
    private int polyCompressedBytes;

    /** <p>The symmetric primitives for the hashing. */
    private Symmetric symmetric;

    /**
     * <p>Creates the IND-CPA layer, caching the sizes derived from the engine's parameter set.
     * @param engine the parameter set supplying the Kyber constants, sizes and symmetric primitives
     */
    public MLKEMIndCpa(MLKEMEngine engine)
    {
        this.engine = engine;
        this.kyberK = engine.getKyberK();
        this.indCpaPublicKeyBytes = engine.getKyberPublicKeyBytes();
        this.polyVecBytes = engine.getKyberPolyVecBytes();
        this.indCpaBytes = engine.getKyberIndCpaBytes();
        this.polyVecCompressedBytes = engine.getKyberPolyVecCompressedBytes();
        this.polyCompressedBytes = engine.getKyberPolyCompressedBytes();
        this.symmetric = engine.getSymmetric();

        KyberGenerateMatrixNBlocks =
            (
                (
                    12 * MLKEMEngine.KyberN
                        / 8 * (1 << 12)
                        / MLKEMEngine.KyberQ + symmetric.xofBlockBytes
                )
                    / symmetric.xofBlockBytes
            );
    }

    /**
     * <p>Generates IndCpa Key Pair
     *
     * @param d the 32-byte random seed from which the keypair is derived
     * @return KeyPair where each key is represented as bytes
     */
    byte[][] generateKeyPair(byte[] d)
    {
        PolyVec secretKey = new PolyVec(engine),
            publicKey = new PolyVec(engine),
            e = new PolyVec(engine);

        // (p, sigma) <- G(d || k)

        byte[] buf = new byte[64];
        symmetric.hash_g(buf, Util.append(d, (byte)kyberK));

        byte[] publicSeed = new byte[32]; // p in docs
        byte[] noiseSeed = new byte[32]; // sigma in docs
        System.arraycopy(buf, 0, publicSeed, 0, 32);
        System.arraycopy(buf, 32, noiseSeed, 0, 32);

        byte count = (byte)0;

        // Helper.printByteArray(buf);

        PolyVec[] aMatrix = new PolyVec[kyberK];

        int i;
        for (i = 0; i < kyberK; i++)
        {
            aMatrix[i] = new PolyVec(engine);
        }

        generateMatrix(aMatrix, publicSeed, false);

        for (i = 0; i < kyberK; i++)
        {
            secretKey.getVectorIndex(i).getEta1Noise(noiseSeed, count);

            count = (byte)(count + (byte)1);
        }

        for (i = 0; i < kyberK; i++)
        {
            e.getVectorIndex(i).getEta1Noise(noiseSeed, count);
            count = (byte)(count + (byte)1);
        }

        secretKey.polyVecNtt();

        e.polyVecNtt();

        for (i = 0; i < kyberK; i++)
        {
            PolyVec.pointwiseAccountMontgomery(publicKey.getVectorIndex(i), aMatrix[i], secretKey, engine);
            publicKey.getVectorIndex(i).convertToMont();
        }

        //    System.out.print("PublicKey PolyVec = [");
        //    Helper.printPolyVec(publicKey, kyberK);

        publicKey.addPoly(e);
        publicKey.reducePoly();

        return new byte[][]{packPublicKey(publicKey, publicSeed), packSecretKey(secretKey)};
    }

    /**
     * <p>
     * Encrypts a message under the IND-CPA public key, drawing all noise from the supplied coins.
     * @param publicKeyInput the packed encapsulation key, the compressed key vector then the 32-byte seed
     * @param msg the plaintext to encrypt, KyberIndCpaMsgBytes long
     * @param coins the 32-byte random coins supplying the encryption noise
     * @return the packed ciphertext, KyberIndCpaBytes long
     */
    public byte[] encrypt(byte[] publicKeyInput, byte[] msg, byte[] coins)
    {
        int i;
        byte[] seed;
        byte nonce = (byte)0;
        PolyVec sp = new PolyVec(engine),
            publicKeyPolyVec = new PolyVec(engine),
            errorPolyVector = new PolyVec(engine),
            bp = new PolyVec(engine);
        PolyVec[] aMatrixTranspose = new PolyVec[engine.getKyberK()];
        Poly errorPoly = new Poly(engine),
            v = new Poly(engine),
            k = new Poly(engine);

        seed = unpackPublicKey(publicKeyPolyVec, publicKeyInput);

        k.fromMsg(msg);

        for (i = 0; i < kyberK; i++)
        {
            aMatrixTranspose[i] = new PolyVec(engine);
        }

        generateMatrix(aMatrixTranspose, seed, true);

        for (i = 0; i < kyberK; i++)
        {
            sp.getVectorIndex(i).getEta1Noise(coins, nonce);
            nonce = (byte)(nonce + (byte)1);
        }

        for (i = 0; i < kyberK; i++)
        {
            errorPolyVector.getVectorIndex(i).getEta2Noise(coins, nonce);
            nonce = (byte)(nonce + (byte)1);
        }
        errorPoly.getEta2Noise(coins, nonce);

        sp.polyVecNtt();

        for (i = 0; i < kyberK; i++)
        {

            PolyVec.pointwiseAccountMontgomery(bp.getVectorIndex(i), aMatrixTranspose[i], sp, engine);
        }

        PolyVec.pointwiseAccountMontgomery(v, publicKeyPolyVec, sp, engine);

        bp.polyVecInverseNttToMont();

        v.polyInverseNttToMont();

        bp.addPoly(errorPolyVector);

        v.addCoeffs(errorPoly);
        v.addCoeffs(k);

        bp.reducePoly();
        v.reduce();

        byte[] outputCipherText = packCipherText(bp, v);

        return outputCipherText;
    }

    /**
     * <p>Packs the two parts into the ciphertext.
     *
     * @param b the vector part
     * @param v the polynomial part
     * @return the packed ciphertext
     */
    private byte[] packCipherText(PolyVec b, Poly v)
    {
        byte[] outBuf = new byte[indCpaBytes];
        System.arraycopy(b.compressPolyVec(), 0, outBuf, 0, polyVecCompressedBytes);
        System.arraycopy(v.compressPoly(), 0, outBuf, polyVecCompressedBytes, polyCompressedBytes);
        // System.out.print("outBuf = [");
        // Helper.printByteArray(outBuf);
        return outBuf;
    }

    /**
     * <p>Unpacks the ciphertext into its two parts.
     *
     * @param b the vector part to fill
     * @param v the polynomial part to fill
     * @param cipherText the packed ciphertext
     */
    private void unpackCipherText(PolyVec b, Poly v, byte[] cipherText)
    {
        byte[] compressedPolyVecCipherText = Arrays.copyOfRange(cipherText, 0, engine.getKyberPolyVecCompressedBytes());
        b.decompressPolyVec(compressedPolyVecCipherText);

        byte[] compressedPolyCipherText = Arrays.copyOfRange(cipherText, engine.getKyberPolyVecCompressedBytes(), cipherText.length);
        v.decompressPoly(compressedPolyCipherText);
    }

    /**
     * <p>Packs a public key vector and its seed into the encapsulation key wire format.
     * @param publicKeyPolyVec the key vector to serialize, filled in by this call
     * @param seed the 32-byte public seed appended after the key vector
     * @return the packed encapsulation key, KyberPublicKeyBytes long
     */
    public byte[] packPublicKey(PolyVec publicKeyPolyVec, byte[] seed)
    {
        byte[] buf = new byte[indCpaPublicKeyBytes];
        System.arraycopy(publicKeyPolyVec.toBytes(), 0, buf, 0, polyVecBytes);
        System.arraycopy(seed, 0, buf, polyVecBytes, MLKEMEngine.KyberSymBytes);
        return buf;
    }

    /**
     * <p>Splits a packed encapsulation key into its key vector and its trailing public seed.
     * @param publicKeyPolyVec the destination for the key vector in the leading bytes, before the seed
     * @param publicKey the packed encapsulation key to split
     * @return the trailing KyberSymBytes-byte public seed
     */
    public byte[] unpackPublicKey(PolyVec publicKeyPolyVec, byte[] publicKey)
    {
        byte[] outputSeed = new byte[MLKEMEngine.KyberSymBytes];
        publicKeyPolyVec.fromBytes(publicKey);
        System.arraycopy(publicKey, polyVecBytes, outputSeed, 0, MLKEMEngine.KyberSymBytes);
        return outputSeed;
    }

    /**
     * <p>Packs a secret key vector into the decapsulation key wire format.
     * @param secretKeyPolyVec the decapsulation key vector to serialize
     * @return the packed decapsulation key, KyberIndCpaSecretKeyBytes long
     */
    public byte[] packSecretKey(PolyVec secretKeyPolyVec)
    {
        return secretKeyPolyVec.toBytes();
    }

    /**
     * <p>Deserializes a packed decapsulation key into the destination vector.
     * @param secretKeyPolyVec the destination for the deserialized key vector
     * @param secretKey the packed decapsulation key
     */
    public void unpackSecretKey(PolyVec secretKeyPolyVec, byte[] secretKey)
    {
        secretKeyPolyVec.fromBytes(secretKey);
    }

    /**
     * <p>Number of XOF blocks squeezed per matrix entry, computed once in the constructor.
     */
    public final int KyberGenerateMatrixNBlocks;

    /**
     * <p>Expands a 32-byte seed into the KyberK by KyberK public matrix A by rejection sampling.
     * @param aMatrix the KyberK by KyberK matrix to fill, one PolyVec per row
     * @param seed the 32-byte seed absorbed by the XOF to expand the matrix
     * @param transposed true to swap the row and column indices, producing the transposed matrix used by encryption
     */
    public void generateMatrix(PolyVec[] aMatrix, byte[] seed, boolean transposed)
    {
        int i, j, k, ctr, off;
        byte[] buf = new byte[KyberGenerateMatrixNBlocks * symmetric.xofBlockBytes + 2];
        for (i = 0; i < kyberK; i++)
        {
            for (j = 0; j < kyberK; j++)
            {
                if (transposed)
                {
                    symmetric.xofAbsorb(seed, (byte) i, (byte) j);
                }
                else
                {
                    symmetric.xofAbsorb(seed, (byte) j, (byte) i);
                }
                symmetric.xofSqueezeBlocks(buf, 0, symmetric.xofBlockBytes * KyberGenerateMatrixNBlocks);

                int buflen = KyberGenerateMatrixNBlocks * symmetric.xofBlockBytes;
                ctr = rejectionSampling(aMatrix[i].getVectorIndex(j), 0, MLKEMEngine.KyberN, buf, buflen);

                while (ctr < MLKEMEngine.KyberN)
                {
                    off = buflen % 3;
                    for (k = 0; k < off; k++)
                    {
                        buf[k] = buf[buflen - off + k];
                    }
                    symmetric.xofSqueezeBlocks(buf, off, symmetric.xofBlockBytes * 2);
                    buflen = off + symmetric.xofBlockBytes;
                    // Error in code Section Unsure
                    ctr += rejectionSampling(aMatrix[i].getVectorIndex(j), ctr, MLKEMEngine.KyberN - ctr, buf, buflen);
                }
            }
        }

    }

    /**
     * <p>Fills the polynomial by rejection sampling.
     *
     * @param outputBuffer the polynomial to fill
     * @param coeffOff where to start writing coefficients
     * @param len the number of coefficients to read
     * @param inpBuf the random bytes to sample from
     * @param inpBufLen the length of the random bytes
     * @return the number of input bytes consumed
     */
    private static int rejectionSampling(Poly outputBuffer, int coeffOff, int len, byte[] inpBuf, int inpBufLen)
    {
        int ctr, pos;
        short val0, val1;
        ctr = pos = 0;
        while (ctr < len && pos + 3 <= inpBufLen)
        {
            val0 = (short)(((((short)(inpBuf[pos] & 0xFF)) >> 0) | (((short)(inpBuf[pos + 1] & 0xFF)) << 8)) & 0xFFF);
            val1 = (short)(((((short)(inpBuf[pos + 1] & 0xFF)) >> 4) | (((short)(inpBuf[pos + 2] & 0xFF)) << 4)) & 0xFFF);
            pos = pos + 3;
            if (val0 < (short)MLKEMEngine.KyberQ)
            {
                outputBuffer.setCoeffIndex(coeffOff + ctr, (short)val0);
                ctr++;
            }
            if (ctr < len && val1 < (short)MLKEMEngine.KyberQ)
            {
                outputBuffer.setCoeffIndex(coeffOff + ctr, (short)val1);
                ctr++;
            }
        }
        return ctr;

    }

    /**
     * <p>Decrypts a ciphertext under the IND-CPA secret key, recovering the plaintext.
     * @param secretKey the packed decapsulation key
     * @param cipherText the packed ciphertext to decrypt
     * @return the recovered plaintext, KyberIndCpaMsgBytes long
     */
    public byte[] decrypt(byte[] secretKey, byte[] cipherText)
    {
        // DELIBERATE DEVIATION from Bouncy Castle 1.81: upstream allocates an
        // outputMessage array here, never reads it, and reassigns it from
        // toMsg() at the return. Dropping the dead allocation is inert, and
        // everything else in this file is kept upstream byte-for-byte so a
        // future sync stays a clean diff.
        PolyVec bp = new PolyVec(engine), secretKeyPolyVec = new PolyVec(engine);
        Poly v = new Poly(engine), mp = new Poly(engine);

        unpackCipherText(bp, v, cipherText);

        unpackSecretKey(secretKeyPolyVec, secretKey);

        bp.polyVecNtt();

        PolyVec.pointwiseAccountMontgomery(mp, secretKeyPolyVec, bp, engine);

        mp.polyInverseNttToMont();

        mp.polySubtract(v);

        mp.reduce();

        return mp.toMsg();
    }

}
