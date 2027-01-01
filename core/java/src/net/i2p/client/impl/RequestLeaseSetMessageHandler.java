package net.i2p.client.impl;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.client.I2PSessionException;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyGenerator;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.Lease2;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.MetaLease;
import net.i2p.data.MetaLeaseSet;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.RequestLeaseSetMessage;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.SimpleTimer2;

import java.io.EOFException;
import java.io.Serializable;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <p>Handle I2CP RequestLeaseSetMessage from the router by granting all leases,
 * using the specified expiration time for each lease.
 *
 */
class RequestLeaseSetMessageHandler extends HandlerImpl {
    /** <p>The lease sets already published, by destination. */
    private final Map<Destination, LeaseInfo> _existingLeaseSets;
    /**
     * <p>_ls2Type.
     */
    protected volatile int _ls2Type = DatabaseEntry.KEY_TYPE_LS2;

    /** <p>Config key enabling lease set encryption. */
    private static final String PROP_LS_ENCRYPT = "i2cp.encryptLeaseSet";
    /** <p>Config key of the lease set encryption key. */
    private static final String PROP_LS_KEY = "i2cp.leaseSetKey";
    /** <p>Config key of the lease set private key. */
    private static final String PROP_LS_PK = "i2cp.leaseSetPrivateKey";
    /** <p>Config key of the lease set signing key. */
    private static final String PROP_LS_SPK = "i2cp.leaseSetSigningPrivateKey";
    /**
     * <p>PROP_LS_TYPE — used for LS2.
     */
    public static final String PROP_LS_TYPE = "i2cp.leaseSetType";
    /** <p>Config key of the lease set encryption type. */
    private static final String PROP_LS_ENCTYPE = "i2cp.leaseSetEncType";
    /** <p>Config key of the destination's secret code. */
    private static final String PROP_SECRET = "i2cp.leaseSetSecret";
    /** <p>Config key of the destination's auth type. */
    private static final String PROP_AUTH_TYPE = "i2cp.leaseSetAuthType";
    /** <p>Config key of the destination's private key. */
    private static final String PROP_PRIV_KEY = "i2cp.leaseSetPrivKey";
    /** <p>Config key of the client's DH crypto settings. */
    private static final String PROP_DH = "i2cp.leaseSetClient.dh.";
    /** <p>Config key of the client's pre shared key. */
    private static final String PROP_PSK = "i2cp.leaseSetClient.psk.";

    /** <p>True to prefer the new style lease set encryption. */
    private static final boolean PREFER_NEW_ENC = true;

    /**
     * <p>Minimum remaining lifetime required on a lease end relative to the
     * LS2 published timestamp so {@code LeaseSet2.writeHeader()} does not
     * reject the set with "LeaseSet expired".
     */
    static final long MIN_LS2_LEASE_TTL_MS = 1000L;

    /**
     * <p>Maximum prompt re-runs of a request after a transient signing failure.
     * Each re-run rebuilds the set with fresh timestamps, so a clock-skewed
     * or stale request heals within seconds instead of waiting out the
     * router's 60-second check timeout.
     */
    static final int MAX_TRANSIENT_SIGN_RETRIES = 2;

    /**
     * <p>Delay before a transient signing failure is re-run, in ms.
     */
    static final long TRANSIENT_SIGN_RETRY_DELAY_MS = 1000L;

    /**
     * <p>Registers the handler for the standard request-lease-set message type.
     *
     * @param context the client context the handler runs in, passed to the
     *                superclass for logging and session lookup
     */
    public RequestLeaseSetMessageHandler(I2PAppContext context) {
        this(context, RequestLeaseSetMessage.MESSAGE_TYPE);
    }

    /**
     * <p>For extension.
     *
     * @param context the client context the handler runs in, passed to the
     * superclass for logging and session lookup
     * @param messageType the I2CP message type to register for, so subclasses
     * can claim a different request message
     * @since 0.9.7
     */
    protected RequestLeaseSetMessageHandler(I2PAppContext context, int messageType) {
        super(context, messageType);
        // not clear why there would ever be more than one
        _existingLeaseSets = new ConcurrentHashMap<>(4);
    }

    /**
     * <p>Do we send a LeaseSet or a LeaseSet2?
     * As of 0.9.69, always use LS2 unless the router doesn't support it
     * <p>
     * Side effect: sets _ls2Type.
     *
     * @param session the session whose LeaseSet2 preference is consulted, and
     * which is torn down when that preference cannot be parsed
     * @return true if LS2 should be used
     * @since 0.9.38
     */
    protected boolean requiresLS2(I2PSessionImpl session) {
        if (!session.supportsLS2()) {
            return false;
        }
        // we do this check first because we must set _ls2Type regardless
        String s = session.getOptions().getProperty(PROP_LS_TYPE);
        if (s != null) {
            try {
                int type = Integer.parseInt(s);
                // override LS1 setting
                if (type == DatabaseEntry.KEY_TYPE_LEASESET)
                    type = DatabaseEntry.KEY_TYPE_LS2;
                _ls2Type = type;
            } catch (NumberFormatException nfe) {
                session.propagateError("BAD LeaseSet2 type", nfe);
                session.destroySession();
                return true;
            }
        }
        return true;
    }

