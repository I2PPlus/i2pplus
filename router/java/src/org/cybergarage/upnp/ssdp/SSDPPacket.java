/*
 * CyberLink for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.upnp.ssdp;

import java.net.*;
import java.nio.charset.StandardCharsets;
import org.cybergarage.http.*;
import org.cybergarage.upnp.device.*;

/**
 * <p>Represents an SSDP packet received over UDP.
 *
 * <p>This class wraps a DatagramPacket to provide SSDP-specific functionality for parsing and
 * handling UDP packets containing SSDP messages. It provides access to both the raw packet data and
 * parsed SSDP message content.
 *
 * <p>Key features:
 *
 * <ul>
 *   <li>DatagramPacket wrapping and management
 *   <li>Remote and local address access
 *   <li>SSDP message parsing
 *   <li>Root device detection
 *   <li>Packet data extraction
 * </ul>
 *
 * <p>This class is used by {@link SSDP} components to handle incoming UDP packets containing discovery and
 * advertisement messages, providing convenient access to both network information and message
 * content.
 *
 * @since 1.0
 */
public class SSDPPacket {

    /**
     * <p>Wraps a received SSDP datagram without copying its bytes.
     *
     * @param buf the buffer holding the received datagram, wrapped rather than copied
     * @param length how many bytes of buf this packet spans, in bytes
     */
    public SSDPPacket(byte[] buf, int length) {
        dgmPacket = new DatagramPacket(buf, length);
    }

    private DatagramPacket dgmPacket = null;

    /**
     * <p>The socket this packet arrived on, so a reply can go back out of the same one
     * rather than a fresh ephemeral port.
     */
    private DatagramSocket recvSocket = null;

    /**
     * <p>Records the socket this packet was received on.
     *
     * @param sock the socket that received this packet, null when unknown
     */
    public void setSocket(DatagramSocket sock) {
        recvSocket = sock;
    }

    /**
     * <p>Returns the socket this packet was received on.
     *
     * @return the receiving DatagramSocket, or null if it was not recorded
     */
    public DatagramSocket getSocket() {
        return recvSocket;
    }

    /**
     * <p>Returns the underlying datagram.
     *
     * @return the wrapped DatagramPacket carrying this SSDP message
     */
    public DatagramPacket getDatagramPacket() {
        return dgmPacket;
    }

    private String localAddr = "";

    /**
     * <p>Records the local IP address that received this datagram.
     *
     * @param addr the local IP address that received the datagram
     */
    public void setLocalAddress(String addr) {
        localAddr = addr;
    }

    /**
     * <p>Returns the local IP address that received this datagram.
     *
     * @return the local IP address that received this datagram
     */
    public String getLocalAddress() {
        return localAddr;
    }

    private long timeStamp;

    /**
     * <p>Records when this datagram was received.
     *
     * @param value the receipt time in milliseconds since the epoch
     */
    public void setTimeStamp(long value) {
        timeStamp = value;
    }

    /**
     * <p>Returns when this datagram was received.
     *
     * @return when this datagram was received, in milliseconds since the epoch, or 0
     */
    public long getTimeStamp() {
        return timeStamp;
    }

    /**
     * <p>Returns the address this datagram was sent from.
     *
     * @return the InetAddress this datagram was sent from
     */
    public InetAddress getRemoteInetAddress() {
        return getDatagramPacket().getAddress();
    }

    /**
     * <p>Returns the IP address this datagram was sent from.
     *
     * @return the IP address string this datagram was sent from
     */
    public String getRemoteAddress() {
        return getDatagramPacket().getAddress().getHostAddress();
    }

    /**
     * <p>Returns the UDP port this datagram was sent from.
     *
     * @return the UDP port number this datagram was sent from
     */
    public int getRemotePort() {
        return getDatagramPacket().getPort();
    }

    /**
     * <p>Cached copy of the message bytes, filled in by the first read of the data.
     */
    public byte[] packetBytes = null;

    /**
     * <p>Returns the message bytes, caching them on the first call.
     *
     * @return the UTF-8 message bytes of this datagram, cached in packetBytes once read
     */
    public byte[] getData() {
        if (packetBytes != null) return packetBytes;

        DatagramPacket packet = getDatagramPacket();
        int packetLen = packet.getLength();
        String packetData = new String(packet.getData(), 0, packetLen, StandardCharsets.UTF_8);
        packetBytes = packetData.getBytes(StandardCharsets.UTF_8);

        return packetBytes;
    }

    /**
     * <p>Returns the HOST header value.
     *
     * @return the HOST header value, or an empty string if the message carries none
     */
    public String getHost() {
        return HTTPHeader.getValue(getData(), HTTP.HOST);
    }

    /**
     * <p>Returns the CACHE-CONTROL header value.
     *
     * @return the CACHE-CONTROL header value, or an empty string if the message
     *         carries none
     */
    public String getCacheControl() {
        return HTTPHeader.getValue(getData(), HTTP.CACHE_CONTROL);
    }

