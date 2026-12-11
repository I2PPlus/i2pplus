package net.i2p.router.transport.udp;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.util.Addresses;

/**
 * <p>Unique ID for a peer - its IP + port, all bundled into a tidy obj.
 * If the remote peer is not reachable through an IP+port, this contains
 * the hash of their identity.
 *
 */
final class RemoteHostId {
    /** <p>The peer's address bytes. */
    private final byte[] _ip;
    /** <p>The peer's SSU port. */
    private final int _port;
    /** <p>The peer's hash, if known. */
    private final Hash _peerHash;
    /** <p>Precomputed hash of the id. */
    private final int _hashCode;

    /**
     * <p>Direct (IP + port).
     * @param ip the peer's address bytes, 4 or 16 long
     * @param port the UDP port the peer is reachable on
     */
    public RemoteHostId(byte[] ip, int port) {
        this(ip, port, null);
    }

    /**
     * <p>Indirect (hash only).
     * @param peerHash the hash of the peer's RouterIdentity
     */
    public RemoteHostId(Hash peerHash) {
        this(null, 0, peerHash);
    }

    /**
     * <p>Combines an address, port and hash into one key.
     *
     * @param ip the address bytes
     * @param port the SSU port
     * @param peerHash the peer's hash, may be null
     */
    private RemoteHostId(byte[] ip, int port, Hash peerHash) {
        _ip = ip;
        _port = port;
        _peerHash = peerHash;
        _hashCode = DataHelper.hashCode(_ip) ^ DataHelper.hashCode(_peerHash) ^ _port;
    }

    /**
     * <p>The IP address, or null if indirect.
     * @return the raw address bytes, or null for a hash-only id
     */
    public byte[] getIP() { return _ip; }

    /**
     * <p>The port, or 0 if indirect.
     * @return the peer's UDP port, or 0 for a hash-only id
     */
    public int getPort() { return _port; }

    /**
     * <p>The peer hash, or null if direct.
     * @return the hash of the peer's RouterIdentity, or null for a direct id
     */
    public Hash getPeerHash() { return _peerHash; }

    @Override
    public int hashCode() {
        return _hashCode;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == null)
            return false;
        if (!(obj instanceof RemoteHostId))
            return false;
        RemoteHostId id = (RemoteHostId)obj;
        return (_port == id._port) && DataHelper.eq(_ip, id._ip) && DataHelper.eq(_peerHash, id._peerHash);
    }

    @Override
    public String toString() {
        if (_ip != null) {
            return Addresses.toString(_ip, _port);
        } else {
            return _peerHash.toBase64();
        }
    }
}
