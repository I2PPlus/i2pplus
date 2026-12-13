package net.i2p.data.router;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.crypto.DSAEngine;
import net.i2p.crypto.SigType;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.KeysAndCert;
import net.i2p.data.Signature;
import net.i2p.data.SimpleDataStructure;
import net.i2p.router.Router;
import net.i2p.util.Clock;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;

/**
 * <p>Defines the data that a router either publishes to the global routing table or
 * provides to trusted peers.
 * <p>
 * For efficiency, the methods and structures here are now unsynchronized.
 * Initialize the RI with {@link #readBytes}, or call the setters and then sign() in a single thread.
 * Don't change it after that.
 * <p>
 * To ensure integrity of the RouterInfo, methods that change an element of the
 * RouterInfo will throw an IllegalStateException after the RouterInfo is signed.
 *
 * @since 0.9.16 moved from net.i2p.data
 */
public class RouterInfo extends DatabaseEntry {
    /** <p>Router context. */
    private final I2PAppContext ctx = I2PAppContext.getGlobalContext();
    /** <p>Class logger. */
    private final Log log = ctx.logManager().getLog(RouterInfo.class);
    /** <p>This router's identity (router key + certificate). */
    private RouterIdentity _identity;
    /** <p>Last published time in ms since epoch. */
    private volatile long _published;
    /**
     * <p>Save addresses in the order received so the signature works.
     */
    private final List<RouterAddress> _addresses;
    /** <p>May be null to save memory, no longer final. */
    private Set<Hash> _peers;
    /** <p>Config properties for this router info. */
    private final Properties _options;
    /** <p>Whether the signature has been verified. */
    private volatile boolean _validated;
    /** <p>Whether this router info is valid. */
    private volatile boolean _isValid;
    /** <p>Cached serialized byte form. */
    private volatile byte[] _byteified;
    /** <p>Cached hash code. */
    private volatile int _hashCode;
    /** <p>Whether the hash code has been initialized. */
    private volatile boolean _hashCodeInitialized;
    /** <p>Whether to cache the byte and string versions of this router info. */
    private volatile boolean _shouldCache;
    /**
     * <p>Maybe we should check if we are floodfill?
     * If we do bring this back, don't do on ARM or Android.
     * The disabled initializer below uses the max memory.
     */
    private static final boolean CACHE_ALL = false; // SystemVersion.getMaxMemory() > 128*1024*1024L;
    /** <p>Property key for network id. */

    public static final String PROP_NETWORK_ID = "netId";
    /** <p>Property key for capabilities. */
    public static final String PROP_CAPABILITIES = "caps";
    /** <p>Capability flag for hidden. */
    public static final char CAPABILITY_HIDDEN = 'H';
    /** <p>Most addresses one router info may carry. */
    private static final int MAX_ADDRESSES = 16;

    /**
     * <p>The message of the {@link DataFormatException} thrown when a router info
     * does not verify its own signature. A transport that catches a parse
     * failure matches on it to tell a bad signature from a bad format - only the
     * first says anything about the peer that sent it.
     *
     * @since 0.9.72+
     */
    public static final String BAD_SIGNATURE_MESSAGE = "BAD RouterInfo signature";

    /**
     * <p>All legit RIs are currently under 2KB.
     * May need to be adjusted if we add a huge new enctype or sigtype.
     * Enforced in DatabaseStoreMessage, the transports, and reseed.
     *
     * @since 0.9.62
     */
    public static final int MAX_UNCOMPRESSED_SIZE = 4*1024;

    /**
     * <p>Public string of chars which serve as bandwidth capacity markers
     * NOTE: individual chars defined in Router.java.
     */
    public static final String BW_CAPABILITY_CHARS = "" +
        // reverse, so e.g. "POfR" works correctly
        Router.CAPABILITY_BW_UNLIMITED +
        Router.CAPABILITY_BW512 +
        Router.CAPABILITY_BW256 +
        Router.CAPABILITY_BW128 +
        Router.CAPABILITY_BW64 +
        Router.CAPABILITY_BW32 +
        Router.CAPABILITY_BW12;