    /**
     * <p>Handle an incoming I2CP message.
     *
     * @param message the inbound I2CP request naming the destination whose LeaseSet
     *                should be published
     * @param session the session that sent the request and that the resulting
     *                LeaseSet is published for
     */
    @Override
    public void handleMessage(I2CPMessage message, I2PSessionImpl session) {
        handleMessage(message, session, 0);
    }

    /**
     * <p>Handle an incoming I2CP message, tracking how many prompt re-runs a
     * transient signing failure has already scheduled for this request.
     *
     * @param message the request from the router
     * @param session the session the request is for
     * @param attempt number of transient sign retries already performed
     * @since 0.9.71+
     */
    protected void handleMessage(I2CPMessage message, I2PSessionImpl session, int attempt) {
        if (_log.shouldDebug()) {
            _log.debug("Handling " + message);
        }
        RequestLeaseSetMessage msg = (RequestLeaseSetMessage) message;
        boolean isLS2 = requiresLS2(session);
        // SubSession options aren't updated via the gui, so use the primary options
        Properties opts;
        if (session instanceof SubSession)
            opts = ((SubSession) session).getPrimaryOptions();
        else
            opts = session.getOptions();
        LeaseSet leaseSet;
        if (isLS2) {
            LeaseSet2 ls2;
            if (_ls2Type == DatabaseEntry.KEY_TYPE_LS2) {
                ls2 = new LeaseSet2();
            } else if (_ls2Type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                ls2 = new EncryptedLeaseSet();
            } else if (_ls2Type == DatabaseEntry.KEY_TYPE_META_LS2) {
                ls2 = new MetaLeaseSet();
            } else {
                session.propagateError("Unsupported LS2 type", new Exception());
                session.destroySession();
                return;
            }
            if (Boolean.parseBoolean(opts.getProperty("i2cp.dontPublishLeaseSet"))) {
                ls2.setUnpublished();
            }

            // Service records, proposal 167
            Properties props = null;
            StringBuilder buf = new StringBuilder(32);
            for (int i = 0; i < 10; i++) {
                buf.setLength(0);
                buf.append("i2cp.leaseSetOption.").append(i);
                String v = opts.getProperty(buf.toString());
                if (v == null) {
                    break;
                }
                String[] vs = DataHelper.split(v, "=", 2);
                if (vs.length < 2) {
                    continue;
                }
                if (props == null) {
                    props = new OrderedProperties();
                }
                props.setProperty(vs[0], vs[1]);
            }
            if (props != null) {
                ls2.setOptions(props);
            }

            leaseSet = ls2;
        } else {
            leaseSet = new LeaseSet();
        }
        String validationError = validateLeaseSetRequest(msg.getEndpoints(), msg.getEndDate());
        if (validationError != null) {
            session.propagateError(validationError,
                    new IllegalStateException(validationError));
            return;
        }
        long publishStamp = 0;
        if (isLS2) {
            // Compute the monotonic publish floor only after the request is
            // known valid, but do not advance lastLS2SignTime yet: an empty
            // or rejected request must not push the floor ahead of the real
            // clock. The floor is committed after a successful sign below.
            // ensure 1-second resolution timestamp is higher than last one
            long now = Math.max(_context.clock().now(), session.getLastLS2SignTime() + 1000);
            ((LeaseSet2) leaseSet).setPublished(now);
            publishStamp = now;
        }
        // Full Meta support TODO
        long published = isLS2 ? ((LeaseSet2) leaseSet).getPublished() : 0;
        long current = _context.clock().now();
        for (int i = 0; i < msg.getEndpoints(); i++) {
            Lease lease;
            if (_ls2Type == DatabaseEntry.KEY_TYPE_META_LS2) {
                lease = new MetaLease();
            } else if (isLS2) {
                lease = new Lease2();
                lease.setTunnelId(msg.getTunnelId(i));
            } else {
                lease = new Lease();
                lease.setTunnelId(msg.getTunnelId(i));
            }
            lease.setGateway(msg.getRouter(i));
            lease.setEndDate(ensurePositiveLs2Expiry(msg.getEndDate().getTime(), published, current));
            // lease.setStartDate(msg.getStartDate());
            leaseSet.addLease(lease);
        }
        boolean signed = signLeaseSet(leaseSet, isLS2, session, msg, attempt);
        if (signed && publishStamp > 0) {
            // Advance the monotonic floor only on a successful sign; a
            // rejected or failed request must not move it past the clock.
            session.setLastLS2SignTime(publishStamp);
        }
    }

