/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.net;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Vector;
import org.cybergarage.util.Debug;

/**
 * <p>Utility class for network host interface management and configuration.
 *
 * <p>This class provides static methods for discovering and managing network interfaces and IP
 * addresses on the local system. It supports both IPv4 and IPv6 addresses, with configurable
 * options for address selection and interface binding.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>Network interface enumeration and discovery
 *   <li>IPv4 and IPv6 address management
 *   <li>Loopback address inclusion/exclusion
 *   <li>Interface-specific binding support
 *   <li>Host name and address resolution
 * </ul>
 *
 * <p>This class is essential for UPnP devices that need to bind to specific network interfaces or
 * discover available network addresses for device advertisement and communication.
 *
 * @since 1.0
 */
public class HostInterface {
    /**
     * <p>Constructor. The interface list is read from the static NetworkInterface
     * and InetAddress helpers below, so an instance carries no state.
     */
    public HostInterface() {}

    ////////////////////////////////////////////////
    //	Constants
    ////////////////////////////////////////////////

    /**
     * <p>Whether the loopback address is treated as usable.
     */
    public static boolean USE_LOOPBACK_ADDR = false;
    /**
     * <p>USE_ONLY_IPV4_ADDR.
     */
    public static boolean USE_ONLY_IPV4_ADDR = false;
    /**
     * <p>USE_ONLY_IPV6_ADDR.
     */
    public static boolean USE_ONLY_IPV6_ADDR = false;

    ////////////////////////////////////////////////
    //	Network Interfaces
    ////////////////////////////////////////////////

    private static String ifAddress = "";
    /**
     * <p>IPV4_BITMASK.
     */
    public static final int IPV4_BITMASK = 0x0001;
    /**
     * <p>IPV6_BITMASK.
     */
    public static final int IPV6_BITMASK = 0x0010;
    /**
     * <p>Bit selecting addresses that belong to a local network interface.
     */
    public static final int LOCAL_BITMASK = 0x0100;

    /**
     * <p>Restricts interface enumeration to a single address.
     *
     * @param ifaddr the address of the single interface to report, empty for all
     */
    public static final void setInterface(String ifaddr) {
        ifAddress = ifaddr;
    }

    /**
     * <p>Gets the address interface enumeration has been restricted to.
     *
     * @return the assigned interface address, or an empty string if none was assigned
     */
    public static final String getInterface() {
        return ifAddress;
    }

    /**
     * <p>True if the host has an interface worth using.
     *
     * @return true if an address was assigned
     */
    private static final boolean hasAssignedInterface() {
        return (0 < ifAddress.length()) ? true : false;
    }

    ////////////////////////////////////////////////
    //	Network Interfaces
    ////////////////////////////////////////////////


    /**
     * <p>Whether the address is usable for a network interface,
     * loopbacks only when they are enabled.
     *
     * @param addr the address to check
     * @return true if the address may be used
     */
    private static final boolean isUsableAddress(InetAddress addr) {
        if (USE_LOOPBACK_ADDR == false) {
            if (addr.isLoopbackAddress() == true) return false;
        }
        if (USE_ONLY_IPV4_ADDR == true) {
            if (addr instanceof Inet6Address) return false;
        }
        if (USE_ONLY_IPV6_ADDR == true) {
            if (addr instanceof Inet4Address) return false;
        }
        return true;
    }

