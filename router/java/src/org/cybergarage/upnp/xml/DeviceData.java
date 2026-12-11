/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.xml;

import java.io.*;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import org.cybergarage.http.*;
import org.cybergarage.upnp.*;
import org.cybergarage.upnp.device.*;
import org.cybergarage.upnp.ssdp.*;
import org.cybergarage.util.*;

/** <p>I2P added multiple location support */
/**
 * <p>Data container for UPnP device information and metadata.
 *
 * <p>This class extends NodeData to represent device definitions from UPnP device descriptions. It
 * encapsulates metadata about devices including description files, locations, and advertisement
 * settings.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>Device description file management
 *   <li>Multiple location support (I2P enhancement)
 *   <li>Advertisement configuration
 *   <li>XML node data inheritance
 *   <li>Device metadata handling
 * </ul>
 *
 * <p>This class is used by UPnP devices to manage their description data and configuration,
 * enabling proper device advertisement and service discovery functionality.
 *
 * @since 1.0
 */
public class DeviceData extends NodeData {
    /** <p>Creates an empty device data holder. */
    public DeviceData() {}

    ////////////////////////////////////////////////
    // description
    ////////////////////////////////////////////////

    private String descriptionURI = null;
    /** <p>The device description file. */
    private File descriptionFile = null;

    /**
     * <p>Fetches the file this description was parsed from.
     *
     * @return the local file backing the description, or null if this device was not registered from a file
     */
    public File getDescriptionFile() {
        return descriptionFile;
    }

    /**
     * <p>Fetches the URL this description was fetched from.
     *
     * @return the URL the description was fetched from, or null if it was parsed from a file
     */
    public String getDescriptionURI() {
        return descriptionURI;
    }

    /**
     * <p>Records the file this description was parsed from.
     *
     * @param descriptionFile the local file this description was parsed from, or null when it was fetched over the network
     */
    public void setDescriptionFile(File descriptionFile) {
        this.descriptionFile = descriptionFile;
    }

    /**
     * <p>Records the URL this description was fetched from.
     *
     * @param descriptionURI the URL this description was fetched from, or null when it was parsed from a file
     */
    public void setDescriptionURI(String descriptionURI) {
        this.descriptionURI = descriptionURI;
    }

    ////////////////////////////////////////////////
    // description
    ////////////////////////////////////////////////

    private String location = "";
    /** <p>The IPv6 location url of the device. */
    private String location_ipv6 = "";

    /**
     * <p>Fetches the control URL this device advertises.
     *
     * @return the control URL of this device, preferring the IPv4 form
     */
    public String getLocation() {
        return getLocation(false);
    }

    /**
     * <p>I2P for multiple location support.
     *
     * @param preferIPv6 whether to prefer IPv6 address
     * @return the location string
     * @since 0.9.50
     */
    public String getLocation(boolean preferIPv6) {
        if (preferIPv6) {
            if (location_ipv6 != null && !location_ipv6.isEmpty()) return location_ipv6;
            return location;
        } else {
            if (location != null && !location.isEmpty()) return location;
            return location_ipv6;
        }
    }

    /**
     * <p>Records the control URL, filing a bracketed host as the IPv6 location.
     *
     * @param location the control URL to advertise; a host in brackets is filed as the IPv6 location, and a malformed URL is rejected with a warning
     */
    public void setLocation(String location) {
        if (location != null) {
            try {
                URL url = new URL(location);
                String host = url.getHost();
                if (host != null && host.startsWith("[")) {
                    location_ipv6 = location;
                    return;
                }
            } catch (MalformedURLException me) {
                Debug.warning("Bad location: " + location, me);
                return;
            }
        }
        this.location = location;
    }

    ////////////////////////////////////////////////
    //	LeaseTime
    ////////////////////////////////////////////////

    private int leaseTime = Device.DEFAULT_LEASE_TIME;

    /**
     * <p>Fetches the advertised lease duration in seconds.
     *
     * @return the advertised lease duration in seconds
     */
    public int getLeaseTime() {
        return leaseTime;
    }