    /**
     * <p>Floor a requested lease end so it remains strictly after both the LS2
     * published timestamp (second resolution) and the current time, leaving
     * at least {@link #MIN_LS2_LEASE_TTL_MS} of validity. Without this, a
     * stale or skewed end time makes {@code LeaseSet2.writeHeader()} throw
     * "LeaseSet expired", and a floor measured only from a stale published
     * stamp would hand out an already-expired set when the clock has moved
     * on by sign time.
     *
     * @param leaseEnd absolute lease end from the router request
     * @param published LS2 published timestamp, or 0 for LS1 / unset
     * @param now current time when the floor is computed; the later of
     *            {@code published} and {@code now} sets the margin, so delay
     *            between publishing and signing does not shrink it
     * @return leaseEnd if already safely after both instants,
     *         else max(published, now) + 1s
     * @since 0.9.71+
     */
    static long ensurePositiveLs2Expiry(long leaseEnd, long published, long now) {
        if (published <= 0) {
            return leaseEnd;
        }
        long floor = published > now ? published : now;
        long minEnd = floor + MIN_LS2_LEASE_TTL_MS;
        return leaseEnd > minEnd ? leaseEnd : minEnd;
    }

    /**
     * <p>Whether a LeaseSet can be signed. An empty set leaves
     * LeaseSet2._expires at 0 and always fails writeHeader, except for a
     * pre-decryption {@link EncryptedLeaseSet}: its leases are only visible
     * after decryption, so an ELS2 with a non-zero expiry is signable even
     * though getLeaseCount() reports 0.
     *
     * @param leaseSet candidate set, may be null
     * @return true if the set can be signed
     * @since 0.9.71+
     */
    static boolean isSignable(LeaseSet leaseSet) {
        if (leaseSet == null) {
            return false;
        }
        if (leaseSet.getLeaseCount() > 0) {
            return true;
        }
        if (leaseSet instanceof EncryptedLeaseSet) {
            return ((EncryptedLeaseSet) leaseSet).getExpires() > 0;
        }
        return false;
    }

    /**
     * <p>Validate a fixed-length LeaseSet request before any state is mutated.
     * An empty request leaves LeaseSet2._expires at 0 and writeHeader would
     * throw "LeaseSet expired"; more than {@link LeaseSet#MAX_LEASES}
     * endpoints overflow addLease()'s cap and throw mid-build; a missing end
     * date (0 on the wire) would NPE at msg.getEndDate().getTime(). One
     * clear error keeps the publish floor and clock untouched on every
     * reject.
     *
     * @param endpoints number of endpoints in the request
     * @param endDate requested end date, null when absent on the wire
     * @return the error to propagate, or null if the request is valid
     * @since 0.9.71+
     */
    static String validateLeaseSetRequest(int endpoints, Date endDate) {
        if (endpoints <= 0) {
            return "LeaseSet request contained no leases";
        }
        if (endpoints > LeaseSet.MAX_LEASES) {
            return "LeaseSet request contained too many leases";
        }
        if (endDate == null) {
            return "LeaseSet request contained no end date";
        }
        return null;
    }

    /**
     * <p>Validate an endpoint count for the variable-length handler. The same
     * empty and over-capacity rules apply, but the variable message carries
     * no end date to check.
     *
     * @param endpoints number of endpoints in the request
     * @return the error to propagate, or null if the count is valid
     * @since 0.9.71+
     */
    static String validateEndpointCount(int endpoints) {
        if (endpoints <= 0) {
            return "LeaseSet request contained no leases";
        }
        if (endpoints > LeaseSet.MAX_LEASES) {
            return "LeaseSet request contained too many leases";
        }
        return null;
    }

    /**
     * <p>Finish creating and signing the new LeaseSet and submitting it to the router.
     * Reuses cached private keys when available, generates new keys otherwise,
     * and handles offline signatures. Failures during signing are propagated to
     * the session; transient expiry errors do not destroy the session so the
     * router can retry with a fresh lease end time.
     *
     * @param leaseSet the unsigned LeaseSet with leases already added
     * @param isLS2 true for LS2, false for LS1
     * @param session the I2CP session requesting the LeaseSet
     * @return true if the LeaseSet was signed and handed to the session,
     *         false if it was rejected or signing failed; callers use this
     *         to advance the monotonic publish floor only on success
     * @since 0.9.7
     */
    protected synchronized boolean signLeaseSet(LeaseSet leaseSet, boolean isLS2, I2PSessionImpl session) {
        return signLeaseSet(leaseSet, isLS2, session, null, 0);
    }

