package net.i2p.util;

/*
 * public domain
 */

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.apache.http.conn.util.InetAddressUtils;
import net.i2p.data.DataHelper;

import java.nio.charset.StandardCharsets;
/**
 * <p>Methods to get the local addresses, and other IP utilities.
 * <p>
 * <b>Performance Warning:</b> Many methods in this class are very slow on Windows
 * (approximately 200ms + 50ms per interface). Consider caching results when possible.
 *
 * @since 0.8.3 moved to core from router/transport
 */
public abstract class Addresses {

    /**
     * <p>Private constructor to prevent instantiation.
     */
    private Addresses() {
    }

    /** <p>Proc file listing the IPv6 interfaces. */
    private static final File IF_INET6_FILE = new File("/proc/net/if_inet6");
    /** <p>Time the interface cache stays valid. */
    private static final long INET6_CACHE_EXPIRE = 10 * (long) 60 * 1000;
    /** <p>True where the proc interface cache is usable. */
    private static final boolean INET6_CACHE_ENABLED = !SystemVersion.isMac() && !SystemVersion.isWindows() &&
                                                    !SystemVersion.isAndroid() && IF_INET6_FILE.exists();
    /** <p>Flag of a permanent interface address. */
    private static final int FLAG_PERMANENT = 0x80;
    /** <p>Flag of a deprecated interface address. */
    private static final int FLAG_DEPRECATED = 0x20;
    /** <p>Flag of a temporary interface address. */
    private static final int FLAG_TEMPORARY = 0x01;
    /** <p>When the interface cache was read. */
    private static long ifCacheTime;
    /** <p>Cached interface addresses, null if disabled. */
    private static final Map<Inet6Address, Inet6Addr> _ifCache = INET6_CACHE_ENABLED ? new HashMap<>(8) : null;
    /** <p>12 char hex lower case. */
    private static final Set<String> _macCache = new HashSet<>();

