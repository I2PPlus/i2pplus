package net.i2p.router.crypto.ratchet;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.i2np.GarlicClove;
import net.i2p.util.Log;

/**
 *
 * <p>Ratchet payload generation and parsing.
 *
 * @since 0.9.44 adapted from NTCP2Payload
 */
class RatchetPayload {

    /** <p>Utility class with static methods only, not instantiable. */
    private RatchetPayload() {}

    /** <p>Log, used only for the block-parsing debug line below. */
    private static final Log _log = new Log(RatchetPayload.class);

    /** <p>Block header size in bytes. */
    public static final int BLOCK_HEADER_SIZE = 3;

    /** <p>Block type of the date and time. */
    private static final int BLOCK_DATETIME = 0;

    /** <p>Block type of the termination reason. */
    private static final int BLOCK_TERMINATION = 4;
    /** <p>Block type of the session options. */
    private static final int BLOCK_OPTIONS = 5;
    /** <p>Block type of the message number. */
    private static final int BLOCK_MSGNUM = 6;
    /** <p>Block type of the next ratchet key. */
    private static final int BLOCK_NEXTKEY = 7;
    /** <p>Block type of the ack. */
    private static final int BLOCK_ACK = 8;
    /** <p>Block type of the ack request. */
    private static final int BLOCK_ACKREQ = 9;
    /** <p>Block type of the garlic clove. */
    private static final int BLOCK_GARLIC = 11;
    /** <p>Block type of the padding. */
    private static final int BLOCK_PADDING = 254;

    /**
     * <p>For all callbacks, recommend throwing exceptions only from the handshake.
     * Exceptions will get thrown out of {@link #processPayload} and prevent
     * processing of succeeding blocks.
     */
    public interface PayloadCallback {
        /**
         * <p>Receive a datetime block.
         * @param time the peer's expiry timestamp, in ms since the epoch
         * @throws DataFormatException on bad data
         */
        public void gotDateTime(long time) throws DataFormatException;

        /**
         * <p>Receive a garlic clove block.
         * @param clove the garlic clove
         */
        public void gotGarlic(GarlicClove clove);

        /**
         * <p>Receive an options block.
         *
         * @param options the option bytes
         * @param isHandshake true only for message 3 part 2
         * @throws DataFormatException on bad data
         */
        public void gotOptions(byte[] options, boolean isHandshake) throws DataFormatException;

        /**
         * <p>Receive a termination block.
         *
         * @param reason 0-255
         */
        public void gotTermination(int reason);

        /**
         * <p>Receive a packet number block.
         *
         * @param pn 0-65535
         */
        public void gotPN(int pn);

        /**
         * <p>Receive a next key block.
         *
         * @param nextKey the next one
         */
        public void gotNextKey(NextSessionKey nextKey);

        /**
         * <p>Receive an ACK block.
         *
         * @param id the key ID
         * @param n the message count acknowledged for that key
         * @since 0.9.46
         */
        public void gotAck(int id, int n);

        /**
         * <p>Receive an ACK request block.
         *
         * @since 0.9.46
         */
        public void gotAckRequest();

        /**
         * <p>For stats.
         *
         * @param paddingLength the number of padding bytes, not including the 3-byte block header
         * @param frameLength the total size of the frame, including all blocks and block headers
         */
        public void gotPadding(int paddingLength, int frameLength);

