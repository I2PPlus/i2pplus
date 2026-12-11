package com.maxmind.db;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>Decoder for MaxMind DB data.
 * <p>
 * This class CANNOT be shared between threads
 * </p>
 */
final class Decoder {

    /** <p>Charset the database strings are decoded with. */
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    /** <p>Value offsets added for each pointer size. */
    private static final int[] POINTER_VALUE_OFFSETS = { 0, 0, 1 << 11, (1 << 19) + ((1) << 11), 0 };

    /**
     * <p>Set by the unit tests to exercise pointer decoding; false in normal use.
     * Not settable through a constructor.
     */
    boolean POINTER_TEST_HACK = false;

    /** <p>Cache of the tree nodes read. */
    private final NodeCache cache;

    /** <p>Offset of the data section start. */
    private final long pointerBase;

    /** <p>Decoder for the database strings. */
    private final CharsetDecoder utfDecoder = UTF_8.newDecoder();

    /** <p>Buffer holding the database data. */
    private final ByteBuffer buffer;

    /**
     * <p>Enumeration of data types supported in MaxMind DB format.
     */
    static enum Type {
        /** <p>Extended type */
        EXTENDED,
        /** <p>Pointer type */
        POINTER,
        /** <p>UTF-8 string type */
        UTF8_STRING,
        /** <p>Double type */
        DOUBLE,
        /** <p>Bytes type */
        BYTES,
        /** <p>Unsigned 16-bit integer */
        UINT16,
        /** <p>Unsigned 32-bit integer */
        UINT32,
        /** <p>Map type */
        MAP,
        /** <p>Signed 32-bit integer */
        INT32,
        /** <p>Unsigned 64-bit integer */
        UINT64,
        /** <p>Unsigned 128-bit integer */
        UINT128,
        /** <p>Array type */
        ARRAY,
        /** <p>Container type */
        CONTAINER,
        /** <p>End marker */
        END_MARKER,
        /** <p>Boolean type */
        BOOLEAN,
        /** <p>Float type */
        FLOAT;

        /**
         * <p>Cached copy of Type.values(), to avoid the array clone on every lookup.
         * Worth about 5000 requests per second on the original author's machine.
         */
        final static Type[] values = Type.values();

        /**
         * <p>Return the data type stored at an index in this enum's declaration order.
         *
         * @param i the zero-based index into the Type values array
         * @return the Type constant at that index
         */
        public static Type get(int i) {
            return Type.values[i];
        }

        /**
         * <p>Returns the type described by a control byte.
         *
         * @param b the control byte to interpret
         * @return the type and its payload size
         */
        private static Type get(byte b) {
            // bytes are signed, but we want to treat them as unsigned here
            return Type.get(b & 0xFF);
        }

        /**
         * <p>Determine the data type encoded in the leading bits of a control byte.
         *
         * @param b the control byte, whose top 3 bits encode the data type
         * @return the type encoded in the top 3 bits of b
         */
        public static Type fromControlByte(int b) {
            // The type is encoded in the first 3 bits of the byte.
            return Type.get((byte) ((0xFF & b) >>> 5));
        }
    }

    /**
     * <p>Construct a decoder over the data section of a MaxMind DB file.
     *
     * @param cache the node cache that pointer indirections resolve through
     * @param buffer the database data section, positioned by the caller
     * @param pointerBase the base offset that stored pointer values are relative to
     */
    Decoder(NodeCache cache, ByteBuffer buffer, long pointerBase) {
        this.cache = cache;
        this.pointerBase = pointerBase;
        this.buffer = buffer;
    }

    /** <p>Loader supplying the nodes to be cached. */
    private final NodeCache.Loader cacheLoader = new NodeCache.Loader() {
        /**
         * <p>Decode the value stored at an offset in the data section.
         */
        @Override
        public Object load(int key) throws IOException {
            return decode(key);
        }
    };

    /**
     * <p>Decode the value stored at an offset in the data section.
     *
     * @param offset the position in the data section to decode from
     * @return the decoded value, of the type named by the control byte at that position
     * @throws IOException if the offset is past the end of the data section, or the data at it is corrupt
     */
    Object decode(int offset) throws IOException {
        if (offset >= this.buffer.capacity()) {
            throw new InvalidDatabaseException(
                    "The MaxMind DB file's data section contains bad data: "
                            + "pointer larger than the database.");
        }

        this.buffer.position(offset);
        return decode();
    }

