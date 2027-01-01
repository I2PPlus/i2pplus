package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PAppContext;
import net.i2p.crypto.DSAEngine;
import net.i2p.crypto.SigType;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DataStructureImpl;
import net.i2p.data.Destination;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.Clock;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Properties;

/**
 * <p>Defines the information a client must provide to create a session.
 *
 */
public class SessionConfig extends DataStructureImpl {
    /** <p>The destination for this session. */
    private Destination _destination;
    /** <p>Signature authorizing this session. */
    private Signature _signature;
    /** <p>When this session config was created. */
    private Date _creationDate;
    /** <p>Session configuration options. */
    private Properties _options;

    /**
     * <p>Seconds since epoch, NOT ms.
     *
     * @since 0.9.38
     */
    public static final String PROP_OFFLINE_EXPIRATION = "i2cp.leaseSetOfflineExpiration";

    /**
     * <p>Base 64, optionally preceded by sig type and ':', default DSA-SHA1.
     *
     * @since 0.9.38
     */
    public static final String PROP_TRANSIENT_KEY = "i2cp.leaseSetTransientPublicKey";

    /**
     * <p>Base 64, optionally preceded by sig type and ':', default DSA-SHA1.
     *
     * @since 0.9.38
     */
    public static final String PROP_OFFLINE_SIGNATURE = "i2cp.leaseSetOfflineSignature";

    /**
     * <p>If the client authorized this session more than the specified period ago,
     * refuse it, since it may be a replay attack.
     * <p>
     * Really? See also ClientManager.REQUEST_LEASESET_TIMEOUT.
     * If I2CP replay attacks are a thing, there's a lot more to do.
     * <p>
     * Maximum age of a session authorization in milliseconds.
     */
    private static final long OFFSET_VALIDITY = 3 * (long) 60 * 1000;

    /**
     * <p>Create a session configuration with no destination chosen yet.
     */
    public SessionConfig() {
        this(null);
    }

    /**
     * <p>Create a session configuration stamped with the current creation time.
     *
     * @param dest the destination this session connects to, or null if not chosen yet
     */
    public SessionConfig(Destination dest) {
        _destination = dest;
        _creationDate = Date.from(Instant.ofEpochMilli(Clock.getInstance().now()));
    }

    /**
     * <p>Retrieve the destination for which this session is supposed to connect.
     *
     * @return Destination for this session
     */
    public Destination getDestination() {
        return _destination;
    }

    /**
     * <p>Determine when this session was authorized by the destination (so we can
     * prevent replay attacks).
     *
     * @return the time the destination authorized this session, or null if never set
     */
    public Date getCreationDate() {
        return _creationDate;
    }

    /**
     * <p>Creation date for this session.
     *
     * @param date the time this session was authorized, used to reject replays
     */
    public void setCreationDate(Date date) {
        _creationDate = date;
    }

    /**
     * <p>Retrieve any configuration options for the session.
     *
     * @return Properties of this session
     */
    public Properties getOptions() {
        return _options;
    }

    /**
     * <p>Configure the session with the given options;
     * keys and values 255 bytes (not chars) max each
     * <p>
     * Defaults in SessionConfig options are, in general, NOT honored.
     * Defaults are not serialized out-of-JVM, and the router does not recognize defaults in-JVM.
     * Client side must promote defaults to the primary map.
     * <p>
     * Does NOT make a copy.
     *
     * @param options Properties for this session
     */
    public void setOptions(Properties options) {
        _options = options;
    }

    /**
     * <p>Return the signature authenticating this session authorization, or null.
     * @return the signature over the session authorization, or null if none was set
     */
    public Signature getSignature() {
        return _signature;
    }

    /**
     * <p>Signature for this session authorization.
     *
     * @param sig the signature authenticating this session authorization
     */
    public void setSignature(Signature sig) {
        _signature = sig;
    }