    /**
     * <p>Finish creating and signing the new LeaseSet and submitting it to the router,
     * with the originating request attached so a transient signing failure can
     * schedule a prompt re-run instead of leaving the router to wait out its
     * 60-second check timeout.
     *
     * @param leaseSet the unsigned LeaseSet with leases already added
     * @param isLS2 true for LS2, false for LS1
     * @param session the I2CP session requesting the LeaseSet
     * @param message the request that produced this set, or null when the
     *                caller cannot supply it (no transient retry is scheduled then)
     * @param attempt number of prompt re-runs already performed for this request
     * @return true if the LeaseSet was signed and handed to the session,
     *         false if it was rejected or signing failed
     * @since 0.9.71+
     */
    protected synchronized boolean signLeaseSet(LeaseSet leaseSet, boolean isLS2, I2PSessionImpl session,
                                                I2CPMessage message, int attempt) {
        if (!isSignable(leaseSet)) {
            session.propagateError("LeaseSet request contained no leases",
                    new IllegalStateException("no leases"));
            return false;
        }
        // must be before setDestination()
        if (isLS2 && _ls2Type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            String secret = session.getOptions().getProperty(PROP_SECRET);
            if (secret != null) {
                EncryptedLeaseSet encls2 = (EncryptedLeaseSet) leaseSet;
                secret = DataHelper.getUTF8(Base64.decode(secret));
                encls2.setSecret(secret);
            }
        }
        Destination dest = session.getMyDestination();
        // also, if this session is connected to multiple routers, include other leases here
        leaseSet.setDestination(dest);

        // reuse the old keys for the client
        LeaseInfo li = _existingLeaseSets.get(dest);
        if (li == null) {
            List<EncType> types = new ArrayList<>(2);
            String senc = session.getOptions().getProperty(PROP_LS_ENCTYPE);
            if (senc != null) {
                if (senc.equals("0,4")) {
                    senc = "4,0";
                }
                String[] senca = DataHelper.split(senc, ",");
                for (String sencaa : senca) {
                    EncType newtype = EncType.parseEncType(sencaa);
                    if (newtype != null) {
                        if (types.contains(newtype)) {
                            _log.error("Duplicate crypto type: " + newtype);
                            continue;
                        }
                        if (newtype.isAvailable()) {
                            types.add(newtype);
                        } else {
                            _log.error("Unsupported crypto type: " + newtype);
                        }
                    } else {
                        _log.error("Unsupported crypto type: " + sencaa);
                    }
                }
            }
            if (types.isEmpty()) {
                // types.add(EncType.ELGAMAL_2048);
                types.add(EncType.ECIES_X25519);
            }

            // [enctype:]b64,... of private keys
            String spk = session.getOptions().getProperty(PROP_LS_PK);
            // [sigtype:]b64 of private key
            // only for LS1
            String sspk = isLS2 ? null : session.getOptions().getProperty(PROP_LS_SPK);
            List<PrivateKey> privKeys = new ArrayList<>(2);
            SigningPrivateKey signingPrivKey = null;
            if (spk != null && (isLS2 || sspk != null)) {
                boolean useOldKeys = true;
                if (!isLS2) {
                    int colon = sspk.indexOf(':');
                    SigType type = dest.getSigType();
                    if (colon > 0) {
                        String stype = sspk.substring(0, colon);
                        SigType t = SigType.parseSigType(stype);
                        if (t == type) {
                            sspk = sspk.substring(colon + 1);
                        } else {
                            useOldKeys = false;
                        }
                    }
                    if (useOldKeys) {
                        try {
                            signingPrivKey = new SigningPrivateKey(type);
                            signingPrivKey.fromBase64(sspk);
                        } catch (DataFormatException dfe) {
                            useOldKeys = false;
                            signingPrivKey = null;
                        }
                    }
                }
                if (useOldKeys) {
                    parsePrivateKeys(spk, privKeys, types);
                }
            }
            if (privKeys.isEmpty() && !_existingLeaseSets.isEmpty()) {
                // look for private keys from another dest using same pubkey
                PublicKey pk = dest.getPublicKey();
                for (Map.Entry<Destination, LeaseInfo> e : _existingLeaseSets.entrySet()) {
                    if (pk.equals(e.getKey().getPublicKey())) {
                        privKeys.addAll(e.getValue().getPrivateKeys());
                        if (_log.shouldInfo()) {
                            _log.info("Creating LeaseInfo for [" +
                                      dest.calculateHash().toShortBase32() +
                                      "] with private key from [" +
                                      e.getKey().toBase32().substring(0, 8) + "]");
                        }
                        break;
                    }
                }
            }
            if (!privKeys.isEmpty()) {
                if (signingPrivKey != null) {
                    li = new LeaseInfo(privKeys, signingPrivKey);
                    if (_log.shouldInfo()) _log.info("Creating LS1 LeaseInfo for [" + dest.calculateHash().toShortBase32() + "] with configured private keys");
                } else if (isLS2) {
                    li = new LeaseInfo(privKeys);
                    if (_log.shouldInfo()) _log.info("Creating LS2 LeaseInfo for [" + dest.calculateHash().toShortBase32() + "] with configured private keys");
                } else {
                    li = new LeaseInfo(privKeys, dest);
                    if (_log.shouldInfo()) {
                        _log.info("Creating LS1 LeaseInfo for [" +
                                  dest.calculateHash().toShortBase32() +
                                  "] with configured private keys and new "
                                  + "revocation key");
                    }
                }
            } else {
                li = new LeaseInfo(dest, types, isLS2);
                if (_log.shouldInfo()) _log.info("Creating LeaseInfo for [" + dest.calculateHash().toShortBase32() + "] without configured private keys");
            }
            _existingLeaseSets.put(dest, li);
        } else {
            if (_log.shouldInfo()) _log.info("Caching old LeaseInfo keys for [" + dest.calculateHash().toShortBase32() + "]");
        }

        if (isLS2) {
            LeaseSet2 ls2 = (LeaseSet2) leaseSet;
            if (_ls2Type != DatabaseEntry.KEY_TYPE_META_LS2) {
                for (PublicKey key : li.getPublicKeys()) {
                    ls2.addEncryptionKey(key);
                }
            }
        } else {
            leaseSet.setEncryptionKey(li.getPublicKey());
            // revocation key
            leaseSet.setSigningKey(li.getSigningPublicKey());
        }
        // SubSession options aren't updated via the gui, so use the primary options
        Properties opts;
        if (session instanceof SubSession) {
            opts = ((SubSession) session).getPrimaryOptions();
        } else {
            opts = session.getOptions();
        }
        boolean encrypt = Boolean.parseBoolean(opts.getProperty(PROP_LS_ENCRYPT));
        String sk = opts.getProperty(PROP_LS_KEY);
        Hash h = dest.calculateHash();
        if (encrypt && sk != null) {
            SessionKey key = new SessionKey();
            try {
                key.fromBase64(sk);
                leaseSet.encrypt(key);
                _context.keyRing().put(h, key);
            } catch (DataFormatException dfe) {
                _log.error("BAD LeaseSet key -> Not cached * Key: " + keyPrefix(sk));
                _context.keyRing().remove(h);
            }
        } else {
            _context.keyRing().remove(h);
        }
        // offline keys
        if (session.isOffline()) {
            LeaseSet2 ls2 = (LeaseSet2) leaseSet;
            long exp = session.getOfflineExpiration();
            boolean ok = ls2.setOfflineSignature(exp, session.getTransientSigningPublicKey(), session.getOfflineSignature());
            if (!ok) {
                String s;
                if (exp <= _context.clock().now()) {
                    s = "Offline Signature for tunnel expired " + DataHelper.formatTime(exp);
                } else {
                    s = "BAD Offline Signature";
                }
                session.propagateError(s, new Exception());
                session.destroySession();
                // The session is destroyed; falling through would attempt to
                // sign with the invalid offline signature anyway.
                return false;
            }
        }
        try {
            if (isLS2 && _ls2Type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                EncryptedLeaseSet els2 = (EncryptedLeaseSet) leaseSet;
                String at = opts.getProperty(PROP_AUTH_TYPE, "0");
                if (at.equals("1")) {
                    int authType = BlindData.AUTH_DH;
                    List<PublicKey> clientKeys = new ArrayList<>(4);
                    String pfx = PROP_DH;
                    String p = opts.getProperty(PROP_PRIV_KEY);
                    if (p == null) {
                        _log.error("No " + PROP_PRIV_KEY + " for DH auth");
                    } else {
                        byte[] b = Base64.decode(p);
                        try {
                            PrivateKey pk = new PrivateKey(EncType.ECIES_X25519, b);
                            clientKeys.add(pk.toPublic());
                        } catch (IllegalArgumentException iae) {
                            _log.error("BAD private key -> Not used * Key: " + keyPrefix(p), iae);
                        }
                    }
                    int i = 0;
                    while ((p = opts.getProperty(pfx + i)) != null) {
                        int colon = p.indexOf(':');
                        if (colon >= 0) {
                            p = p.substring(colon + 1);
                        }
                        byte[] b = Base64.decode(p);
                        try {
                            PublicKey pk = new PublicKey(EncType.ECIES_X25519, b);
                            clientKeys.add(pk);
                        } catch (IllegalArgumentException iae) {
                            _log.errorThrottled("i2cp-bad-client-key", badClientKeyRow(p, iae));
                        }
                        i++;
                    }
                    els2.sign(session.getPrivateKey(), authType, clientKeys);
                } else if (at.equals("2")) {
                    int authType = BlindData.AUTH_PSK;
                    List<PrivateKey> clientKeys = new ArrayList<>(4);
                    String pfx = PROP_PSK;
                    String p = opts.getProperty(PROP_PRIV_KEY);
                    if (p == null) {
                        _log.error("No " + PROP_PRIV_KEY + " for PSK auth");
                    } else {
                        byte[] b = Base64.decode(p);
                        try {
                            PrivateKey pk = new PrivateKey(EncType.ECIES_X25519, b);
                            clientKeys.add(pk);
                        } catch (IllegalArgumentException iae) {
                            _log.error("BAD private key -> Not used * Key: " + keyPrefix(p), iae);
                        }
                    }
                    int i = 0;
                    while ((p = opts.getProperty(pfx + i)) != null) {
                        int colon = p.indexOf(':');
                        if (colon >= 0) {
                            p = p.substring(colon + 1);
                        }
                        byte[] b = Base64.decode(p);
                        try {
                            PrivateKey pk = new PrivateKey(EncType.ECIES_X25519, b);
                            clientKeys.add(pk);
                        } catch (IllegalArgumentException iae) {
                            _log.errorThrottled("i2cp-bad-client-key", badClientKeyRow(p, iae));
                        }
                        i++;
                    }
                    els2.sign(session.getPrivateKey(), authType, clientKeys);
                } else {
                    els2.sign(session.getPrivateKey());
                }
            } else {
                leaseSet.sign(session.getPrivateKey());
            }
            SigningPrivateKey spk = li.getSigningPrivateKey();
            if (isLS2) {
                spk = null;
            } // no revocation key in LS2
            else if (!_context.isRouterContext() && spk.getType() != SigType.DSA_SHA1) {
                // LS1 only - an LS2 carries no revocation key.
                // Neither private key in CreateLeaseSetMessage has a type or
                // length prefix, so the reader infers both lengths from the
                // leading bytes and tries the known layouts, DSA_SHA1 (20
                // bytes) first (see CreateLeaseSetMessage.doReadMessage()).
                // A 20-byte dummy therefore matches whichever encryption-key
                // length follows it.
                // The value is never used to sign or verify anything: the
                // LeaseSet above is signed with the session private key, and
                // the router only registers the revocation key without
                // verifying it (see ClientMessageEventListener). The
                // consequence is that the revocation key the router derives
                // from this dummy does not match the public key in the
                // LeaseSet, so the LeaseSet cannot be revoked later.
                byte[] dummy = new byte[SigningPrivateKey.KEYSIZE_BYTES];
                _context.random().nextBytes(dummy);
                spk = new SigningPrivateKey(dummy);
                if (_log.shouldDebug()) {
                    _log.debug("Generated random dummy SPK " + spk);
                }
            }
            if (session.isClosed()) {
                if (_log.shouldWarn()) {
                    _log.warn("Session closed before LeaseSet creation, cannot create LeaseSet");
                }
                return false;
            }
            try {
                session.getProducer().createLeaseSet(session, leaseSet, spk, li.getPrivateKeys());
                if (session.isClosed()) {
                    if (_log.shouldWarn()) {
                        _log.warn("Session closed during LeaseSet creation");
                    }
                    return false;
                }
                session.setLeaseSet(leaseSet);
                if (_log.shouldInfo()) {
                    _log.info("Created and signed " + leaseSet);
                }
                return true;
            } catch (I2PSessionException ise) {
                if (session.isClosed()) {
                    /*
                     * Race, closed while signing leaseset - EOFExceptions are logged at WARN level
                     * (see I2PSessionImpl.propagateError()) so the user won't see this
                     */
                    EOFException eof = new EOFException("Session closed while signing LeaseSet");
                    eof.initCause(ise);
                    session.propagateError("Session closed while signing LeaseSet", eof);
                } else {
                    session.propagateError("Error sending the signed LeaseSet", ise);
                }
                return false;
            }
        } catch (DataFormatException dfe) {
            if (isLS2 && leaseSet instanceof LeaseSet2) {
                LeaseSet2 ls2 = (LeaseSet2) leaseSet;
                _log.error("Unable to sign LeaseSet -> " + DataHelper.messageOf(dfe) +
                        "\n* Leases: " + leaseSet.getLeaseCount() +
                        " * Published: " + DataHelper.formatTime(ls2.getPublished()) +
                        " * Expires: " + DataHelper.formatTime(ls2.getExpires()) +
                        " * Now: " + DataHelper.formatTime(_context.clock().now()));
            } else {
                _log.error("Unable to sign LeaseSet: " + DataHelper.messageOf(dfe));
            }
            session.propagateError("Error signing the LeaseSet", dfe);
            // Transient expiry (e.g., "LeaseSet expired X seconds ago" from LeaseSet2.writeHeader)
            // and empty-request guards occur when the router's requested end time is stale or
            // clock-skewed. Re-run the same request promptly with fresh timestamps so it heals
            // in seconds instead of waiting out the router's 60-second check timeout; once the
            // bounded retries are exhausted the router's timeout still fails the request.
            // Permanent key/config errors destroy the session immediately.
            if (isTransientSignFailure(dfe.getMessage())) {
                if (message != null) {
                    scheduleSignRetry(message, session, attempt);
                }
            } else {
                session.destroySession();
            }
            return false;
        }
    }