    /**
     * <p>Records the lease duration advertised in seconds.
     *
     * @param val the advertised lease duration in seconds
     */
    public void setLeaseTime(int val) {
        leaseTime = val;
    }

    ////////////////////////////////////////////////
    //	HTTPServer
    ////////////////////////////////////////////////

    private HTTPServerList httpServerList = null;

    /**
     * <p>Fetches the HTTP server list, building it on first use.
     *
     * @return the HTTP server list, lazily created on first use from the bind addresses and port
     */
    public HTTPServerList getHTTPServerList() {
        if (this.httpServerList == null) {
            this.httpServerList = new HTTPServerList(this.httpBinds, this.httpPort);
        }
        return this.httpServerList;
    }

    /** <p>The addresses the http server binds to. */
    private InetAddress[] httpBinds = null;

    /**
     * <p>Records which addresses the embedded HTTP server binds to.
     *
     * @param inets the addresses the embedded HTTP server binds to, or null for the default behaviour
     */
    public void setHTTPBindAddress(InetAddress[] inets) {
        this.httpBinds = inets;
    }

    /**
     * <p>Fetches the addresses the embedded HTTP server binds to.
     *
     * @return the addresses the embedded HTTP server binds to, or null when the default behaviour applies
     */
    public InetAddress[] getHTTPBindAddress() {
        return this.httpBinds;
    }

    ////////////////////////////////////////////////
    //	httpPort
    ////////////////////////////////////////////////

    private int httpPort = Device.HTTP_DEFAULT_PORT;

    /**
     * <p>Fetches the port the embedded HTTP server listens on.
     *
     * @return the port the embedded HTTP server listens on
     */
    public int getHTTPPort() {
        return httpPort;
    }

    /**
     * <p>Records the port the embedded HTTP server should listen on.
     *
     * @param port the port the embedded HTTP server should listen on
     */
    public void setHTTPPort(int port) {
        httpPort = port;
    }

    ////////////////////////////////////////////////
    // controlActionListenerList
    ////////////////////////////////////////////////

    private ListenerList controlActionListenerList = new ListenerList();

    /**
     * <p>Fetches the listeners notified when a control action arrives.
     *
     * @return the list notified when a control action message arrives
     */
    public ListenerList getControlActionListenerList() {
        return controlActionListenerList;
    }

    ////////////////////////////////////////////////
    // SSDPSearchSocket
    ////////////////////////////////////////////////

    private SSDPSearchSocketList ssdpSearchSocketList = null;
    /** <p>The IPv4 multicast address for SSDP. */
    private String ssdpMulticastIPv4 = SSDP.ADDRESS;
    /** <p>The IPv6 multicast address for SSDP. */
    private String ssdpMulticastIPv6 = SSDP.getIPv6Address();
    /** <p>The port used for SSDP. */
    private int ssdpPort = SSDP.PORT;
    /** <p>The addresses SSDP binds to. */
    private InetAddress[] ssdpBinds = null;

    /**
     * <p>Fetches the SSDP search sockets, building them on first use.
     *
     * @return the SSDP search socket list, lazily created on first use from the bind addresses, port and multicast addresses
     */
    public SSDPSearchSocketList getSSDPSearchSocketList() {
        if (this.ssdpSearchSocketList == null) {
            this.ssdpSearchSocketList =
                    new SSDPSearchSocketList(
                            this.ssdpBinds, ssdpPort, ssdpMulticastIPv4, ssdpMulticastIPv6);
        }
        return ssdpSearchSocketList;
    }

    /**
     * <p>Sets the SSDP port for binding.
     *
     * @param port The port to use for binding the SSDP service. The port will be used as source
     *             port for all SSDP messages
     * @since 1.8
     */
    public void setSSDPPort(int port) {
        this.ssdpPort = port;
    }

    /**
     * <p>Returns the SSDP port used for binding.
     *
     * @return The port used for binding the SSDP service. The port will be used as source port for
     *         all SSDP messages
     */
    public int getSSDPPort() {
        return this.ssdpPort;
    }

