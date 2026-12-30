package org.klomp.snark.dht;

/*
 *  From zzzot, modded and relicensed to GPLv2 or later
 */

import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.SimpleDataStructure;
import net.i2p.util.RandomSource;
import org.klomp.snark.SnarkLogFormatter;

/**
 * <p>Comprehensive node information container for DHT operations.
 *
 * <p>This class encapsulates all essential information about a DHT node including its Node ID
 * (NID), destination hash, port, and optionally the full I2P destination. It serves as the primary
 * data structure stored in {@link DHTNodes} for routing table management and node discovery operations.
 *
 * <p>Data structure components:<br>
 * - NID: 20-byte node identifier used for Kademlia distance calculations<br>
 * - Hash: 32-byte destination hash for I2P routing<br>
 * - Port: 2-byte network port for DHT communication<br>
 * - Destination: Optional full I2P destination (may be added later)
 *
 * <p>The compact representation (54 bytes) is immutable and contains NID, hash, and port. This
 * compact format is used for network transmission and efficient storage. The full destination may
 * be added later when available, enabling direct communication with the node.
 *
 * <p>Design considerations:<br>
 * - DHT exchanges often use only hashes initially, with destinations added later<br>
 * - Compact format enables efficient network transmission and storage<br>
 * - Immutable core data ensures consistency in routing operations<br>
 * - Optional destination allows progressive information discovery
 */
class NodeInfo extends SimpleDataStructure {

    /** <p>The node's DHT id. */
    private final NID nID;
    /** <p>The node's router hash. */
    private final Hash hash;
    /** <p>The node's destination, resolved when needed. */
    private Destination dest;
    /** <p>The KRPC port the node listens on. */
    private final int port;

    /**
     * <p>Serialized length in bytes (NID + Hash + 2).
     */
    public static final int LENGTH = NID.HASH_LENGTH + Hash.HASH_LENGTH + 2;

    /**
     * <p>With a fake NID used for pings.
     *
     * @param dest the destination that will be resolved when the node is contacted
     * @param port the DHT query port, or 0 if unknown
     */
    public NodeInfo(Destination dest, int port) {
        super();
        this.nID = KRPC.FAKE_NID;
        this.dest = dest;
        this.hash = dest.calculateHash();
        this.port = port;
        initialize();
    }

    /**
     * <p>Use this if we have the full destination.
     *
     * @param nID the node identifier
     * @param dest the full I2P destination
     * @param port the DHT query port
     * @throws IllegalArgumentException if the NID does not match the destination hash
     */
    public NodeInfo(NID nID, Destination dest, int port) {
        super();
        this.nID = nID;
        this.dest = dest;
        this.hash = dest.calculateHash();
        this.port = port;
        initialize();
        verify();
    }

    /**
     * <p>No Destination yet available.
     *
     * @param nID the node identifier
     * @param hash the destination hash
     * @param port the DHT query port
     * @throws IllegalArgumentException if the NID does not match the hash or port is invalid
     */
    public NodeInfo(NID nID, Hash hash, int port) {
        super();
        this.nID = nID;
        this.hash = hash;
        this.port = port;
        initialize();
        verify();
    }

    /**
     * <p>No Destination yet available. Creates from compact node info.
     *
     * @param compactInfo 20 byte node ID, 32 byte destHash, 2 byte port
     * @param offset starting at this offset in compactInfo
     * @throws IllegalArgumentException if port is invalid
     * @throws ArrayIndexOutOfBoundsException if compactInfo is too short
     */
    public NodeInfo(byte[] compactInfo, int offset) {
        super();
        byte[] d = new byte[LENGTH];
        System.arraycopy(compactInfo, offset, d, 0, LENGTH);
        setData(d);
        byte[] ndata = new byte[NID.HASH_LENGTH];
        System.arraycopy(d, 0, ndata, 0, NID.HASH_LENGTH);
        this.nID = new NID(ndata);
        this.hash = Hash.create(d, NID.HASH_LENGTH);
        this.port = (int) DataHelper.fromLong(d, NID.HASH_LENGTH + Hash.HASH_LENGTH, 2);
        if (port <= 0 || port >= 65535) throw new IllegalArgumentException("Bad port");
        verify();
    }

