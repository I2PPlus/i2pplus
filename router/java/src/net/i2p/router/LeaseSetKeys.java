package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import net.i2p.crypto.EncType;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKey;
import net.i2p.data.SigningPrivateKey;

/**
 * <p>Wrap up the keys given to the router when a destination connects to it.
 * Used by {@link KeyManager}, ClientMessageEventListener, GarlicMessageReceiver.
 */
public class LeaseSetKeys {
    /** <p>Key that revokes the lease set. */
    private final SigningPrivateKey _revocationKey;
    /** <p>The ElGamal decryption key. */
    private final PrivateKey _decryptionKey;
    /** <p>The ECIES decryption key. */
    private final PrivateKey _decryptionKeyEC;
    /** <p>The post-quantum decryption key. */
    private final PrivateKey _decryptionKeyPQ;

    /**
     * <p>Unmodifiable, ElGamal only.
     *
     * @since 0.9.44
     */
    public static final Set<EncType> SET_ELG = Collections.unmodifiableSet(EnumSet.of(EncType.ELGAMAL_2048));
    /**
     * <p>Unmodifiable, ECIES-X25519 only.
     */
    public static final Set<EncType> SET_EC = Collections.unmodifiableSet(EnumSet.of(EncType.ECIES_X25519));
    /**
     * <p>Unmodifiable, ElGamal and ECIES-X25519.
     */
    public static final Set<EncType> SET_BOTH = Collections.unmodifiableSet(EnumSet.of(EncType.ELGAMAL_2048, EncType.ECIES_X25519));
    /** <p>The empty set, for a lease set that accepts nothing. */
    private static final Set<EncType> SET_NONE = Collections.emptySet();
    /**
     * <p>Unmodifiable, PQ only.
     */
    public static final Set<EncType> SET_PQ1 = Collections.unmodifiableSet(EnumSet.of(EncType.MLKEM512_X25519));
    /**
     * <p>Unmodifiable, PQ only.
     */
    public static final Set<EncType> SET_PQ2 = Collections.unmodifiableSet(EnumSet.of(EncType.MLKEM768_X25519));
    /**
     * <p>Unmodifiable, PQ only.
     */
    public static final Set<EncType> SET_PQ3 = Collections.unmodifiableSet(EnumSet.of(EncType.MLKEM1024_X25519));
    /**
     * <p>Unmodifiable, ECIES-X25519 and PQ only.
     */
    public static final Set<EncType> SET_EC_PQ1 = Collections.unmodifiableSet(EnumSet.of(EncType.ECIES_X25519, EncType.MLKEM512_X25519));
    /**
     * <p>Unmodifiable, ECIES-X25519 and PQ only.
     */
    public static final Set<EncType> SET_EC_PQ2 = Collections.unmodifiableSet(EnumSet.of(EncType.ECIES_X25519, EncType.MLKEM768_X25519));
    /**
     * <p>Unmodifiable, ECIES-X25519 and PQ only.
     */
    public static final Set<EncType> SET_EC_PQ3 = Collections.unmodifiableSet(EnumSet.of(EncType.ECIES_X25519, EncType.MLKEM1024_X25519));
    /**
     * <p>Unmodifiable, ECIES-X25519 and PQ only.
     */
    public static final Set<EncType> SET_EC_PQ_ALL = Collections.unmodifiableSet(EnumSet.of(EncType.ECIES_X25519, EncType.MLKEM512_X25519, EncType.MLKEM768_X25519, EncType.MLKEM1024_X25519));

    /**
     * <p>Client with a single key.
     *
     * @param dest not read; the LeaseSetKeys constructor shares its
     * signature with the server-side variant
     * @param revocationKey unused, may be null
     * @param decryptionKey non-null
     */
    public LeaseSetKeys(Destination dest, SigningPrivateKey revocationKey, PrivateKey decryptionKey) {
        _revocationKey = revocationKey;
        EncType type = decryptionKey.getType();
        if (type == EncType.ELGAMAL_2048) {
            _decryptionKey = decryptionKey;
            _decryptionKeyEC = null;
            _decryptionKeyPQ = null;
        } else if (type == EncType.ECIES_X25519) {
            _decryptionKey = null;
            _decryptionKeyEC = decryptionKey;
            _decryptionKeyPQ = null;
        } else if (type.isPQ()) {
            _decryptionKey = null;
            _decryptionKeyEC =null;
            _decryptionKeyPQ = decryptionKey;
        } else {
            throw new IllegalArgumentException("Unknown type " + type);
        }
    }