    /**
     * <p>Counts the usable host addresses the machine has.
     *
     * @return the number of usable host addresses across the network interfaces, or 1
     *         when a single interface has been assigned
     */
    public static final int getNHostAddresses() {
        if (hasAssignedInterface() == true) return 1;

        int nHostAddrs = 0;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (isUsableAddress(addr) == false) continue;
                    nHostAddrs++;
                }
            }
        } catch (Exception e) {
            Debug.warning(e);
        }
       ;
        return nHostAddrs;
    }

    /**
     * <p>Collects the addresses of the selected network interfaces.
     *
     * @param ipfilter bitmask of IPV4_BITMASK, IPV6_BITMASK and LOCAL_BITMASK; with
     *                 LOCAL_BITMASK clear, loopback addresses are skipped
     * @param interfaces names of the network interfaces to inspect, or null for all
     * @return InetAddress[] the addresses found, possibly empty
     * @since 1.8.0
     */
    public static final InetAddress[] getInetAddress(int ipfilter, String[] interfaces) {
        Enumeration<NetworkInterface> nis;
        if (interfaces != null) {
            Vector<NetworkInterface> iflist = new Vector<>();
            for (int i = 0; i < interfaces.length; i++) {
                NetworkInterface ni;
                try {
                    ni = NetworkInterface.getByName(interfaces[i]);
                } catch (SocketException e) {
                    continue;
                }
                if (ni != null) iflist.add(ni);
            }
            nis = iflist.elements();
        } else {
            try {
                nis = NetworkInterface.getNetworkInterfaces();
            } catch (SocketException e) {
                return null;
            }
        }
        ArrayList<InetAddress> addresses = new ArrayList<>();
        while (nis.hasMoreElements()) {
            NetworkInterface ni = nis.nextElement();
            Enumeration<InetAddress> addrs = ni.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (((ipfilter & LOCAL_BITMASK) == 0) && addr.isLoopbackAddress()) continue;

                if (((ipfilter & IPV4_BITMASK) != 0) && addr instanceof Inet4Address) {
                    addresses.add(addr);
                } else if (((ipfilter & IPV6_BITMASK) != 0) && addr instanceof Inet6Address) {
                    addresses.add(addr);
                }
            }
        }
        return addresses.toArray(new InetAddress[] {});
    }

    /**
     * <p>Gets the usable host address at a position in the enumeration.
     *
     * @param n the zero-based index into the enumerated usable host addresses
     * @return the address at that index, or an empty string if there are not that many
     */
    public static final String getHostAddress(int n) {
        if (hasAssignedInterface() == true) return getInterface();

        int hostAddrCnt = 0;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (isUsableAddress(addr) == false) continue;
                    if (hostAddrCnt < n) {
                        hostAddrCnt++;
                        continue;
                    }
                    String host = addr.getHostAddress();
                    // if (addr instanceof Inet6Address)
                    //	host = "[" + host + "]";
                    return host;
                }
            }
        } catch (Exception e) { /* ignored */ }
       ;
        return "";
    }

    ////////////////////////////////////////////////
    //	isIPv?Address
    ////////////////////////////////////////////////

    /**
     * <p>isIPv6Address.
     *
     * @param host the host name or address literal to resolve
     * @return true if host resolves to an IPv6 address
     */
    public static final boolean isIPv6Address(String host) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr instanceof Inet6Address) return true;
            return false;
        } catch (Exception e) { /* ignored */ }
        return false;
    }

    /**
     * <p>isIPv4Address.
     *
     * @param host the host name or address literal to resolve
     * @return true if host resolves to an IPv4 address
     */
    public static final boolean isIPv4Address(String host) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr instanceof Inet4Address) return true;
            return false;
        } catch (Exception e) { /* ignored */ }
        return false;
    }

    ////////////////////////////////////////////////
    //	hasIPv?Interfaces
    ////////////////////////////////////////////////

    /**
     * <p>hasIPv4Addresses.
     *
     * @return true if any usable host address is IPv4
     */
    public static final boolean hasIPv4Addresses() {
        int addrCnt = getNHostAddresses();
        for (int n = 0; n < addrCnt; n++) {
            String addr = getHostAddress(n);
            if (isIPv4Address(addr) == true) return true;
        }
        return false;
    }

    /**
     * <p>hasIPv6Addresses.
     *
     * @return true if any usable host address is IPv6
     */
    public static final boolean hasIPv6Addresses() {
        int addrCnt = getNHostAddresses();
        for (int n = 0; n < addrCnt; n++) {
            String addr = getHostAddress(n);
            if (isIPv6Address(addr) == true) return true;
        }
        return false;
    }

    ////////////////////////////////////////////////
    //	hasIPv?Interfaces
    ////////////////////////////////////////////////

    /**
     * <p>getIPv4Address.
     *
     * @return the first usable host address that is IPv4, or an empty string if
     *         there is none
     */
    public static final String getIPv4Address() {
        int addrCnt = getNHostAddresses();
        for (int n = 0; n < addrCnt; n++) {
            String addr = getHostAddress(n);
            if (isIPv4Address(addr) == true) return addr;
        }
        return "";
    }

    /**
     * <p>getIPv6Address.
     *
     * @return the first usable host address that is IPv6, or an empty string if
     *         there is none
     */
    public static final String getIPv6Address() {
        int addrCnt = getNHostAddresses();
        for (int n = 0; n < addrCnt; n++) {
            String addr = getHostAddress(n);
            if (isIPv6Address(addr) == true) return addr;
        }
        return "";
    }

    ////////////////////////////////////////////////
    //	getHostURL
    ////////////////////////////////////////////////

    /**
     * <p>Builds an absolute http URL for a host, port and path.
     *
     * @param host the host name or address literal to place in the URL
     * @param port the TCP port number to place in the URL
     * @param uri the path and query to append, beginning with a slash
     * @return the absolute http URL naming that host, port and uri, with an IPv6
     *         address literal bracketed
     */
    public static final String getHostURL(String host, int port, String uri) {
        String hostAddr = host;
        if (isIPv6Address(host) == true) hostAddr = "[" + host + "]";
        return "http://" + hostAddr + ":" + Integer.toString(port) + uri;
    }
}