    /**
     * <p>
     * Create from persistent storage string. Format: NID:Hash:Destination:port. First 3 in base 64;
     * Destination may be empty string.
     *
     * @param s the persistent storage string
     * @throws DataFormatException if the string format is invalid
     * @throws IllegalArgumentException if the NID does not match the hash
     */
    public NodeInfo(String s) throws DataFormatException {
        super();
        String[] parts = DataHelper.split(s, ":", 4);
        if (parts.length != 4) throw new DataFormatException("Bad format");
        byte[] nid = Base64.decode(parts[0]);
        if (nid == null || nid.length != NID.HASH_LENGTH) throw new DataFormatException("Bad NID");
        nID = new NID(nid);
        byte[] h = Base64.decode(parts[1]);
        if (h == null || h.length != Hash.HASH_LENGTH) throw new DataFormatException("Bad hash");
        hash = Hash.create(h);
        if (!parts[2].isEmpty()) dest = new Destination(parts[2]);
        try {
            port = Integer.parseInt(parts[3]);
        } catch (NumberFormatException nfe) {
            throw new DataFormatException("Bad port", nfe);
        }
        initialize();
    }

    /**
     * <p>Creates 54-byte compact info from the current fields.
     *
     * @throws IllegalArgumentException if port is invalid
     */
    private void initialize() {
        if (port <= 0 || port >= 65535) throw new IllegalArgumentException("Bad port");
        byte[] compactInfo = new byte[LENGTH];
        System.arraycopy(nID.getData(), 0, compactInfo, 0, NID.HASH_LENGTH);
        System.arraycopy(hash.getData(), 0, compactInfo, NID.HASH_LENGTH, Hash.HASH_LENGTH);
        DataHelper.toLong(compactInfo, NID.HASH_LENGTH + Hash.HASH_LENGTH, 2, port);
        setData(compactInfo);
    }

    /**
     * <p>
     * Generate a secure NID that matches the Hash and port. Rules: First 4 bytes must match Hash.
     * Next 2 bytes must match Hash ^ port. Remaining bytes may be random.
     *
     * @param h the destination hash
     * @param p the port number
     * @param random the source filling the bytes that follow the hash and port
     * @return the generated NID
     */
    public static NID generateNID(Hash h, int p, RandomSource random) {
        byte[] n = new byte[NID.HASH_LENGTH];
        System.arraycopy(h.getData(), 0, n, 0, 6);
        n[4] ^= (byte) (p >> 8);
        n[5] ^= (byte) p;
        random.nextBytes(n, 6, NID.HASH_LENGTH - 6);
        return new NID(n);
    }

    /**
     * <p>Whether a node id is the one {@link #generateNID(Hash, int, RandomSource)} would
     * have made for a destination hash and a port: the first four bytes equal to the
     * hash, the next two equal to the hash XOR the port. {@link #verify()} asks the same
     * question and throws; a caller deciding what to do with a node id a peer named
     * itself with asks it here instead, so the answer is a decision and not an
     * exception through the receive path.
     *
     * @param nid the node id to test
     * @param h the destination hash the id is meant to name
     * @param p the port the id is meant to name
     * @return true if the id belongs to that hash and port
     * @since 0.9.72+
     */
    static boolean nidMatches(NID nid, Hash h, int p) {
        if (!KRPC.SECURE_NID) return true;
        byte[] nb = nid.getData();
        byte[] hb = h.getData();
        return DataHelper.eq(nb, 0, hb, 0, 4)
                && ((nb[4] ^ (p >> 8)) & 0xff) == (hb[4] & 0xff)
                && ((nb[5] ^ p) & 0xff) == (hb[5] & 0xff);
    }

    /**
     * <p>The port a node id claims, decoded from the two bytes {@link #generateNID} XORs it
     * into. Where an id matches a hash but not the port the query arrived from, this is
     * the port the peer computed its id from, and the only half of the answer a reader
     * can act on.
     *
     * @param nid the node id to read
     * @param h the destination hash the id is meant to name
     * @return the port the id encodes, 0-65535
     * @since 0.9.72+
     */
    static int nidPort(NID nid, Hash h) {
        byte[] nb = nid.getData();
        byte[] hb = h.getData();
        return ((nb[4] ^ hb[4]) & 0xff) << 8 | (nb[5] ^ hb[5]) & 0xff;
    }