    /**
     * <p>Regex matching the longest zero run.
     * See also: <a href="https://datatracker.ietf.org/doc/html/rfc5952">RFC 5952 (IPv6 address text representation)</a>
     * See also: <a href="https://stackoverflow.com/questions/7043983/ipv6-address-into-compressed-form-in-java">compressed IPv6 form</a>
     */
    private static final String RFC5952_MATCH = "((?:(?:^|:)0+\\b){2,}):?(?!\\S*\\b\\1:0+\\b)(\\S*)";
    /** <p>Compiled matcher for the zero run. */
    private static final Pattern RFC5952_PATTERN = Pattern.compile(RFC5952_MATCH);

/**
 * <p>Do we have any address of this type?
 * Use {@link #getConnectedAddressTypes()} to get all types at once for better performance.
 *
 * @param type the address type to check
 * @return true if connected to the specified address type
 * @since 0.9.54
 */
    public static boolean isConnected(AddressType type) {
        switch (type) {
            case IPV6:
                return isConnectedIPv6();

            case YGG:
                return getYggdrasilAddress() != null;

            case IPV4:
            default:
                return isConnected();
        }
    }

/**
 * <p>Do we have any non-loop, non-wildcard IPv4 address at all?
 * Use getConnectedAddressTypes() to get all types at once for better performance.
 *
 * @return true if connected to IPv4
 * @since 0.9.4
 */
    public static boolean isConnected() {
        // not as good as using a Java DBus implementation to talk to NetworkManager...
        return !getAddresses(true, false, false).isEmpty();
    }

/**
 * <p>Do we have any non-loop, non-wildcard IPv6 address at all?
 * Use getConnectedAddressTypes() to get all types at once for better performance.
 *
 * @return true if connected to IPv6
 * @since 0.9.29
 */
    public static boolean isConnectedIPv6() {
        // not as good as using a Java DBus implementation to talk to NetworkManager...
        for (String ip : getAddresses(false, true)) {
            if (ip.contains(":"))
                return true;
        }
        return false;
    }

/**
 * <p>First non-local IPv4 address found.
 *
 * @return the first non-local IPv4 address found, or null
 */
    public static String getAnyAddress() {
        SortedSet<String> a = getAddresses();
        if (!a.isEmpty())
            return a.first();
        return null;
    }

/**
 * <p>All non-IPv6 addresses excluding local, broadcast, and multicast addresses.
 *
 * @return a sorted set of all addresses, excluding
 *         IPv6, local, broadcast, multicast, etc.
 */
    public static SortedSet<String> getAddresses() {
        return getAddresses(false, false);
    }

/**
 * <p>All addresses excluding only link-local and multicast addresses.
 *
 * @return a sorted set of all addresses, excluding
 *         only link-local and multicast
 *
 * @since 0.8.3
 */
    public static SortedSet<String> getAllAddresses() {
        return getAddresses(true, true);
    }

/**
 * <p>Warning: When includeLocal is false,
 * all returned addresses should be routable, but they are not necessarily
 * appropriate for external use. For example, Teredo and 6to4 addresses
 * are included with IPv6 results. Additional validation is recommended.
 * See e.g. {@link net.i2p.router.transport.TransportUtil#isPubliclyRoutable}.
 *
 * @param includeLocal whether to include local addresses and deprecated IPv6 addresses
 * @param includeIPv6 whether to include IPv6 addresses
 * @return a sorted set of all addresses including wildcard
 * @since 0.8.3
 */
    public static SortedSet<String> getAddresses(boolean includeLocal, boolean includeIPv6) {
        return getAddresses(includeLocal, includeLocal, includeIPv6);
    }

/**
 * <p>Warning: When includeSiteLocal and includeLoopbackAndWildcard are false,
 * all returned addresses should be routable, but they are not necessarily
 * appropriate for external use. For example, Teredo and 6to4 addresses
 * are included with IPv6 results. Additional validation is recommended.
 * See e.g. {@link net.i2p.router.transport.TransportUtil#isPubliclyRoutable}.
 *
 * @param includeSiteLocal whether to include private addresses like 192.168.x.x and deprecated IPv6 addresses
 * @param includeLoopbackAndWildcard whether to include loopback addresses (127.x.x.x) and wildcard (0.0.0.0)
 * @param includeIPv6 whether to include IPv6 addresses
 * @return a sorted set of all addresses
 * @since 0.9.4
 */
    public static SortedSet<String> getAddresses(boolean includeSiteLocal,
                                                 boolean includeLoopbackAndWildcard,
                                                 boolean includeIPv6) {
        return getAddresses(includeSiteLocal, includeLoopbackAndWildcard, includeIPv6, includeIPv6);
    }

/**
 * <p>Warning: When includeSiteLocal and includeLoopbackAndWildcard are false,
 * all returned addresses should be routable, but they are not necessarily
 * appropriate for external use. For example, Teredo and 6to4 addresses
 * are included with IPv6 results. Additional validation is recommended.
 * See e.g. {@link net.i2p.router.transport.TransportUtil#isPubliclyRoutable}.
 *
 * @param includeSiteLocal whether to include private addresses like 192.168.x.x and deprecated IPv6 addresses
 * @param includeLoopbackAndWildcard whether to include loopback addresses (127.x.x.x) and wildcard (0.0.0.0)
 * @param includeIPv6 whether to include IPv6 addresses
 * @param includeIPv6Temporary whether to include IPv6 temporary addresses
 * @return a sorted set of all addresses
 * @since 0.9.46
 */
    public static SortedSet<String> getAddresses(boolean includeSiteLocal,
                                                 boolean includeLoopbackAndWildcard,
                                                 boolean includeIPv6,
                                                 boolean includeIPv6Temporary) {
        boolean haveIPv4 = false;
        boolean haveIPv6 = false;
        SortedSet<String> rv = new TreeSet<>();
        final boolean omitDeprecated = INET6_CACHE_ENABLED && !includeSiteLocal && includeIPv6;
        try {
            InetAddress localhost = InetAddress.getLocalHost();
            InetAddress[] allMyIps = InetAddress.getAllByName(localhost.getCanonicalHostName());
            if (allMyIps != null) {
                for (int i = 0; i < allMyIps.length; i++) {
                    boolean isv4 = allMyIps[i] instanceof Inet4Address;
                    if (isv4)
                        haveIPv4 = true;
                    else
                        haveIPv6 = true;
                    if (shouldInclude(allMyIps[i], includeSiteLocal,
                                      includeLoopbackAndWildcard, includeIPv6)) {
                        rv.add(stripScope(allMyIps[i].getHostAddress()));
                    }
                }
            }
        } catch (UnknownHostException e) { /* ignored */ }

        try {
            Enumeration<NetworkInterface> ifcs = NetworkInterface.getNetworkInterfaces();
            if (ifcs != null) {
                Set<String> newMacs = new HashSet<>(8);
                while (ifcs.hasMoreElements()) {
                    NetworkInterface ifc = ifcs.nextElement();
                    if (!ifc.isUp()) {
                        // This is super-important on Windows which has 40+ down interfaces
                        // and will also deliver IP addresses for down interfaces,
                        // for example recently disconnected wifi.
                        continue;
                    }
                    try {
                        byte[] mac = ifc.getHardwareAddress();
                        if (mac != null && mac.length == 6) {
                            newMacs.add(DataHelper.toString(mac));
                        }
                    } catch (SocketException ioe) { /* ignored */ }
                    for (Enumeration<InetAddress> addrs =  ifc.getInetAddresses(); addrs.hasMoreElements();) {
                        InetAddress addr = addrs.nextElement();
                        boolean isv4 = addr instanceof Inet4Address;
                        if (isv4)
                            haveIPv4 = true;
                        else
                            haveIPv6 = true;
                        if (omitDeprecated && !isv4 && isDeprecated((Inet6Address) addr))
                            continue;
                        if (!includeIPv6Temporary && !isv4 && isTemporary((Inet6Address) addr))
                            continue;
                        if (shouldInclude(addr, includeSiteLocal,
                                          includeLoopbackAndWildcard, includeIPv6)) {
                            rv.add(stripScope(addr.getHostAddress()));
                        }
                    }
                }
                if (!newMacs.isEmpty()) {
                    synchronized (_macCache) {
                        _macCache.clear();
                        _macCache.addAll(newMacs);
                    }
                }
            }
        } catch (SocketException e) { /* ignored */ } catch (Error e) {
            // Windows, possibly when IPv6 only...
            // https://bugs.openjdk.java.net/browse/JDK-8046500
            // java.lang.Error: IP Helper Library GetIfTable function failed
            //   at java.net.NetworkInterface.getAll(Native Method)
            //   at java.net.NetworkInterface.getNetworkInterfaces(Unknown Source)
            //   at net.i2p.util.Addresses.getAddresses ...
        }

        if (includeLoopbackAndWildcard) {
            if (haveIPv4)
                rv.add("0.0.0.0");
            if (includeIPv6 && haveIPv6)
                rv.add("0:0:0:0:0:0:0:0");  // we could do "::" but all the other ones are probably in long form
        }
        return rv;
    }

/**
 * <p>Caller should cache results for better performance.
 *
 * @return the IPv6 address with prefix 02xx: or 03xx:, or null
 * @since 0.9.49
 */
    public static byte[] getYggdrasilAddress() {
        if (SystemVersion.isAndroid())
            return null;
        try {
            Enumeration<NetworkInterface> ifcs = NetworkInterface.getNetworkInterfaces();
            if (ifcs != null) {
                while (ifcs.hasMoreElements()) {
                    NetworkInterface ifc = ifcs.nextElement();
                    if (!ifc.isUp())
                        continue;
                    for (Enumeration<InetAddress> addrs =  ifc.getInetAddresses(); addrs.hasMoreElements();) {
                        InetAddress addr = addrs.nextElement();
                        byte[] ip = addr.getAddress();
                        if (ip.length == 16 && (ip[0] & 0xfe) == 0x02)
                            return ip;
                    }
                }
            }
        } catch (SocketException e) { /* ignored */ } catch (Error e) { /* ignored */ }
        return null;
    }

/**
 * <p>Efficiently get all connected address types in one pass.
 * Caller should cache results for better performance.
 *
 * @return the set of connected address types, non-null
 * @since 0.9.54
 */
    public static Set<AddressType> getConnectedAddressTypes() {
        Set<AddressType> rv = EnumSet.noneOf(AddressType.class);
        try {
            Enumeration<NetworkInterface> ifcs = NetworkInterface.getNetworkInterfaces();
            if (ifcs != null) {
                while (ifcs.hasMoreElements()) {
                    NetworkInterface ifc = ifcs.nextElement();
                    if (!ifc.isUp())
                        continue;
                    for (Enumeration<InetAddress> addrs =  ifc.getInetAddresses(); addrs.hasMoreElements();) {
                        InetAddress addr = addrs.nextElement();
                        byte[] ip = addr.getAddress();
                        if (ip.length == 16 && (ip[0] & 0xfe) == 0x02) {
                            rv.add(AddressType.YGG);
                        } else if (shouldInclude(addr, true, false, true)) {
                            rv.add(ip.length == 16 ? AddressType.IPV6 : AddressType.IPV4);
                        }
                    }
                }
            }
        } catch (SocketException e) { /* ignored */ } catch (Error e) { /* ignored */ }
        return rv;
    }

