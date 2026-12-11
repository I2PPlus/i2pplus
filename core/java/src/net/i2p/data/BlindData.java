package net.i2p.data;

import net.i2p.I2PAppContext;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.SigType;

import java.time.Instant;

/**
 * <p>Cache data for EdDSA key blinding as specified in
 * <a href="https://i2p.net/en/proposals/123-new-netdb-entries/">Proposal 123: New NetDb Entries</a>.
 * <p>BlindData provides the infrastructure for cryptographic key blinding in I2P:</p>
 * <ul>
 * <li>Manages blinded and unblinded EdDSA signing key pairs</li>
 * <li>Supports multiple authentication methods for encrypted LeaseSets</li>
 * <li>Caches computed blinded keys and related metadata</li>
 * <li>Handles time-based key rotation and expiration</li>
 * <li>Generates blinded destination addresses (.b32.i2p)</li>
 * </ul>
 * <p><strong>Key Components:</strong></p>
 * <ul>
 * <li><strong>Key Blinding:</strong> Transforms clear signing keys into blinded equivalents</li>
 * <li><strong>Authentication:</strong> Supports DH, PSK, and no-authentication modes</li>
 * <li><strong>Caching:</strong> Stores computed values to avoid expensive recalculation</li>
 * <li><strong>Address Generation:</strong> Creates blinded .b32 addresses for services</li>
 * </ul>
 * <p><strong>Authentication Types:</strong></p>
 * <ul>
 * <li>{@link #AUTH_NONE} - No authentication required</li>
 * <li>{@link #AUTH_DH} - Diffie-Hellman key exchange for per-client keys</li>
 * <li>{@link #AUTH_PSK} - Pre-shared key authentication</li>
 * </ul>
 * <p><strong>Usage Scenarios:</strong></p>
 * <ul>
 * <li><strong>Encrypted LeaseSets:</strong> Generate blinded keys for restricted access</li>
 * <li><strong>Destination Blinding:</strong> Create anonymous service endpoints</li>
 * <li><strong>Access Control:</strong> Implement authentication for private services</li>
 * <li><strong>Key Rotation:</strong> Manage time-based blinded key updates</li>
 * </ul>
 * <p><strong>Security Considerations:</strong></p>
 * <ul>
 * <li>Blinded keys provide unlinkability between clear and blinded identities</li>
 * <li>Authentication data must be securely stored and transmitted</li>
 * <li>Key rotation intervals should balance security and usability</li>
 * <li>Proper validation of blinded signatures is essential</li>
 * </ul>
 * <p><strong>Implementation Status:</strong> PRELIMINARY - Subject to change as proposal evolves.</p>
 *
 * @since 0.9.40
 */
public class BlindData {

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The clear signing key of the destination. */
    private final SigningPublicKey _clearSPK;
    /** <p>The secret code required to use the destination. */
    private final String _secret;
    /** <p>The blinded signing key, once calculated. */
    private volatile SigningPublicKey _blindSPK;
    /** <p>The signature type of the blinded key. */
    private final SigType _blindType;
    /** <p>The authorization type of the destination. */
    private final int _authType;
    /** <p>The key proving the authorization, if any. */
    private final PrivateKey _authKey;
    /** <p>The hash of the blinded destination. */
    private volatile Hash _blindHash;
    /** <p>The blinding private key, for the server side. */
    private volatile SigningPrivateKey _alpha;
    /** <p>The blinded destination, once calculated. */
    private volatile Destination _dest;
    /** <p>Modifier for the blinded routing key derivation. */
    private volatile long _routingKeyGenMod;
    /** <p>True if the secret code must be presented. */
    private volatile boolean _secretRequired;
    /** <p>True if the authorization key must be presented. */
    private volatile boolean _authRequired;
    /** <p>When the blind data was created. */
    private volatile long _date;
    /** <p>When the blind data expires. */
    private volatile long _expiration;
    /** <p>Cached base32 address of the destination. */
    private volatile String _b32;

    /**
     * <p>Bits 3-0 including per-client bit.
     *
     * @since 0.9.41
     */
    public static final int AUTH_NONE = 0;

