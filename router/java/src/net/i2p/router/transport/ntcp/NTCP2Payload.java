package net.i2p.router.transport.ntcp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.I2NPMessageImpl;
import net.i2p.data.router.RouterInfo;

/**
 * <p>NTCP 2 payload generation and parsing utilities.
 *
 * @since 0.9.35
 */
class NTCP2Payload {

    /**
     * <p>Not instantiated - every member below is static.
     */
    NTCP2Payload() {}

    /** <p>Block header size in bytes. */
    public static final int BLOCK_HEADER_SIZE = 3;

    /** <p>Block type of the date and time. */
    private static final int BLOCK_DATETIME = 0;
    /** <p>Block type of the session options. */
    private static final int BLOCK_OPTIONS = 1;
    /** <p>Block type of the router info. */
    private static final int BLOCK_ROUTERINFO = 2;
    /** <p>Block type of the I2NP message. */
    private static final int BLOCK_I2NP = 3;
    /** <p>Block type of the termination reason. */
    private static final int BLOCK_TERMINATION = 4;
    /** <p>Block type of the padding. */
    private static final int BLOCK_PADDING = 254;

    /**
     * <p>The words for a block type, so a row listing what a frame held can be read
     * without the spec open. The number is printed beside the words by the caller,
     * so the row stays greppable against the type byte.
     *
     * @param type the block type byte from a frame header
     * @return the block named in words, never null
     * @since 0.9.72+
     */
    static String blockName(int type) {
        switch (type) {
            case BLOCK_DATETIME:    return "date and time";
            case BLOCK_OPTIONS:     return "options";
            case BLOCK_ROUTERINFO:  return "router info";
            case BLOCK_I2NP:        return "I2NP message";
            case BLOCK_TERMINATION: return "termination";
            case BLOCK_PADDING:     return "padding";
            default:                return "unknown block";
        }
    }

    /**
     * <p>For all callbacks, recommend throwing exceptions only from the handshake.
     * Exceptions will get thrown out of {@link #processPayload} and prevent
     * processing of succeeding blocks.
     */
    public interface PayloadCallback {
        /**
         * <p>Receive the data/time block.
         * @param time milliseconds since the epoch, as sent in the block
         * @throws DataFormatException if the callback cannot process the block
         */
        public void gotDateTime(long time) throws DataFormatException;

        /**
         * <p>Receive an I2NP message block.
         * @param msg the message, already deserialized out of the frame
         * @throws I2NPMessageException if the callback cannot process the message
         */
        public void gotI2NP(I2NPMessage msg) throws I2NPMessageException;

        /**
         * <p>Receive an options block, the peer's padding negotiation parameters.
         * @param options the option bytes, copied out of the frame
         * @param isHandshake true only for message 3 part 2
         * @throws DataFormatException if the callback cannot process the block
         */
        public void gotOptions(byte[] options, boolean isHandshake) throws DataFormatException;

        /**
         * <p>Receive a RouterInfo block.
         * @param ri will already be validated
         * @param isHandshake true only for message 3 part 2
         * @param flood true if the flag byte asks the receiver to flood this RouterInfo
         * @throws DataFormatException if the RouterInfo is rejected, e.g. an unpublished date
         */
        public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) throws DataFormatException;

        /**
         * <p>Receive a termination block, the peer is closing the connection.
         * @param reason the termination reason code
         * @param lastReceived in theory could wrap around to negative, but very unlikely
         */
        public void gotTermination(int reason, long lastReceived);

        /**
         * <p>For stats.
         * @param paddingLength the number of padding bytes, not including the 3-byte block header
         * @param frameLength the total size of the frame, including all blocks and block headers
         */
        public void gotPadding(int paddingLength, int frameLength);