    /**
     * <p>Strip the trailing "%nn" from {@link java.net.Inet6Address#getHostAddress}.
     *
     * @param ip the host address string, possibly with a %nn scope suffix
     * @return the address with any scope suffix removed
     */
    private static String stripScope(String ip) {
        int pct = ip.indexOf('%');
        if (pct > 0)
            ip = ip.substring(0, pct);
        return ip;
    }

    /**
     * <p>Checks whether an address counts as one of ours.
     *
     * @param ia the address to check
     * @param includeSiteLocal true to accept site local addresses
     * @param includeLoopbackAndWildcard true to accept loopback and wildcard
     * @param includeIPv6 true to accept IPv6 addresses
     * @return true if the address is local
     */
    private static boolean shouldInclude(InetAddress ia, boolean includeSiteLocal,
                                         boolean includeLoopbackAndWildcard, boolean includeIPv6) {
        byte[] ip = ia.getAddress();

        return
            (!ia.isLinkLocalAddress()) &&     // 169.254.x.x
            (!ia.isMulticastAddress()) &&
            (includeLoopbackAndWildcard ||
             ((!ia.isAnyLocalAddress()) &&
              (!ia.isLoopbackAddress()))) &&
            (includeSiteLocal ||
             ((!ia.isSiteLocalAddress()) &&
              // disallow fc00::/8 and fd00::/8 (Unique local addresses RFC 4193)
              // and yggdrasil
              // not recognized as local by InetAddress
              (ip.length != 16 ||
               ((ip[0] & 0xff) >= 0x20 && (ip[0] & 0xff) <= 0x3f)))) &&
            // Hamachi 5/8 allocated to RIPE (30 November 2010)
            // Removed from TransportImpl.isPubliclyRoutable()
            // Check moved to here, for now, but will eventually need to
            // remove it from here also.
            //(includeLocal ||
            //(!ia.getHostAddress().startsWith("5."))) &&
            (includeIPv6 ||
             ip.length == 4);
    }

/**
 * <p>Convenience method to convert an IP address to a String without throwing an exception.
 *
 * @param addr the IP address as byte array
 * @return string representation, or "null" for null input, or "Bad IP length x" if length is invalid
 * @since 0.8.12
 */
    public static String toString(byte[] addr) {
        if (addr == null)
            return "null";
        try {
            return InetAddress.getByAddress(addr).getHostAddress();
        } catch (UnknownHostException uhe) {
            return "Bad IP length " + addr.length;
        }
    }

/**
 * <p>
 * Convenience method to convert an IP address and port to a String without throwing an exception.
 *
 * @param addr the IP address as byte array
 * @param port the port number
 * @return formatted string as "ipv4:port" or "[ipv6]:port", or error message for invalid input
 * @since 0.8.12
 */
    public static String toString(byte[] addr, int port) {
        if (addr == null)
            return "null:" + port;
        try {
            String ip = InetAddress.getByAddress(addr).getHostAddress();
            if (addr.length != 16)
                return ip + ':' + port;
            return '[' + ip + "]:" + port;
        } catch (UnknownHostException uhe) {
            return "(Bad IP length " + addr.length + "):" + port;
        }
    }

/**
 * <p>Same as {@link #toString()} but returns IPv6 in compressed form per RFC 5952.
 *
 * @param addr the IP address as byte array
 * @return canonical string representation, or "null" for null input, or "bad IP length x" if length is invalid
 * @since 0.9.57
 */
    public static String toCanonicalString(byte[] addr) {
        if (addr == null)
            return "null";
        try {
            String rv = InetAddress.getByAddress(addr).getHostAddress();
            if (addr.length == 16)
                rv = x_toCanonicalString(rv);
            return rv;
        } catch (UnknownHostException uhe) {
            return "bad IP length " + addr.length;
        }
    }

/**
 * <p>Same as toString() but returns IPv6 in compressed form per RFC 5952.
 *
 * @param addr the IP address as byte array
 * @param port the port number
 * @return canonical string representation with port, or error message for invalid input
 * @since 0.9.57
 */
    public static String toCanonicalString(byte[] addr, int port) {
        if (addr == null)
            return "null:" + port;
        try {
            String ip = InetAddress.getByAddress(addr).getHostAddress();
            if (addr.length != 16)
                return ip + ':' + port;
            ip = x_toCanonicalString(ip);
            return '[' + ip + "]:" + port;
        } catch (UnknownHostException uhe) {
            return "(bad IP length " + addr.length + "):" + port;
        }
    }

/**
 * <p>Converts IPv6 to compressed form per RFC 5952. IPv4 returned unchanged.
 *
 * @param host the address to compress, an IPv6 literal containing ':' or an
 *             IPv4 literal returned unchanged
 * @return canonical string representation, or "null" for null input
 * @since 0.9.57
 */
    public static String toCanonicalString(String host) {
        if (host == null)
            return "null";
        if (host.indexOf(':') < 0)
            return host;
        return x_toCanonicalString(host);
    }