    /**
     * <p>Bits 3-0 including per-client bit.
     *
     * @since 0.9.41
     */
    public static final int AUTH_DH = 1;

    /**
     * <p>Bits 3-0 including per-client bit.
     *
     * @since 0.9.41
     */
    public static final int AUTH_PSK = 3;

    /**
     * <p>Enabled, unspecified type.
     *
     * @since 0.9.41
     */
    public static final int AUTH_ON = 999;

    /**
     * <p>How long a blinded destination is kept once it has been looked up, when using
     * it takes something the client has to hold - a private key or a lookup password.
     * A year, so a destination the operator keeps is not re-blinded every few months.
     *
     * @since 0.9.72+
     */
    public static final long AUTHENTICATED_LIFETIME = 365L * 24 * 60 * 60 * 1000;

    /**
     * <p>How long a blinded destination is kept once it has been looked up, when nothing
     * has to be held to use it. Three months, so a destination whose key or secret the
     * operator rotates is retired without a manual flush.
     *
     * @since 0.9.72+
     */
    public static final long UNAUTHENTICATED_LIFETIME = 90L * 24 * 60 * 60 * 1000;

    /**
     * <p>How long a freshly minted BlindData should be kept, so the two places that mint
     * one - the console's blinding-info form and a name lookup of a b32 address -
     * stamp the same lifetime.
     *
     * @param authRequired whether a private key is needed to use the destination
     * @param secretRequired whether a lookup password is needed
     * @return the lifetime in ms, one of the two constants above
     * @since 0.9.72+
     */
    public static long lifetime(boolean authRequired, boolean secretRequired) {
        return authRequired || secretRequired ? AUTHENTICATED_LIFETIME : UNAUTHENTICATED_LIFETIME;
    }

    /**
     * <p>Creates a new BlindData instance for the given destination.
     *
     * @param ctx the application context
     * @param dest the destination, whose signing public key is the one blinded; must be non-null
     * @param blindType the type of blinded signature
     * @param secret may be null or zero-length
     * @throws IllegalArgumentException on various errors
     */
    public BlindData(I2PAppContext ctx, Destination dest, SigType blindType, String secret) {
        this(ctx, dest, blindType, secret, AUTH_NONE, null);
    }

    /**
     * <p>Creates a new BlindData instance for the given destination with authentication.
     *
     * @param ctx the application context
     * @param dest the destination, whose signing public key is the one blinded; must be non-null
     * @param blindType the type of blinded signature
     * @param secret may be null or zero-length
     * @param authType the authentication type
     * @param authKey the authentication key
     * @throws IllegalArgumentException on various errors
     * @since 0.9.41
     */
    public BlindData(I2PAppContext ctx, Destination dest, SigType blindType, String secret, int authType, PrivateKey authKey) {
        this(ctx, dest.getSigningPublicKey(), blindType, secret, authType, authKey);
        _dest = dest;
    }

    /**
     * <p>Creates a new BlindData instance for the given signing public key.
     *
     * @param ctx the application context
     * @param spk the signing public key
     * @param blindType the type of blinded signature
     * @param secret may be null or zero-length
     * @throws IllegalArgumentException on various errors
     */
    public BlindData(I2PAppContext ctx, SigningPublicKey spk, SigType blindType, String secret) {
        this(ctx, spk, blindType, secret, AUTH_NONE, null);
    }

    /**
     * <p>Creates a new BlindData instance for the given signing public key with authentication.
     *
     * @param ctx the application context
     * @param spk the signing public key
     * @param blindType the type of blinded signature
     * @param secret may be null or zero-length
     * @param authType the authentication type
     * @param authKey the authentication key
     * @throws IllegalArgumentException on various errors
     * @since 0.9.41
     */
    public BlindData(I2PAppContext ctx, SigningPublicKey spk, SigType blindType, String secret, int authType, PrivateKey authKey) {
        _context = ctx;
        _clearSPK = spk;
        _blindType = blindType;
        _secret = secret;
        // fix, previous default was -1
        if (authType < 0) authType = AUTH_NONE;
        if ((authType != AUTH_NONE && authKey == null) || (authType == AUTH_NONE && authKey != null)) throw new IllegalArgumentException();
        _authType = authType;
        _authKey = authKey;
        if (secret != null) _secretRequired = true;
        if (authKey != null) _authRequired = true;
        _date = _context.clock().now();
    }