    /**
     * <p>Public string of chars which serve as bandwidth congestion markers
     * NOTE: individual chars defined in Router.java.
     *
     * @since 0.9.63+
     */
    public static final String CONGESTION_CAPABILITY_CHARS = "" +
        Router.CAPABILITY_CONGESTION_MODERATE +
        Router.CAPABILITY_CONGESTION_SEVERE +
        Router.CAPABILITY_NO_TUNNELS;
    /** <p>Constructor with default address list and options properties. */

    public RouterInfo() {
        _addresses = new ArrayList<>(2);
        _options = new OrderedProperties();
    }

    /**
     * <p>Used only by Router and PublishLocalRouterInfoJob.
     * Copies ONLY the identity and peers.
     * Does not copy published, addresses, options, or signature.
     *
     * @param old the RouterInfo to copy the identity and peer set from
     */
    public RouterInfo(RouterInfo old) {
        this();
        setIdentity(old.getIdentity());
        setPeers(old.getPeers());
    }
    /** <p>Return the date. */

    public long getDate() {
        return _published;
    }
    /** <p>Return the keysAndCert. */

    public KeysAndCert getKeysAndCert() {
        return _identity;
    }
    /** <p>Return the type. */

    public int getType() {
        return KEY_TYPE_ROUTERINFO;
    }

    /**
     * <p>Retrieve the identity of the router represented.
     *
     * @return the RouterIdentity holding the public key and certificate
     */
    public RouterIdentity getIdentity() {
        return _identity;
    }

    /**
     * <p>Configure the identity of the router represented.
     *
     * @param ident the RouterIdentity whose public key and certificate describe this router
     * @throws IllegalStateException if RouterInfo is already signed
     */
    public void setIdentity(RouterIdentity ident) {
        if (_signature != null)
            throw new IllegalStateException();
        _identity = ident;
        // We only want to cache the bytes for our own RI, which is frequently written.
        // To cache for all RIs doubles the RI memory usage.
        // setIdentity() is only called when we are creating our own RI.
        // Otherwise, the data is populated with readBytes().
        _shouldCache = true;
    }

    /**
     * <p>Retrieve the timestamp on which the info was published,
     * essentially a version number for the RouterInfo.
     * This should be used to expire old RouterInfo structures.
     *
     * @return the publication date in milliseconds since the epoch
     */
    public long getPublished() {
        return _published;
    }

    /**
     * <p>Date on which it was published, in milliseconds since Midnight GMT on Jan 01, 1970.
     *
     * @param published the publication time in milliseconds since the epoch
     * @throws IllegalStateException if RouterInfo is already signed
     */
    public void setPublished(long published) {
        if (_signature != null)
            throw new IllegalStateException();
        _published = published;
    }

    /**
     * <p>Return the number of router addresses.
     * More efficient than {@link #getAddresses()}.size().
     *
     * @return the address count
     * @since 0.9.27
     */
    public int getAddressCount() {
        return _addresses.size();
    }

    /**
     * <p>Retrieve the set of RouterAddress structures at which this
     * router can be contacted.
     *
     * @return unmodifiable view, non-null
     */
    public Collection<RouterAddress> getAddresses() {
            return Collections.unmodifiableList(_addresses);
    }

    /**
     * <p>Specify a set of RouterAddress structures at which this router
     * can be contacted.
     *
     * @param addresses may be null
     * @throws IllegalStateException if RouterInfo is already signed or addresses previously set
     * @throws IllegalArgumentException if too many addresses
     */
    public void setAddresses(Collection<RouterAddress> addresses) {
        if (_signature != null || !_addresses.isEmpty()) {throw new IllegalStateException();}
        if (addresses != null) {
            if (addresses.size() > MAX_ADDRESSES) {throw new IllegalArgumentException("Too many addresses");}
            _addresses.addAll(addresses);
        }
    }