    /**
     * <p>Set the offline signing data.
     * Does NOT validate the signature.
     * Must be called AFTER {@link #setOptions}. Will throw ISE otherwise.
     * Side effect - modifies options.
     *
     * @param expires expiration of the offline signature, in milliseconds since the epoch
     * @param transientSPK the transient signing key the offline signature covers
     * @param offlineSig the signature over the offline signing data
     * @throws IllegalStateException if options are not set
     * @since 0.9.38
     */
    public void setOfflineSignature(long expires, SigningPublicKey transientSPK, Signature offlineSig) {
        if (_options == null) {
            throw new IllegalStateException();
        }
        _options.setProperty(PROP_OFFLINE_EXPIRATION, Long.toString(expires / 1000));
        _options.setProperty(PROP_TRANSIENT_KEY, transientSPK.getType().getCode() + ":" + transientSPK.toBase64());
        _options.setProperty(PROP_OFFLINE_SIGNATURE, offlineSig.toBase64());
    }

    /**
     * <p>Get the offline expiration.
     *
     * @return Java time (ms) or 0 if not initialized or does not have offline keys
     * @since 0.9.38
     */
    public long getOfflineExpiration() {
        if (_options == null) {
            return 0;
        }
        String s = _options.getProperty(PROP_OFFLINE_EXPIRATION);
        if (s == null) {
            return 0;
        }
        try {
            return Long.parseLong(s) * 1000;
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    /**
     * <p>Gets the transient signing public key for offline signing.
     *
     * @return null on error or if not initialized or does not have offline keys
     * @since 0.9.38
     */
    public SigningPublicKey getTransientSigningPublicKey() {
        if (_options == null || _destination == null) {
            return null;
        }
        String s = _options.getProperty(PROP_TRANSIENT_KEY);
        if (s == null) {
            return null;
        }
        int colon = s.indexOf(':');
        SigType type;
        if (colon > 0) {
            String stype = s.substring(0, colon);
            type = SigType.parseSigType(stype);
            if (type == null) {
                return null;
            }
            s = s.substring(colon + 1);
        } else {
            type = SigType.DSA_SHA1;
        }
        SigningPublicKey rv = new SigningPublicKey(type);
        try {
            rv.fromBase64(s);
            return rv;
        } catch (DataFormatException dfe) {
            return null;
        }
    }

    /**
     * <p>The offline signature parsed from the "offlineSignature" session
     * option.
     *
     * @return null on error or if not initialized or does not have offline keys
     * @since 0.9.38
     */
    public Signature getOfflineSignature() {
        if (_options == null || _destination == null) {
            return null;
        }
        String s = _options.getProperty(PROP_OFFLINE_SIGNATURE);
        if (s == null) {
            return null;
        }
        Signature rv = new Signature(_destination.getSigningPublicKey().getType());
        try {
            rv.fromBase64(s);
            return rv;
        } catch (DataFormatException dfe) {
            return null;
        }
    }

    /**
     * <p>Sign the structure using the supplied private key.
     *
     * @param signingKey SigningPrivateKey to sign with.
     * If offline data is set, must be with the transient key.
     *
     * @throws DataFormatException if the data cannot be signed
     */
    public void signSessionConfig(SigningPrivateKey signingKey) throws DataFormatException {
        byte[] data = getBytes();
        if (data == null) throw new DataFormatException("Unable to retrieve bytes for signing");
        if (signingKey == null) {
            throw new DataFormatException("No Signing Key");
        }
        _signature = DSAEngine.getInstance().sign(data, signingKey);
        if (_signature == null) {
            throw new DataFormatException("Signature failed with " + signingKey.getType() + " key");
        }
    }

    /**
     * <p>Verify that the signature matches the destination's signing public key.
     * <p>
     * Note that this also returns false if the creation date is too far in the
     * past or future. See {@link #tooOld()} and getCreationDate().
     * <p>
     * As of 0.9.38, validates the offline signature if included.
     *
     * @return true only if the signature matches
     */
    public boolean verifySignature() {
        if (getSignature() == null || getDestination() == null || getCreationDate() == null || tooOld()) {
            return false;
        }
        byte[] data = getBytes();
        if (data == null) {
            return false;
        }

        SigningPublicKey spk = getTransientSigningPublicKey();
        if (spk != null) {
            long expires = getOfflineExpiration(); // validate offline sig
            if (expires < _creationDate.getTime()) {
                return false;
            }
            Signature sig = getOfflineSignature();
            if (sig == null) {
                return false;
            }
            ByteArrayStream baos = new ByteArrayStream(6 + spk.length());
            try {
                DataHelper.writeLong(baos, 4, expires / 1000);
                DataHelper.writeLong(baos, 2, spk.getType().getCode());
                spk.writeBytes(baos);
            } catch (IOException ioe) {
                return false;
            } catch (DataFormatException dfe) {
                return false;
            }
            boolean ok = baos.verifySignature(sig, _destination.getSigningPublicKey());
            if (!ok) {
                return false;
            }
        } else {
            spk = getDestination().getSigningPublicKey();
        }

        boolean ok = DSAEngine.getInstance().verifySignature(getSignature(), data, spk);
        if (!ok) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(SessionConfig.class);
            if (log.shouldWarn()) log.warn("DSA signature verification failed");
        }
        return ok;
    }

    /**
     * <p>Misnamed, could be too old or too far in the future.
     *
     * @return true if the creation date is out of range
     */
    public boolean tooOld() {
        long now = Clock.getInstance().now();
        long earliestValid = now - OFFSET_VALIDITY;
        long latestValid = now + OFFSET_VALIDITY;
        if (_creationDate == null || _creationDate.getTime() < earliestValid || _creationDate.getTime() > latestValid) {
            return true;
        }
        return false;
    }

    /**
     * <p>Serialized session config, or empty array on failure.
     * @return the serialized session config, or empty array on failure
     */
    private byte[] getBytes() {
        if (_destination == null || _options == null || _creationDate == null) {
            return new byte[0];
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        try {
            _destination.writeBytes(out);
            DataHelper.writeProperties(out, _options, true); // UTF-8
            DataHelper.writeDate(out, _creationDate);
        } catch (IOException ioe) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(SessionConfig.class);
            log.error("IOError signing", ioe);
            return new byte[0];
        } catch (DataFormatException dfe) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(SessionConfig.class);
            log.error("Error writing out the bytes for signing/verification", dfe);
            return new byte[0];
        }
        return out.toByteArray();
    }