    /**
     * <p>Sets the SSDP bind addresses.
     *
     * @param inets The <code>InetAddress</code> that will be bound for listing this service. Use
     *              <code>null</code> for the default behavior.
     * @see org.cybergarage.upnp.ssdp
     * @see org.cybergarage.upnp
     * @see org.cybergarage.net.HostInterface
     * @since 1.8
     */
    public void setSSDPBindAddress(InetAddress[] inets) {
        this.ssdpBinds = inets;
    }

    /**
     * <p>Returns the SSDP bind addresses.
     *
     * @return The <code>InetAddress</code> that will be bound for this service <code>null
     *         </code> means that default behavior will be used
     * @since 1.8
     */
    public InetAddress[] getSSDPBindAddress() {
        return this.ssdpBinds;
    }

    /**
     * <p>Sets the IPv4 multicast address.
     *
     * @param ip The IPv4 address used as destination address for Multicast communication
     * @since 1.8
     */
    public void setMulticastIPv4Address(String ip) {
        this.ssdpMulticastIPv4 = ip;
    }

    /**
     * <p>Returns the IPv4 multicast address.
     *
     * @return The IPv4 address used for Multicast communication
     */
    public String getMulticastIPv4Address() {
        return this.ssdpMulticastIPv4;
    }

    /**
     * <p>Sets the IPv6 multicast address.
     *
     * @param ip The IPv6 address used as destination address for Multicast communication
     * @since 1.8
     */
    public void setMulticastIPv6Address(String ip) {
        this.ssdpMulticastIPv6 = ip;
    }

    /**
     * <p>Returns the IPv6 multicast address.
     *
     * @return The IPv6 address used as destination address for Multicast communication
     * @since 1.8
     */
    public String getMulticastIPv6Address() {
        return this.ssdpMulticastIPv6;
    }

    ////////////////////////////////////////////////
    // SSDPPacket
    ////////////////////////////////////////////////

    private SSDPPacket ssdpPacket = null;
    /** <p>The IPv6 SSDP packet received. */
    private SSDPPacket ssdpPacket_ipv6 = null;

    /**
     * <p>Fetches the packet advertising this device.
     *
     * @return the packet describing this device, preferring the IPv4 form
     */
    public SSDPPacket getSSDPPacket() {
        return getSSDPPacket(false);
    }

    /**
     * <p>I2P for multiple location support.
     *
     * @param preferIPv6 whether to prefer IPv6 address
     * @return the SSDP packet
     * @since 0.9.50
     */
    public SSDPPacket getSSDPPacket(boolean preferIPv6) {
        if (preferIPv6) {
            if (ssdpPacket_ipv6 != null) return ssdpPacket_ipv6;
            return ssdpPacket;
        } else {
            if (ssdpPacket != null) return ssdpPacket;
            return ssdpPacket_ipv6;
        }
    }

    /**
     * <p>Records the advertisement packet, filing a bracketed host as the IPv6 one.
     *
     * @param packet the packet to advertise; a bracketed host in its location is filed as the IPv6 packet, and a malformed URL is rejected with a warning
     */
    public void setSSDPPacket(SSDPPacket packet) {
        String location = packet.getLocation();
        if (location != null) {
            try {
                URL url = new URL(location);
                String host = url.getHost();
                if (host != null && host.startsWith("[")) {
                    ssdpPacket_ipv6 = packet;
                    return;
                }
            } catch (MalformedURLException me) {
                Debug.warning("Bad location: " + location, me);
                return;
            }
        }
        ssdpPacket = packet;
    }

    ////////////////////////////////////////////////
    // Advertiser
    ////////////////////////////////////////////////

    private Advertiser advertiser = null;

    /**
     * <p>Records the advertiser that schedules this device's announcements.
     *
     * @param adv the advertiser to schedule this device's SSDP announcements with
     */
    public void setAdvertiser(Advertiser adv) {
        advertiser = adv;
    }

    /**
     * <p>Fetches the advertiser scheduling this device's announcements.
     *
     * @return the advertiser scheduling this device's SSDP announcements, or null when none has been set
     */
    public Advertiser getAdvertiser() {
        return advertiser;
    }
}