    /**
     * <p>Is a signing failure transient — a stale or clock-skewed request the
     * caller can fix with fresh data — rather than a permanent key or
     * configuration error?
     *
     * @param reason the DataFormatException message, or null
     * @return true for expiry and empty-request rejections that a prompt
     *         re-run of the request can resolve
     * @since 0.9.71+
     */
    static boolean isTransientSignFailure(String reason) {
        if (reason == null) {
            return false;
        }
        String lc = reason.toLowerCase(Locale.US);
        return lc.contains("expired") || lc.contains("no leases");
    }

    /**
     * <p>Schedule a prompt re-run of a request whose signing failed transiently.
     * Without this, no CreateLeaseSet is sent and the router waits out its
     * 60-second CheckLeaseRequestStatus before retrying. The re-run rebuilds
     * the set against the current clock, so a skewed published stamp or stale
     * lease end is corrected on the next attempt; attempts are bounded and
     * the router's check timeout remains the fallback once they are exhausted.
     *
     * @param message the request to re-run
     * @param session the session the request is for
     * @param attempt the attempt number just completed (0 for the first)
     * @since 0.9.71+
     */
    void scheduleSignRetry(final I2CPMessage message, final I2PSessionImpl session, final int attempt) {
        if (attempt >= MAX_TRANSIENT_SIGN_RETRIES) {
            if (_log.shouldWarn()) {
                _log.warn("Giving up after " + attempt + " transient LeaseSet sign retries for " + session);
            }
            return;
        }
        SimpleTimer2 timer = _context.simpleTimer2();
        timer.addEvent(new SimpleTimer2.TimedEvent(timer) {
            @Override
            public void timeReached() {
                if (session.isClosed()) {
                    return;
                }
                handleMessage(message, session, attempt + 1);
            }
        }, TRANSIENT_SIGN_RETRY_DELAY_MS);
    }