    /** <p>Reads the session config from a stream. */
    @Override
    public void readBytes(InputStream rawConfig) throws DataFormatException, IOException {
        _destination = Destination.create(rawConfig);
        _options = DataHelper.readProperties(rawConfig);
        _creationDate = DataHelper.readDate(rawConfig);
        SigningPublicKey spk = getTransientSigningPublicKey();
        if (spk == null) {
            spk = _destination.getSigningPublicKey();
        }
        _signature = new Signature(spk.getType());
        _signature.readBytes(rawConfig);
    }

    /** <p>Writes the session config to a stream. */
    @Override
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if ((_destination == null) || (_options == null) || (_signature == null) || (_creationDate == null)) {
            throw new DataFormatException("Not enough data to create the session config");
        }
        _destination.writeBytes(out);
        DataHelper.writeProperties(out, _options, true); // UTF-8
        DataHelper.writeDate(out, _creationDate);
        _signature.writeBytes(out);
    }

    /** <p>Compares this session config with another object for equality. */
    @Override
    public boolean equals(Object object) {
        if ((object != null) && (object instanceof SessionConfig)) {
            SessionConfig cfg = (SessionConfig) object;
            return DataHelper.eq(getSignature(), cfg.getSignature()) && DataHelper.eq(getDestination(), cfg.getDestination()) && DataHelper.eq(getCreationDate(), cfg.getCreationDate()) && DataHelper.eq(getOptions(), cfg.getOptions());
        }
        return false;
    }

    /** <p>Hash code derived from the session signature. */
    @Override
    public int hashCode() {
        return _signature != null ? _signature.hashCode() : 0;
    }

    /** <p>Returns a string representation of this session config. */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder("SessionConfig: ");
        buf.append("\n* Destination: ").append(getDestination()).append("\n* Signature: ").append(getSignature()).append("\n* Creation Date: ").append(getCreationDate()).append("\n* Options (").append(_options.size()).append(")");
        Properties sorted = new OrderedProperties();
        sorted.putAll(_options);
        for (Map.Entry<Object, Object> e : sorted.entrySet()) {
            String key = (String) e.getKey();
            String val = (String) e.getValue();
            buf.append("\n\t\t[").append(key).append("] = [").append(val).append("]");
        }
        return buf.toString();
    }
}
