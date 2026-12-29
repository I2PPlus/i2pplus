package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind { either expressed or implied.
 * It probably won't make your computer catch on fire { or eat
 * your children { but it might.  Use at your own risk.
 */

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.data.router.RouterAddress;
import net.i2p.router.RouterContext;
import net.i2p.util.Addresses;
import net.i2p.util.AddressType;
import net.i2p.util.Log;

/**
 * <p>Utility class providing common transport operations and configurations.
 * <p>
 * This class contains static methods and constants used throughout
 * the transport system for address validation, port management,
 * IPv6 configuration, and network utility functions.
 * <p>
 * <strong>Key Features:</strong>
 * <ul>
 * <li>IPv4 and IPv6 address validation and parsing</li>
 * <li>Port range validation and assignment</li>
 * <li>IPv6 configuration options for transports</li>
 * <li>Firewall and NAT detection utilities</li>
 * <li>Geographic IP filtering and validation</li>
 * <li>Transport-specific constants and defaults</li>
 * </ul>
 * <p>
 * <strong>IPv6 Support:</strong>
 * <ul>
 * <li>Configuration options for NTCP and SSU transports</li>
 * <li>Address format validation for IPv6</li>
 * <li>Port assignment and range checking</li>
 * <li>Compatibility helpers for mixed IPv4/IPv6 environments</li>
 * </ul>
 * <p>
 * <strong>Network Utilities:</strong>
 * <ul>
 * <li>Port assignment strategies (random vs. configured)</li>
 * <li>Firewall detection and bypass methods</li>
 * <li>Transport protocol constants and defaults</li>
 * <li>Address type detection and validation</li>
 * </ul>
 */
public abstract class TransportUtil {
    /**
     * <p>Constructor for subclasses; the operations in this base class are static.
     */

    public TransportUtil() {}


    /**
     * <p>NTCP_IPV6_CONFIG.
     */
    public static final String NTCP_IPV6_CONFIG = "i2np.ntcp.ipv6";
    /**
     * <p>SSU_IPV6_CONFIG.
     */
    public static final String SSU_IPV6_CONFIG = "i2np.udp.ipv6";
    /**
     * <p>PROP_IPV4_FIREWALLED.
     */
    public static final String PROP_IPV4_FIREWALLED = "i2np.ipv4.firewalled";
    /** <p>If true, this router believes its IPv6 address is firewalled. */
    public static final String PROP_IPV6_FIREWALLED = "i2np.ipv6.firewalled";
    /**
     * <p>Config keys for the data port range and minimums.
     *
     * @since 0.9.28
     */
    private static final String PROP_PORT_PFX = "i2np.";
    /** <p>Suffix of a transport's minimum-port property. */
    private static final String PROP_MIN_PORT_SFX = ".minPort";
    /** <p>Suffix of a transport's maximum-port property. */
    private static final String PROP_MAX_PORT_SFX = ".maxPort";
    /**
     * <p>8998 is monotone, and 31000 is the wrapper outbound, so let's stay between those
     * Was 9111, increase to skip Tor browser at 9050.
     */
    private static final int MIN_RANDOM_PORT = 9151;
    /** <p>Highest port chosen by the random picker. */
    private static final int MAX_RANDOM_PORT = 30777;

    /** <p>Matches an address on the Yggdrasil network. */
    private static final Pattern YGGDRASIL_PATTERN = Pattern.compile("^[2-3][0-9a-fA-F]{2}:[0-9a-fA-F:]*");

    /**
     * <p>IPv6 configuration options for transports.
     */
    public enum IPv6Config {
        /** <p>IPv6 disabled. */
        IPV6_DISABLED("false"),

        /** <p>Lower priority than IPv4. */
        IPV6_NOT_PREFERRED("preferIPv4"),

        /** <p>Equal priority to IPv4. */
        IPV6_ENABLED("enable"),

        /** <p>Higher priority than IPv4. */
        IPV6_PREFERRED("preferIPv6"),

        /** <p>IPv4 disabled. */
        IPV6_ONLY("only"),

        /**
         * <p>Force enabled even if we don't have a public IP,
         * mainly for Docker with an IPv6 bridge.
         * @since 0.9.71
         */
        IPV6_FORCE_ON("force");

        /** <p>The config value this mode was named by. */
        private final String cfgstr;

        /**
         * <p>Names an IPv6 mode after its config value.
         *
         * @param cfgstr the config value
         */
        IPv6Config(String cfgstr) {
            this.cfgstr = cfgstr;
        }

        /**
         * <p>The config string for this option.
         *
         * @return the config string this option serialises to
         */
        public String toConfigString() {
            return cfgstr;
        }
    }

    /** <p>The IPv6 modes, by config value. */
    private static final Map<String, IPv6Config> BY_NAME = new HashMap<>();
    /**
     * <p>DEFAULT_IPV6_CONFIG.
     */
    public static final IPv6Config DEFAULT_IPV6_CONFIG = IPv6Config.IPV6_PREFERRED;

    static {
        for (IPv6Config cfg : IPv6Config.values()) {
            BY_NAME.put(cfg.toConfigString(), cfg);
        }
        // alias
        BY_NAME.put("true", IPv6Config.IPV6_ENABLED);
        BY_NAME.put("disable", IPv6Config.IPV6_DISABLED);
    }

    /**
     * <p>The IPv6 config for the given transport style.
     *
     * @param ctx the router context
     * @param transportStyle the transport to read the config for, NTCP or SSU
     * @return the IPv6 config
     */
    public static IPv6Config getIPv6Config(RouterContext ctx, String transportStyle) {
        String cfg;
        if (transportStyle.equals("NTCP"))
            cfg = ctx.getProperty(NTCP_IPV6_CONFIG);
        else if (transportStyle.equals("SSU"))
            cfg = ctx.getProperty(SSU_IPV6_CONFIG);
        else
            return DEFAULT_IPV6_CONFIG;
        return getIPv6Config(cfg);
    }

    /**
     * <p>The IPv6 config for the given config string.
     *
     * @param cfg the config string to look up
     * @return the IPv6 config
     */
    public static IPv6Config getIPv6Config(String cfg) {
        if (cfg == null)
            return DEFAULT_IPV6_CONFIG;
        IPv6Config c = BY_NAME.get(cfg);
        if (c != null)
            return c;
        return DEFAULT_IPV6_CONFIG;
    }

    /**
     * <p>This returns true if the force-firewalled setting is configured, false otherwise.
     *
     * @param ctx the router context
     * @return whether i pv4 firewalled
     * @since 0.9.20
     */
    public static boolean isIPv4Firewalled(RouterContext ctx) {
        return ctx.getBooleanProperty(PROP_IPV4_FIREWALLED);
    }

    /**
     * <p>This returns true if the force-firewalled setting is configured, false otherwise.
     *
     * @param ctx the router context
     * @return whether IPv6 firewalled
     * @since 0.9.27, implemented in 0.9.28
     */
    public static boolean isIPv6Firewalled(RouterContext ctx) {
        return ctx.getBooleanProperty(PROP_IPV6_FIREWALLED);
    }

    /**
     * <p>Addresses without a host (i.e. w/introducers)
     * are assumed to be IPv4 unless a '6' cap is present.
     * <p>Delegates to {@link #getType(String)} so that the two family tests cannot drift
     * apart again: they used to read the same host by different rules — a colon here, a
     * dot there — and one peer was presented as IPv4 in one place and IPv6 in another.
     * A Yggdrasil address rides an IPv6 socket, so it counts as IPv6 here as it always did.
     *
     * @param addr non-null
     * @return whether IPv6
     */
    public static boolean isIPv6(RouterAddress addr) {
        // do this the fast way, without calling getIP() to parse the host string
        String host = addr.getHost();
        if (host != null) {
            AddressType type = getType(host);
            return type == AddressType.IPV6 || type == AddressType.YGG;
        }
        String caps = addr.getOption("caps");
        return caps != null && caps.contains(TransportImpl.CAP_IPV6) && !caps.contains(TransportImpl.CAP_IPV4);
    }

    /**
     * <p>Is the RouterAddress usable for tunnel building?
     * <p>SSU requires protocol v2 plus a valid IP/port or an introduction; SSU2 requires a
     * valid IP/port or an introduction; NTCP/NTCP2 require a valid IP/port.
     * <p>Lives here rather than in {@code TunnelPeerSelector} because both the tunnel
     * selectors and {@code ProfileOrganizer} need it, and the latter must not reach into
     * {@code tunnel.pool} — that package already depends on {@code peermanager}, so the
     * reverse edge would close a cycle.
     * <p>Pure decision: no context access, safe for unit tests.
     *
     * @param ra the router address to check (non-null)
     * @return true if the address is usable
     * @since 0.9.71+ (moved from TunnelPeerSelector)
     */
    public static boolean isUsableRouterAddress(RouterAddress ra) {
        String style = ra.getTransportStyle();
        byte[] ip = ra.getIP();
        int port = ra.getPort();
        if ("SSU".equals(style)) {
            if (!"2".equals(ra.getOption("v")))
                return false;
            if (ip != null && TransportUtil.isValidPort(port))
                return true;
            return ra.getOption("itag0") != null;
        } else if ("SSU2".equals(style)) {
            if (ip != null && TransportUtil.isValidPort(port))
                return true;
            return ra.getOption("itag0") != null;
        } else if ("NTCP".equals(style) || "NTCP2".equals(style)) {
            return ip != null && TransportUtil.isValidPort(port);
        }
        return false;
    }

    /**
     * <p>Does this RouterInfo carry at least one address we could still send to?
     * <p>A peer whose addresses have all expired or become unusable cannot be selected for
     * a build and cannot be pre-connected to, so admitting it to a selection tier only
     * produces a candidate that is guaranteed to fail. Gate promotion on this.
     * <p>Pure decision: takes the RouterInfo rather than consulting the netdb, so callers
     * holding an entry do not pay for a second lookup.
     *
     * @param ri the router info to check (non-null)
     * @return true if at least one address is usable
     * @since 0.9.71+
     */
    public static boolean hasUsableTransportAddress(net.i2p.data.router.RouterInfo ri) {
        for (RouterAddress ra : ri.getAddresses()) {
            if (isUsableRouterAddress(ra)) {return true;}
        }
        return false;
    }

    /**
     * <p>Whether the address is an in-network Yggdrasil address.
     * @param addr the address to classify
     * @return true if the host string matches the Yggdrasil overlay pattern
     * @since 0.9.49
     */
    public static boolean isYggdrasil(RouterAddress addr) {
        // do this the fast way, without calling getIP() to parse the host string
        String host = addr.getHost();
        return host != null && YGGDRASIL_PATTERN.matcher(host).matches();
    }

    /**
     * <p>Address type of the given RouterAddress.
     *
     * @param addr the address to classify
     * @return null if unknown
     * @since 0.9.54
     */
    public static AddressType getType(RouterAddress addr) {
        String host = addr.getHost();
        return getType(host);
    }

    /**
     * <p>Address type of the given host string.
     * <p>An IPv4-mapped host ({@code ::ffff:a.b.c.d}) is IPv4, so it is collapsed before
     * the shape is read. The colon is then tested first: a host with a colon is IPv6 even
     * when it carries a dot, which the deprecated IPv4-compatible form {@code ::a.b.c.d}
     * and the NAT64 form {@code 64:ff9b::a.b.c.d} both do.
     *
     * @param host the host string to classify
     * @return null if unknown
     * @since 0.9.54
     */
    public static AddressType getType(String host) {
        if (host == null)
            return null;
        String norm = Addresses.normalizeHost(host);
        if (norm.indexOf(':') >= 0) {
            if (YGGDRASIL_PATTERN.matcher(norm).matches())
                return AddressType.YGG;
            return AddressType.IPV6;
        }
        if (norm.indexOf('.') >= 0)
            return AddressType.IPV4;
        return null;
    }

    /**
     * <p>Address type of the given IP address.
     *
     * @param ip the raw 4 or 16 byte address to classify
     * @return null if unknown
     * @since 0.9.54
     */
    public static AddressType getType(byte[] ip) {
        if (ip == null)
            return null;
        if (ip.length == 4)
            return AddressType.IPV4;
        if (ip.length == 16) {
            if (ip[0] == 2 || ip[0] == 3)
                return AddressType.YGG;
            return AddressType.IPV6;
        }
        return null;
    }

    /**
     * <p>Whether the address is publicly routable, optionally allowing IPv6.
     *
     * @param addr non-null
     * @param allowIPv6 true to treat global IPv6 addresses as routable
     * @return whether publicly routable
     */
    public static boolean isPubliclyRoutable(byte[] addr, boolean allowIPv6) {
        return isPubliclyRoutable(addr, true, allowIPv6);
    }

    /**
     * <p>Ref: RFC 5735.
     *
     * @param addr non-null
     * @param allowIPv4 true to treat global IPv4 addresses as routable
     * @param allowIPv6 true to treat global IPv6 addresses as routable
     * @return whether publicly routable
     */
    public static boolean isPubliclyRoutable(byte[] addr, boolean allowIPv4, boolean allowIPv6) {
        if (I2PAppContext.getGlobalContext().getBooleanProperty("i2np.allowLocal"))
            return true;
        if (addr.length == 4) {
            if (!allowIPv4)
                return false;
            int a0 = addr[0] & 0xFF;
            // please keep sorted by IP
            if (a0 == 0) return false;
            if (a0 == 10) return false;
            // 5/8 allocated to RIPE (30 November 2010)
            // Hamachi moved to 25/8 Nov. 2012
            // Assigned to UK Ministry of Defence
            // http://blog.logmein.com/products/changes-to-hamachi-on-november-19th
            if (a0 == 25) return false;
            if (a0 == 127) return false;
            int a1 = addr[1] & 0xFF;
            // Carrier Grade NAT RFC 6598
            if (a0 == 100 && a1 >= 64 && a1 <= 127) return false;
            // DHCP autoconfig RFC 3927
            if (a0 == 169 && a1 == 254) return false;
            if (a0 == 172 && a1 >= 16 && a1 <= 31) return false;
            if (a0 == 192) {
                if (a1 == 168) return false;
                if (a1 == 0) {
                    int a2 = addr[2] & 0xFF;
                    // protocol assignment, documentation
                    // 192.0.0.2 seen in the wild, RFC 6333 "Dual-Stack Lite Broadband Deployments Following IPv4 Exhaustion"
                    if (a2 == 0 || a2 == 2) return false;
                }
                // 6to4 anycast
                if (a1 == 88 && (addr[2] & 0xff) == 99) return false;
            }
            if (a0 == 198) {
                // tests
                if (a1 == 18 || a1 == 19) return false;
                if (a1 == 51 && (addr[2] & 0xff) == 100) return false;
            }
            // test
            if (a0 == 203 && a1 == 0 && (addr[2] & 0xff) == 113) return false;
            return a0 < 224; // or at least possible to be true
        } else if (addr.length == 16) {
            if (allowIPv6) {
                int a0 = addr[0] & 0xFF;
                if (a0 == 0x20) {
                    // disallow 2002::/16 (6to4 RFC 3056)
                    if (addr[1] == 0x02)
                        return false;
                    if (addr[1] == 0x01) {
                        // disallow 2001:0::/32 (Teredo RFC 4380)
                        if (addr[2] == 0x00 && addr[3] == 0x00)
                            return false;
                        // Documenation (example) RFC 3849
                        if (addr[2] == 0x0d && (addr[3] & 0xff) == 0xb8)
                            return false;
                    }
                    return true;
                } else if (a0 == 0x26) {
                    // Hamachi IPv6
                    return addr[1] != 0x20 || addr[2] != 0x00 || (addr[3] & 0xff) != 0x9b;
                } else {
                    // https://www.iana.org/assignments/ipv6-address-space/ipv6-address-space.xhtml
                    // Global unicast
                    if (a0 >= 0x20 && a0 <= 0x3f)
                        return true;
                    // 00-1f and 40-ff
                    // loopback, broadcast,
                    // IPv4 compat ::xxxx:xxxx
                    // Yggdrasil 0200:/7
                    // https://yggdrasil-network.github.io/faq.html
                    // reserved
                    // 6bone RFC 2471 3ff3::
                    // disallow fc00::/8 and fd00::/8 (Unique local addresses RFC 4193)
                    // not recognized as local by InetAddress
                    // reserved, unique local, site local, multicast
                    // fall through return false
                }
            }
        }
        return false;
    }

    /**
     * <p>Is this a valid port for us or a remote router?
     * <p>
     * ref: http://i2p-projekt.i2p/en/docs/ports
     * ref: https://cs.chromium.org/chromium/src/net/base/port_util.cc
     *
     * @param port the port to test
     * @return whether valid port
     * @since 0.9.17 moved from logic in individual transports
     */
    public static boolean isValidPort(int port) {
        // update log message below if you update this list
        // do the fast check first
        return (port >= MIN_RANDOM_PORT && port <= MAX_RANDOM_PORT) || (
               port >= 1024 &&
               port <= 65535 &&
               port != 1900 &&  // UPnP SSDP
               port != 1719 &&  // H.323
               port != 1720 &&  // H.323
               port != 2049 &&  // NFS
               port != 2827 &&  // BOB
               port != 3659 &&  // Apple-sasl
               port != 4045 &&  // lockd
               port != 4444 &&  // HTTP
               port != 4445 &&  // HTTPS
               port != 5060 &&  // SIP https://groups.google.com/a/chromium.org/g/blink-dev/c/tTGznHWRB9U
               port != 5061 &&  // SIP https://groups.google.com/a/chromium.org/g/blink-dev/c/tTGznHWRB9U
               port != 6000 &&  // lockd
               (!(port >= 6665 && port <= 6669)) && // IRC and alternates
               port != 6697 &&  // IRC+TLS
               (!(port >= 7650 && port <= 7668)) && // standard I2P range
               port != 7070 &&  // i2pd console
               port != 8080 &&  // web server
               port != 9001 &&  // Tor
               port != 9030 &&  // Tor
               port != 9050 &&  // Tor
               port != 9100 &&  // network printer
               port != 9150 &&  // Tor browser
               port != 31000 && // Wrapper
               port != 32000);   // Wrapper
    }

    /**
     * <p>Logs an error for an invalid port.
     *
     * @param log the logger to write to
     * @param transportStyle the transport that was configured
     * @param port the rejected port
     * @since 0.9.39 pulled out of UDPEndpoint
     */
    public static void logInvalidPort(Log log, String transportStyle, int port) {
        // The blocklist is a constant, so it is not a fact about this event.
        log.error("Specified " + transportStyle + " port " + port + " is not valid -> Selecting a new port");
    }

    /**
     * <p>Pick a random port between the configured boundaries.
     *
     * @param ctx the router context
     * @param transportStyle the transport the port is for, NTCP or SSU
     * @return the port chosen
     */
    public static int selectRandomPort(RouterContext ctx, String transportStyle) {
        if (transportStyle.equals("SSU"))
            transportStyle = "udp";
        else
            transportStyle = transportStyle.toLowerCase(Locale.US);
        String minprop = PROP_PORT_PFX + transportStyle + PROP_MIN_PORT_SFX;
        String maxprop = PROP_PORT_PFX + transportStyle + PROP_MAX_PORT_SFX;
        int minPort = Math.min(65535, Math.max(1, ctx.getProperty(minprop, MIN_RANDOM_PORT)));
        int maxPort = Math.min(65535, Math.max(minPort, ctx.getProperty(maxprop, MAX_RANDOM_PORT)));
        return minPort + ctx.random().nextInt(1 + maxPort - minPort);
    }

}