    /**
     * <p>Retrieve a set of SHA-256 hashes of RouterIdentities from routers
     * this router can be reached through.
     * Obsolete — peer set is typically empty.
     * <p>
     * The set is a snapshot, not the field: it cannot be modified, and walking it
     * stays safe while a later {@link #setPeers(Set)} replaces the contents held
     * here. Returning the field itself let a caller add to a router info's peer
     * list through the getter, and let a concurrent {@code setPeers()} end the
     * caller's iteration with a {@link java.util.ConcurrentModificationException}.
     *
     * @return an unmodifiable snapshot of the peer hashes, empty if there are none
     */
    public Set<Hash> getPeers() {
        Set<Hash> peers = _peers;
        if (peers == null)
            return Collections.emptySet();
        synchronized (peers) {
            return Collections.unmodifiableSet(new HashSet<Hash>(peers));
        }
    }

    /**
     * <p>Specify a set of SHA-256 hashes of RouterIdentities from routers
     * this router can be reached through.
     * Obsolete — peer set is typically empty.
     *
     * @param peers SHA-256 hashes of the peers this router can be reached through; null or empty clears the set
     * @throws IllegalStateException if RouterInfo is already signed
     */
    public void setPeers(Set<Hash> peers) {
        if (_signature != null)
            throw new IllegalStateException();
        if (peers == null || peers.isEmpty()) {
            _peers = null;
            return;
        }
        if (_peers == null)
            _peers = new HashSet<>(2);
        synchronized (_peers) {
            _peers.clear();
            _peers.addAll(peers);
        }
    }

    /**
     * <p>Retrieve a set of options or statistics that the router can expose.
     * Prefer {@link #getOptionsMap()} for an unmodifiable view.
     *
     * @return sorted, non-null, NOT a copy, do not modify!!!
     */
    public Properties getOptions() {return _options;}

    /**
     * <p>Retrieve a set of options or statistics that the router can expose.
     *
     * @return an unmodifiable view, non-null, sorted
     * @since 0.8.13
     */
    public Map<Object, Object> getOptionsMap() {
        return Collections.unmodifiableMap(_options);
    }
    /**
     * <p>Return the value of a single option.
     *
     * @param opt the name of the option to look up
     * @return the option's value, or null if that option is not set
     */

    public String getOption(String opt) {return _options.getProperty(opt);}

    /**
     * <p>For convenience, the same as getOption("{@code router.version}"),
     * but returns "0" if unset.
     *
     * @return non-null, "0" if unknown.
     * @since 0.9.18
     */
    public String getVersion() {
        String rv = _options.getProperty("router.version");
        return rv != null ? rv : "0";
    }

    /**
     * <p>Configure a set of options or statistics that the router can expose.
     * Makes a copy.
     * <p>
     * Warning, clears all capabilities.
     *
     * @param options if null, clears current options
     * @throws IllegalStateException if RouterInfo is already signed
     */
    public void setOptions(Properties options) {
        if (_signature != null) {throw new IllegalStateException();}
        _options.clear();
        if (options != null) {_options.putAll(options);}
    }

    /**
     * <p>Write out the raw payload of the routerInfo, excluding the signature.  This
     * caches the data in memory if possible.
     *
     * @return the serialized payload excluding the signature
     * @throws DataFormatException if the data is somehow b0rked (missing props, etc)
     */
    protected byte[] getBytes() throws DataFormatException {
        if (_byteified != null) return _byteified;
        ByteArrayOutputStream out = new ByteArrayOutputStream(2*1024);
        try {writeDataBytes(out);}
        catch (IOException ioe) {throw new DataFormatException("IO Error getting bytes", ioe);}
        byte[] data = out.toByteArray();
        if (CACHE_ALL || _shouldCache) {_byteified = data;}
        return data;
    }

