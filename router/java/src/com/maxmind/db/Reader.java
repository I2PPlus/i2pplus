package com.maxmind.db;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <p>Instances of this class provide a reader for the MaxMind DB format. IP
 * addresses can be looked up using the <code>get</code> method.
 */
public final class Reader implements Closeable {
    /** <p>Size of the separator before the data section, in bytes. */
    private static final int DATA_SECTION_SEPARATOR_SIZE = 16;
    /** <p>Marker preceding the database metadata. */
    private static final byte[] METADATA_START_MARKER = {(byte) 0xAB,
            (byte) 0xCD, (byte) 0xEF, 'M', 'a', 'x', 'M', 'i', 'n', 'd', '.',
            'c', 'o', 'm'};

    /** <p>Index of the IPv4 subtree's start node. */
    private final int ipV4Start;
    /** <p>Metadata read from the database. */
    private final Metadata metadata;
    /** <p>Holder for the database data, for reloads. */
    private final AtomicReference<BufferHolder> bufferHolderReference;
    /** <p>Cache of the tree nodes read. */
    private final NodeCache cache;

    /**
     * <p>The file mode to use when opening a MaxMind DB.
     */
    public enum FileMode {
        /**
         * <p>The default file mode. This maps the database to virtual memory. This
         * often provides similar performance to loading the database into real
         * memory without the overhead.
         */
        MEMORY_MAPPED,
        /**
         * <p>Loads the database into memory when the reader is constructed.
         */
        MEMORY
    }

    /**
     * <p>Constructs a Reader for the MaxMind DB format, with no caching. The file
     * passed to it must be a valid MaxMind DB file such as a GeoIP2 database
     * file.
     *
     * @param database the MaxMind DB file to use.
     * @throws IOException if there is an error opening or reading from the file.
     */
    public Reader(File database) throws IOException {
        this(database, NoCache.getInstance());
    }

    /**
     * <p>Constructs a Reader for the MaxMind DB format, with the specified backing
     * cache. The file passed to it must be a valid MaxMind DB file such as a
     * GeoIP2 database file.
     *
     * @param database the MaxMind DB file to use.
     * @param cache backing cache instance
     * @throws IOException if there is an error opening or reading from the file.
     */
    public Reader(File database, NodeCache cache) throws IOException {
        this(database, FileMode.MEMORY_MAPPED, cache);
    }

    /**
     * <p>Constructs a Reader with no caching, as if in mode
     * {@link FileMode#MEMORY}, without using a <code>File</code> instance.
     *
     * @param source the InputStream that contains the MaxMind DB file.
     * @throws IOException if there is an error reading from the Stream.
     */
    public Reader(InputStream source) throws IOException {
        this(source, NoCache.getInstance());
    }

    /**
     * <p>Constructs a Reader with the specified backing cache, as if in mode
     * {@link FileMode#MEMORY}, without using a <code>File</code> instance.
     *
     * @param source the InputStream that contains the MaxMind DB file.
     * @param cache backing cache instance
     * @throws IOException if there is an error reading from the Stream.
     */
    public Reader(InputStream source, NodeCache cache) throws IOException {
        this(new BufferHolder(source), "<InputStream>", cache);
    }

    /**
     * <p>Constructs a Reader for the MaxMind DB format, with no caching. The file
     * passed to it must be a valid MaxMind DB file such as a GeoIP2 database
     * file.
     *
     * @param database the MaxMind DB file to use.
     * @param fileMode the mode to open the file with.
     * @throws IOException if there is an error opening or reading from the file.
     */
    public Reader(File database, FileMode fileMode) throws IOException {
        this(database, fileMode, NoCache.getInstance());
    }

    /**
     * <p>Constructs a Reader for the MaxMind DB format, with the specified backing
     * cache. The file passed to it must be a valid MaxMind DB file such as a
     * GeoIP2 database file.
     *
     * @param database the MaxMind DB file to use.
     * @param fileMode the mode to open the file with.
     * @param cache backing cache instance
     * @throws IOException if there is an error opening or reading from the file.
     */
    public Reader(File database, FileMode fileMode, NodeCache cache) throws IOException {
        this(new BufferHolder(database, fileMode), database.getName(), cache);
    }