    /**
     * <p>
     * Verify the NID matches the Hash. See {@link #generateNID(Hash, int, RandomSource)} for requirements.
     *
     * @throws IllegalArgumentException if the NID does not match the hash, per generateNID()
     */
    private void verify() {
        if (!nidMatches(nID, hash, port))
            throw new IllegalArgumentException("NID/Hash mismatch");
    }

    public int length() {
        return LENGTH;
    }

    /**
     * <p>The node ID.
     *
     * @return the n i d
     */
    public NID getNID() {
        return this.nID;
    }

    /**
     * <p>The destination, may be null if we don't have it.
     *
     * @return may be null if we don't have it
     */
    public Destination getDestination() {
        return this.dest;
    }

    /**
     * <p>The hash.
     *
     * @return the hash this node is identified by
     */
    public Hash getHash() {
        return this.hash;
    }

    /**
     * <p>Calculate the hash.
     */
    @Override
    public Hash calculateHash() {
        return this.hash;
    }

    /**
     * <p>This can come in later but the hash must match.
     *
     * @param dest the destination to attach, which must hash to the current hash
     * @throws IllegalArgumentException if hash of dest doesn't match previous hash
     */
    public void setDestination(Destination dest) throws IllegalArgumentException {
        if (this.dest != null) return;
        Hash calculated = dest.calculateHash();
        if (!calculated.equals(this.hash))
            throw new IllegalArgumentException(
                    destinationMismatchMessage(String.valueOf(nID), hash, calculated));
        this.dest = dest;
    }

    /**
     * <p>The message for a destination that does not hash to the node it was sent with.
     * <p>Both hashes are the eight-character base32 form. The full base64 form is 52
     * characters each, and this message rides on a log row as an {@code Error:} segment, so
     * the two of them plus the node id put the row at 155 characters - past the log page -
     * while a reader comparing two hashes only needs enough characters to see that they
     * differ. The node id stays whole: it is what the reader greps the peer by.
     *
     * @param nid the node id as it was received, the identifier the row is searched by
     * @param expected the hash the node id names, from the entry we were sent
     * @param calculated the hash of the destination that arrived, never null
     * @return the message, on one line, short enough to ride as an error segment
     * @since 0.9.72+
     */
    static String destinationMismatchMessage(String nid, Hash expected, Hash calculated) {
        return "Node " + nid + " is " + expected.toShortBase32() +
               " but its destination hashes to " + calculated.toShortBase32();
    }


    /**
     * <p>The port.
     *
     * @return the UDP port this node was last heard from on
     */
    public int getPort() {
        return this.port;
    }

    /**
     * <p>When this node was last successfully heard from, taken from the node ID.
     *
     * @return the timestamp in milliseconds since epoch, or 0 if never seen
     */
    public long lastSeen() {
        return nID.lastSeen();
    }

    /**
     * <p>Whether hash code is present.
     *
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        return super.hashCode() ^ nID.hashCode() ^ port;
    }

    /**
     * <p>Whether this node equals the other.
     */
    @Override
    public boolean equals(Object o) {
        try {
            NodeInfo ni = (NodeInfo) o;
            // assume dest matches, ignore it
            return this.hash.equals(ni.hash) && nID.equals(ni.nID) && port == ni.port;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * <p>String form of the node: its short id. The port is left off - a node id is what
     * identifies a node in a log, and the same node is named by the same eight characters
     * whether it is reached on its query port or its reply port. Whether the destination is
     * known is deliberately not part of this either - every message that names a node would
     * inherit the aside, and it reads as a second parenthetical next to the one the
     * message itself needs. The sites where a missing destination is the reason
     * something happened say so in their own words.
     *
     * @return the eight base32 characters of the node id, as {@code xxxxxxxx}
     */
    @Override
    public String toString() {
        return SnarkLogFormatter.node(nID);
    }

    /**
     * <p>To persistent storage string. Format: NID:Hash:Destination:port First 3 in base 64;
     * Destination may be empty string.
     *
     * @return the colon-separated persistence form, with an empty destination
     * field when the full destination is not yet known
     */
    public String toPersistentString() {
        StringBuilder buf = new StringBuilder(650);
        buf.append(nID.toBase64()).append(':');
        buf.append(hash.toBase64()).append(':');
        if (dest != null) buf.append(dest.toBase64());
        buf.append(':').append(port);
        return buf.toString();
    }
}