    /**
     * <p>Does the RFC 5952 substitution and drops a redundant leading zero group.
     *
     * @param host non-null
     * @return the canonical form of the IPv6 host string
     * @since 0.9.57
     */
    private static String x_toCanonicalString(String host) {
        String rv =  RFC5952_PATTERN.matcher(host).replaceAll("::$2");
        if (rv.startsWith("0::"))
            rv = rv.substring(1);
        return rv;
    }

    /**
     * <p>Convenience method to convert and validate a port String
     * without throwing an exception.
     * Does not trim.
     *
     * @param port the port number
     * @return 1-65535 or 0 if invalid
     * @since 0.9.3
     */
    public static int getPort(String port) {
        int rv = 0;
        if (port != null) {
            try {
                int iport = Integer.parseInt(port);
                if (iport > 0 && iport <= 65535)
                    rv = iport;
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        return rv;
    }

    /**
     * <p>Textual IP to bytes, because {@link java.net.InetAddress#getByName} is slow.
     *
     * @since 0.9.3
     */
    private static final Map<String, byte[]> _IPAddress;
    /** <p>Hosts recently found not to resolve. */
    private static final Map<String, Long> _negativeCache;
    /** <p>Time a failed lookup is remembered. */
    private static final long NEG_CACHE_TIME = 60*60*1000L;

    static {
        int size;
        I2PAppContext ctx = I2PAppContext.getCurrentContext();
        if (ctx != null && ctx.isRouterContext()) {
            long maxMemory = SystemVersion.getMaxMemory();
            long min = 256;
            long max = 4096;
            // 2048 nominal for 128 MB
            size = (int) Math.max(min, Math.min(max, 1 + (maxMemory / (64*1024))));
        } else {
            size = 32;
        }
        _IPAddress = new LHMCache<>(size);
        _negativeCache = new LHMCache<>(128);
    }

/**
 * <p>
 * Caching version of {@link java.net.InetAddress#getByName(String) getByName(host)}.getAddress(), which is slow.
 * Caches numeric addresses only. Will resolve but not cache DNS addresses.
 * <p>
 * DEPRECATED for IPs in RouterAddresses, blocklists, etc.; use {@link #getIPOnly} instead.
 * <p>
 * Behavior differences from {@link java.net.InetAddress#getByName}:
 * <ul>
 * <li>Does not allow numeric IPs of the form d.d.d, d.d, or d (considered mistakes)
 * <li>Returns null for null or empty host (vs. 127.0.0.1 in {@link InetAddress}).
 * </ul>
 *
 * @param host DNS or IPv4 or IPv6 address; if null or empty returns null
 * @return IP address bytes or null
 * @since 0.9.3
 */
    public static byte[] getIP(String host) {
        if (host == null || host.isEmpty())
            return null;
        byte[] rv;
        synchronized (_IPAddress) {
            rv = _IPAddress.get(host);
        }
        if (rv == null) {
            synchronized (_negativeCache) {
                Long when = _negativeCache.get(host);
                if (when != null) {
                    if (when.longValue() > System.currentTimeMillis() - NEG_CACHE_TIME)
                        return null;
                    _negativeCache.remove(host);
                }
            }
            try {
                rv = InetAddress.getByName(host).getAddress();
                if (isIPAddress(host)) {
                    synchronized (_IPAddress) {
                        _IPAddress.put(host, rv);
                    }
                }
                // else we do not cache hostnames here, we rely on the JVM
            } catch (UnknownHostException uhe) {
                synchronized (_negativeCache) {
                    _negativeCache.put(host, Long.valueOf(System.currentTimeMillis()));
                }
            }
        }
        return rv;
    }

/**
 * <p>
 * Caching version of {@link java.net.InetAddress#getByName(String) getByName(host)}.getAddress(), which is slow.
 * Resolves literal IP addresses only without DNS lookups. Returns null for hostnames.
 * <p>
 * PREFERRED for IPs in RouterAddresses, blocklists, etc. over {@link #getIP}
 * because it avoids getByName() in most cases.
 * <p>
 * Behavior differences from {@link java.net.InetAddress#getByName}:
 * <ul>
 * <li>Does not allow numeric IPs of the form d.d.d, d.d, or d (considered mistakes)
 * <li>Returns null for null or empty host (vs. 127.0.0.1 in InetAddress).
 * </ul>
 *
 * @param host literal IPv4 or IPv6 address; if null returns null
 * @return IP address bytes or null
 * @since 0.9.32
 */
    public static byte[] getIPOnly(String host) {
        if (host == null || host.isEmpty())
            return null;
        byte[] rv;
        synchronized (_IPAddress) {
            rv = _IPAddress.get(host);
        }
        // An IPv4-mapped host such as "::ffff:1.2.3.4" is not a valid IPv6 literal to
        // isIPAddress(), and getIPv4() rejects it at the colons, so collapse it first —
        // otherwise the address parses as null and the peer is unreachable.
        String norm = normalizeHost(host);
        if (rv == null && isIPAddress(norm)) {
            if (norm.indexOf('.') > 0) {
                rv = getIPv4(norm);
                if (rv == null)
                    return null;
            } else if (norm.indexOf(':') >= 0 && !norm.contains("::")) {
                rv = getIPv6(norm);
                if (rv == null)
                    return null;
            } else {
                return null;
            }
            synchronized (_IPAddress) {
                _IPAddress.put(host, rv);
            }
        }
        return rv;
    }

/**
 * <p>
 * Collapse an IPv4-mapped IPv6 address to its IPv4 form. A dual-stack socket hands these
 * to us for every IPv4 peer that reaches it, and {@link java.net.Inet6Address#getHostAddress()}
 * renders one as {@code ::ffff:a.b.c.d}, which every family test in the tree then reads
 * as IPv6. Ref: RFC 4291 sec. 2.5.5.2.
 * <p>
 * See {@link #isIPv4Mapped(byte[])} for why the deprecated {@code ::a.b.c.d} form is left alone.
 *
 * @param ip 4 or 16 byte address, null ok
 * @return 4 bytes if the address is IPv4-mapped, otherwise ip unchanged
 * @since 0.9.72+
 */
    public static byte[] normalize(byte[] ip) {
        if (isIPv4Mapped(ip)) {
            byte[] rv = new byte[4];
            System.arraycopy(ip, 12, rv, 0, 4);
            return rv;
        }
        return ip;
    }

/**
 * <p>
 * Whether the address is an IPv4-mapped IPv6 address, the {@code ::ffff:a.b.c.d} form.
 * Not the deprecated IPv4-compatible form {@code ::a.b.c.d} — that one is a real IPv6
 * address, and Java renders it as {@code 0:0:0:0:0:0:a.b.c.d}, so collapsing it would
 * change which address we mean. Ref: RFC 4291 sec. 2.5.5.2.
 *
 * @param ip 4 or 16 byte address, null ok
 * @return true if the address is 16 bytes and IPv4-mapped
 * @since 0.9.72+
 */
    public static boolean isIPv4Mapped(byte[] ip) {
        if (ip == null || ip.length != 16)
            return false;
        for (int i = 0; i < 10; i++) {
            if (ip[i] != 0)
                return false;
        }
        return (ip[10] & 0xff) == 0xff && (ip[11] & 0xff) == 0xff;
    }

/**
 * <p>
 * {@link #normalize(byte[])} for the textual form of an address: {@code ::ffff:a.b.c.d}
 * becomes {@code a.b.c.d}. A hostname, a plain IPv4 address and a genuine IPv6 address
 * are all returned unchanged, so this is safe to apply to any host option.
 *
 * @param host host string, null ok
 * @return the address in IPv4 form if it is IPv4-mapped, otherwise host unchanged; null for null
 * @since 0.9.72+
 */
    public static String normalizeHost(String host) {
        if (host == null)
            return null;
        // "::ffff:" is 7 characters, and only collapse when a dotted quad follows it,
        // so a hex IPv6 group that happens to spell ffff is never truncated
        if (host.length() > 7 && host.charAt(0) == ':' && host.charAt(1) == ':' &&
            host.regionMatches(true, 2, "ffff:", 0, 5) && isDottedQuad(host.substring(7)))
            return host.substring(7);
        return host;
    }

/**
 * <p>
 * Whether the string is four dot-separated decimal groups, the tail of an IPv4-mapped
 * host string. Deliberately lax about values over 255 — {@link #getIPv4(String)} rejects
 * those, and this only decides whether the {@code ::ffff:} prefix may be dropped.
 *
 * @param s the string to test, non-null
 * @return true if s is shaped like a dotted quad
 */
    private static boolean isDottedQuad(String s) {
        int dots = 0;
        int digits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.') {
                if (digits == 0 || ++dots > 3)
                    return false;
                digits = 0;
            } else if (c < '0' || c > '9') {
                return false;
            } else if (++digits > 3) {
                return false;
            }
        }
        return dots == 3 && digits > 0;
    }

/**
 * <p>For literal IP addresses, same as getIP(String).
 * For hostnames, returns the preferred type (IPv4/v6) if available, else the other type.
 * Will resolve but not cache DNS hostnames.
 * <p>
 * Behavior differences from {@link java.net.InetAddress#getByName}:
 * <ul>
 * <li>Returns null for null or empty host (vs. 127.0.0.1 in InetAddress).
 * </ul>
 *
 * @param host DNS or IPv4 or IPv6 address; if null returns null
 * @param preferIPv6 whether to prefer IPv6 addresses
 * @return IP address bytes or null
 * @since 0.9.28
 */
    public static byte[] getIP(String host, boolean preferIPv6) {
        if (host == null || host.isEmpty())
            return null;
        if (isIPAddress(host))
            return getIP(host);
        synchronized (_negativeCache) {
            Long when = _negativeCache.get(host);
            if (when != null) {
                if (when.longValue() > System.currentTimeMillis() - NEG_CACHE_TIME)
                    return null;
                _negativeCache.remove(host);
            }
        }
        byte[] rv = null;
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0)
                return null;
            for (int i = 0; i < addrs.length; i++) {
                rv = addrs[i].getAddress();
                if (preferIPv6) {
                    if (rv.length == 16)
                        break;
                } else {
                    if (rv.length == 4)
                        break;
                }
            }
        } catch (UnknownHostException uhe) {
            synchronized (_negativeCache) {
                _negativeCache.put(host, Long.valueOf(System.currentTimeMillis()));
            }
        }
        return rv;
    }

