/*
 * CyberLink for Java
 * Copyright (C) Satoshi Konno 2002-2004
 */

package org.cybergarage.upnp.ssdp;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import org.cybergarage.http.HTTPRequest;
import org.cybergarage.upnp.UPnP;
import org.cybergarage.util.Debug;

/**
 * <p>Multicast UDP socket implementation for SSDP communication.
 *
 * <p>This class provides multicast socket functionality specifically designed for SSDP operations
 * in UPnP networks. It handles both sending and receiving multicast UDP packets for device
 * discovery and advertisement.
 *
 * <p>Key features:
 *
 * <ul>
 * <li>Multicast socket management and configuration
 * <li>SSDP multicast address handling
 * <li>TTL (Time To Live) configuration
 * <li>Network interface binding
 * <li>Packet sending and receiving
 * </ul>
 *
 * <p>This class is used by {@link SSDP} components to send multicast discovery messages and receive
 * multicast advertisements from UPnP devices, enabling the core device discovery functionality in
 * UPnP networks.
 *
 */
public class HTTPMUSocket {
    ////////////////////////////////////////////////
    //	Member
    ////////////////////////////////////////////////

    private InetSocketAddress ssdpMultiGroup = null;
    /** <p>The multicast socket used for SSDP. */
    private MulticastSocket ssdpMultiSock = null;
    /** <p>Interface the multicast socket is bound to. */
    private NetworkInterface ssdpMultiIf = null;

    /** <p>I2P */
    private InetAddress _bindAddress;

    ////////////////////////////////////////////////
    //	Constructor
    ////////////////////////////////////////////////

    public HTTPMUSocket() {}

    /**
     * <p>Create a new HTTPMU socket and open it.
     *
     * @param addr the multicast address
     * @param port the multicast port
     * @param bindAddr the bind address
     */
    public HTTPMUSocket(String addr, int port, String bindAddr) {
        open(addr, port, bindAddr);
    }

    protected void finalize() {
        close();
    }

    ////////////////////////////////////////////////
    //	bindAddr
    ////////////////////////////////////////////////

    /**
     * <p>Get the local address.
     *
     * @return the local address string
     */
    public String getLocalAddress() {
        if (_bindAddress == null) return "";
        return _bindAddress.getHostAddress();
    }

    /**
     * <p>Get the destination port for multicast packet.
     *
     * @return the multicast port
     */
    public int getMulticastPort() {
        return ssdpMultiGroup.getPort();
    }

    /**
     * <p>Get the source port for multicast packet.
     *
     * @return the local port
     */
    public int getLocalPort() {
        return ssdpMultiSock.getLocalPort();
    }

    /**
     * <p>Get the opened multicast socket.
     *
     * @return the {@link MulticastSocket}
     */
    public MulticastSocket getSocket() {
        return ssdpMultiSock;
    }

    ////////////////////////////////////////////////
    //	MulticastAddr
    ////////////////////////////////////////////////

    /**
     * <p>Get the multicast inet address.
     *
     * @return the multicast address
     */
    public InetAddress getMulticastInetAddress() {
        return ssdpMultiGroup.getAddress();
    }

    /**
     * <p>Get the multicast address string.
     *
     * @return the multicast address
     */
    public String getMulticastAddress() {
        return getMulticastInetAddress().getHostAddress();
    }

    /**
     * <p>Open a multicast socket and join the given group.
     *
     * @param addr {@link String} rappresenting the multicast hostname to join into.
     * @param port int rappresenting the port to be use poth as source and destination
     * @param bindAddr {@link InetAddress} which identify the hostname of the interface to use for
     *                 sending and receiving multicast packet
     * @return true if successful
     */
    public boolean open(String addr, int port, InetAddress bindAddr) {
        try {
            ssdpMultiSock = new MulticastSocket(null);
            ssdpMultiSock.setReuseAddress(true);
            InetSocketAddress bindSockAddr = new InetSocketAddress(port);
            ssdpMultiSock.bind(bindSockAddr);
            ssdpMultiGroup = new InetSocketAddress(InetAddress.getByName(addr), port);
            ssdpMultiIf = NetworkInterface.getByInetAddress(bindAddr);
            ssdpMultiSock.joinGroup(ssdpMultiGroup, ssdpMultiIf);
            // I2P
            _bindAddress = bindAddr;
        } catch (Exception e) {
            Debug.warning(e);
            return false;
        }

        return true;
    }

