package net.i2p.client.streaming;

import java.net.SocketAddress;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;

/**
 * <p>A SocketAddress (Destination + port) so we can have SocketChannels.
 * Ports are not widely used in I2P, in most cases the port will be zero.
 * See InetSocketAddress for javadocs.
 *
 * @since 0.9.1
 */
public class I2PSocketAddress extends SocketAddress {
    /** <p>Serial version unique identifier. */
    private static final long serialVersionUID = 1L;
    /** <p>Port number, 0 if not specified. */
    private final int _port;
    /** <p>The I2P destination. */
    private transient Destination _dest;
    /** <p>Hostname from the constructor. */
    private final String _host;

    /**
     * <p>Convenience constructor that parses host:port.
     *
     * Does a naming service lookup to resolve the dest.
     * May take several seconds for b32.
     * @param host hostname or b64 dest or b32, may have :port appended
     * @throws IllegalArgumentException for port &lt; 0 or port &gt; 65535 or invalid port
     * @since 0.9.9
     */
    public I2PSocketAddress(String host) {
        int port = 0;
        int colon = host.indexOf(':');
        if (colon > 0) {
            try {
                port = Integer.parseInt(host.substring(colon + 1));
                host = host.substring(0, colon);
                if (port < 0 || port > 65535)
                    throw new IllegalArgumentException("Bad port " + port);
            } catch (IndexOutOfBoundsException ioobe) {
                throw new IllegalArgumentException("Bad port " + host);
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Bad port " + host);
            }
        }
        _port = port;
        _dest = I2PAppContext.getGlobalContext().namingService().lookup(host);
        _host = host;
    }

    /**
     * <p>Does not do a reverse lookup. Host will be null.
     * @param dest the destination to address, which must not be null
     * @param port the TCP port on that destination, from 0 to 65535
     * @throws IllegalArgumentException for port &lt; 0 or port &gt; 65535
     */
    public I2PSocketAddress(Destination dest, int port) {
        if (dest == null)
            throw new NullPointerException();
        if (port < 0 || port > 65535)
            throw new IllegalArgumentException("Bad port " + port);
        _port = port;
        _dest = dest;
        _host = null;
    }

    /**
     * <p>Does a naming service lookup to resolve the dest.
     * May take several seconds for b32.
     * @param host the hostname to resolve, e.g. a b32 address or an .i2p name
     * @param port the TCP port on the resolved destination, from 0 to 65535
     * @throws IllegalArgumentException for port &lt; 0 or port &gt; 65535
     */
    public I2PSocketAddress(String host, int port) {
        if (port < 0 || port > 65535)
            throw new IllegalArgumentException("Bad port " + port);
        _port = port;
        _dest = I2PAppContext.getGlobalContext().namingService().lookup(host);
        _host = host;
    }

    /**
     * <p>Creates an unresolved address for the given host and port.
     * @param host the hostname to record now and resolve on the first getAddress() call
     * @param port the TCP port on the destination, from 0 to 65535
     * @return an address holding that host and port, with no destination yet
     * @throws IllegalArgumentException for port &lt; 0 or port &gt; 65535
     */
    public static I2PSocketAddress createUnresolved(String host, int port) {
        return new I2PSocketAddress(port, host);
    }

    /**
     * <p>Creates an address without resolving anything.
     *
     * @param port the TCP port, from 0 to 65535
     * @param host the hostname or address, may be null
     */
    private I2PSocketAddress(int port, String host) {
        if (port < 0 || port > 65535)
            throw new IllegalArgumentException("Bad port " + port);
        _port = port;
        _dest = null;
        _host = host;
    }

    /**
     * <p>The port number of this address.
     * @return the port number, 0 if not specified
     */
    public int getPort() {
        return _port;
    }

    /**
     * <p>Does a naming service lookup to resolve the dest if this was created unresolved
     * or if the resolution failed in the constructor.
     * If unresolved, this may take several seconds for b32.
     * @return the resolved destination, or null if the lookup failed
     */
    public synchronized Destination getAddress() {
        if (_dest == null)
            _dest = I2PAppContext.getGlobalContext().namingService().lookup(_host);
        return _dest;
    }

    /**
     * <p>Host name of this address, as given in the constructor.
     * @return the host only if given in the constructor. Does not do a reverse lookup.
     */
    public String getHostName() {
        return _host;
    }

    /**
     * <p>Whether the destination has not been resolved.
     * @return true if this address was created unresolved or resolution failed
     */
    public boolean isUnresolved() {
        return _dest == null;
    }

    /**
     * <p>String representation of this address.
     */
    @Override
    @SuppressWarnings("PMD.AvoidUnnecessaryStringBuilderCreation")
    public String toString() {
        StringBuilder buf = new StringBuilder();
        if (_dest != null)
            buf.append(_dest.calculateHash().toString());
        else
            buf.append(_host);
        buf.append(':');
        buf.append(_port);
        return buf.toString();
    }

    /**
     * <p>Whether this address equals another, comparing port, destination, and host.
     */
    @Override
    public boolean equals(Object obj) {
        if (obj == null || !(obj instanceof I2PSocketAddress))
            return false;
        I2PSocketAddress o = (I2PSocketAddress) obj;
        if (_port != o._port)
            return false;
        if (_dest != null)
            return _dest.equals(o._dest);
        if (o._dest != null)
            return false;
        if (_host != null)
            return _host.equals(o._host);
        return o._host == null;
    }

    /**
     * <p>Hash code of this address.
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        return DataHelper.hashCode(_dest) ^ DataHelper.hashCode(_host) ^ _port;
    }
}
