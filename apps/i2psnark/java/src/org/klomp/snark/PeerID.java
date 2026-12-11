/* PeerID - All public information concerning a peer.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.util.Map;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import org.klomp.snark.bencode.BEValue;
import org.klomp.snark.bencode.InvalidBEncodingException;

/**
 * <p>
 * Store the address information about a peer. Prior to 0.8.1, an instantiation required a peer ID,
 * and full Destination address. Starting with 0.8.1, to support compact tracker responses, a PeerID
 * can be instantiated with a Destination Hash alone. The full destination lookup is deferred until
 * {@link #getAddress()} is called, and the PeerID is not required. Equality is now determined solely by the
 * dest hash.
 */
public class PeerID implements Comparable<PeerID> {
    /** <p>The 20-byte peer id, null if the peer sent none. */
    private byte[] id;
    /** <p>The peer's I2P destination. */
    private Destination address;
    /** <p>The peer's torrent port, for HTTP trackers. */
    private final int port;
    /** <p>Hash of the peer's destination, for the shared cache. */
    private byte[] destHash;

    /** <p>Whether we have tried to get the dest from the hash; only do once. */
    private boolean triedDestLookup;

    /** <p>Precomputed hashCode. */
    private final int hash;
    /** <p>Supplies the shared destination hash cache. */
    private final I2PSnarkUtil util;
    /** <p>Cached display string. */
    private String _toStringCache;

    /**
     * <p>Creates a PeerID from a peer ID byte array and destination address.
     *
     * @param id the peer ID bytes
     * @param address the destination address
     */
    public PeerID(byte[] id, Destination address) {
        this.id = id;
        this.address = address;
        this.port = TrackerClient.PORT;
        this.destHash = address.calculateHash().getData();
        hash = calculateHash();
        util = null;
    }

    /**
     * <p>Creates a PeerID from a Map containing BEncoded peer id, ip and port.
     * Non-compact tracker response.
     *
     * @param m the map containing peer id and ip entries
     * @throws InvalidBEncodingException if the map entries are missing or invalid,
     *                                   including a peer id that is not the 20 bytes
     *                                   the protocol defines
     */
    public PeerID(Map<String, BEValue> m) throws InvalidBEncodingException {
        BEValue bevalue = m.get("peer id");
        if (bevalue == null) throw new InvalidBEncodingException("peer id missing");
        id = bevalue.getBytes();
        // The protocol defines a peer id as 20 bytes. Anything else can never match
        // what the peer sends in its handshake, so checking it here is what keeps a
        // malformed tracker entry from costing a full outbound connection - Peer
        // only reads this array once the socket is open and the handshake is in.
        if (id.length != 20) throw new InvalidBEncodingException("Bad peer id length " + id.length);

        bevalue = m.get("ip");
        if (bevalue == null) throw new InvalidBEncodingException("ip missing");
        address = I2PSnarkUtil.getDestinationFromBase64(bevalue.getString());
        if (address == null)
            throw new InvalidBEncodingException(
                    "Invalid destination [" + bevalue.getString() + "]");

        port = TrackerClient.PORT;
        this.destHash = address.calculateHash().getData();
        hash = calculateHash();
        util = null;
    }

    /**
     * <p>Creates a PeerID from a destHash.
     *
     * @param destHashParam the destination hash, which must be exactly 32 bytes
     * @param util for eventual destination lookup
     * @throws InvalidBEncodingException if destHashParam is not 32 bytes long
     * @since 0.8.1
     */
    public PeerID(byte[] destHashParam, I2PSnarkUtil util) throws InvalidBEncodingException {
        // id and address remain null
        port = TrackerClient.PORT;
        if (destHashParam.length != 32) throw new InvalidBEncodingException("Bad hash length");
        destHash = destHashParam;
        hash = DataHelper.hashCode(destHashParam);
        this.util = util;
    }

    /**
     * <p>Returns the peer ID bytes.
     *
     * @return the peer ID, or null if not yet set
     */
    public byte[] getID() {
        return id;
    }

    /**
     * <p>Store the peer ID bytes, for connecting out to the peer based on its dest hash.
     *
     * @param xid the peer ID bytes
     * @since 0.8.1
     */
    public void setID(byte[] xid) {
        id = xid;
    }

    /**
     * <p>The destination. If this PeerId was instantiated with a destHash, and we have not yet
     * done so, lookup the full destination, which may take up to a minute.
     *
     * @return Dest or null if unknown
     */
    public synchronized Destination getAddress() {
        // A hash-only id built without a util has no session to ask, and returning null is the
        // answer - throwing here would take down the caller's connection thread
        if (address == null && destHash != null && !triedDestLookup && util != null) {
            String b32 = Base32.encode(destHash) + ".b32.i2p";
            address = util.getDestination(b32);
            triedDestLookup = true;
        }
        return address;
    }