    /**
     * <p>Opens a reader on an already loaded database.
     *
     * @param bufferHolder the holder for the database data
     * @param name the database name for the error messages
     * @param cache the node cache to use
     * @throws IOException if the metadata cannot be read
     */
    private Reader(BufferHolder bufferHolder, String name, NodeCache cache) throws IOException {
        this.bufferHolderReference = new AtomicReference<>(
                bufferHolder);

        if (cache == null) {
            throw new NullPointerException("Cache cannot be null");
        }
        this.cache = cache;

        ByteBuffer buffer = bufferHolder.get();
        int start = this.findMetadataStart(buffer, name);

        Decoder metadataDecoder = new Decoder(this.cache, buffer, start);
        this.metadata = new Metadata((Map) metadataDecoder.decode(start));

        this.ipV4Start = this.findIpV4StartNode(buffer);
    }

    /**
     * <p>Looks up the <code>address</code> in the MaxMind DB.
     *
     * @param ipAddress the IP address to look up.
     * @return the record for the IP address.
     * @throws IOException if a file I/O error occurs.
     */
    public Object get(InetAddress ipAddress) throws IOException {
        ByteBuffer buffer = this.getBufferHolder().get();
        int pointer = this.findAddressInTree(buffer, ipAddress);
        if (pointer == 0) {
            return null;
        }
        return this.resolveDataPointer(buffer, pointer);
    }

    /**
     * <p>I2P -
     * Write all IPv4 address ranges for the given country to out.
     *
     * @param country the ISO 3166-1 alpha-2 code, upper case
     * @param out caller must close
     * @throws IOException if the database cannot be read or the output cannot be written
     * @since 0.9.48
     */
    public void countryToIP(String country, Writer out) throws IOException {
        Walker walker = new Walker(country, out);
        walker.walk();
    }

    /**
     * <p>Walks the search tree writing the IPv4 ranges of one country.
     *
     * @since 0.9.48
     */
    private class Walker {
        /** <p>The country code being walked. */
        private final String _country;
        /** <p>Where the walk writes its output. */
        private final Writer _out;
        /** <p>Number of nodes in the search tree. */
        private final int _nodeCount;
        /** <p>Buffer holding the database data. */
        private final ByteBuffer _buffer;
        /** <p>Node numbers already reported as not found. */
        private final Set<Integer> _negativeCache;
        /** <p>Record number of the country being walked, -1 until found. */
        private int _countryRecord = -1;

        /**
         * <p>Write all IPv4 address ranges for the given country to out.
         *
         * @param country the ISO 3166-1 alpha-2 code, upper case
         * @param out where the ranges are written, in CIDR form
         * @throws IOException declared by the signature, not thrown here
         */
        public Walker(String country, Writer out) throws IOException {
            _country = country;
            _out = out;
            _nodeCount = metadata.getNodeCount();
            _buffer = getBufferHolder().get();
            _negativeCache = new HashSet<>(256);
        }

        /**
         * <p>Writes the IPv4 ranges of the country, call once only.
         *
         * @throws IOException if the output write fails
         */
        public void walk() throws IOException {
            _out.write("# IPs for country " + _country + " from GeoIP2 database\n");
            int record = startNode(32);
            walk(record, 0, 0);
            // TODO if supported in blocklist
        }