    /**
     * <p>Returns the LOCATION header value.
     *
     * @return the LOCATION header value, or an empty string if the message carries none
     */
    public String getLocation() {
        return HTTPHeader.getValue(getData(), HTTP.LOCATION);
    }

    /**
     * <p>Returns the MAN header value.
     *
     * @return the MAN header value, or an empty string if the message carries none
     */
    public String getMAN() {
        return HTTPHeader.getValue(getData(), HTTP.MAN);
    }

    /**
     * <p>Returns the ST header value.
     *
     * @return the ST header value, or an empty string if the message carries none
     */
    public String getST() {
        return HTTPHeader.getValue(getData(), HTTP.ST);
    }

    /**
     * <p>Returns the NT header value.
     *
     * @return the NT header value, or an empty string if the message carries none
     */
    public String getNT() {
        return HTTPHeader.getValue(getData(), HTTP.NT);
    }

    /**
     * <p>Returns the NTS header value.
     *
     * @return the NTS header value, or an empty string if the message carries none
     */
    public String getNTS() {
        return HTTPHeader.getValue(getData(), HTTP.NTS);
    }

    /**
     * <p>Returns the SERVER header value.
     *
     * @return the SERVER header value, or an empty string if the message carries none
     */
    public String getServer() {
        return HTTPHeader.getValue(getData(), HTTP.SERVER);
    }

    /**
     * <p>Returns the USN header value.
     *
     * @return the USN header value, or an empty string if the message carries none
     */
    public String getUSN() {
        return HTTPHeader.getValue(getData(), HTTP.USN);
    }

    /**
     * <p>Returns the MX header as a number of seconds.
     *
     * @return the MX header in seconds, or 0 if it is missing or unparseable
     */
    public int getMX() {
        return HTTPHeader.getIntegerValue(getData(), HTTP.MX);
    }

    /**
     * <p>Resolves the HOST header to the multicast address the message was sent to.
     *
     * <p>The header is peer-supplied, so it is read as a numeric literal and nothing
     * else. The old form handed the text to {@link InetSocketAddress}, which resolved a
     * name the peer had chosen with a blocking DNS lookup on the receive thread, and
     * threw StringIndexOutOfBoundsException for a header like ":1900" - an exception
     * that escaped the notify loop and left that interface deaf to notifications.
     *
     * @return the address named in the HOST header, or null if it is not a numeric IPv4
     *         or IPv6 address on the SSDP port
     */
    public InetAddress getHostInetAddress() {
        String host = getHost();
        int colon = host.lastIndexOf(':');
        if (colon <= 0) {
            return null;
        }
        String address = host.substring(0, colon);
        if (address.startsWith("[")) {
            if (!address.endsWith("]") || address.length() <= 2) {
                return null;
            }
            address = address.substring(1, address.length() - 1);
        } else if (address.indexOf(':') >= 0) {
            return null;
        }
        // a numeric literal only, so a peer-chosen name never reaches the resolver
        if (!address.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        try {
            int port = Integer.parseInt(host.substring(colon + 1));
            if (port != SSDP.PORT) {
                return null;
            }
            if (address.indexOf(':') >= 0) {
                return InetAddress.getByName(address);
            }
            String[] octets = address.split("\\.", -1);
            if (octets.length != 4) {
                return null;
            }
            byte[] bytes = new byte[4];
            for (int i = 0; i < octets.length; i++) {
                if (!octets[i].matches("[0-9]{1,3}")) {
                    return null;
                }
                int value = Integer.parseInt(octets[i]);
                if (value > 255) {
                    return null;
                }
                bytes[i] = (byte) value;
            }
            return InetAddress.getByAddress(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Returns whether NT, ST or USN identifies the root device.
     *
     * @return true if the NT, ST or USN header identifies this as the root device
     */
    public boolean isRootDevice() {
        if (NT.isRootDevice(getNT()) == true) return true;
        if (ST.isRootDevice(getST()) == true) return true;
        return USN.isRootDevice(getUSN());
    }

    /**
     * <p>Returns whether this is a discover advertisement.
     *
     * @return true if the MAN header carries the discover advertisement
     */
    public boolean isDiscover() {
        return MAN.isDiscover(getMAN());
    }

    /**
     * <p>Returns whether this is an ssdp:alive advertisement.
     *
     * @return true if the NTS header is ssdp:alive
     */
    public boolean isAlive() {
        return NTS.isAlive(getNTS());
    }

    /**
     * <p>Returns whether this is an ssdp:byebye advertisement.
     *
     * @return true if the NTS header is ssdp:byebye
     */
    public boolean isByeBye() {
        return NTS.isByeBye(getNTS());
    }

    /**
     * <p>Returns the advertised lease duration.
     *
     * @return the lease time in seconds, or 0 if the CACHE-CONTROL header carries no
     *         usable max-age
     */
    public int getLeaseTime() {
        return SSDP.getLeaseTime(getCacheControl());
    }

    /**
     * <p>Renders the raw message text.
     */
    public String toString() {
        return new String(getData(), StandardCharsets.UTF_8);
    }
}
