package org.freenetproject;

/**
 * <p>A public Internet Protocol port on the node which needs to be forwarded if the
 * node is NATed.
 */
public class ForwardPort {

	/** <p>Name of the interface e.g. "opennet" */
	public final String name;
	/** <p>IPv4 vs IPv6? */
	public final boolean isIP6;
	/** <p>Protocol number. See constants. */
	public final int protocol;
	/**
	 * <p>PROTOCOL_UDP_IPV4.
	 */
	public static final int PROTOCOL_UDP_IPV4 = 17;
	/**
	 * <p>PROTOCOL_TCP_IPV4.
	 */
	public static final int PROTOCOL_TCP_IPV4 = 6;
	/** <p>Port number to forward */
	public final int portNumber;
	/**
	 * <p>Precomputed hash of the forwarding rule. The rule names no internal
	 * interface - binding to one would be complicated, as different interfaces
	 * may be on different LANs and an IGD is normally on only one LAN.
	 */
	private final int hashCode;

	/**
	 * <p>Records one interface, protocol and port to forward, and its hash.
	 *
	 * @param name name of the interface the port belongs to, e.g. "opennet"
	 * @param isIP6 true for an IPv6 port, false for IPv4
	 * @param protocol IP protocol number, PROTOCOL_UDP_IPV4 or PROTOCOL_TCP_IPV4
	 * @param portNumber port to forward, on the named interface
	 */
	public ForwardPort(String name, boolean isIP6, int protocol, int portNumber) {
		this.name = name;
		this.isIP6 = isIP6;
		this.protocol = protocol;
		this.portNumber = portNumber;
		hashCode = name.hashCode() | (isIP6 ? 1 : 0) | protocol | portNumber;
	}

	/**
	 * <p>Returns the name, family, protocol and port combined.
	 */
	@Override
	public int hashCode() {
		return hashCode;
	}

	/**
	 * <p>Compares name, family, protocol and port against another port.
	 */
	@Override
	public boolean equals(Object o) {
		if(o == this) return true;
		if(!(o instanceof ForwardPort)) return false;
		ForwardPort f = (ForwardPort) o;
		return (f.name.equals(name)) && f.isIP6 == isIP6 && f.protocol == protocol && f.portNumber == portNumber;
	}
}
