package net.i2p.router.transport.udp;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Map;
import net.i2p.data.Base64;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.util.Addresses;
import net.i2p.util.LHMCache;
import net.i2p.util.SystemVersion;

/**
 * <p>Parses and caches the host, port, introducer list, MTU, and key data from a RouterAddress
 * for the SSU and SSU2 transport styles.
 */
class UDPAddress {
    /** <p>The host name or literal address. */
    private final String _host;
    /** <p>The resolved host address. */
    private InetAddress _hostAddress;
    /** <p>The UDP port. */
    private final int _port;
    /** <p>The introducer tags. */
    private final long[] _introTags;
    /** <p>When the introducers expire. */
    private final long[] _introExps;
    /** <p>The introducer hashes. */
    private final Hash[] _introHashes;
    /** <p>The MTU of the address. */
    private final int _mtu;
    /** <p>True if the address supports IPv4, both flags if both. */
    private final boolean _isIPv4;
    /** <p>True if the address supports IPv6. */
    private final boolean _isIPv6;

    /** <p>Config key for SSU port. */
    public static final String PROP_PORT = RouterAddress.PROP_PORT;
    /** <p>Config key for SSU host. */
    public static final String PROP_HOST = RouterAddress.PROP_HOST;
    /** <p>Property key for MTU. */
    public static final String PROP_MTU = "mtu";

    /** <p>Property key for capabilities. */
    public static final String PROP_CAPACITY = "caps";
    /** <p>'B'. */
    public static final char CAPACITY_TESTING = 'B';
    /** <p>'C'. */
    public static final char CAPACITY_INTRODUCER = 'C';

    /** <p>Introducer tag. */
    public static final String PROP_INTRO_TAG_PREFIX = "itag";
    /** <p>Introduction expiration prefix. */
    public static final String PROP_INTRO_EXP_PREFIX = "iexp";
    /** <p>Introduction hash prefix for SSU2. */
    public static final String PROP_INTRO_HASH_PREFIX = "ih";

    /** <p>Maximum number of introducers per address. */
    static final int MAX_INTRODUCERS = 5;
    /** <p>Introducer tag property names indexed by position. */
    static final String[] PROP_INTRO_TAG;
    /** <p>Config keys of the introducer expirations. */
    private static final String[] PROP_INTRO_EXP;
    /** <p>Config keys of the introducer hashes. */
    private static final String[] PROP_INTRO_HASH;
    /** <p>Static initializer. */
    static {
        // object churn
        PROP_INTRO_TAG = new String[MAX_INTRODUCERS];
        PROP_INTRO_EXP = new String[MAX_INTRODUCERS];
        PROP_INTRO_HASH = new String[MAX_INTRODUCERS];
        for (int i = 0; i < MAX_INTRODUCERS; i++) {
            PROP_INTRO_TAG[i] = PROP_INTRO_TAG_PREFIX + i;
            PROP_INTRO_EXP[i] = PROP_INTRO_EXP_PREFIX + i;
            PROP_INTRO_HASH[i] = PROP_INTRO_HASH_PREFIX + i;
        }
    }