    /**
     * <p>Write out the raw payload of the routerInfo, excluding the signature.  This
     * caches the data in memory if possible.
     *
     * @param out the stream to write to
     * @throws DataFormatException if the data is somehow b0rked (missing props, etc)
     * @throws IOException if writing to the stream fails
     * @since 0.9.24
     */
    private void writeDataBytes(OutputStream out) throws DataFormatException, IOException {
        if (_identity == null) {throw new DataFormatException("Missing identity");}
        if (_published < 0) {throw new DataFormatException("Invalid published date: " + _published);}

            _identity.writeBytes(out);
            DataHelper.writeLong(out, 8, _published);
            // There shouldn't be any addresses when hidden, but if there are,
            // write them out, so as not to invalidate the signature
            int sz = _addresses.size();
            out.write((byte) sz);
            if (sz > 0) {
                for (RouterAddress addr : _addresses) {addr.writeBytes(out);}
            }
            // XXX: what about peers?
            // answer: they're always empty... they're a placeholder for one particular
            //         method of trusted links, which isn't implemented in the router
            //         at the moment, and may not be later.
            int psz = _peers == null ? 0 : _peers.size();
            out.write((byte) psz);
            if (psz > 0) {
                Collection<Hash> peers = _peers;
                if (psz > 1)
                    // WARNING this sort algorithm cannot be changed, as it must be consistent
                    // network-wide. The signature is not checked at readin time, but only
                    // later, and the hashes are stored in a Set, not a List.
                    peers = SortHelper.sortStructures(peers);
                for (Hash peerHash : peers) {
                    peerHash.writeBytes(out);
                }
            }
            DataHelper.writeProperties(out, _options, true, true);
    }

    /**
     * <p>Determine whether this router info is authorized with a valid signature.
     *
     * @return true if the signature verifies, false otherwise
     */
    public boolean isValid() {
        if (!_validated) doValidate();
        return _isValid;
    }

    /**
     * <p>Return true if the signature is valid, as {@link #isValid} does.
     */
    @Override
    public boolean verifySignature() {
        return isValid();
    }

