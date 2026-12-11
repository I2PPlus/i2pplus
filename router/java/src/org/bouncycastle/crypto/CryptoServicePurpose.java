package org.bouncycastle.crypto;

/**
 * <p>Enumeration of cryptographic service purposes.
 * Defines the intended use case for cryptographic operations.
 */
public enum CryptoServicePurpose
{
    /** <p>Key agreement protocol */
    AGREEMENT,
    /** <p>Encryption operation */
    ENCRYPTION,
    /** <p>Decryption operation */
    DECRYPTION,
    /** <p>Key generation */
    KEYGEN,
    /** <p>Signing operation (for signatures and digests) */
    SIGNING,
    /** <p>Verification operation */
    VERIFYING,
    /** <p>Authentication operation (for MACs and digests) */
    AUTHENTICATION,
    /** <p>Verification operation */
    VERIFICATION,
    /** <p>Pseudo-random function */
    PRF,
    /** <p>Any purpose */
    ANY
}