    /**
     * <p>Check whether a peer address declares more introducers than the spec
     * allows. Each introducer requires a tag property, so any tag at or
     * beyond our cap means the peer is out of spec.
     *
     * @param addr the peer's transport address
     * @return true if introducer properties beyond MAX_INTRODUCERS are present
     * @since 0.9.71+
     */
    static boolean tooManyIntroducers(RouterAddress addr) {
        for (int i = MAX_INTRODUCERS; i < 32; i++) {
            if (addr.getOption(PROP_INTRO_TAG_PREFIX + i) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * <p>Check whether a property-order parse error names an introducer
     * property beyond our cap, e.g. "iexp10". Such a peer wrote its
     * introducer options numerically instead of in the required sorted
     * order, which only happens with more introducers than we support.
     *
     * @param msg the DataFormatException message
     * @return true if an over-cap introducer key appears in the message
     * @since 0.9.71+
     */
    static boolean overCapIntroducerKey(String msg) {
        String[] prefixes = {PROP_INTRO_TAG_PREFIX,
                             PROP_INTRO_EXP_PREFIX, PROP_INTRO_HASH_PREFIX};
        for (String prefix : prefixes) {
            int i = msg.indexOf(prefix);
            while (i >= 0) {
                int j = i + prefix.length();
                int k = j;
                while (k < msg.length() && Character.isDigit(msg.charAt(k))) {k++;}
                if (k > j) {
                    try {
                        if (Integer.parseInt(msg.substring(j, k)) >= MAX_INTRODUCERS) {
                            return true;
                        }
                    } catch (NumberFormatException nfe) { /* absurdly long digits */ }
                }
                i = msg.indexOf(prefix, i + 1);
            }
        }
        return false;
    }

    /**
     * <p>Parse and cache router address data.
     *
     * @param addr the address to parse, null for an invalid address
     */
    public UDPAddress(RouterAddress addr) {
        if (addr == null) {
            _host = null;
            _port = 0;
            _introTags = null;
            _introExps = null;
            _introHashes = null;
            _mtu = 0;
            _isIPv4 = false;
            _isIPv6 = false;
            return;
        }
        // An IPv4-mapped host ("::ffff:a.b.c.d", what i2pd up to 0.9.64 publishes for an
        // IPv4 address) is IPv4. Collapsing it here keeps _isIPv4/_isIPv6, the MTU
        // rectification below and the host the socket is built from all agreeing on the
        // family — unnormalized, both flags come out true.
        _host = Addresses.normalizeHost(addr.getHost());
        _port = addr.getPort();
        String caps = addr.getOption(PROP_CAPACITY);
        _isIPv4 = (_host != null && _host.contains(".")) || (caps != null && caps.contains("4"));
        _isIPv6 = (_host != null && _host.contains(":")) || (caps != null && caps.contains("6"));

        /** <p>True if the address advertises SSU2 only. */
        final boolean ssu2only = addr.getTransportStyle().equals("SSU2");
        int cmtu = 0;
        try {
            String mtu = addr.getOption(PROP_MTU);
            if (mtu != null) {
                int imtu = Integer.parseInt(mtu);
                boolean isIPv6 = _host != null && _host.contains(":");
                if (isIPv6 && imtu > 1420) {
                    // fix for brokered tunnels with too big MTU
                    if (imtu > 1472 && _host.startsWith("2001:470:"))
                        imtu = 1472;
                    else if (_host.startsWith("2a06:a004:"))
                        imtu = 1420;
                }
                if (ssu2only) {
                    // 1280 min is not enforced here, so that it may be
                    // rejected in OES2 constructor and IES2.gotRI()
                    cmtu = Math.min(imtu, PeerState2.MAX_MTU);
                } else {
                    cmtu = MTU.rectify(isIPv6, imtu);
                }
            } else if (_host != null) {
                if (_host.startsWith("2001:470:"))
                    cmtu = 1472;
                else if (_host.startsWith("2a06:a004:"))
                    cmtu = 1420;
            }
        } catch (NumberFormatException nfe) { /* ignored */ }
        _mtu = cmtu;

        long[] cintroTags = null;
        long[] cintroExps = null;
        Hash[] cintroHashes = null;
        for (int i = MAX_INTRODUCERS - 1; i >= 0; i--) {
            String t = addr.getOption(PROP_INTRO_TAG[i]);
            if (t == null) continue;
            long tag;
            try {
                tag = Long.parseLong(t);
                if (tag <= 0) continue;
            } catch (NumberFormatException nfe) {
                continue;
            }

            // An introducer we can use is named by its router hash
            Hash hash = null;
            String shash = addr.getOption(PROP_INTRO_HASH[i]);
            if (shash != null) {
                byte[] bhash = Base64.decode(shash);
                if (bhash != null && bhash.length == Hash.HASH_LENGTH) {
                    hash = Hash.create(bhash);
                }
            }
            if (hash == null) continue;

            // expiration is optional
            long exp = 0;
            t = addr.getOption(PROP_INTRO_EXP[i]);
            if (t != null) {
                try {
                    exp = Long.parseLong(t) * 1000L;
                } catch (NumberFormatException nfe) { /* ignored */ }
            }

            if (cintroTags == null) {
                cintroTags = new long[i+1];
                cintroExps = new long[i+1];
                cintroHashes = new Hash[i+1];
            }
            cintroTags[i] = tag;
            cintroExps[i] = exp;
            cintroHashes[i] = hash;
        }

        int numOK = 0;
        if (cintroTags != null) {
            // Validate the intro parameters, and shrink the
            // introTags array if they aren't all valid,
            // since we use the length for the valid count.
            // A peer that numbers its introducers with a gap leaves a
            // zero tag in the middle of the arrays.
            for (int i = 0; i < cintroTags.length; i++) {
                if (cintroTags[i] > 0 && cintroHashes[i] != null)
                    numOK++;
            }
            if (numOK != cintroTags.length) {
                int cur = 0;
                for (int i = 0; i < cintroTags.length; i++) {
                    if (cintroTags[i] > 0 && cintroHashes[i] != null) {
                        if (cur != i) {
                            // just shift these down, all three arrays stay aligned
                            cintroTags[cur] = cintroTags[i];
                            cintroExps[cur] = cintroExps[i];
                            cintroHashes[cur] = cintroHashes[i];
                        }
                        cur++;
                    }
                }
                cintroTags = Arrays.copyOfRange(cintroTags, 0, numOK);
                cintroExps = Arrays.copyOfRange(cintroExps, 0, numOK);
                cintroHashes = Arrays.copyOfRange(cintroHashes, 0, numOK);
            }
        }
        _introTags = cintroTags;
        _introExps = cintroExps;
        _introHashes = cintroHashes;
    }

    /**
     * <p>Host string from the router address.
     *
     * @return the host, null when the address is invalid
     */
    public String getHost() { return _host; }

    /**
     * <p>The InetAddress for the router address's host, looked up on first use.
     * <p>
     * Hostnames are not resolved; a host that is not a literal IP address
     * gives a null address.
     *
     * @return InetAddress or null
     */
    InetAddress getHostAddress() {
        if (_hostAddress == null)
            _hostAddress = getByName(_host);
        return _hostAddress;
    }

    /**
     * <p>Port number from the router address.
     *
     * @return the port, 0 when the address is invalid
     */
    public int getPort() { return _port; }

    /**
     * <p>How many introducers this address carries.
     *
     * @return the introducer count, 0 when there are none
     */
    int getIntroducerCount() { return (_introTags == null ? 0 : _introTags.length); }

    /**
     * <p>Introducer tag for the given introducer.
     *
     * @param i the introducer index, from 0
     * @return greater than zero
     */
    long getIntroducerTag(int i) {
        if (_introTags == null || i < 0 || i >= getIntroducerCount())
            return 0;
        return _introTags[i];
    }

    /**
     * <p>Expiration for the given introducer.
     *
     * @param i the introducer index, from 0
     * @return ms since epoch, zero if unset
     * @since 0.9.30
     */
    long getIntroducerExpiration(int i) {
        if (_introExps == null || i < 0 || i >= getIntroducerCount())
            return 0;
        return _introExps[i];
    }

    /**
     * <p>Introducer hash for the given introducer.
     *
     * @param i the introducer index, from 0
     * @return the introducer hash, null when unset or out of range
     * @since 0.9.55
     */
    Hash getIntroducerHash(int i) {
        if (_introHashes == null || i < 0 || i >= getIntroducerCount())
            return null;
        return _introHashes[i];
    }

    /**
     * <p>Whether this address is IPv4.
     *
     * @return true when the address is IPv4
     * @since 0.9.55
     */
    boolean isIPv4() { return _isIPv4; }

    /**
     * <p>Whether this address is IPv6.
     *
     * @return true when the address is IPv6
     * @since 0.9.55
     */
    boolean isIPv6() { return _isIPv6; }

    /**
     * <p>The MTU to use for this address.
     *
     * @return 0 if unset or invalid; rectified via {@link net.i2p.router.transport.udp.MTU#rectify}
     * @since 0.9.2
     */
    int getMTU() {
        return _mtu;
    }

    /**
     * <p>String representation.
     *
     * @return a human readable description of this address
     */
    @Override
    public String toString() {
        StringBuilder rv = new StringBuilder(64);
        rv.append("ssu://");
        if ( (_host != null) && (_port > 0) )
            rv.append(_host).append(':').append(_port);
        else
            rv.append("autodetect.not.yet.complete:").append(_port);
        return rv.toString();
    }


    /**
     * <p>Textual IP to InetAddress, because {@link java.net.InetAddress#getByName} is slow.
     * Copied from Addresses.java, but caching InetAddress rather than byte[].
     */
    private static final Map<String, InetAddress> _inetAddressCache;

    /** <p>Static initializer. */
    static {
        long maxMemory = SystemVersion.getMaxMemory();
        long min = 128;
        long max = 2048;
        // 512 nominal for 128 MB
        int size = (int) Math.max(min, Math.min(max, 1 + (maxMemory / (256*1024))));
        _inetAddressCache = new LHMCache<>(size);
    }

    /**
     * <p>
     * Caching version of {@link java.net.InetAddress#getByName(String) getByName(host)}, which is slow.
     * Caches numeric IPs only.
     * As of 0.9.32, will NOT resolve hostnames.
     * <p>
     * Unlike {@link java.net.InetAddress#getByName}, we do NOT allow numeric IPs
     * of the form d.d.d, d.d, or d, as these are almost certainly mistakes.
     *
     * @param host literal IPv4 or IPv6; if null or hostname, returns null
     * @return InetAddress or null
     */
    private static InetAddress getByName(String host) {
        if (host == null)
            return null;
        InetAddress rv;
        synchronized (_inetAddressCache) {
            rv = _inetAddressCache.get(host);
        }
        if (rv == null && Addresses.isIPAddress(host)) {
            try {
                rv = InetAddress.getByName(host);
                synchronized (_inetAddressCache) {
                    _inetAddressCache.put(host, rv);
                }
            } catch (UnknownHostException uhe) { /* ignored */ }
        }
        return rv;
    }

    /** <p>Clear cache. */
    static void clearCache() {
        synchronized(_inetAddressCache) {
            _inetAddressCache.clear();
        }
    }

}
