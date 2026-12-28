/*
 * CyberUPnP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.ssdp;

import java.net.InetAddress;
import java.util.*;
import org.cybergarage.net.*;
import org.cybergarage.upnp.*;
import org.cybergarage.util.*;

/**
 * <p>A list of SSDP search response sockets for handling SSDP search responses.<br>
 * This class manages multiple {@link SSDPSearchResponseSocket} instances to send SSDP search
 * requests and receive responses across different network interfaces.
 *
 * @version 1.8
 */
public class SSDPSearchResponseSocketList extends Vector<SSDPSearchResponseSocket> {

    /** <p>The local addresses the response sockets are bound to, or null for the default. */
    private InetAddress[] binds = null;

    /**
     * <p>Creates an empty list of SSDP search response sockets.
     */
    public SSDPSearchResponseSocketList() {}

    /**
     * <p>Create a socket list bound to the given addresses.
     *
     * @param binds The host to bind.Use <code>null</code> for the default behavior
     */
    public SSDPSearchResponseSocketList(InetAddress[] binds) {
        this.binds = binds;
    }

    /**
     * <p>Sets the control point every socket in the list reports to.
     * @param ctrlPoint the control point every socket in the list reports to
     */
    public void setControlPoint(ControlPoint ctrlPoint) {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchResponseSocket sock = getSSDPSearchResponseSocket(n);
            sock.setControlPoint(ctrlPoint);
        }
    }

    /**
     * <p>Gets the response socket at a position in the list.
     * @param n the zero-based position in the list
     * @return the response socket at that position
     */
    public SSDPSearchResponseSocket getSSDPSearchResponseSocket(int n) {
        return get(n);
    }

    /**
     * <p>Opens a response socket per bound interface on the given port.
     *
     * <p>An interface whose socket cannot be bound is skipped rather than added to the
     * list as a broken socket. The constructor reports a failed bind by leaving its
     * datagram socket null, so a list of those answers that discovery is listening while
     * nothing is, and the caller's retry-with-another-port loop never runs.
     *
     * @param port the port every response socket is opened on
     * @return false only if no address could be bound, after closing and clearing the list
     */
    public boolean open(int port) {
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
        for (int j = 0; j < bindAddresses.length; j++) {
            if (bindAddresses[j] == null || bindAddresses[j].length() <= 0) {
                continue;
            }
            try {
                SSDPSearchResponseSocket socket =
                        new SSDPSearchResponseSocket(bindAddresses[j], port);
                // an address we cannot bind is that interface's problem, not a reason to
                // stop listening on the ones we can
                if (socket.getDatagramSocket() == null) {
                    continue;
                }
                add(socket);
            } catch (Exception e) {
                Debug.warning(
                        "Unable to open SSDP search response socket on " + bindAddresses[j], e);
            }
        }
        if (size() > 0) {
            return true;
        }
        stop();
        close();
        clear();
        return false;
    }

    /**
     * <p>Opens a response socket per bound interface on the default port.
     * @return false if a socket could not be opened, after closing and clearing the list
     */
    public boolean open() {
        return open(SSDP.PORT);
    }

    /**
     * <p>Closes every response socket and empties the list.
     */
    public void close() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchResponseSocket sock = getSSDPSearchResponseSocket(n);
            sock.close();
        }
        clear();
    }

    /**
     * <p>Starts the listener thread of every response socket.
     */
    public void start() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchResponseSocket sock = getSSDPSearchResponseSocket(n);
            sock.start();
        }
    }

    /**
     * <p>Stops the listener thread of every response socket.
     */
    public void stop() {
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchResponseSocket sock = getSSDPSearchResponseSocket(n);
            sock.stop();
        }
    }

    /**
     * <p>Sends an M-SEARCH request from all sockets in the list.
     *
     * @param req the search request to broadcast
     * @return true if all sends succeeded
     */
    public boolean post(SSDPSearchRequest req) {
        boolean ret = true;
        int nSockets = size();
        for (int n = 0; n < nSockets; n++) {
            SSDPSearchResponseSocket sock = getSSDPSearchResponseSocket(n);
            String bindAddr = sock.getLocalAddress();
            req.setLocalAddress(bindAddr);
            String ssdpAddr = SSDP.ADDRESS;
            if (HostInterface.isIPv6Address(bindAddr) == true) ssdpAddr = SSDP.getIPv6Address();
            // sock.joinGroup(ssdpAddr, SSDP.PORT, bindAddr);
            if (sock.post(ssdpAddr, SSDP.PORT, req) == false) ret = false;
            // sock.leaveGroup(ssdpAddr, SSDP.PORT, bindAddr);
        }
        return ret;
    }
}