    /**
     * <p>Gets the unblinded signing public key.
     *
     * @return The unblinded SPK, non-null
     */
    public SigningPublicKey getUnblindedPubKey() {
        return _clearSPK;
    }

    /**
     * <p>Gets the type of the blinded signature.
     *
     * @return The type of the blinded key
     */
    public SigType getBlindedSigType() {
        return _blindType;
    }

    /**
     * <p>Gets the blinded signing public key for the current day.
     *
     * @return The blinded key for the current day, non-null
     * @throws IllegalArgumentException if the blinded key cannot be derived, a
     *                                  malformed key or an unsupported blinded
     *                                  signature type
     */
    public SigningPublicKey getBlindedPubKey() {
        calculate();
        return _blindSPK;
    }

    /**
     * <p>Gets the destination hash if known.
     *
     * @return The hash of the destination if known, or null
     */
    public Hash getDestHash() {
        Destination d = _dest;
        return d != null ? d.getHash() : null;
    }

    /**
     * <p>Gets the hash of the blinded key for the current day.
     *
     * @return The hash of the blinded key for the current day
     * @throws IllegalArgumentException if the blinded key cannot be derived, a
     *                                  malformed key or an unsupported blinded
     *                                  signature type
     */
    public Hash getBlindedHash() {
        calculate();
        return _blindHash;
    }

    /**
     * <p>Gets the alpha value for the current day.
     *
     * @return Alpha for the current day
     * @throws IllegalArgumentException if the blinded key cannot be derived, a
     *                                  malformed key or an unsupported blinded
     *                                  signature type
     */
    public SigningPrivateKey getAlpha() {
        calculate();
        return _alpha;
    }

    /**
     * <p>Gets the destination if known.
     *
     * @return null if unknown
     */
    public Destination getDestination() {
        return _dest;
    }

    /**
     * <p>Sets the destination for this blinded data.
     *
     * @param d the destination to set
     * @throws IllegalArgumentException on SigningPublicKey mismatch
     */
    public void setDestination(Destination d) {
        if (_dest != null) {
            if (!_dest.equals(d)) throw new IllegalArgumentException("Dest mismatch");
            return;
        }
        if (!d.getSigningPublicKey().equals(_clearSPK)) throw new IllegalArgumentException("Dest mismatch");
        _dest = d;
    }

    /**
     * <p>Gets the secret if set.
     *
     * @return null if none
     */
    public String getSecret() {
        return _secret;
    }

    /**
     * <p>Gets the authentication type.
     *
     * @return 0 for no client auth, 1 for DH, 3 for PSK
     */
    public int getAuthType() {
        return _authType;
    }

    /**
     * <p>Gets the authentication private key.
     *
     * @return null for no client auth
     */
    public PrivateKey getAuthPrivKey() {
        return _authKey;
    }

    /**
     * <p>Calculates the blinded key, hash and alpha, skipping the work when the
     * routing key modifier has not changed since the last calculation.
     *
     * @throws IllegalArgumentException if the blinded key cannot be derived, a
     *                                  malformed key or an unsupported blinded
     *                                  signature type
     */
    private synchronized void calculate() {
        if (_context.isRouterContext()) {
            RoutingKeyGenerator gen = _context.routingKeyGenerator();
            long mod = gen.getLastChanged();
            if (mod == _routingKeyGenMod) return;
            _routingKeyGenMod = mod;
        }
        // For now, always calculate in app context,
        // where we don't have a routingKeyGenerator
        // TODO we could cache based on current day
        _alpha = Blinding.generateAlpha(_context, _clearSPK, _secret);
        _blindSPK = Blinding.blind(_clearSPK, _alpha);
        SigType bsigt2 = _blindSPK.getType();
        if (_blindType != bsigt2) {
            throw new IllegalArgumentException("Requested blinded sig type " + _blindType + " supported type " + bsigt2);
        }
        byte[] hashData = new byte[2 + Hash.HASH_LENGTH];
        DataHelper.toLong(hashData, 0, 2, _blindType.getCode());
        System.arraycopy(_blindSPK.getData(), 0, hashData, 2, _blindSPK.length());
        _blindHash = _context.sha().calculateHash(hashData);
    }

