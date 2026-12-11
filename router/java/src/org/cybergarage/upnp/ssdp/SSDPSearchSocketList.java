/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.ssdp;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Vector;
import org.cybergarage.net.HostInterface;
import org.cybergarage.upnp.device.SearchListener;
import org.cybergarage.util.Debug;

/**
 * <p>A collection of SSDP search sockets.
 *
 * <p>This class extends Vector to manage multiple SSDPSearchSocket objects that handle outgoing
 * SSDP search requests. It provides type-safe management of the socket pool used for device
 * discovery operations.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>Multi-socket management for search requests
 *   <li>Control request broadcasting to all sockets
 *   <li>Network interface support
 *   <li>Socket lifecycle management
 *   <li>Efficient search request distribution
 * </ul>
 *
 * <p>This class is used by UPnP control points to manage multiple sockets for sending SSDP M-SEARCH
 * requests across different network interfaces, enabling comprehensive device discovery in
 * multi-homed environments.
 *
 * @since 1.0
 */
public class SSDPSearchSocketList extends Vector<SSDPSearchSocket> {
    ////////////////////////////////////////////////
    //  Constructor
    ////////////////////////////////////////////////

    /** <p>Local addresses the sockets are opened on, or null to bind all interfaces. */
    private InetAddress[] binds = null;
    /** <p>IPv4 SSDP multicast group the search requests are sent to. */
    private String multicastIPv4 = SSDP.ADDRESS;
    /** <p>IPv6 SSDP multicast group the search requests are sent to. */
    private String multicastIPv6 = SSDP.getIPv6Address();
    /** <p>SSDP port the search requests are sent to. */
    private int port = SSDP.PORT;

    /** <p>Creates an empty list. */
    public SSDPSearchSocketList() {}

    /**
     * <p>Constructor with bind addresses.
     * @param binds the local addresses the sockets are opened on
     */
    public SSDPSearchSocketList(InetAddress[] binds) {
        this.binds = binds;
    }

    /**
     * <p>Create SSDP search socket list.
     *
     * @param binds the local addresses each search socket binds to
     * @param port the port the search sockets send from
     * @param multicastIPv4 IPv4 multicast address
     * @param multicastIPv6 IPv6 multicast address
     */
    public SSDPSearchSocketList(
            InetAddress[] binds, int port, String multicastIPv4, String multicastIPv6) {
        this.binds = binds;
        this.port = port;
        this.multicastIPv4 = multicastIPv4;
        this.multicastIPv6 = multicastIPv6;
    }

    ////////////////////////////////////////////////
    //  Methods
    ////////////////////////////////////////////////

    /**
     * <p>Returns the socket at the given index.
     * @param n the zero-based position in the list
     * @return the search socket at that position
     */
    public SSDPSearchSocket getSSDPSearchSocket(int n) {
        return get(n);
    }

    /**
     * <p>Adds a search listener to all sockets.
     * @param listener the listener to register on every socket in the list
     */
    public void addSearchListener(SearchListener listener) {
        int nServers = size();
        for (int n = 0; n < nServers; n++) {
            SSDPSearchSocket sock = getSSDPSearchSocket(n);
            sock.addSearchListener(listener);
        }
    }

    ////////////////////////////////////////////////
    //  Methods
    ////////////////////////////////////////////////

    /**
     * <p>Opens all search sockets.
     * @return true always, even when every bind fails and no socket is opened
     */
    public boolean open() {
        InetAddress[] binds = this.binds;
        String[] bindAddresses;
        if (binds != null) {
            bindAddresses = new String[binds.length];
            for (int i = 0; i < binds.length; i++) {
                bindAddresses[i] = binds[i].getHostAddress();
            }
        } else {
            int nHostAddrs = HostInterface.getNHostAddresses();
            bindAddresses = new String[nHostAddrs];
            for (int n = 0; n < nHostAddrs; n++) {
                bindAddresses[n] = HostInterface.getHostAddress(n);
            }
        }

        for (int i = 0; i < bindAddresses.length; i++) {
            if (bindAddresses[i] != null) {
                try {
                    SSDPSearchSocket ssdpSearchSocket;
                    if (HostInterface.isIPv6Address(bindAddresses[i]))
                        ssdpSearchSocket =
                                new SSDPSearchSocket(bindAddresses[i], port, multicastIPv6);
                    else
                        ssdpSearchSocket =
                                new SSDPSearchSocket(bindAddresses[i], port, multicastIPv4);
                    add(ssdpSearchSocket);
                } catch (IOException ioe) {
                    Debug.warning("Failed bind to " + bindAddresses[i], ioe);
                }
            }
        }
        return true;
    }

    /** <p>Closes all search sockets. */
    public void close() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchSocket sock = getSSDPSearchSocket(n);
            sock.close();
        }
        clear();
    }

    ////////////////////////////////////////////////
    //  Methods
    ////////////////////////////////////////////////

    /** <p>Starts all search sockets. */
    public void start() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchSocket sock = getSSDPSearchSocket(n);
            sock.start();
        }
    }

    /** <p>Stops all search sockets. */
    public void stop() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchSocket sock = getSSDPSearchSocket(n);
            sock.stop();
        }
    }
}