        /**
         * <p>Receive an unknown block type.
         * @param type the block type byte from the block header
         * @param len the block length in bytes, not counting the 3-byte header
         */
        public void gotUnknown(int type, int len);
    }

    /**
     * <p>Incoming payload. Calls the callback for each received block.
     *
     * @param ctx used to deserialize the RouterInfo and I2NP blocks
     * @param cb receives each block in the order it appears in the frame
     * @param payload the frame bytes, holding a sequence of blocks
     * @param off index in payload of the first block's type byte
     * @param length how many bytes of payload to parse, bounding the block walk
     * @param isHandshake true only for message 3 part 2, which allows only RouterInfo, options and padding
     * @return number of blocks processed
     * @throws IOException on major errors
     * @throws DataFormatException on parsing of individual blocks
     * @throws I2NPMessageException on parsing of I2NP block
     */
    public static int processPayload(I2PAppContext ctx, PayloadCallback cb,
                                     byte[] payload, int off, int length, boolean isHandshake)
                                    throws IOException, DataFormatException, I2NPMessageException {
        int blocks = 0;
        boolean gotPadding = false;
        boolean gotTermination = false;
        int i = off;
        final int end = off + length;
        while (i < end) {
            // A block header is three bytes. Reading a shorter one takes the
            // length from past the end of the frame - the read buffer is reused,
            // so those bytes are the previous frame's, and a peer that ends a
            // frame with one or two stray bytes gets a phantom block out of them.
            if (end - i < BLOCK_HEADER_SIZE)
                throw new IOException("Truncated block header at offset " + (i - off) +
                                      ", " + (end - i) + " of " + BLOCK_HEADER_SIZE + " bytes present");
            int type = payload[i++] & 0xff;
            checkBlockOrder(isHandshake, blocks, gotPadding, gotTermination, type);
            int len = (int) DataHelper.fromLong(payload, i, 2);
            i += 2;
            checkFrameOverflow(off, length, end, i, len, blocks, type);
            switch (type) {
                // don't modify i inside switch

                case BLOCK_DATETIME:
                    checkHandshakeOnly(isHandshake, type);
                    processDateTime(cb, payload, i, len);
                    break;

                case BLOCK_OPTIONS:
                    processOptions(cb, payload, i, len, isHandshake);
                    break;

                case BLOCK_ROUTERINFO:
                    processRouterInfo(ctx, cb, payload, i, len, isHandshake);
                    break;

                case BLOCK_I2NP:
                    checkHandshakeOnly(isHandshake, type);
                    processI2NP(ctx, cb, payload, i, len);
                    break;

                case BLOCK_TERMINATION:
                    checkHandshakeOnly(isHandshake, type);
                    gotTermination = processTermination(cb, payload, i, len);
                    break;

                case BLOCK_PADDING:
                    gotPadding = true;
                    cb.gotPadding(len, length);
                    break;

                default:
                    checkHandshakeOnly(isHandshake, type);
                    cb.gotUnknown(type, len);
                    break;

            }
            i += len;
            blocks++;
        }
        if (isHandshake && blocks == 0)
            throw new IOException("No blocks in handshake");
        return blocks;
    }

    /**
     * <p>Check the payload-wide ordering rules for the next block: no block may
     * follow padding, only padding may follow termination, and the first block
     * of a handshake frame must be a RouterInfo.
     *
     * @param isHandshake true for the handshake frame, where the block is not allowed
     * @param blocks blocks already processed in this frame
     * @param gotPadding whether padding was already seen
     * @param gotTermination whether termination was already seen
     * @param type the next block type
     * @throws IOException if ordering is violated
     */
    private static void checkBlockOrder(boolean isHandshake, int blocks, boolean gotPadding,
                                        boolean gotTermination, int type) throws IOException {
        if (gotPadding)
            throw new IOException("Illegal block after padding: " + blockName(type) + " (type " + type + ')');
        if (gotTermination && type != BLOCK_PADDING)
            throw new IOException("Illegal block after termination: " + blockName(type) + " (type " + type + ')');
        if (isHandshake && blocks == 0 && type != BLOCK_ROUTERINFO)
            throw new IOException("Illegal first block in handshake: " + blockName(type) + " (type " + type + ')');
    }

    /**
     * <p>Check that the block fits inside the frame.  Called with i pointing just
     * past the 3-byte header, so the block's offset is {@code i - 3 - off}.
     * The frame contents are deliberately not included, they may be
     * decrypted data; callers that want a dump log it at DEBUG.
     *
     * @param off index in payload of the first block's type byte, for the error message
     * @param length frame size in bytes, for the error message
     * @param end exclusive end index of the frame, i.e. off + length
     * @param i index of the block's first data byte, just past its 3-byte header
     * @param len the block's data length, as read from its header
     * @param blocks blocks already processed in this frame, for the error message
     * @param type the current block's type, for the error message
     * @throws IOException if the block runs over the end of the frame
     */
    private static void checkFrameOverflow(int off, int length, int end,
                                           int i, int len, int blocks, int type) throws IOException {
        if (i + len > end) {
            throw new IOException("Block " + blocks + " type " + type + " (" + blockName(type) +
                                  ") of " + len + "B at offset " + (i - 3 - off) +
                                  " runs over a frame of " + length + "B");
        }
    }

    /**
     * <p>Check that the block type is not allowed in a handshake frame.
     *
     * @param isHandshake true for the handshake frame, where the block is not allowed
     * @param type the block's type, for the error message
     * @throws IOException if the block appears in a handshake frame
     */
    private static void checkHandshakeOnly(boolean isHandshake, int type) throws IOException {
        if (isHandshake)
            throw new IOException("Illegal block in handshake: " + blockName(type) + " (type " + type + ')');
    }

    /**
     * <p>Parse a DATETIME block (exactly 4 bytes) and report it to the callback.
     *
     * @param cb receives the peer's clock, in milliseconds
     * @param payload the frame bytes
     * @param i index of the block's first data byte
     * @param len the block's data length, must be exactly 4
     * @throws IOException if the length is not 4
     * @throws DataFormatException if the callback cannot process the block
     */
    private static void processDateTime(PayloadCallback cb, byte[] payload, int i, int len)
                                        throws IOException, DataFormatException {
        if (len != 4)
            throw new IOException("Bad length for DATETIME: " + len);
        long time = DataHelper.fromLong(payload, i, 4) * 1000;
        cb.gotDateTime(time);
    }

    /**
     * <p>Copy an OPTIONS block and report it to the callback.
     *
     * @param cb receives a copy of the block's data
     * @param payload the frame bytes
     * @param i index of the block's first data byte
     * @param len the block's data length
     * @param isHandshake true for the handshake frame, passed on to the callback
     * @throws DataFormatException if the callback cannot process the block
     */
    private static void processOptions(PayloadCallback cb, byte[] payload, int i, int len,
                                       boolean isHandshake) throws DataFormatException {
        byte[] options = new byte[len];
        System.arraycopy(payload, i, options, 0, len);
        cb.gotOptions(options, isHandshake);
    }

    /**
     * <p>Deserialize a ROUTERINFO block (a 1-byte flag then the RouterInfo) and
     * report it to the callback.
     *
     * @param ctx used to deserialize the RouterInfo
     * @param cb receives the RouterInfo and whether the peer is a floodfill
     * @param payload the frame bytes
     * @param i index of the block's first data byte, the 1-byte flag
     * @param len the block's data length, including the flag byte
     * @param isHandshake true for the handshake frame, passed on to the callback
     * @throws IOException if the RouterInfo cannot be read
     * @throws DataFormatException if the block is empty or too big, or the callback
     *                             rejects the RouterInfo
     */
    private static void processRouterInfo(I2PAppContext ctx, PayloadCallback cb, byte[] payload,
                                          int i, int len, boolean isHandshake) throws IOException, DataFormatException {
        // The flag byte is part of the block. A zero-length block reads the flag
        // from outside it and then hands readBytes a negative length.
        if (len < 1)
            throw new DataFormatException("RouterInfo block has no flag byte");
        int flag = payload[i] & 0xff;
        if (len - 1 > RouterInfo.MAX_UNCOMPRESSED_SIZE)
            throw new DataFormatException("RouterInfo too big: " + (len - 1));
        RouterInfo alice = new RouterInfo();
        ByteArrayInputStream bais = new ByteArrayInputStream(payload, i + 1, len - 1);
        alice.readBytes(bais, true);
        cb.gotRI(alice, isHandshake, (flag & 0x01) != 0 && len < 3*1024L);
    }

    /**
     * <p>Parse an I2NP block (at least 9 bytes) and report it to the callback.
     *
     * @param ctx used to deserialize the message
     * @param cb receives the message
     * @param payload the frame bytes
     * @param i index of the block's first data byte
     * @param len the block's data length, at least 9
     * @throws IOException if the block is shorter than 9 bytes
     * @throws I2NPMessageException if the message cannot be deserialized, or the callback
     *                              cannot process it
     */
    private static void processI2NP(I2PAppContext ctx, PayloadCallback cb, byte[] payload,
                                    int i, int len) throws IOException, I2NPMessageException {
        if (len < 9)
            throw new IOException("I2NP block too short: " + len);
        I2NPMessage msg = I2NPMessageImpl.fromRawByteArrayNTCP2(ctx, payload, i, len, null);
        cb.gotI2NP(msg);
    }

    /**
     * <p>Parse a TERMINATION block (at least 9 bytes) and report it to the callback.
     *
     * @param cb receives the reason and the peer's last received date and time
     * @param payload the frame bytes
     * @param i index of the block's first data byte
     * @param len the block's data length, at least 9
     * @return true, so the caller records that termination has been seen
     * @throws IOException if the block is shorter than 9 bytes
     */
    private static boolean processTermination(PayloadCallback cb, byte[] payload, int i, int len)
                                              throws IOException {
        if (len < 9)
            throw new IOException("Bad length for TERMINATION: " + len);
        long last = DataHelper.fromLong8(payload, i);
        int rsn = payload[i + 8] & 0xff;
        cb.gotTermination(rsn, last);
        return true;
    }

    /**
     * <p>Write the blocks out to the frame, in list order.
     *
     * @param payload writes to it starting at off
     * @param off index in payload to write the first block's header at
     * @param blocks each one written at the offset the previous one ended at
     * @return the new offset
     */
    public static int writePayload(byte[] payload, int off, List<Block> blocks) {
        for (Block block : blocks) {
            off = block.write(payload, off);
        }
        return off;
    }

    /**
     * <p>Base class for NTCP 2 payload blocks to be transmitted.
     * Not used for receive; we use callbacks instead.
     */
    public abstract static class Block {
        /** <p>Type of the block being read or written. */
        private final int type;

        /**
         * <p>Stores the type byte written as the block's first header byte.
         * @param ttype the block type byte, written as the first header byte
         */
        public Block(int ttype) {
            type = ttype;
        }

        /**
         * <p>Write the block to the target array, returning the new offset.
         * @param tgt the destination array
         * @param off index in tgt to write the 3-byte block header at
         * @return the offset just past the block's data
         */
        public int write(byte[] tgt, int off) {
            tgt[off++] = (byte) type;
            // we do it this way so we don't call getDataLength(),
            // which may be inefficient
            // off is where the length goes
            int rv = writeData(tgt, off + 2);
            DataHelper.toLong(tgt, off, 2, (long) rv - (off + 2));
            return rv;
        }

        /**
         * <p>How many bytes the whole block occupies in a frame.
         *
         * @return the size of the block, including the 3 byte header (type and size)
         */
        public int getTotalLength() {
            return BLOCK_HEADER_SIZE + getDataLength();
        }

        /**
         * <p>Size of the data, which becomes the length field of the block header.
         *
         * @return the size of the block, NOT including the 3 byte header (type and size)
         */
        public abstract int getDataLength();

        /**
         * <p>Write the block data to the target array, returning the new offset.
         * @param tgt the destination array
         * @param off index in tgt to write the data at, past the 3-byte header
         * @return the offset just past the written data
         */
        public abstract int writeData(byte[] tgt, int off);

        /**
         * <p>Describes this block for a log row: the kind of block, its type byte
         * kept beside the words so the row stays greppable, and the bytes it takes
         * up in a frame including the three byte header, so the blocks of one frame
         * add up to the frame size quoted with them.
         */
        @Override
        public String toString() {
            return blockName(type) + " (type " + type + "), " + getTotalLength() + "B";
        }
    }

    /**
     * <p>Block containing router information.
     */
    public static class RIBlock extends Block {
        /** <p>The encoded router info. */
        private final byte[] data;
        /** <p>True if the receiver should flood the router info. */
        private final boolean f;

        /**
         * <p>Serializes the RouterInfo and records whether the receiver should flood it.
         * @param ri the RouterInfo to serialize into the block
         * @param flood true to set the flag byte asking the receiver to flood it
         */
        public RIBlock(RouterInfo ri, boolean flood) {
            super(BLOCK_ROUTERINFO);
            data = ri.toByteArray();
            f = flood;
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return 1 + data.length;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            tgt[off++] = (byte) (f ? 1 : 0);    // flag
            System.arraycopy(data, 0, tgt, off, data.length);
            return off + data.length;
        }
    }

    /**
     * <p>Block containing I2NP message.
     */
    public static class I2NPBlock extends Block {
        /** <p>The message carried in the block. */
        private I2NPMessage m;

        /**
         * <p>I2NPBlock.
         * @param msg the message to write, whose size less 7 bytes becomes the block data
         */
        public I2NPBlock(I2NPMessage msg) {
            super(BLOCK_I2NP);
            m = msg;
        }

        /**
         * <p>Set the message, for reuse of a pooled block.
         * @param msg the message to write in place of the current one
         * @since 0.9.71+
         */
        void setMessage(I2NPMessage msg) {
            m = msg;
        }

        /**
         * <p>Drop the message this block points at, for pooling only.
         * <p>A pooled block that keeps its message keeps the whole message and the
         * buffer it reads from reachable for the life of the thread that pooled
         * it. Every acquire re-arms the message, so a cleared block is never read.
         *
         * @since 0.9.72+
         */
        void clearMessage() {
            m = null;
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return m.getMessageSize() - 7;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            return m.toRawByteArrayNTCP2(tgt, off);
        }
    }

    /**
     * <p>Block containing padding data.
     */
    public static class PaddingBlock extends Block {
        /** <p>Size of the padding, in bytes. */
        private int sz;
        /** <p>The app context. */
        private final I2PAppContext ctx;

        /**
         * <p>With zero-filled data.
         * @param size number of padding bytes to write, not counting the 3-byte header
         */
        public PaddingBlock(int size) {
            this(null, size);
        }

        /**
         * <p>With random data.
         * @param context supplies the random source for the padding, null to zero-fill
         * @param size number of padding bytes to write, not counting the 3-byte header
         */
        public PaddingBlock(I2PAppContext context, int size) {
            super(BLOCK_PADDING);
            sz = size;
            ctx = context;
        }

        /**
         * <p>Set the size, for reuse of a pooled block.
         * @param size number of padding bytes to write, not counting the 3-byte header
         * @since 0.9.71+
         */
        void setSize(int size) {
            sz = size;
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return sz;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            if (ctx != null)
                ctx.random().nextBytes(tgt, off, sz);
            else
                Arrays.fill(tgt, off, off + sz, (byte) 0);
            return off + sz;
        }
    }

    /**
     * <p>Block containing the current date and time.
     * Used for time synchronization in NTCP2 protocol.
     */
    public static class DateTimeBlock extends Block {
        /** <p>The date and time sent in the payload. */
        private final long now;

        /**
         * <p>Captures the current clock time for the timestamp the block carries.
         * @param ctx clock source for the timestamp the block carries
         */
        public DateTimeBlock(I2PAppContext ctx) {
            super(BLOCK_DATETIME);
            now = ctx.clock().now();
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return 4;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            DataHelper.toLong(tgt, off, 4, (now + 500) / 1000);
            return off + 4;
        }
    }

    /**
     * <p>Block containing options data.
     */
    public static class OptionsBlock extends Block {
        /** <p>The option flags sent in the payload. */
        private final byte[] opts;

        /**
         * <p>Holds the option bytes, copied into the block verbatim.
         * @param options the option bytes, copied into the block verbatim
         */
        public OptionsBlock(byte[] options) {
            super(BLOCK_OPTIONS);
            opts = options;
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return opts.length;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            System.arraycopy(opts, 0, tgt, off, opts.length);
            return off + opts.length;
        }
    }

    /**
     * <p>Block containing termination data.
     */
    public static class TerminationBlock extends Block {
        /** <p>The termination reason sent in the payload. */
        private final byte rsn;
        /** <p>When the message was received, per the sender. */
        private final long rcvd;

        /**
         * <p>Records the termination reason code and the peer's received frame count.
         * @param reason termination reason code (0-255)
         * @param lastReceived count of valid frames the peer has received from us
         */
        public TerminationBlock(int reason, long lastReceived) {
            super(BLOCK_TERMINATION);
            rsn = (byte) reason;
            rcvd = lastReceived;
        }

        /**
         * <p>The data length of this block.
         * @return the data length
         */
        public int getDataLength() {
            return 9;
        }

        /**
         * <p>Write the block data to the target array.
         */
        public int writeData(byte[] tgt, int off) {
            DataHelper.toLong8(tgt, off, rcvd);
            tgt[off + 8] = rsn;
            return off + 9;
        }
    }
}