    /**
     * <p>Which network this router info is a part of, configured through the property
     * PROP_NETWORK_ID.
     * @return -1 if unknown
     */
    public int getNetworkId() {
        String id = _options.getProperty(PROP_NETWORK_ID);
        // shortcut
        if ("2".equals(id)) {return 2;}
        if (id != null) {
            try {return Integer.parseInt(id);}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
        return -1;
    }

    /**
     * <p>What special capabilities this router offers.
     * @return non-null, empty string if none
     */
    public String getCapabilities() {
        String capabilities = _options.getProperty(PROP_CAPABILITIES);
        if (capabilities != null) {return capabilities;}
        else {return "";}
    }

    /**
     * <p>Is this a hidden node?
     *
     * @return true if either 'H' is in the capabilities, or router identity contains a hidden cert.
     */
    public boolean isHidden() {
        return (getCapabilities().indexOf(CAPABILITY_HIDDEN) >= 0) ||
               (_identity != null && _identity.isHidden());
    }

    /**
     * <p>Return a string representation of this node's bandwidth tier,
     * or "Unknown".
     * @return the bandwidth tier
     */
    public String getBandwidthTier() {
        String bwTiers = BW_CAPABILITY_CHARS;
        String bwTier = "Unknown";
        String capabilities = getCapabilities();
        // Iterate through capabilities, searching for known bandwidth tier
        for (int i = 0; i < capabilities.length(); i++) {
            if (bwTiers.indexOf(capabilities.charAt(i)) != -1) {
                bwTier = String.valueOf(capabilities.charAt(i));
                break;
            }
        }
        return (bwTier);
    }

    /**
     * <p>Return a string representation of this node's congestion cap,
     * or "Unknown".
     *
     * @return the congestion cap
     * @since 0.9.63+
     */
    public String getCongestionCap() {
        String congestionCaps = CONGESTION_CAPABILITY_CHARS;
        String congestionCap = "Unknown";
        String capabilities = getCapabilities();
        // Iterate through capabilities, searching for known bandwidth tier
        for (int i = 0; i < capabilities.length(); i++) {
            if (congestionCaps.indexOf(capabilities.charAt(i)) != -1) {
                congestionCap = String.valueOf(capabilities.charAt(i));
                break;
            }
        }
        return (congestionCap);
    }

    /**
     * <p>Determine whether the router was published recently (within the given age milliseconds).
     * The age should be large enough to take into consideration any clock fudge factor, so
     * values such as 1 or 2 hours are probably reasonable.
     *
     * @param maxAgeMs milliseconds between the current time and publish date to check
     * @return true if it was published recently, false otherwise
     */
    public boolean isCurrent(long maxAgeMs) {
        long earliestExpire = Clock.getInstance().now() - maxAgeMs;
        if (_published < earliestExpire)
            return false;

        return true;
    }

    /**
     * <p>Pull the first workable target address for the given transport.
     * Use to check for any address. For all addresses, use {@link #getTargetAddresses},
     * which you probably want if you care about IPv6.
     * @param transportStyle the transport style to match, e.g. NTCP2 or SSU2
     * @return the target address, or null if this router advertises none for that style
     */
    public RouterAddress getTargetAddress(String transportStyle) {
        for (RouterAddress addr : _addresses) {
            if (addr.getTransportStyle().equals(transportStyle))
                return addr;
        }
        return null;
    }

    /**
     * <p>For multiple addresses per-transport (IPv4 or IPv6).
     * @param transportStyle the transport style to match, e.g. NTCP2 or SSU2
     * @return a mutable list of the advertised addresses in that style, never null
     * @since 0.7.11
     */
    public List<RouterAddress> getTargetAddresses(String transportStyle) {
        List<RouterAddress> ret = new ArrayList<>(_addresses.size());
        for (RouterAddress addr : _addresses) {
            if (addr.getTransportStyle().equals(transportStyle))
                ret.add(addr);
        }
        return ret;
    }

    /**
     * <p>For multiple addresses per-transport (IPv4 or IPv6)
     * Return addresses matching either of two styles.
     *
     * @param transportStyle1 the first transport style to match, e.g. NTCP2
     * @param transportStyle2 the second transport style to match, e.g. SSU2
     * @return a mutable list of the advertised addresses in either style, never null
     * @since 0.9.35
     */
    public List<RouterAddress> getTargetAddresses(String transportStyle1, String transportStyle2) {
        List<RouterAddress> ret = new ArrayList<>(_addresses.size());
        for (RouterAddress addr : _addresses) {
            String style = addr.getTransportStyle();
            if (style.equals(transportStyle1) || style.equals(transportStyle2))
                ret.add(addr);
        }
        return ret;
    }

    /**
     * <p>Actually validate the signature.
     */
    private void doValidate() {
        _isValid = super.verifySignature();
        _validated = true;

        if (!_isValid) {
            if (log.shouldWarn()) {
                log.warn("RouterInfo [" + _identity.getHash().toShortBase64() + "] -> Signature verify failed");
            }
        }
    }

    /**
     * <p>This does NOT validate the signature.
     *
     * @throws IllegalStateException if RouterInfo was already read in
     */
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        readBytes(in, false);
    }