        /**
         * <p>Recursive, depth first
         * @param record the node number being visited
         * @param ip the IPv4 prefix walked so far, packed into the high bits of an int
         * @param depth the number of address bits already walked
         * @throws IOException if the output write fails
         */
        private void walk(int record, int ip, int depth) throws IOException {
            if (record == _nodeCount) {
                return;
            }
            if (record > _nodeCount) {
                boolean found;
                if (_countryRecord < 0) {
                    // Without a negative cache, perversely, the rarest
                    // countries take the longest, because it takes longer to
                    // find the right record and set _countryRecord.
                    // The negative cache speeds up the search for an unknown country by 25x.
                    // If we could find the country record in advance that would
                    // be even better, but there's no way to do that other than
                    // "priming" it with a known IP.
                    if (_negativeCache.contains(Integer.valueOf(record)))
                        return;
                    // This is the slow part
                    // we only need to read and parse the country record once
                    // wouldn't work on a city database?
                    Object o = resolveDataPointer(_buffer, record);
                    if (!(o instanceof Map))
                        return;
                    Map m = (Map) o;
                    o = m.get("country");
                    if (!(o instanceof Map))
                        return;
                    m = (Map) o;
                    o = m.get("iso_code");
                    found = _country.equals(o);
                    if (found) {
                        _countryRecord = record;
                        _negativeCache.clear();
                    } else {
                        if (_negativeCache.size() < 10000)  // don't blow up on city database?
                            _negativeCache.add(Integer.valueOf(record));
                    }
                } else {
                    found = record == _countryRecord;
                }
                if (found) {
                    String sip;
                    sip = ((ip >> 24) & 0xff) + "." +
                          ((ip >> 16) & 0xff) + '.' +
                          ((ip >> 8) & 0xff) + '.' +
                          (ip & 0xff);
                    _out.write(sip);
                    if (depth < 32) {
                        _out.write('/');
                        _out.write(Integer.toString(depth));
                    }
                    _out.write('\n');
                }
                return;
            }
            if (depth >= 32)
                return;
            walk(readNode(_buffer, record, 0), ip, depth + 1);
            ip |= 1 << (31 - depth);
            walk(readNode(_buffer, record, 1), ip, depth + 1);
        }
    }

    /**
     * <p>Returns the holder for the database data.
     *
     * @return the current holder
     * @throws ClosedDatabaseException if the database is closed
     */
    private BufferHolder getBufferHolder() throws ClosedDatabaseException {
        BufferHolder bufferHolder = this.bufferHolderReference.get();
        if (bufferHolder == null) {
            throw new ClosedDatabaseException();
        }
        return bufferHolder;
    }

    /**
     * <p>Finds the node or data pointer for an address.
     *
     * @param buffer the buffer holding the database data
     * @param address the address to locate
     * @return the record number, or -1 if not found
     * @throws InvalidDatabaseException if the tree is corrupt
     */
    private int findAddressInTree(ByteBuffer buffer, InetAddress address)
            throws InvalidDatabaseException {
        byte[] rawAddress = address.getAddress();

        int bitLength = rawAddress.length * 8;
        int record = this.startNode(bitLength);

        for (int i = 0; i < bitLength; i++) {
            if (record >= this.metadata.getNodeCount()) {
                break;
            }
            int b = 0xFF & rawAddress[i / 8];
            int bit = 1 & (b >> 7 - (i % 8));
            record = this.readNode(buffer, record, bit);
        }
        if (record == this.metadata.getNodeCount()) {
            // record is empty
            return 0;
        } else if (record > this.metadata.getNodeCount()) {
            // record is a data pointer
            return record;
        }
        throw new InvalidDatabaseException("Something bad happened");
    }

    /**
     * <p>Returns the first node to search for an address family.
     *
     * @param bitLength the address family size, in bits
     * @return the start node number
     */
    private int startNode(int bitLength) {
        // Check if we are looking up an IPv4 address in an IPv6 tree. If this
        // is the case, we can skip over the first 96 nodes.
        if (this.metadata.getIpVersion() == 6 && bitLength == 32) {
            return this.ipV4Start;
        }
        // The first node of the tree is always node 0, at the beginning of the
        // value
        return 0;
    }

    /**
     * <p>Finds the start node of the IPv4 subtree.
     *
     * @param buffer the buffer holding the database data
     * @return the start node number, 0 if the tree is smaller
     * @throws InvalidDatabaseException if the tree is corrupt
     */
    private int findIpV4StartNode(ByteBuffer buffer)
            throws InvalidDatabaseException {
        if (this.metadata.getIpVersion() == 4) {
            return 0;
        }

        int node = 0;
        for (int i = 0; i < 96 && node < this.metadata.getNodeCount(); i++) {
            node = this.readNode(buffer, node, 0);
        }
        return node;
    }