    /**
     * <p>Decode the value stored at the buffer's current position.
     *
     * @return the decoded value, of the type named by the control byte at the current position
     * @throws IOException if the data at the current position is corrupt
     */
    Object decode() throws IOException {
        int ctrlByte = 0xFF & this.buffer.get();

        Type type = Type.fromControlByte(ctrlByte);

        // Pointers are a special case, we don't read the next 'size' bytes, we
        // use the size to determine the length of the pointer and then follow
        // it.
        if (type.equals(Type.POINTER)) {
            int pointerSize = ((ctrlByte >>> 3) & 0x3) + 1;
            int base = pointerSize == 4 ? (byte) 0 : (byte) (ctrlByte & 0x7);
            int packed = this.decodeInteger(base, pointerSize);
            long pointer = packed + this.pointerBase + POINTER_VALUE_OFFSETS[pointerSize];

            // for unit testing
            if (this.POINTER_TEST_HACK) {
                return Long.valueOf(pointer);
            }

            int targetOffset = (int) pointer;
            int position = buffer.position();
            Object node = cache.get(targetOffset, cacheLoader);
            buffer.position(position);
            return node;
        }

        if (type.equals(Type.EXTENDED)) {
            int nextByte = this.buffer.get();

            int typeNum = nextByte + 7;

            if (typeNum < 8) {
                throw new InvalidDatabaseException(
                        "Something went horribly wrong in the decoder. An extended type "
                                + "resolved to a type number < 8 (" + typeNum
                                + ")");
            }

            type = Type.get(typeNum);
        }

        int size = ctrlByte & 0x1f;
        if (size >= 29) {
            int bytesToRead = size - 28;
            int i = this.decodeInteger(bytesToRead);
            switch (size) {
            case 29:
                size = 29 + i;
                break;
            case 30:
                size = 285 + i;
                break;
            default:
                size = 65821 + (i & (0x0FFFFFFF >>> 32 - 8 * bytesToRead));
            }
        }

        return this.decodeByType(type, size);
    }

    /**
     * <p>Decodes one value of the given type.
     *
     * @param type the type of the value
     * @param size the payload size from the control byte
     * @return the decoded value
     * @throws IOException if the data cannot be read
     */
    private Object decodeByType(Type type, int size)
            throws IOException {
        switch (type) {
            case MAP:
                return this.decodeMap(size);
            case ARRAY:
                return this.decodeArray(size);
            case BOOLEAN:
                return Decoder.decodeBoolean(size);
            case UTF8_STRING:
                return this.decodeString(size);
            case DOUBLE:
                return this.decodeDouble(size);
            case FLOAT:
                return this.decodeFloat(size);
            case BYTES:
                return this.getByteArray(size);
            case UINT16:
                return this.decodeUint16(size);
            case UINT32:
                return this.decodeUint32(size);
            case INT32:
                return this.decodeInt32(size);
            case UINT64:
                return this.decodeBigInteger(size);
            case UINT128:
                return this.decodeBigInteger(size);
            default:
                throw new InvalidDatabaseException(
                        "Unknown or unexpected type: " + type.name());
        }
    }

    /**
     * <p>Decodes a string value.
     *
     * @param size the number of bytes to read
     * @return the decoded text
     * @throws CharacterCodingException if the bytes are not valid UTF-8
     */
    private String decodeString(int size) throws CharacterCodingException {
        int oldLimit = buffer.limit();
        buffer.limit(buffer.position() + size);
        String s = utfDecoder.decode(buffer).toString();
        buffer.limit(oldLimit);
        return s;
    }

    /**
     * <p>Decodes a 16-bit unsigned integer.
     *
     * @param size the number of bytes to read
     * @return the value, 0 to 65535
     */
    private Integer decodeUint16(int size) {
        return Integer.valueOf(this.decodeInteger(size));
    }

    /**
     * <p>Decodes a 32-bit signed integer.
     *
     * @param size the number of bytes to read
     * @return the value, signed 32-bit
     */
    private Integer decodeInt32(int size) {
        return Integer.valueOf(this.decodeInteger(size));
    }

    /**
     * <p>Decodes a 64-bit signed integer.
     *
     * @param size the number of bytes to read
     * @return the value, signed 64-bit
     */
    private long decodeLong(int size) {
        long integer = 0;
        for (int i = 0; i < size; i++) {
            integer = (integer << 8) | (this.buffer.get() & 0xFF);
        }
        return integer;
    }