    /**
     * <p>If verifySig is true,
     * this validates the signature while reading in,
     * and throws a DataFormatException if the sig is invalid.
     * This is faster than reserializing to validate later.
     *
     * @param in the stream to read the RouterInfo from
     * @param verifySig if true, validate the signature as the bytes are read
     * @throws DataFormatException if the data cannot be parsed, or if verifySig is
     *                             true and the signature does not validate
     * @throws IllegalStateException if RouterInfo was already read in
     * @throws IOException if the stream cannot be read
     */
    public void readBytes(InputStream in, boolean verifySig) throws DataFormatException, IOException {
        if (_signature != null) {throw new IllegalStateException();}
        _identity = new RouterIdentity();
        _identity.readBytes(in);
        // can't set the digest until we know the sig type
        InputStream din;
        MessageDigest digest;
        SigType type = _identity.getSigningPublicKey().getType();
        // Even if not verifying, we have to construct a Signature object
        // below, which will fail for null type.
        if (type == null) {throw new DataFormatException("Unknown Signature Type");}
        if (verifySig) {
            if (type != SigType.EdDSA_SHA512_Ed25519) {
                // This won't work for EdDSA
                digest = type.getDigestInstance();
                // TODO any better way?
                digest.update(_identity.toByteArray());
                din = new DigestInputStream(in, digest);
            } else {
                digest = null;
                din = in;
            }
        } else {
            digest = null;
            din = in;
        }
        _published = DataHelper.readLong(din, 8);

        // EOF will be thrown in properties read below
        int numAddresses = din.read();
        if (numAddresses > MAX_ADDRESSES) {throw new DataFormatException("Too many addresses");}
        for (int i = 0; i < numAddresses; i++) {
            RouterAddress address = new RouterAddress();
            address.readBytes(din);
            _addresses.add(address);
        }
        // EOF will be thrown in properties read below
        int numPeers = din.read();
        if (numPeers <= 0) {_peers = null;}
        else {
            // The spec requires this list to be empty, and nothing here uses it,
            // so a peer that fills it is bounded only by MAX_UNCOMPRESSED_SIZE -
            // 4 KB of router info cannot hold more than about 120 32-byte hashes,
            // well under the 255 this one byte can name.
            _peers = new HashSet<>(numPeers);
            for (int i = 0; i < numPeers; i++) {
                Hash peerIdentityHash = new Hash();
                peerIdentityHash.readBytes(din);
                _peers.add(peerIdentityHash);
            }
        }
        // enforce mapping order so bad ones will fail-fast
        // before the signature check
        DataHelper.readProperties(din, _options, true);
        _signature = new Signature(type);
        _signature.readBytes(in);

        if (verifySig) {
            if (type != SigType.EdDSA_SHA512_Ed25519) {
                // This won't work for EdDSA
                SimpleDataStructure hash = type.getHashInstance();
                hash.setData(digest.digest());
                _isValid = DSAEngine.getInstance().verifySignature(_signature, hash, _identity.getSigningPublicKey());
                _validated = true;
            } else {doValidate();} // doValidate will log
            if (!_isValid) {throw new DataFormatException(BAD_SIGNATURE_MESSAGE);}
        }
    }

    /**
     * <p>This does NOT validate the signature.
     */
    public void writeBytes(OutputStream out) throws DataFormatException, IOException {
        if (_signature == null) throw new DataFormatException("Signature is null");
        writeDataBytes(out);
        _signature.writeBytes(out);
    }

    /**
     * <p>
     * Compare the published time, signature, identity, addresses, options, and peers for equality.
     */
    @Override
    public boolean equals(Object object) {
        if (object == this) return true;
        if ((object == null) || !(object instanceof RouterInfo)) return false;
        RouterInfo info = (RouterInfo) object;
        return
               _published == info.getPublished()
               && DataHelper.eq(_signature, info.getSignature())
               && DataHelper.eq(_identity, info.getIdentity())
               // Let's speed up the NetDB
               && DataHelper.eq(_addresses, info.getAddresses())
               && DataHelper.eq(_options, info.getOptions())
               && DataHelper.eq(getPeers(), info.getPeers());
    }

    /**
     * <p>Hash code based on the identity and published time.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        if (!_hashCodeInitialized) {
            _hashCode = DataHelper.hashCode(_identity) + (int) _published;
            _hashCodeInitialized = true;
        }
        return _hashCode;
    }

    /**
     * <p>String form for debugging, showing all router info fields.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(1024);
        buf.append("\n* Signature: ").append(_signature);
        buf.append("\n* Published: ").append(new Date(_published));
        if (log.shouldInfo()) {
            if (_peers != null) {
                buf.append("\n* Peers (").append(_peers.size()).append("):");
                for (Hash hash : _peers) {
                    buf.append("\n* Peer hash: ").append(hash);
                }
            }
            buf.append("\nOptions (").append(_options.size()).append("):");
            for (Map.Entry<Object, Object> e : _options.entrySet()) {
                String key = (String) e.getKey();
                String val = (String) e.getValue();
                buf.append("\n* ").append(key).append(": ").append(val);
            }
            if (!_addresses.isEmpty()) {
                buf.append("\nAddresses (").append(_addresses.size()).append("):");
                for (RouterAddress addr : _addresses) {
                    buf.append("\n    ").append(addr);
                }
            }
        }
        String rv = buf.toString();
        return rv;
    }

}