    /**
     * <p>Remove the cached lease info for the given destination.
     * Called on session destroy to prevent unbounded map growth
     * and timely release of private key material.
     *
     * @param dest the destination whose cached lease info and private keys are
     *             to be dropped
     * @since 0.9.70+
     */
    public void removeLeaseSet(Destination dest) {
        _existingLeaseSets.remove(dest);
    }

    /**
     * <p>First 6 chars of a base64 key string, for logging without leaking key
     * material. The values this is called on include the client's pre-shared key
     * as well as its public keys, so a row that carried one whole put a secret
     * in a log readable by anyone with console access.
     *
     * @param b64 the base64-encoded key string
     * @return its first 6 chars, or the whole string if shorter
     */
    static String keyPrefix(String b64) {
        return b64.length() <= 6 ? b64 : b64.substring(0, 6);
    }

    /**
     * <p>The row for a client key this router could not parse, naming the key by
     * its prefix only. Under PSK auth the option carrying it holds the client's
     * pre-shared key, and the row used to write that whole into a log readable
     * by anyone with console access.
     *
     * @param b64 the key as the client sent it
     * @param iae why the key was rejected
     * @return the message, never null
     * @since 0.9.72+
     */
    static String badClientKeyRow(String b64, IllegalArgumentException iae) {
        return "BAD client key -> Not used * Key: " + keyPrefix(b64) + Log.errorWords(iae);
    }

