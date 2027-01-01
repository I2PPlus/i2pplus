package net.i2p.router.tunnel;

import java.util.Arrays;
import java.util.List;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

/**
 * <p>Do the simplest thing possible for preprocessing - for each message available,
 * turn it into the minimum number of fragmented preprocessed blocks, sending
 * each of those out.  This does not coalesce message fragments or delay for more
 * optimal throughput.
 * <p>
 * See FragmentHandler Javadoc for tunnel message fragment format
 * <p>
 * Not instantiated directly except in unit tests; see {@link BatchedPreprocessor}.
 */
class TrivialPreprocessor implements TunnelGateway.QueuePreprocessor {
    /** <p>The router context. */
    protected final RouterContext _context;
    /** <p>The logger. */
    protected final Log _log;

    /** <p>Size of preprocessed data blocks. */
    public static final int PREPROCESSED_SIZE = 1024;
    /** <p>Length of the IV. */
    protected static final int IV_SIZE = HopProcessor.IV_LENGTH;

    /**
     * <p>Here in tunnels, we take from the cache but never add to it.
     * In other words, we take advantage of other places in the router also using 1024-byte ByteCaches
     * (since ByteCache only maintains once instance for each size)
     * Used in BatchedPreprocessor; see add'l comments there.
     */
    protected static final ByteCache _dataCache = ByteCache.getInstance(512, PREPROCESSED_SIZE);

    /**
     * <p>Binds the router context and initializes the log.
     *
     * @param ctx the router context
     */
    public TrivialPreprocessor(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
    }

    /** <p>How long to wait before flushing. */
    public long getDelayAmount() { return 0; }

    /**
     * <p>Return true if there were messages remaining, and we should queue up
     * a delayed flush to clear them
     * <p>
     * NOTE: Unused here, see BatchedPreprocessor override, super is not called.
     */
    public boolean preprocessQueue(List<PendingGatewayMessage> pending, TunnelGateway.Sender sender, TunnelGateway.Receiver rec) {
        throw new UnsupportedOperationException("unused, right?");
    }

    /**
     * <p>Note preprocessing statistics.
     * No-op - intentionally empty.
     *
     * @param messageId the message this fragment carries data for
     * @param numFragments the fragment number within that message
     * @param totalLength the total length of the message the fragment belongs to
     * @param messageIds the message ids of everything coalesced into this fragment
     * @param msg a description of the flush event, for debugging output
     */
    protected void notePreprocessing(long messageId, int numFragments, int totalLength, List<Long> messageIds, String msg) {
        // No-op - intentionally empty
    }

    /**
     * <p>Wrap the preprocessed fragments with the necessary padding / checksums
     * to act as a tunnel message.
     *
     * @param fragments the fragment data
     * @param fragmentLength fragments[0:fragmentLength] is used
     */
    protected void preprocess(byte[] fragments, int fragmentLength) {
        byte[] iv = SimpleByteCache.acquire(IV_SIZE);
        _context.random().nextBytes(iv);

        // payload ready, now H(instructions+payload+IV)
        System.arraycopy(iv, 0, fragments, fragmentLength, IV_SIZE);

        byte[] hashBuf = SimpleByteCache.acquire(Hash.HASH_LENGTH);
        _context.sha().calculateHash(fragments, 0, fragmentLength + IV_SIZE, hashBuf, 0);

        // now shiiiiiift
        int distance = PREPROCESSED_SIZE - fragmentLength;
        System.arraycopy(fragments, 0, fragments, distance, fragmentLength);

        Arrays.fill(fragments, 0, distance, (byte)0x0);

        int offset = 0;
        System.arraycopy(iv, 0, fragments, offset, IV_SIZE);
        offset += IV_SIZE;
        System.arraycopy(hashBuf, 0, fragments, offset, 4);
        offset += 4;

        SimpleByteCache.release(hashBuf);
        SimpleByteCache.release(iv);

        // fits in a single message, so may be smaller than the full size
        int numPadBytes = PREPROCESSED_SIZE     // max
                          - IV_SIZE             // hmm..
                          - 4                   // 4 bytes of the SHA256
                          - 1                   // the 0x00 after the padding
                          - fragmentLength;     // the size of the fragments (instructions+payload)

        if (numPadBytes > 0) {
            fillRandomNonZero(fragments, offset, numPadBytes);
            offset += numPadBytes;
        }

        fragments[offset] = 0x0; // no more padding
        offset++;
        if (_log.shouldDebug())
            _log.debug("Preprocessing beginning of the fragment instructions at offset: " + offset);
    }