        /**
         * <p>Receive an unknown block.
         *
         * @param type the block type
         * @param len the block length
         */
        public void gotUnknown(int type, int len);
    }

/**
 * <p>Process a ratchet payload, calling the callback for each block found.
 *
 * @param ctx the I2P app context
 * @param cb the payload callback
 * @param payload the frame holding the encoded blocks, read from off for length bytes
 * @param off the offset into the payload
 * @param length the number of payload bytes to scan, from off to the end of the frame
 * @param isHandshake true for handshake messages
 * @return the number of blocks processed
 * @throws IOException on I/O error
 * @throws DataFormatException on data format error
 * @since 0.9.44 adapted from NTCP2Payload
 */
    public static int processPayload(I2PAppContext ctx, PayloadCallback cb,
                                     byte[] payload, int off, int length, boolean isHandshake)
                                     throws IOException, DataFormatException {
        int blocks = 0;
        boolean gotPadding = false;
        boolean gotTermination = false;
        int i = off;
        final int end = off + length;
        while (i < end) {
            int type = payload[i++] & 0xff;
            if (gotPadding)
                throw new IOException("Illegal block after padding: " + type);
            if (gotTermination && type != BLOCK_PADDING)
                throw new IOException("Illegal block after termination: " + type);
            int len = (int) DataHelper.fromLong(payload, i, 2);
            i += 2;
            if (i + len > end) {
                // The offsets describe the defect completely. The frame bytes are
                // for chasing a serialization bug, so they are debug-only, and
                // never in the exception message - callers print the message
                // with the stack, which made one malformed packet 100 log lines.
                if (_log.shouldDebug())
                    _log.debug("Ratchet payload block runs over the frame -> Block " + blocks +
                               " is malformed" +
                               "\n* Type: " + type + " * Length: " + len + " bytes" +
                               " * Offset: " + (i - 3 - off) + " bytes" +
                               " * Frame size: " + length + " bytes" +
                               "\n" + net.i2p.util.HexDump.dump(payload, off, length));
                throw new IOException("Block " + blocks + " type " + type + " length " + len +
                                      " at offset " + (i - 3 - off) + " runs over frame of size " + length);
            }
            switch (type) {
                // don't modify i inside switch

                case BLOCK_DATETIME:
                    if (len != 4)
                        throw new IOException("Bad length for DATETIME: " + len);
                    long time = DataHelper.fromLong(payload, i, 4) * 1000;
                    cb.gotDateTime(time);
                    break;

                case BLOCK_OPTIONS:
                    byte[] options = new byte[len];
                    System.arraycopy(payload, i, options, 0, len);
                    cb.gotOptions(options, isHandshake);
                    break;

                case BLOCK_GARLIC:
                    GarlicClove clove = new GarlicClove(ctx);
                    clove.readBytesRatchet(payload, i, len);
                    cb.gotGarlic(clove);
                    break;

                case BLOCK_NEXTKEY:
                  {
                    if (len != 3 && len != 35)
                        throw new IOException("Bad length for NEXTKEY: " + len);
                    boolean hasKey = (payload[i] & 0x01) != 0;
                    boolean isReverse = (payload[i] & 0x02) != 0;
                    boolean isRequest = (payload[i] & 0x04) != 0;
                    int id = (int) DataHelper.fromLong(payload, i + 1, 2);
                    NextSessionKey nsk;
                    if (hasKey) {
                        byte[] data = new byte[32];
                        System.arraycopy(payload, i + 3, data, 0, 32);
                        nsk = new NextSessionKey(data, id, isReverse, isRequest);
                    } else {
                        nsk = new NextSessionKey(id, isReverse, isRequest);
                    }
                    cb.gotNextKey(nsk);
                  }
                    break;

                case BLOCK_ACK:
                  {
                    if (len < 4 || (len % 4) != 0)
                        throw new IOException("Bad length for ACK: " + len);
                    for (int j = i; j < i + len; j += 4) {
                        int id = (int) DataHelper.fromLong(payload, j, 2);
                        int n = (int) DataHelper.fromLong(payload, j + 2, 2);
                        cb.gotAck(id, n);
                    }
                  }
                    break;

                case BLOCK_ACKREQ:
                    if (len < 1)
                        throw new IOException("Bad length for ACKREQ: " + len);
                    cb.gotAckRequest();
                    break;

                case BLOCK_TERMINATION:
                    if (isHandshake)
                        throw new IOException("Illegal block in handshake: " + type);
                    if (len < 1)
                        throw new IOException("Bad length for TERMINATION: " + len);
                    int rsn = payload[i] & 0xff;
                    cb.gotTermination(rsn);
                    gotTermination = true;
                    break;

                case BLOCK_MSGNUM:
                    if (isHandshake)
                        throw new IOException("Illegal block in handshake: " + type);
                    if (len < 2)
                        throw new IOException("Bad length for PN: " + len);
                    int pn = (int) DataHelper.fromLong(payload, i, 2);
                    cb.gotPN(pn);
                    break;

                case BLOCK_PADDING:
                    gotPadding = true;
                    cb.gotPadding(len, length);
                    break;

                default:
                    if (isHandshake)
                        throw new IOException("Illegal block in handshake: " + type);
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
     * <p>Write blocks to a payload buffer.
     *
     * @param payload writes to it starting at off
     * @param off the starting offset
     * @param blocks the blocks to write, in order, each with its own header
     * @return the new offset
     */
    public static int writePayload(byte[] payload, int off, List<Block> blocks) {
        for (Block block : blocks) {
            off = block.write(payload, off);
        }
        return off;
    }

    /**
     * <p>Base class for blocks to be transmitted.
     * Not used for receive; we use callbacks instead.
     */
    public abstract static class Block {
        /** <p>Type of the block being read or written. */
        private final int type;

        /**
         * <p>Block of the given type.
         *
         * @param ttype the block type
         */
        public Block(int ttype) {
            type = ttype;
        }

        /**
         * <p>Writes the block header and data to the target.
         *
         * @param tgt the buffer the 3 byte header and the block data are written into
         * @param off the offset in tgt where the header starts
         * @return the offset just past the block data written to tgt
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
         * <p>Total size of the block.
         *
         * @return the size of the block, including the 3 byte header (type and size)
         */
        public int getTotalLength() {
            return BLOCK_HEADER_SIZE + getDataLength();
        }

        /**
         * <p>Data size of the block.
         *
         * @return the size of the block, NOT including the 3 byte header (type and size)
         */
        public abstract int getDataLength();

        /**
         * <p>Write the block data.
         *
         * @param tgt the target buffer
         * @param off the offset in tgt where the block data starts
         * @return the offset just past the data written to tgt
         */
        public abstract int writeData(byte[] tgt, int off);

        /**
         * <p>A debug string naming the block type and length.
         *
         * @return the debug text
         */
        @Override
        public String toString() {
            return "Payload block type " + type + " length " + getDataLength();
        }
    }

    /**
     * <p>Garlic clove block for embedding I2NP messages in ratchet payload.
     */
    public static class GarlicBlock extends Block {
        /** <p>The clove carried in the garlic block. */
        private GarlicClove c;

        /**
         * <p>The clove carried by this block.
         *
         * @param clove the garlic clove
         */
        public GarlicBlock(GarlicClove clove) {
            super(BLOCK_GARLIC);
            c = clove;
        }

        /**
         * <p>Set the clove carried by this block, for reuse.
         *
         * @param clove the garlic clove
         * @since 0.9.71+
         */
        void setClove(GarlicClove clove) {
            c = clove;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return c.getSizeRatchet();
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            return c.writeBytesRatchet(tgt, off);
        }
    }

    /**
     * <p>Padding block for ratchet payload size alignment and obfuscation.
     */
    public static class PaddingBlock extends Block {
        /** <p>Encoded size of the clove block. */
        private int sz;
        /** <p>The app context. */
        private final I2PAppContext ctx;

        /**
         * <p>Size of the zero-filled padding.
         *
         * @param size padding size, with zero-filled data
         */
        public PaddingBlock(int size) {
            this(null, size);
        }

        /**
         * <p>Padding block filled with random data from the given context.
         *
         * @param context the context used to generate the random padding data
         * @param size padding size, with random data
         * @deprecated Use {@link #PaddingBlock(int)} instead.
         * @since 0.9.70
         */
        @Deprecated
        public PaddingBlock(I2PAppContext context, int size) {
            super(BLOCK_PADDING);
            sz = size;
            ctx = context;
        }

        /**
         * <p>Set the padding size, for reuse.
         *
         * @param size the new padding size
         * @since 0.9.71+
         */
        void setSize(int size) {
            sz = size;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return sz;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            if (ctx != null)
                ctx.random().nextBytes(tgt, off, sz);
            else
                Arrays.fill(tgt, off, off + sz, (byte) 0);
            return off + sz;
        }
    }

    /**
     * <p>Timestamp block for ratchet payload synchronization and timing.
     */
    public static class DateTimeBlock extends Block {
        /** <p>The date and time sent in the payload. */
        private long now;

        /**
         * <p>Timestamp carried by this block.
         *
         * @param time the expiry in ms since the epoch; divided by 1000 on the wire
         */
        public DateTimeBlock(long time) {
            super(BLOCK_DATETIME);
            now = time;
        }

        /**
         * <p>Set the timestamp, for reuse.
         *
         * @param time the expiry in ms since the epoch; divided by 1000 on the wire
         * @since 0.9.71+
         */
        void setTime(long time) {
            now = time;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return 4;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            DataHelper.toLong(tgt, off, 4, now / 1000);
            return off + 4;
        }
    }

    /**
     * <p>Options block for ratchet protocol configuration and negotiation.
     */
    public static class OptionsBlock extends Block {
        /** <p>The option flags sent in the payload. */
        private final byte[] opts;

        /**
         * <p>Options bytes carried by this block.
         *
         * @param options the NTCP2 options in their serialized form
         */
        public OptionsBlock(byte[] options) {
            super(BLOCK_OPTIONS);
            opts = options;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return opts.length;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            System.arraycopy(opts, 0, tgt, off, opts.length);
            return off + opts.length;
        }
    }

    /**
     * <p>Next session key block for ratchet key exchange operations.
     */
    public static class NextKeyBlock extends Block {
        /** <p>The next ratchet key sent in the payload. */
        private NextSessionKey next;

        /**
         * <p>Next session key carried by this block.
         *
         * @param nextKey the next session key
         */
        public NextKeyBlock(NextSessionKey nextKey) {
            super(BLOCK_NEXTKEY);
            next = nextKey;
        }

        /**
         * <p>Set the next session key, for reuse.
         *
         * @param nextKey the next session key
         * @since 0.9.71+
         */
        void setNext(NextSessionKey nextKey) {
            next = nextKey;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return next.getData() != null ? 35 : 3;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            if (next.getData() != null)
                tgt[off] = 0x01;
            if (next.isReverse())
                tgt[off] |= 0x02;
            if (next.isRequest())
                tgt[off] |= 0x04;
            DataHelper.toLong(tgt, off + 1, 2, next.getID());
            if (next.getData() != null) {
                System.arraycopy(next.getData(), 0, tgt, off + 3, 32);
                return off + 35;
            }
            return off + 3;
        }
    }

    /**
     * <p>Acknowledgment block for ratchet payload.
     *
     * @since 0.9.46
     */
    public static class AckBlock extends Block {
        /** <p>The message number bytes sent in the payload. */
        private byte[] data;
        /**
         * <p>Builds an ACK block for a single key ID and count.
         *
         * @param keyID the ratchet key ID being acknowledged
         * @param n the message count acknowledged for that key
         */
        public AckBlock(int keyID, int n) {
            super(BLOCK_ACK);
            data = new byte[4];
            DataHelper.toLong(data, 0, 2, keyID);
            DataHelper.toLong(data, 2, 2, n);
        }

        /**
         * <p>ACK block for multiple key IDs and counts.
         *
         * @param acks each is id &lt;&lt; 16 | n
         */
        public AckBlock(List<Integer> acks) {
            super(BLOCK_ACK);
            data = new byte[4 * acks.size()];
            int i = 0;
            for (Integer a : acks) {
                toInt4(data, i, a.intValue());
                i += 4;
            }
        }

        /**
         * <p>Set the ACK data, for reuse.  Reallocates only if the size changes.
         *
         * @param acks each is id &lt;&lt; 16 | n
         * @since 0.9.71+
         */
        void setAcks(List<Integer> acks) {
            int len = 4 * acks.size();
            if (data == null || data.length != len) {
                data = new byte[len];
            }
            int i = 0;
            for (Integer a : acks) {
                toInt4(data, i, a.intValue());
                i += 4;
            }
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return data.length;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            System.arraycopy(data, 0, tgt, off, data.length);
            return off + data.length;
        }
    }

    /**
     * <p>Acknowledgment request block for ratchet payload.
     *
     * @since 0.9.46
     */
    public static class AckRequestBlock extends Block {

        /** <p>Builds an ACK request block with a zero flag byte. */
        public AckRequestBlock() {
            super(BLOCK_ACKREQ);
            // flag is zero
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return 1;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            tgt[off] = 0;
            return off + 1;
        }
    }

    /**
     * <p>Termination block for ratchet session closure with reason codes.
     */
    public static class TerminationBlock extends Block {
        /** <p>The termination reason sent in the payload. */
        private final byte rsn;

        /**
         * <p>Termination reason carried by this block.
         *
         * @param reason the termination reason
         */
        public TerminationBlock(int reason) {
            super(BLOCK_TERMINATION);
            rsn = (byte) reason;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return 1;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            tgt[off] = rsn;
            return off + 1;
        }
    }

    /**
     * <p>Packet number block for ratchet payload.
     *
     * @since 0.9.46
     */
    public static class PNBlock extends Block {
        /** <p>The packet number being acked. */
        private final int pn;
        /**
         * <p>Builds a packet number block.
         *
         * @param pn the message sequence number this block reports
         */
        public PNBlock(int pn) {
            super(BLOCK_MSGNUM);
            this.pn = pn;
        }
        /** <p>Data length of the block. */
        public int getDataLength() {
            return 2;
        }
        /** <p>Writes the block to the output buffer at the given offset. */
        public int writeData(byte[] tgt, int off) {
            DataHelper.toLong(tgt, off, 2, pn);
            return off + 2;
        }
    }

    /**
     * <p>Big endian.
     * Same as {@link net.i2p.data.DataHelper#toLong} for 4 bytes, but allows a
     * negative value.
     *
     * @param target the buffer the 4 big endian bytes are written into
     * @param offset the index of the first of the 4 bytes in target
     * @param value the value to encode, negative values included
     * @throws ArrayIndexOutOfBoundsException if offset is negative or the 4
     *                                        bytes at offset run past the end
     *                                        of target
     * @since 0.9.46
     */
    private static void toInt4(byte[] target, int offset, int value) {
        for (int i = offset + 3; i >= offset; i--) {
            target[i] = (byte) value;
            value >>= 8;
        }
    }
}