    /**
     * <p>Non-null [type:]b64[,[type:]b64]...
     * @param spkl non-null [type:]b64[,[type:]b64]...
     * @param privKeys the list the parsed keys are appended to; entries that
     *                 fail to parse are logged and skipped
     * @param allowedTypes list of allowed encryption types
     * @since 0.9.39
     */
    private void parsePrivateKeys(String spkl, List<PrivateKey> privKeys, List<EncType> allowedTypes) {
        String[] spks = DataHelper.split(spkl, ",");
        for (String spk : spks) {
            int colon = spk.indexOf(':');
            if (colon > 0) {
                EncType type = EncType.parseEncType(spk.substring(0, colon));
                if (type != null) {
                    if (type.isAvailable()) {
                        if (allowedTypes.contains(type)) {
                            try {
                                PrivateKey privKey = new PrivateKey(type);
                                privKey.fromBase64(spk.substring(colon + 1));
                                privKeys.add(privKey);
                            } catch (DataFormatException dfe) {
                                _log.error("BAD private key -> Not used * Key: " +
                                           keyPrefix(spk.substring(colon + 1)), dfe);
                            }
                        } else if (_log.shouldDebug()) {
                            _log.debug("Ignoring private key with unconfigured crypto type: " + type);
                        }
                    } else {
                        _log.error("Unsupported crypto type: " + type);
                    }
                } else {
                    _log.error("Unsupported crypto type: " + spk.substring(0, colon));
                }
            } else if (colon < 0) {
                EncType type = EncType.ELGAMAL_2048;
                if (allowedTypes.contains(type)) {
                    try {
                        PrivateKey privKey = new PrivateKey();
                        privKey.fromBase64(spk);
                        privKeys.add(privKey);
                    } catch (DataFormatException dfe) {
                        _log.error("BAD private key -> Not used * Key: " + keyPrefix(spk), dfe);
                    }
                } else if (_log.shouldDebug()) {
                    _log.debug("Ignoring private key with unconfigured crypto type: " + type);
                }
            } else {
                _log.error("Empty crypto type");
            }
        }
    }

    /**
     * <p>Multiple encryption keys supported, as of 0.9.39, for LS2.
     */
    private static class LeaseInfo {
        /** <p>The encryption public keys of the destination. */
        private final List<PublicKey> _pubKeys;
        /** <p>The encryption private keys of the destination. */
        private final List<PrivateKey> _privKeys;
        /** <p>The signing public key of the destination. */
        private final SigningPublicKey _signingPubKey;
        /** <p>The signing private key of the destination. */
        private final SigningPrivateKey _signingPrivKey;