    /**
     * <p>Efficiently fill with nonzero random data
     * Don't waste too much entropy or call random() too often.
     *
     * @param b the buffer to fill
     * @param off the index in b of the first byte to fill
     * @param len the number of bytes to fill, none of which will be zero
     * @since 0.8.5
     */
    private void fillRandomNonZero(byte[] b, int off, int len) {
        // get about as much as we think we will need, overestimate some
        final int est = len + (len / 128) + 3;
        // One call per outbound tunnel message, for up to ~1000 bytes. The buffer
        // is method-local and never escapes, so take it from the pool - from ONE
        // pool: SimpleByteCache keys its pools on the exact size, and len varies
        // continuously, so acquiring `est` would build ~1000 pools.
        final boolean pooled = est <= PAD_POOL_SIZE;
        final byte[] tmp = pooled ? SimpleByteCache.acquire(PAD_POOL_SIZE) : new byte[est];
        try {
            _context.random().nextBytes(tmp);
            int extra = len;
            for (int i = 0; i < len; i++) {
                while (tmp[i] == 0) {
                    if (extra < est)
                        tmp[i] = tmp[extra++];  // use from the extra we have at the end
                    else
                        tmp[i] = (byte)(_context.random().nextInt() & 0xFF);  // waste 3/4 of the entropy
                }
            }
            System.arraycopy(tmp, 0, b, off, len);
        } finally {
            if (pooled)
                SimpleByteCache.release(tmp);
        }
    }

    /**
     * <p>The single buffer size used for the padding pool above: the largest
     * overestimate fillRandomNonZero() asks for, given a full-size fragment.
     *
     * @since 0.9.72+
     */
    private static final int PAD_POOL_SIZE = (PREPROCESSED_SIZE - IV_SIZE - 5) + ((PREPROCESSED_SIZE - IV_SIZE - 5) / 128) + 3;

    /** <p>Is this a follow-up byte? */
    private static final byte MASK_IS_SUBSEQUENT = FragmentHandler.MASK_IS_SUBSEQUENT;
    /** <p>Is this the first fragment of a fragmented message? */
    private static final byte MASK_FRAGMENTED = FragmentHandler.MASK_FRAGMENTED;

    /** <p>Type bits of a tunnel fragment */
    private static final byte MASK_TUNNEL = (byte)(FragmentHandler.TYPE_TUNNEL << 5);
    /** <p>Type bits of a router fragment */
    private static final byte MASK_ROUTER = (byte)(FragmentHandler.TYPE_ROUTER << 5);

    /**
     * <p>Write the first fragment of a tunnel message.
     *
     * @param msg the pending gateway message
     * @param target the buffer to write the control byte and fragment body into
     * @param offset the starting offset
     * @return the new offset after writing
     */
    protected int writeFirstFragment(PendingGatewayMessage msg, byte[] target, int offset) {
        boolean fragmented = false;
        int instructionsLength = getInstructionsSize(msg);
        int payloadLength = msg.getData().length - msg.getOffset();
        if (offset + payloadLength + instructionsLength + IV_SIZE + 1 + 4 > PREPROCESSED_SIZE) {
            fragmented = true;
            instructionsLength += 4; // messageId
            payloadLength = PREPROCESSED_SIZE - IV_SIZE - 1 - 4 - instructionsLength - offset;
            if (payloadLength <= 0)
                throw new RuntimeException("Fragment too small! payloadLen=" + payloadLength
                                           + " target.length=" + target.length + " offset="+offset
                                           + " msg.length=" + msg.getData().length + " msg.offset=" + msg.getOffset()
                                           + " instructionsLength=" + instructionsLength + " for " + msg);
        }
        if (payloadLength <= 0)
            throw new RuntimeException("Full size too small! payloadLen=" + payloadLength
                                       + " target.length=" + target.length + " offset="+offset
                                       + " msg.length=" + msg.getData().length + " msg.offset=" + msg.getOffset()
                                       + " instructionsLength=" + instructionsLength + " for " + msg);

        // first fragment, or full message
        target[offset] = 0x0;
        if (msg.getToTunnel() != null)
            target[offset] |= MASK_TUNNEL;
        else if (msg.getToRouter() != null)
            target[offset] |= MASK_ROUTER;
        if (fragmented)
            target[offset] |= MASK_FRAGMENTED;

        if (_log.shouldDebug())
            _log.debug("CONTROL: " + Integer.toHexString(target[offset]));

        offset++;

        if (msg.getToTunnel() != null) {
            DataHelper.toLong(target, offset, 4, msg.getToTunnel().getTunnelId());
            offset += 4;
        }
        if (msg.getToRouter() != null) {
            System.arraycopy(msg.getToRouter().getData(), 0, target, offset, Hash.HASH_LENGTH);
            offset += Hash.HASH_LENGTH;
        }
        if (fragmented) {
            DataHelper.toLong(target, offset, 4, msg.getMessageId());
            if (_log.shouldDebug())
                _log.debug("Writing MsgID " + msg.getMessageId() + " at offset: " + offset);
            offset += 4;
        }
        DataHelper.toLong(target, offset, 2, payloadLength);
        offset += 2;
        System.arraycopy(msg.getData(), msg.getOffset(), target, offset, payloadLength);
        if (_log.shouldDebug())
            _log.debug("Initial fragment with MsgID " + msg.getMessageId() + " / " + msg.getFragmentNumber() + " / "
                       + (PREPROCESSED_SIZE - offset - payloadLength) + " / " + payloadLength);

        offset += payloadLength;

        msg.setOffset(msg.getOffset() + payloadLength);
        if (fragmented)
            msg.incrementFragmentNumber();
        return offset;
    }