/**
 * <p>For literal IP addresses, same as getIP(String).
 * For hostnames, may return multiple addresses (both IPv4 and IPv6), even if unreachable.
 * Will resolve but not cache DNS hostnames.
 * <p>
 * Note: Order and number of results are platform-specific and depend on JVM options
 * (java.net.preferIPv4Stack, java.net.preferIPv6Addresses) and caching layers.
 * <p>
 * Behavior differences from {@link java.net.InetAddress#getByName}:
 * <ul>
 * <li>Returns null for null or empty host (vs. 127.0.0.1 in InetAddress).
 * </ul>
 *
 * @param host DNS or IPv4 or IPv6 address; if null returns null
 * @return non-empty list of IP addresses, or null if none
 * @since 0.9.28
 */
    public static List<byte[]> getIPs(String host) {
        if (host == null || host.isEmpty())
            return null;
        if (isIPAddress(host)) {
            byte[] brv = getIP(host);
            if (brv == null)
                return null;
            return Collections.singletonList(brv);
        }
        synchronized (_negativeCache) {
            Long when = _negativeCache.get(host);
            if (when != null) {
                if (when.longValue() > System.currentTimeMillis() - NEG_CACHE_TIME)
                    return null;
                _negativeCache.remove(host);
            }
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0)
                return null;
            List<byte[]> rv = new ArrayList<>(addrs.length);
            for (int i = 0; i < addrs.length; i++) {
                rv.add(addrs[i].getAddress());
            }
            return rv;
        } catch (UnknownHostException uhe) {
            synchronized (_negativeCache) {
                _negativeCache.put(host, Long.valueOf(System.currentTimeMillis()));
            }
        }
        return null;
    }

    /**
     * <p>Checks if the host is a valid IPv4 address.
     *
     * @param host the string to test, not resolved or looked up
     * @return true if IPv4 address
     * @since 0.9.34
     */
    public static boolean isIPv4Address(String host) {
        return InetAddressUtils.isIPv4Address(host);
    }

    /**
     * <p>Checks if the host is a valid IPv6 address.
     *
     * @param host the string to test, not resolved or looked up
     * @return true if IPv6 address
     * @since 0.9.34
     */
    public static boolean isIPv6Address(String host) {
        return InetAddressUtils.isIPv6Address(host);
    }

    /**
     * <p>Checks if the host is a valid IP address (IPv4 or IPv6).
     *
     * @param host the string to test, not resolved or looked up
     * @return true if either IPv4 or IPv6
     * @since 0.9.34
     */
    public static boolean isIPAddress(String host) {
        return InetAddressUtils.isIPv4Address(host) || InetAddressUtils.isIPv6Address(host);
    }