    /**
     * <p>Encodes the blinded key in b33 format.
     *
     * @return the b33 encoded string
     * @since 0.9.41
     */
    public String toBase32() {
        String s = _b32;
        if (s == null) {
            _b32 = Blinding.encode(_clearSPK, _secretRequired, _authRequired);
            s = _b32;
        }
        return s;
    }

    /**
     * <p>Marks that a secret is required for this blinded key.
     *
     * @since 0.9.41
     */
    public void setSecretRequired() {
        _secretRequired = true;
        _b32 = null;
    }

    /**
     * <p>Checks if a secret is required.
     *
     * @return true if a secret is required
     * @since 0.9.41
     */
    public boolean getSecretRequired() {
        return _secretRequired;
    }

    /**
     * <p>Marks that authentication is required for this blinded key.
     *
     * @since 0.9.41
     */
    public void setAuthRequired() {
        _authRequired = true;
        _b32 = null;
    }

    /**
     * <p>Checks if authentication is required.
     *
     * @return true if authentication is required
     * @since 0.9.41
     */
    public boolean getAuthRequired() {
        return _authRequired;
    }

    /**
     * <p>Creation date. Absolute timestamp.
     *
     * @param date the creation date in milliseconds
     * @since 0.9.41
     */
    public void setDate(long date) {
        _date = date;
    }

    /**
     * <p>Creation date. Absolute timestamp.
     * Returns zero if not specified.
     *
     * @return creation date or as overridden by {@link #setDate}
     * @since 0.9.41
     */
    public long getDate() {
        return _date;
    }

    /**
     * <p>Expiration date. Absolute timestamp.
     *
     * @param date the expiration date in milliseconds
     * @since 0.9.43
     */
    public void setExpiration(long date) {
        _expiration = date;
    }

    /**
     * <p>Expiration date. Absolute timestamp.
     * Returns zero if not specified.
     *
     * @return expiration date or as overridden by {@link #setExpiration}
     * @since 0.9.43
     */
    public long getExpiration() {
        return _expiration;
    }

    @Override
    public String toString() {
        calculate();
        StringBuilder buf = new StringBuilder(1024); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("[BlindData: ");
        buf.append("\n\tSigningPublicKey: ").append(_clearSPK);
        buf.append("\n\tAlpha           : ").append(getAlpha());
        buf.append("\n\tAlpha valid for : ").append(Instant.ofEpochMilli(_routingKeyGenMod));
        buf.append("\n\tBlindedPublicKey: ").append(_blindSPK);
        buf.append("\n\tBlinded Hash    : ").append(_blindHash);
        if (_secret != null) buf.append("\n\tSecret          : set");
        else buf.append("\n\tSecret Required : ").append(_secretRequired);
        buf.append("\n\tAuth Type       : ");
        if (_authType > 0) buf.append(_authType);
        else buf.append("none");
        if (_authKey != null) buf.append("\n\tAuth Key        : ").append(_authKey);
        else buf.append("\n\tAuth Required   : ").append(_authRequired);
        if (_dest != null) buf.append("\n\tDestination     : ").append(_dest);
        else buf.append("\n\tDestination     : unknown");
        buf.append("\n\tB32             : ").append(toBase32());
        if (!_authRequired) buf.append("\n\t  + auth        : ").append(Blinding.encode(_clearSPK, _secretRequired, true));
        if (!_secretRequired) buf.append("\n\t  + secret      : ").append(Blinding.encode(_clearSPK, true, _authRequired));
        if (!(_authRequired || _secretRequired)) buf.append("\n\t  + auth,secret : ").append(Blinding.encode(_clearSPK, true, true));
        if (_date > 0) buf.append("\n\tCreated         : ").append(Instant.ofEpochMilli(_date));
        if (_expiration > 0) buf.append("\n\tExpires         : ").append(Instant.ofEpochMilli(_expiration));
        buf.append(']');
        return buf.toString();
    }
}