    /**
     * <p>Client with multiple keys
     * <p>
     * The ONLY valid combinations are X25519 + ElG or X25519 + (MLKEM512 OR MLKEM768 OR MLKEM1024).
     * Other combinations will throw IllegalArgumentException.
     *
     * @param dest not read; the LeaseSetKeys constructor shares its
     *             signature with the server-side variant
     * @param revocationKey unused, may be null
     * @param decryptionKeys non-null, non-empty
     * @throws IllegalArgumentException if the list is empty, holds two keys of the same
     *                                  encryption type, mixes ElGamal with a PQ key, or holds an unrecognized type
     * @since 0.9.44
     */
    public LeaseSetKeys(Destination dest, SigningPrivateKey revocationKey, List<PrivateKey> decryptionKeys) {
        if (decryptionKeys.isEmpty())
            throw new IllegalArgumentException("no keys");
        _revocationKey = revocationKey;
        PrivateKey elg = null;
        PrivateKey ec = null;
        PrivateKey pq = null;
        for (PrivateKey pk : decryptionKeys) {
            EncType type = pk.getType();
            if (type == EncType.ELGAMAL_2048) {
                if (elg != null)
                    throw new IllegalArgumentException("Multiple keys same type");
                if (pq != null)
                    throw new IllegalArgumentException("Invalid combination ElG + PQ");
                elg = pk;
            } else if (type == EncType.ECIES_X25519) {
                if (ec != null)
                    throw new IllegalArgumentException("Multiple keys same type");
                ec = pk;
            } else if (type.isPQ()) {
                if (pq != null)
                    throw new IllegalArgumentException("Multiple keys same type");
                if (elg != null)
                    throw new IllegalArgumentException("Invalid combination ElG + PQ");
                pq = pk;
            } else {
                throw new IllegalArgumentException("Unknown type " + type);
            }
        }
        _decryptionKey = elg;
        _decryptionKeyEC = ec;
        _decryptionKeyPQ = pq;
    }

    /**
     * <p>Key with which a LeaseSet can be revoked (by republishing it with no Leases)
     * <p>
     * Deprecated, unused.
     * @return the revocation key
     */
    public SigningPrivateKey getRevocationKey() { return _revocationKey; }

    /**
     * <p>Decryption key which can open up garlic messages encrypted to the
     * LeaseSet's public key.  This is used because the general public does not
     * know on what router the destination is connected and as such can't encrypt
     * to that router's normal public key.
     *
     * @return ElGamal key or null if the LS does not support ElGamal
     */
    public PrivateKey getDecryptionKey() { return _decryptionKey; }

    /**
     * <p>Decryption key which can open up garlic messages encrypted to the
     * LeaseSet's public key.  This is used because the general public does not
     * know on what router the destination is connected and as such can't encrypt
     * to that router's normal public key.
     *
     * @param type encryption type whose matching key is wanted; a PQ type must match the stored key
     * @return key of the specified type or null if the LS does not support that type
     * @since 0.9.44
     */
    public PrivateKey getDecryptionKey(EncType type) {
        if (type == EncType.ELGAMAL_2048)
            return _decryptionKey;
        if (type == EncType.ECIES_X25519)
            return _decryptionKeyEC;
        if (type.isPQ() && _decryptionKeyPQ != null && _decryptionKeyPQ.getType() == type)
            return _decryptionKeyPQ;
        return null;
    }

    /**
     * <p>The PQ decryption key of any type, or null if the LS does not support PQ.
     *
     * @return PQ key (any type) or null if the LS does not support PQ
     * @since 0.9.67
     */
    public PrivateKey getPQDecryptionKey() { return _decryptionKeyPQ; }

    /**
     * <p>Do we support this type of encryption?
     *
     * @param type the encryption type to test; true comes back when a key of that type is present
     * @return true if a key of that type is held; false for an unrecognized type
     * @since 0.9.44
     */
    public boolean isSupported(EncType type) {
        if (type == EncType.ELGAMAL_2048)
            return _decryptionKey != null;
        if (type == EncType.ECIES_X25519)
            return _decryptionKeyEC != null;
        if (type.isPQ())
            return _decryptionKeyPQ != null && _decryptionKeyPQ.getType() == type;
        return false;
    }

    /**
     * <p>The types of encryption supported by this LeaseSet.
     *
     * @return the supported encryption
     * @since 0.9.44
     */
    public Set<EncType> getSupportedEncryption() {
        if (_decryptionKey != null)
            return (_decryptionKeyEC != null) ? SET_BOTH : SET_ELG;
        if (_decryptionKeyPQ != null) {
            if (_decryptionKeyEC != null) {
                switch (_decryptionKeyPQ.getType()) {
                  case MLKEM512_X25519:
                    return SET_EC_PQ1;
                  case MLKEM768_X25519:
                    return SET_EC_PQ2;
                  case MLKEM1024_X25519:
                    return SET_EC_PQ3;
                  default:
                    break;
                }
            } else {
                switch (_decryptionKeyPQ.getType()) {
                  case MLKEM512_X25519:
                    return SET_PQ1;
                  case MLKEM768_X25519:
                    return SET_PQ2;
                  case MLKEM1024_X25519:
                    return SET_PQ3;
                  default:
                    break;
                }
            }
        }
        return (_decryptionKeyEC != null) ? SET_EC : SET_NONE;
    }
}