/**
 * <p>Fast IPv4 address parsing that avoids slow {@link java.net.InetAddress#getByName} on Windows.
 * Also avoids split(), {@link java.lang.Integer#parseInt}, and object churn.
 *
 * @param host IPv4 address in w.x.y.z format only
 * @return 4-byte array or null if invalid
 * @since 0.9.50
 */
    private static byte[] getIPv4(String host) {
        byte[] rv = new byte[4];
        int b = 0;
        int dots = 0;
        int len = host.length();
        for (int i = 0; i < len; i++) {
            char c = host.charAt(i);
            if (c == '.') {
                if (i == 0 || i == len - 1 || dots == 3 || b > 255 || host.charAt(i - 1) == '.')
                    return null;
                rv[dots++] = (byte) b;
                b = 0;
            } else if (c >= '0' && c <= '9') {
                b *= 10;
                b += c - '0';
            } else {
                return null;
            }
        }
        if (dots != 3 || b > 255)
            return null;
        rv[3] = (byte) b;
        return rv;
    }

/**
 * <p>Fast IPv6 address parsing that avoids slow {@link java.net.InetAddress#getByName} on Windows.
 * Also avoids split(), {@link java.lang.Integer#parseInt}, and object churn.
 *
 * @param host full IPv6 address in 0:1:2:3:4:5:6:7 format only (no :: compression)
 * @return 16-byte array or null if invalid
 * @since 0.9.50
 */
    private static byte[] getIPv6(String host) {
        byte[] rv = new byte[16];
        int b = 0;
        int j = 0;
        int colons = 0;
        int len = host.length();
        for (int i = 0; i < len; i++) {
            char c = host.charAt(i);
            if (c == ':') {
                if (i == 0 || i == len - 1 || colons == 7 || b > 65535 || host.charAt(i - 1) == ':')
                    return null;
                rv[j++] = (byte) (b >> 8);
                rv[j++] = (byte) b;
                colons++;
                b = 0;
            } else if (c >= '0' && c <= '9') {
                b <<= 4;
                b |= c - '0';
            } else if (c >= 'a' && c <= 'f') {
                b <<= 4;
                b |= 10 + c - 'a';
            } else if (c >= 'A' && c <= 'F') {
                b <<= 4;
                b |= 10 + c - 'A';
            } else {
                return null;
            }
        }
        if (colons != 7 || b > 65535)
            return null;
        rv[14] = (byte) (b >> 8);
        rv[15] = (byte) b;
        return rv;
    }


    /**
     * <p>Cached IPv6 address with its scope.
     *
     * @since 0.9.28
     */
    private static class Inet6Addr {
        /** <p>The interface address. */
        private final Inet6Address addr;
        /** <p>True unless the address is flagged permanent. */
        private final boolean isDyn;
        /** <p>True if the address is flagged deprecated. */
        private final boolean isDep;
        /** <p>True if the address is flagged temporary. */
        private final boolean isTemp;

        /**
         * <p>Records one interface address with its flags.
         *
         * @param a the interface address
         * @param flags the flags from the proc file
         */
        public Inet6Addr(Inet6Address a, int flags) {
            addr = a;
            isDyn = (flags & FLAG_PERMANENT) == 0;
            isDep = (flags & FLAG_DEPRECATED) != 0;
            isTemp = (flags & FLAG_TEMPORARY) != 0;
        }

        /**
         * <p>Returns the interface address.
         *
         * @return the address of the interface
         */
        public Inet6Address getAddress() { return addr; }
        /**
         * <p>Checks whether the address may change.
         *
         * @return true unless the address is permanent
         */
        public boolean isDynamic() { return isDyn; }
        /**
         * <p>Checks whether the address is deprecated.
         *
         * @return true if deprecated
         */
        public boolean isDeprecated() { return isDep; }
        /**
         * <p>Checks whether the address is temporary.
         *
         * @return true if temporary
         */
        public boolean isTemporary() { return isTemp; }
    }

    /**
     * <p>Only call if INET6_CACHE_ENABLED.
     * Caller must sync on _ifCache.
     *
     * @since 0.9.28
     */
    private static void refreshCache() {
        long now = System.currentTimeMillis();
        if (now - ifCacheTime < INET6_CACHE_EXPIRE)
            return;
        _ifCache.clear();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(IF_INET6_FILE), StandardCharsets.ISO_8859_1), 1024)) {
            String line = null;
            StringBuilder buf = new StringBuilder(40);
            while ((line = in.readLine()) != null) {
                // http://tldp.org/HOWTO/html_single/Linux+IPv6-HOWTO/#PROC-NET
                // 00000000000000000000000000000001 01 80 10 80       lo
                String[] parts = DataHelper.split(line, " ", 6);
                if (parts.length < 5)
                    continue;
                String as = parts[0];
                if (as.length() != 32)
                    continue;
                buf.setLength(0);
                int i = 0;
                while (true) {
                    buf.append(as.substring(i, i+4));
                    i += 4;
                    if (i >= 32)
                        break;
                    buf.append(':');
                }
                Inet6Address addr;
                try {
                    addr = (Inet6Address) InetAddress.getByName(buf.toString());
                } catch (UnknownHostException uhe) {
                    continue;
                }
                int flags = FLAG_PERMANENT;
                try {
                    flags = Integer.parseInt(parts[4], 16);
                } catch (NumberFormatException nfe) { /* ignored */ }
                Inet6Addr a = new Inet6Addr(addr, flags);
                _ifCache.put(addr, a);
            }
        } catch (IOException ioe) { /* ignored */ }
        ifCacheTime = now;
    }