    /**
     * <p>Open a multicast socket with the given string address.
     *
     * @param addr the multicast address
     * @param port the multicast port to join
     * @param bindAddr the bind address string
     * @return true if successful
     */
    public boolean open(String addr, int port, String bindAddr) {
        try {
            return open(addr, port, InetAddress.getByName(bindAddr));
        } catch (Exception e) {
            Debug.warning(e);
            return false;
        }
    }

    /**
     * <p>Close the multicast socket and leave the group.
     *
     * @return true if successful
     */
    public boolean close() {
        if (ssdpMultiSock == null) return true;

        try {
            ssdpMultiSock.leaveGroup(ssdpMultiGroup, ssdpMultiIf);
            ssdpMultiSock.close();
            ssdpMultiSock = null;
        } catch (Throwable e) {
            // I2P was Exception
            // Oracle 19 Windows 10
            // java.lang.AssertionError: java.net.BindException: Cannot assign requested address: no
            // further information
            // Debug.warning(e);
            return false;
        }

        return true;
    }

    ////////////////////////////////////////////////
    //	send
    ////////////////////////////////////////////////

    /**
     * <p>Send a multicast message.
     *
     * @param msg the message to send
     * @param bindAddr the bind address
     * @param bindPort the bind port
     * @return true if successful
     */
    public boolean send(String msg, String bindAddr, int bindPort) {
        MulticastSocket msock = null;
        try {
            if ((bindAddr) != null && (0 < bindPort)) {
                msock = new MulticastSocket(null);
                msock.bind(new InetSocketAddress(bindAddr, bindPort));
            } else {
                msock = new MulticastSocket();
            }
            DatagramPacket dgmPacket =
                    new DatagramPacket(
                            msg.getBytes(StandardCharsets.UTF_8), msg.length(), ssdpMultiGroup);
            // Thnaks for Theo Beisch (11/09/04)
            msock.setTimeToLive(UPnP.getTimeToLive());
            msock.send(dgmPacket);
        } catch (Exception e) {
            Debug.warning(e);
            return false;
        } finally {
            if (msock != null) msock.close();
        }
        return true;
    }

    /**
     * <p>Send a multicast message using default bind settings.
     *
     * @param msg the message to send
     * @return true if successful
     */
    public boolean send(String msg) {
        return send(msg, null, -1);
    }

    ////////////////////////////////////////////////
    //	post (HTTPRequest)
    ////////////////////////////////////////////////

    /**
     * <p>Post an HTTP request as a multicast message.
     *
     * @param req the HTTP request
     * @param bindAddr the bind address
     * @param bindPort the bind port
     * @return true if successful
     */
    public boolean post(HTTPRequest req, String bindAddr, int bindPort) {
        return send(req.toString(), bindAddr, bindPort);
    }

    /**
     * <p>Post an HTTP request using default bind settings.
     *
     * @param req the HTTP request
     * @return true if successful
     */
    public boolean post(HTTPRequest req) {
        return send(req.toString(), null, -1);
    }

    ////////////////////////////////////////////////
    //	reveive
    ////////////////////////////////////////////////

    /**
     * <p>Receive a multicast packet.
     *
     * @return the received packet
     * @throws IOException if an I/O error occurs
     */
    public SSDPPacket receive() throws IOException {
        byte[] ssdvRecvBuf = new byte[SSDP.RECV_MESSAGE_BUFSIZE];
        SSDPPacket recvPacket = new SSDPPacket(ssdvRecvBuf, ssdvRecvBuf.length);
        recvPacket.setLocalAddress(getLocalAddress());

        if (ssdpMultiSock != null)
            ssdpMultiSock.receive(recvPacket.getDatagramPacket()); // throws IOException
        else throw new IOException("Multicast socket has already been closed.");

        recvPacket.setTimeStamp(System.currentTimeMillis());

        return recvPacket;
    }

    /** <p>I2P */
    @Override
    public String toString() {
        return getLocalAddress();
    }
}