        /**
         * <p>New keys.
         *
         * @param dest the destination these keys belong to
         * @param types must be available
         * @param isLS2 true for LS2, which omits the signing keypair
         */
        public LeaseInfo(Destination dest, List<EncType> types, boolean isLS2) {
            if (types.size() > 1 && PREFER_NEW_ENC) {
                Collections.sort(types, Collections.reverseOrder());
            }
            _privKeys = new ArrayList<>(types.size());
            _pubKeys = new ArrayList<>(types.size());
            for (EncType type : types) {
                KeyPair encKeys = KeyGenerator.getInstance().generatePKIKeys(type);
                _pubKeys.add(encKeys.getPublic());
                _privKeys.add(encKeys.getPrivate());
            }
            if (isLS2) {
                _signingPubKey = null;
                _signingPrivKey = null;
            } else {
                // must be same type as the Destination's signing key
                SimpleDataStructure[] signKeys;
                try {
                    signKeys = KeyGenerator.getInstance().generateSigningKeys(dest.getSigningPublicKey().getType());
                } catch (GeneralSecurityException gse) {
                    throw new IllegalStateException(gse);
                }
                _signingPubKey = (SigningPublicKey) signKeys[0];
                _signingPrivKey = (SigningPrivateKey) signKeys[1];
            }
        }

        /**
         * <p>Existing keys, LS1 only.
         *
         * @param privKeys all EncTypes must be available
         * @param signingPrivKey the signing private key
         * @since 0.9.18
         */
        public LeaseInfo(List<PrivateKey> privKeys, SigningPrivateKey signingPrivKey) {
            if (privKeys.size() > 1) {
                Collections.sort(privKeys, new PrivKeyComparator());
            }
            _privKeys = privKeys;
            _pubKeys = new ArrayList<>(privKeys.size());
            for (PrivateKey privKey : privKeys) {
                _pubKeys.add(KeyGenerator.getPublicKey(privKey));
            }
            _signingPubKey = KeyGenerator.getSigningPublicKey(signingPrivKey);
            _signingPrivKey = signingPrivKey;
        }

        /**
         * <p>Existing crypto keys, new signing key, LS1 only.
         *
         * @param privKeys all EncTypes must be available
         * @param dest the destination for key generation
         * @since 0.9.21
         */
        public LeaseInfo(List<PrivateKey> privKeys, Destination dest) {
            SimpleDataStructure[] signKeys;
            try {
                signKeys = KeyGenerator.getInstance().generateSigningKeys(dest.getSigningPublicKey().getType());
            } catch (GeneralSecurityException gse) {
                throw new IllegalStateException(gse);
            }
            _privKeys = privKeys;
            _pubKeys = new ArrayList<>(privKeys.size());
            for (PrivateKey privKey : privKeys) {
                _pubKeys.add(KeyGenerator.getPublicKey(privKey));
            }
            _signingPubKey = (SigningPublicKey) signKeys[0];
            _signingPrivKey = (SigningPrivateKey) signKeys[1];
        }

        /**
         * <p>Existing keys, LS2 only.
         *
         * @param privKeys all EncTypes must be available
         * @since 0.9.47
         */
        public LeaseInfo(List<PrivateKey> privKeys) {
            if (privKeys.size() > 1) {
                Collections.sort(privKeys, new PrivKeyComparator());
            }
            _privKeys = privKeys;
            _pubKeys = new ArrayList<>(privKeys.size());
            for (PrivateKey privKey : privKeys) {
                _pubKeys.add(KeyGenerator.getPublicKey(privKey));
            }
            _signingPubKey = null;
            _signingPrivKey = null;
        }

        /**
         * <p>First public key; returns the first when multiple are present.
         * @return the first one if more than one
         */
        public PublicKey getPublicKey() {
            return _pubKeys.get(0);
        }

        /**
         * <p>First private key; returns the first when multiple are present.
         * @return the first one if more than one
         */
        public PrivateKey getPrivateKey() {
            return _privKeys.get(0);
        }

        /**
         * <p>The blinded public keys.
         *
         * @return the list of blinded public keys
         * @since 0.9.39
         */
        public List<PublicKey> getPublicKeys() {
            return _pubKeys;
        }

        /**
         * <p>The blinded private keys.
         *
         * @return the list of blinded private keys
         * @since 0.9.39
         */
        public List<PrivateKey> getPrivateKeys() {
            return _privKeys;
        }

        /**
         * <p>Signing public key; null for LS2.
         * @return null for LS2
         */
        public SigningPublicKey getSigningPublicKey() {
            return _signingPubKey;
        }

        /**
         * <p>Signing private key; null for LS2.
         * @return null for LS2
         */
        public SigningPrivateKey getSigningPrivateKey() {
            return _signingPrivKey;
        }

        /**
         * <p>Reverse order by enc type.
         *
         * @since 0.9.39
         */
        private static class PrivKeyComparator implements Comparator<PrivateKey>, Serializable {
            /** <p>Orders private keys by their destination. */
            private PrivKeyComparator() {}
            /** <p>Serial version of the serialized form. */
            private static final long serialVersionUID = 1L;

            /**
             * <p>Compare two objects.
             */
            @Override
            public int compare(PrivateKey l, PrivateKey r) {
                return r.getType().compareTo(l.getType());
            }
        }
    }
}