/**
 * <p>Determines if an IPv6 address is dynamic.
 * Reliable on Linux. Best guess on Windows, Mac, and BSD (only valid for global scope).
 *
 * @param addr IPv6 address of a local interface, as returned from {@link #getAddresses()}
 * @return true if address is dynamic
 * @since 0.9.28
 */
    public static boolean isDynamic(Inet6Address addr) {
        if (!INET6_CACHE_ENABLED)
            return isTemporary(addr);
        Inet6Addr a;
        synchronized (_ifCache) {
            refreshCache();
            a = _ifCache.get(addr);
        }
        if (a == null)
            return false;
        return a.isDynamic();
    }

/**
 * <p>Determines if an IPv6 address is deprecated.
 * Reliable on Linux. Returns false on Windows, Mac, and BSD.
 *
 * @param addr IPv6 address of a local interface, as returned from getAddresses()
 * @return true if address is deprecated
 * @since 0.9.28
 */
    public static boolean isDeprecated(Inet6Address addr) {
        if (!INET6_CACHE_ENABLED)
            return false;
        Inet6Addr a;
        synchronized (_ifCache) {
            refreshCache();
            a = _ifCache.get(addr);
        }
        if (a == null)
            return false;
        return a.isDeprecated();
    }

/**
 * <p>Determines if an IPv6 address is temporary.
 * Reliable on Linux. Best guess on Windows, Mac, and BSD (only valid for global scope).
 *
 * @param addr IPv6 address of a local interface, as returned from getAddresses()
 * @return true if address is temporary
 * @since 0.9.28
 */
    public static boolean isTemporary(Inet6Address addr) {
        if (!INET6_CACHE_ENABLED) {
            // do some guessing for Win, Mac, and BSD
            byte[] b = addr.getAddress();
            if (b.length != 16)
                return false;
            if (b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0)
                return false;
            String last3 = DataHelper.toHexString(Arrays.copyOfRange(b, 13, 16));
            synchronized (_macCache) {
                for (String m : _macCache) {
                    if (m.endsWith(last3))
                        return false;
                }
            }
            // RFC 7136 Section 3 says the 'U' bit (byte[8] & 0x02) can't be relied on
            // See also RFC 4291 Appendix A
            // Windows doesn't do this but BSD seems to
            if (!SystemVersion.isWindows())
                return (b[8] & 0x02) == 0;
            // This will often be wrong for Windows, which follows
            // RFC 4941 Section 3.2.1, the 'U' bit is always 0.
            // No apparent way to tell.
            return true;
        }
        Inet6Addr a;
        synchronized (_ifCache) {
            refreshCache();
            a = _ifCache.get(addr);
        }
        if (a == null)
            return false;
        return a.isTemporary();
    }


    /**
     * <p>Clears all internal caches.
     *
     * @since 0.9.3
     */
    public static void clearCaches() {
        synchronized (_IPAddress) {
            _IPAddress.clear();
        }
        synchronized (_negativeCache) {
            _negativeCache.clear();
        }
        if (_ifCache != null) {
            synchronized (_ifCache) {
                _ifCache.clear();
                ifCacheTime = 0;
            }
        }
        synchronized (_macCache) {
            _macCache.clear();
        }
    }

    /**
     * <p>Print out the local addresses.
     *
     * @param args command line arguments
     */
    public static void main(String[] args) {
        System.out.println("Connected Address Types: " + getConnectedAddressTypes() + '\n');
        System.out.println("External IPv4 Addresses:");
        Set<String> a = getAddresses(false, false, false);
        print(a);
        System.out.println("\nExternal and Local IPv4 Addresses:");
        a = getAddresses(true, false, false);
        print(a);
        System.out.println("\nAll External Addresses (except deprecated IPv6):");
        a = getAddresses(false, false, true);
        printCanonical(a);
        byte[] ygg = getYggdrasilAddress();
        if (ygg != null) {
            System.out.println("\nYggdrasil Address:");
            System.out.println(toCanonicalString(ygg));
        }
        System.out.println("\nAll External and Local Addresses (may include deprecated IPv6):");
        a = getAddresses(true, false, true);
        printCanonical(a);
        System.out.println("\nAll addresses:");
        long time = System.currentTimeMillis();
        a = getAddresses(true, true, true);
        time = System.currentTimeMillis() - time;
        printCanonical(a);
        System.out.println("\nIPv6 address flags:");
        StringBuilder buf = new StringBuilder(64);
        for (String s : a) {
            if (!s.contains(":"))
                continue;
            buf.append(toCanonicalString(s));
            Inet6Address addr;
            try {
                addr = (Inet6Address) InetAddress.getByName(buf.toString());
                if (addr.isSiteLocalAddress())
                    buf.append(" host");
                else if (addr.isLinkLocalAddress())
                    buf.append(" link");
                else if (addr.isAnyLocalAddress())
                    buf.append(" wildcard");
                else if (addr.isLoopbackAddress())
                    buf.append(" loopback");
                else {
                    buf.append(" global");
                    if (isTemporary(addr))
                        buf.append(" temporary");
                    if (isDynamic(addr))
                        buf.append(" dynamic");
                    else
                        buf.append(" permanent");
                    if (isDeprecated(addr))
                        buf.append(" deprecated");
                }
            } catch (UnknownHostException uhe) { /* ignored */ }
            System.out.println(buf.toString());
            buf.setLength(0);
        }

        System.out.println("\nMac addresses:");
        Set<String> macs = new TreeSet<>();
        for (String m : _macCache) {
            int i = 0;
            while (true) {
                buf.append(m.substring(i, i+2));
                i += 2;
                if (i >= 12)
                    break;
                buf.append(':');
            }
            macs.add(buf.toString());
            buf.setLength(0);
        }
        print(macs);
        System.out.println("\nHas IPv4?     " + isConnected() +
                           "\nHas IPv6?     " + isConnectedIPv6() +
                           "\nHas Ygg?      " + (ygg != null));
        System.out.println("Has v6 flags? " + INET6_CACHE_ENABLED);
        System.out.println("Uses v6 temp? " + getPrivacyStatus());
        // Windows 8.1 Java 1.8.0_66 netbook appx. 200ms + 50ms/interface
        System.out.println("scan time:    " + DataHelper.formatDuration(time));
    }

    /**
     * <p>Print the addresses to stdout.
     *
     * @param a the address strings to print, one per line, or "none" if empty
     * @since 0.9.34
     */
    private static void print(Set<String> a) {
        if (a.isEmpty()) {
            System.out.println("none");
        } else {
            for (String s : a) {
                System.out.println(s);
            }
        }
    }

    /**
     * <p>Print the addresses in canonical form to stdout.
     *
     * @param a the address strings to print canonically, one per line, or "none" if empty
     * @since 0.9.57
     */
    private static void printCanonical(Set<String> a) {
        if (a.isEmpty()) {
            System.out.println("none");
        } else {
            for (String s : a) {
                System.out.println(toCanonicalString(s));
            }
        }
    }