    /**
     * <p>Whether this id already carries a full destination, without running the deferred lookup.
     * An id built from a destination, or from an inbound socket, does; the hash-only id a compact
     * tracker answer, a PEX reply or the DHT hands us does not, and that is the one whose
     * destination may never resolve.
     *
     * @return true if {@link #getAddress()} answers without asking the router
     * @since 0.9.72+
     */
    boolean hasDestination() {
        return address != null;
    }

    /**
     * <p>Returns the port number.
     *
     * @return the TCP port this peer is reachable on
     */
    public int getPort() {
        return port;
    }

    /**
     * <p>The dest hash.
     *
     * @return the 32-byte I2P destination hash, or null
     * @since 0.8.1
     */
    public byte[] getDestHash() {
        return destHash;
    }

    /**
     * <p>True if this is a BEP 19 webseed's synthetic id rather than a peer with a
     * BitTorrent peer id. A webseed has no I2P destination - its dest hash is a
     * hash of the URL - so a caller that names the peer in a log message must not
     * render that hash as a destination link.
     *
     * @return true for a webseed's id
     * @since 0.9.72+
     */
    boolean isWebSeed() {
        return id != null && DataHelper.eq(id, 0, WebPeer.IDBytes, 0, WebPeer.IDBytes.length);
    }

    /**
     * <p>Computes the hashCode from the id bytes.
     *
     * @return the hash code computed from the id bytes
     */
    private int calculateHash() {
        return DataHelper.hashCode(destHash);
    }

    /** <p>The hash code of a PeerID is the hashcode of the desthash. */
    @Override
    public int hashCode() {
        return hash;
    }

    /**
     * <p>
     * Returns true if and only if this peerID and the given peerID have the same destination hash.
     *
     * @param pid the peer to compare destination hashes with
     * @return true if both peers hash to the same destination
     */
    public boolean sameID(PeerID pid) {
        return DataHelper.eq(destHash, pid.getDestHash());
    }

    /** <p>Two PeerIDs are equal when they have the same dest hash. */
    @Override
    public boolean equals(Object o) {
        if (o instanceof PeerID) {
            PeerID pid = (PeerID) o;

            return sameID(pid);
        } else return false;
    }

    /**
     * <p>Returns the String "id@address" where id is the first four characters of the
     * base64-encoded BEP 20 peer id and address is the first eight characters of the
     * base32 destination hash - the same eight characters the console log names this
     * peer's destination by. The id half stays base64: those first four characters are
     * the client signature other clients report, and the client-name lookup greps for
     * exactly that prefix.
     */
    @Override
    public String toString() {
        if (_toStringCache != null) return _toStringCache;
        if (isWebSeed()) {
            _toStringCache = "WebSeed@" + Base32.encode(destHash) + ".b32.i2p";
            return _toStringCache;
        }
        String dest = Base32.encode(destHash).substring(0, 8);
        if (id == null) return "unkn@" + dest;
        int nonZero = 0;
        for (int i = 0; i < id.length; i++) {
            if (id[i] != 0) {
                nonZero = i;
                break;
            }
        }
        _toStringCache =
                Base64.encode(id, nonZero, Math.min(3, id.length - nonZero)) + '@' + dest;
        return _toStringCache;
    }

    /**
     * <p>Compares port, address and id.
     *
     * @param pid the peer ID to compare to
     * @return a negative, zero, or positive integer
     */
    public int compareTo(PeerID pid) {
        int result = port - pid.port;
        if (result != 0) return result;

        result = address.hashCode() - pid.address.hashCode();
        if (result != 0) return result;

        for (int i = 0; i < id.length; i++) {
            result = id[i] - pid.id[i];
            if (result != 0) return result;
        }

        return 0;
    }

    /**
     * <p>Encode an id as a hex encoded string and remove leading zeros.
     *
     * @param bs the peer id bytes, each rendered as two hex digits
     * @return the hex digits with any leading zero bytes omitted
     */
    public static String idencode(byte[] bs) {
        boolean leadingZeros = true;

        StringBuilder sb = new StringBuilder(bs.length * 2);
        for (int i = 0; i < bs.length; i++) {
            int c = bs[i] & 0xFF;
            if (leadingZeros && c == 0) continue;
            else leadingZeros = false;

            if (c < 16) sb.append('0');
            sb.append(Integer.toHexString(c));
        }

        return sb.toString();
    }
}