    /**
     * <p>Write a subsequent fragment of a tunnel message.
     *
     * @param msg the pending gateway message
     * @param target the buffer to write the control byte and fragment body into
     * @param offset the starting offset
     * @return the new offset after writing
     */
    protected int writeSubsequentFragment(PendingGatewayMessage msg, byte[] target, int offset) {
        boolean isLast = true;

        int instructionsLength = getInstructionsSize(msg);
        int payloadLength = msg.getData().length - msg.getOffset();
        if (payloadLength + instructionsLength + IV_SIZE + 1 + 4 > PREPROCESSED_SIZE) {
            isLast = false;
            payloadLength = PREPROCESSED_SIZE - IV_SIZE - 1 - 4 - instructionsLength;
        }

        // first fragment, or full message
        target[offset] = 0x0;
        target[offset] |= MASK_IS_SUBSEQUENT;
        target[offset] |= (byte)(msg.getFragmentNumber() << 1); // max 63 fragments
        if (isLast)
            target[offset] |= 1;

        if (_log.shouldDebug())
            _log.debug("CONTROL: " + Integer.toHexString(target[offset]) + "/"
                       + Base64.encode(target, offset, 1) + " at offset: " + offset);

        offset++;

        DataHelper.toLong(target, offset, 4, msg.getMessageId());
        offset += 4;
        DataHelper.toLong(target, offset, 2, payloadLength);
        offset += 2;
        System.arraycopy(msg.getData(), msg.getOffset(), target, offset, payloadLength);
        if (_log.shouldDebug())
            _log.debug("Subsequent fragment -> MessageID: " + msg.getMessageId() +
                       " * Fragment: " + msg.getFragmentNumber() +
                       "\n* Offset: " + offset + " bytes * Payload: " + payloadLength + " bytes");
                       //+ Base64.encode(target, offset, payloadLength));

        offset += payloadLength;

        if (!isLast)
            msg.incrementFragmentNumber();
        msg.setOffset(msg.getOffset() + payloadLength);
        return offset;
    }

    /**
     * <p>Calculate the size of the instructions for a pending message.
     * Does NOT include 4 for the message ID if the message will be fragmented;
     * call {@link #getInstructionAugmentationSize} for that.
     *
     * @param msg the pending gateway message
     * @return generally 3 or 35 or 39 for first fragment, 7 for subsequent fragments.
     */
    protected static int getInstructionsSize(PendingGatewayMessage msg) {
        if (msg.getFragmentNumber() > 0)
            return 7;
        // control byte
        int header = 1;
        // tunnel ID
        if (msg.getToTunnel() != null)
            header += 4;
        // router hash
        if (msg.getToRouter() != null)
            header += 32;
        // size
        header += 2;

        return header;
    }

    /**
     * <p>Get the augmentation size for instructions if fragmentation is needed.
     *
     * @param msg the pending gateway message
     * @param offset the current offset
     * @param instructionsSize the current instructions size
     * @return 0 or 4
     */
    protected static int getInstructionAugmentationSize(PendingGatewayMessage msg, int offset, int instructionsSize) {
        int payloadLength = msg.getData().length - msg.getOffset();
        if (offset + payloadLength + instructionsSize + IV_SIZE + 1 + 4 > PREPROCESSED_SIZE) {
            // requires fragmentation, so include the messageId
            return 4;
        }
        return 0;
    }
}