/**
 * <p>Checks if temporary IPv6 addresses are enabled system-wide.
 *
 * @return "true", "false", or "unknown" (for Windows/Mac where detection is not supported)
 * @since 0.9.50
 */
    public static String useIPv6TempAddresses() {
        // Windows: netsh interface ipv6 show privacy
        // Mac: sysctl net.inet6.ip6.use_tempaddr (1 is enabled)
        if (SystemVersion.isMac() || SystemVersion.isWindows())
            return "unknown";
        long t = getLong("/proc/sys/net/ipv6/conf/all/use_tempaddr");
        String rv;
        if (t == 0)
            rv = "false";
        else if (t == 2)
            rv = "true";
        else
            rv = "unknown";
        return rv;
    }

    /**
     * <p>RFC 4941.
     *
     * @return the privacy status
     * @since 0.9.34
     */
    private static String getPrivacyStatus() {
        String rv = useIPv6TempAddresses();
        if (Boolean.parseBoolean(rv)) {
            long pref = getLong("/proc/sys/net/ipv6/conf/all/temp_prefered_lft");
            if (pref > 0)
                rv += ", preferred lifetime " + DataHelper.formatDuration(pref * 1000);
            long valid = getLong("/proc/sys/net/ipv6/conf/all/temp_valid_lft");
            if (pref > 0)
                rv += ", valid lifetime " + DataHelper.formatDuration(valid * 1000);
        }
        return rv;
    }


    /**
     * <p>Return first line in a file as a long.
     *
     * @param s the file path whose first line is parsed as a decimal long
     * @return -1 on failure
     * @since 0.9.34
     */
    private static long getLong(String s) {
        File f = new File(s);
        long rv = -1;
        if (f.exists()) {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.ISO_8859_1), 64)) {
                String line = in.readLine();
                if (line != null) {
                    try {
                        rv = Long.parseLong(line.trim());
                    } catch (NumberFormatException nfe) { /* ignored */ }
                }
            } catch (IOException ioe) { /* ignored */ }
        }
        return rv;
    }
}