    /**
     * <p>Reads one node from the tree.
     *
     * @param buffer the buffer holding the database data
     * @param nodeNumber the node to read
     * @param index the index of the node's data
     * @return the node value
     * @throws InvalidDatabaseException if the tree is corrupt
     */
    private int readNode(ByteBuffer buffer, int nodeNumber, int index)
            throws InvalidDatabaseException {
        int baseOffset = nodeNumber * this.metadata.getNodeByteSize();

        switch (this.metadata.getRecordSize()) {
            case 24:
                buffer.position(baseOffset + index * 3);
                return Decoder.decodeInteger(buffer, 0, 3);
            case 28:
                int middle = buffer.get(baseOffset + 3);

                if (index == 0) {
                    middle = (0xF0 & middle) >>> 4;
                } else {
                    middle = 0x0F & middle;
                }
                buffer.position(baseOffset + index * 4);
                return Decoder.decodeInteger(buffer, middle, 3);
            case 32:
                buffer.position(baseOffset + index * 4);
                return Decoder.decodeInteger(buffer, 0, 4);
            default:
                throw new InvalidDatabaseException("Unknown record size: "
                        + this.metadata.getRecordSize());
        }
    }

    /**
     * <p>Resolves a data pointer to its value.
     *
     * @param buffer the buffer holding the database data
     * @param pointer the pointer to resolve
     * @return the decoded value
     * @throws IOException if the data cannot be read
     */
    private Object resolveDataPointer(ByteBuffer buffer, int pointer)
            throws IOException {
        int resolved = (pointer - this.metadata.getNodeCount())
                + this.metadata.getSearchTreeSize();

        if (resolved >= buffer.capacity()) {
            throw new InvalidDatabaseException(
                    "The MaxMind DB file's search tree is corrupt: "
                            + "contains pointer larger than the database.");
        }

        // We only want the data from the decoder, not the offset where it was
        // found.
        Decoder decoder = new Decoder(this.cache, buffer,
                this.metadata.getSearchTreeSize() + DATA_SECTION_SEPARATOR_SIZE);
        return decoder.decode(resolved);
    }

    /**
     * <p>Finds the start of the database metadata in the buffer.
     *
     * @param buffer the buffer holding the database data
     * @param databaseName the database name for the error message
     * @return the metadata offset
     * @throws InvalidDatabaseException if the marker is missing
     */
    private int findMetadataStart(ByteBuffer buffer, String databaseName)
            throws InvalidDatabaseException {
        int fileSize = buffer.capacity();

        FILE:
        for (int i = 0; i < fileSize - METADATA_START_MARKER.length + 1; i++) {
            for (int j = 0; j < METADATA_START_MARKER.length; j++) {
                byte b = buffer.get(fileSize - i - j - 1);
                if (b != METADATA_START_MARKER[METADATA_START_MARKER.length - j
                        - 1]) {
                    continue FILE;
                }
            }
            return fileSize - i;
        }
        throw new InvalidDatabaseException(
                "Could not find a MaxMind DB metadata marker in this file ("
                        + databaseName + "). Is this a valid MaxMind DB file?");
    }

    /**
     * <p>Returns the metadata for the MaxMind DB file.
     *
     * @return the metadata for the MaxMind DB file.
     */
    public Metadata getMetadata() {
        return this.metadata;
    }

    /**
     * <p>
     * Closes the database.
     * </p>
     * <p>
     * If you are using <code>FileMode.MEMORY_MAPPED</code>, this will
     * <em>not</em> unmap the underlying file due to a limitation in Java's
     * <code>MappedByteBuffer</code>. It will however set the reference to
     * the buffer to <code>null</code>, allowing the garbage collector to
     * collect it.
     * </p>
     *
     * @throws IOException if an I/O error occurs.
     */
    @Override
    public void close() throws IOException {
        this.bufferHolderReference.set(null);
    }
}