    /**
     * <p>Decodes a 32-bit unsigned integer.
     *
     * @param size the number of bytes to read
     * @return the value, 0 to 2^32-1
     */
    private Long decodeUint32(int size) {
        return Long.valueOf(this.decodeLong(size));
    }

    /**
     * <p>Decodes an integer at the current position.
     *
     * @param size the number of bytes to read
     * @return the value read
     */
    private int decodeInteger(int size) {
        return this.decodeInteger(0, size);
    }

    /**
     * <p>Decodes an integer from a buffer position.
     *
     * @param base the buffer position to read from
     * @param size the number of bytes to read
     * @return the value read
     */
    private int decodeInteger(int base, int size) {
        return Decoder.decodeInteger(this.buffer, base, size);
    }

    /**
     * <p>Assemble a big-endian integer from size bytes of the buffer.
     *
     * @param buffer the buffer the bytes are read from, left advanced past them
     * @param base the starting value that the bytes are shifted in on top of
     * @param size the number of bytes to read
     * @return the assembled integer
     */
    static int decodeInteger(ByteBuffer buffer, int base, int size) {
        int integer = base;
        for (int i = 0; i < size; i++) {
            integer = (integer << 8) | (buffer.get() & 0xFF);
        }
        return integer;
    }

    /**
     * <p>Decodes an arbitrary precision integer.
     *
     * @param size the number of bytes to read
     * @return the value, always positive
     */
    private BigInteger decodeBigInteger(int size) {
        byte[] bytes = this.getByteArray(size);
        return new BigInteger(1, bytes);
    }

    /**
     * <p>Decodes a double value.
     *
     * @param size the number of bytes, must be 8
     * @return the number read
     * @throws InvalidDatabaseException if the size is not 8
     */
    private Double decodeDouble(int size) throws InvalidDatabaseException {
        if (size != 8) {
            throw new InvalidDatabaseException(
                    "The MaxMind DB file's data section contains bad data: "
                            + "invalid size of double.");
        }
        return Double.valueOf(this.buffer.getDouble());
    }

    /**
     * <p>Decodes a float value.
     *
     * @param size the number of bytes, must be 4
     * @return the number read
     * @throws InvalidDatabaseException if the size is not 4
     */
    private Float decodeFloat(int size) throws InvalidDatabaseException {
        if (size != 4) {
            throw new InvalidDatabaseException(
                    "The MaxMind DB file's data section contains bad data: "
                            + "invalid size of float.");
        }
        return Float.valueOf(this.buffer.getFloat());
    }

    /**
     * <p>Decodes a boolean value.
     *
     * @param size the payload size, 0 for false or 1 for true
     * @return the flag read
     * @throws InvalidDatabaseException if the size is neither 0 nor 1
     */
    private static Boolean decodeBoolean(int size)
            throws InvalidDatabaseException {
        switch (size) {
            case 0:
                return Boolean.FALSE;
            case 1:
                return Boolean.TRUE;
            default:
                throw new InvalidDatabaseException(
                        "The MaxMind DB file's data section contains bad data: "
                                + "invalid size of boolean.");
        }
    }

    /**
     * <p>Decode an array of size entries from the data section.
     *
     * @param size the number of entries to decode
     * @return modifiable, don't modify it
     * @throws IOException if the data section is truncated or invalid
     */
    private List<Object> decodeArray(int size) throws IOException {

        List<Object> array = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            Object r = this.decode();
            array.add(r);
        }

        return array;
    }

    /**
     * <p>Decode a map with size key-value entries from the data section.
     *
     * @param size the number of entries to decode
     * @return modifiable, don't modify it
     * @throws IOException if the data section is truncated or invalid
     */
    private Map<String, Object> decodeMap(int size) throws IOException {
        int capacity = (int) (size / 0.75F + 1.0F);
        Map<String, Object> map = new HashMap<>(capacity);

        for (int i = 0; i < size; i++) {
            String key = (String) this.decode();
            Object value = this.decode();
            map.put(key, value);
        }

        return map;
    }

    /**
     * <p>Reads bytes from the current position.
     *
     * @param length the number of bytes to read
     * @return the bytes read
     */
    private byte[] getByteArray(int length) {
        return Decoder.getByteArray(this.buffer, length);
    }

    /**
     * <p>Reads bytes from a buffer position.
     *
     * @param buffer the buffer to read from
     * @param length the number of bytes to read
     * @return the bytes read
     */
    private static byte[] getByteArray(ByteBuffer buffer, int length) {
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return bytes;
    }
}
