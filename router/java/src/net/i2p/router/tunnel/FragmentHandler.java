package net.i2p.router.tunnel;

import java.security.DigestException;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Base64;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.I2NPMessageHandler;
import net.i2p.data.i2np.UnknownI2NPMessage;
import net.i2p.router.RouterContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.ByteCache;
import net.i2p.util.HexDump;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Handle fragments at the endpoint of a tunnel, peeling off fully completed
 * I2NPMessages when they arrive, and dropping fragments if they take too long
 * to arrive.
 * <p>
 * When the gateway wants to deliver data through the tunnel it gathers zero or
 * more <a href="{@docRoot}/net/i2p/data/i2np/package-summary.html">I2NP</a>
 * messages, chooses how much padding to use, splits them across as many 1 KB
 * tunnel messages as they need, and writes in front of each message what the
 * tunnel endpoint should do with it. The payload of one tunnel message, before
 * encryption:
 * <table class="doc-table">
 * <caption>The tunnel message payload, as the gateway writes it</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-3</td><td>tunnel ID</td></tr>
 * <tr><td>4-19</td><td>IV</td></tr>
 * <tr><td>20-23</td><td>first 4 bytes of the SHA-256 of the rest of the payload
 * concatenated with the IV, using the IV as the endpoint will see it - the IV as
 * seen at the gateway for an inbound tunnel</td></tr>
 * <tr><td>24-x</td><td>random nonzero padding, terminated by a 0x00 byte</td></tr>
 * <tr><td>x-end</td><td>zero or more instruction / message pairs</td></tr>
 * </tbody>
 * </table>
 * <p>
 * The padding, if any, is always before the instruction and message pairs -
 * there is no provision for padding at the end. The pairs are what the endpoint
 * reads: each instruction travels with its own message, so one tunnel message
 * can hand a payload to this router, another to a different tunnel, and a third
 * to the router itself.
 * <p>
 * An instruction is one control byte plus only the fields its own flags call
 * for. The high bit separates a first or unfragmented message from a follow-on
 * fragment, and the rest of the byte says which of the remaining fields follow.
 * <table class="doc-table">
 * <caption>Control byte, first or unfragmented message, high bit 0</caption>
 * <thead><tr><th>Bits</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>7</td><td>follow-on fragment, must be 0</td></tr>
 * <tr><td>6-5</td><td>delivery type: 0 local, 1 tunnel, 2 router</td></tr>
 * <tr><td>4</td><td>delay included, unimplemented</td></tr>
 * <tr><td>3</td><td>fragmented</td></tr>
 * <tr><td>2</td><td>extended options, unimplemented</td></tr>
 * <tr><td>1-0</td><td>reserved</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Fields after the control byte, first or unfragmented message</caption>
 * <thead><tr><th>Size</th><th>Present when</th></tr></thead>
 * <tbody>
 * <tr><td>4 bytes</td><td>the delivery type is tunnel: the destination's tunnel ID</td></tr>
 * <tr><td>32 bytes</td><td>the delivery type is tunnel or router: the endpoint's router hash</td></tr>
 * <tr><td>1 byte</td><td>the delay flag is set, unimplemented: the high bit selects strict or
 * randomized, the low 7 bits are the delay as 2^value minutes</td></tr>
 * <tr><td>4 bytes</td><td>the fragmented flag is set: the message ID the fragments share</td></tr>
 * <tr><td>1 + n bytes</td><td>the extended options flag is set, unimplemented: the option
 * size in bytes, then that many bytes</td></tr>
 * <tr><td>2 bytes</td><td>always: the size of the I2NP message or of this fragment</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Control byte, follow-on fragment, high bit 1</caption>
 * <thead><tr><th>Bits</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>7</td><td>follow-on fragment, must be 1</td></tr>
 * <tr><td>6-1</td><td>fragment number</td></tr>
 * <tr><td>0</td><td>last fragment</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Fields after the control byte, follow-on fragment</caption>
 * <thead><tr><th>Size</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>4 bytes</td><td>the message ID defined by the first fragment</td></tr>
 * <tr><td>2 bytes</td><td>the size of this fragment</td></tr>
 * </tbody>
 * </table>
 * <p>
 * The I2NP message itself is in its standard form, and the preprocessed payload
 * is padded to a multiple of 16 bytes - with the tunnel ID and the IV the total
 * is 1028 bytes.
 *
 */
class FragmentHandler {
    /** <p>The router context. */
    protected final RouterContext _context;
    /** <p>The log. */
    protected final Log _log;
    /** <p>The messages being fragmented, by id. */
    private final Map<Integer, FragmentedMessage> _fragmentedMessages;
    /** <p>The receiver of the defragmented messages. */
    private final DefragmentedReceiver _receiver;
    /** <p>Messages fully sent or received. */
    private final AtomicInteger _completed = new AtomicInteger();
    /** <p>Messages that failed to send. */
    private final AtomicInteger _failed = new AtomicInteger();
    /** <p>True for the inbound handler. */
    private final boolean _isInbound;
    /**
     * <p>Fragment shape stats, resolved once. These are per verified fragment, and
     * addRateData(String) does a map lookup plus a synchronized Rate walk per call.
     * Declared by {@link TunnelDispatcher#registerFragmentStats} before any tunnel
     * is built, so the periods below are only a fallback.
     *
     * @since 0.9.72+
     */
    private static final long[] RATES = { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };
    /**
     * <p>{@code tunnel.smallFragments}: the excess padding bytes in verified fragments
     * that did not fill their block, the sign of suboptimal fragmentation.
     */
    private final RateStat _smallFragmentsStat;
    /** <p>{@code tunnel.fullFragments}: verified fragments that filled their block. */
    private final RateStat _fullFragmentsStat;
    /**
     * <p>Per-thread I2NP message reader, used for inbound data only.
     * <p>
     * I2NPMessageHandler is NOT threadsafe because it caches the message it last
     * parsed in an instance field that readMessage() and lastRead() share, and
     * a single FragmentHandler is called by every UDPHandle thread reading tunnel
     * messages.  One handler per thread keeps that state confined to the thread
     * that wrote it, and costs an allocation per thread rather than per message.
     *
     * @since 0.9.71+
     */
    private final ThreadLocal<I2NPMessageHandler> _inboundHandler;

    /** <p>Don't wait more than this long to completely receive a fragmented message. */
    static long MAX_DEFRAGMENT_TIME = 45*1000L;
    /**
     * <p>Maximum number of partially reassembled messages held at once. Entries
     * expire after MAX_DEFRAGMENT_TIME, but a peer that sends fragments for
     * many distinct message IDs faster than they expire would otherwise grow
     * the map without bound, so new messages are refused while the map is at
     * the limit and the remaining fragments of those messages are dropped.
     * <p>
     * This is a memory bound, not a throughput one. One in-progress message
     * holds a buffer per fragment slot, and each buffer is a full cache buffer
     * whatever the fragment's own length, so a handler's worst case is this cap
     * times the slots in {@link FragmentedMessage} times that buffer size: 1,024
     * was 64 MB per tunnel endpoint, which an attacker pays for with a few
     * hundred small messages. This is upstream's figure.
     *
     * @since 0.9.71+
     */
    static final int MAX_FRAGMENTED_MESSAGES = 128;
    /** <p>The cache supplying the write buffers. */
    private static final ByteCache _cache = ByteCache.getInstance(512, TrivialPreprocessor.PREPROCESSED_SIZE);

    /**
     * <p>For unit tests only, others use 3-arg constructor.
     *
     * @param context the router context
     * @param receiver callback that receives each fully reassembled message
     */
    public FragmentHandler(RouterContext context, DefragmentedReceiver receiver) {
        this(context, receiver, true);
    }

    /**
     * <p>Binds the given context and receiver, storing the inbound flag.
     *
     * @param context the router context
     * @param receiver the defragmented receiver
     * @param isInbound true for IBEP, false for OBEP
     */
    public FragmentHandler(RouterContext context, DefragmentedReceiver receiver, boolean isInbound) {
        _context = context;
        _log = context.logManager().getLog(FragmentHandler.class);
        _fragmentedMessages = new ConcurrentHashMap<>(16);
        _receiver = receiver;
        _isInbound = isInbound;
        _inboundHandler = ThreadLocal.withInitial(() -> new I2NPMessageHandler(_context));
        // all createRateStat in TunnelDispatcher
        _smallFragmentsStat = context.statManager().getOrCreateRateStat("tunnel.smallFragments",
                                                                        "Excess padding bytes seen in small fragments", "Tunnels",
                                                                        RATES);
        _fullFragmentsStat = context.statManager().getOrCreateRateStat("tunnel.fullFragments",
                                                                       "Maximum-size fragments received", "Tunnels",
                                                                       RATES);
    }

    /**
     * <p>Receive the raw preprocessed message at the endpoint, parsing out each
     * of the fragments, using those to fill various FragmentedMessages, and
     * sending the resulting I2NPMessages where necessary.  The received
     * fragments are all verified.
     *
     * @param preprocessed the preprocessed message as read from the transport
     * @param offset index in the buffer at which the message starts
     * @param length number of bytes of the message to process
     * @return ok (false if corrupt)
     */
    public boolean receiveTunnelMessage(byte[] preprocessed, int offset, int length) {
        boolean ok = verifyPreprocessed(preprocessed, offset, length);
        if (!ok) {
            if (_log.shouldWarn())
                _log.warnThrottled("fh-verify-preprocessed",
                                   "Unable to verify preprocessed tunnel data -> Dropping the message" +
                                   " * Buffer: " + preprocessed.length + " bytes" +
                                   "\n* Offset: " + offset + " bytes * Length: " + length + " bytes");
            _cache.release(new ByteArray(preprocessed));
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
            return false;
        }
        offset += HopProcessor.IV_LENGTH; // skip the IV
        offset += 4; // skip the hash segment
        int padding = 0;
        while (preprocessed[offset] != (byte)0x00) {
            offset++; // skip the padding
            if (offset >= TrivialPreprocessor.PREPROCESSED_SIZE) {
                _cache.release(new ByteArray(preprocessed));
                // padding-only message, this is allowed by the spec
                return false;
            }
            padding++;
        }
        offset++; // skip the final 0x00, terminating the padding
        if (_log.shouldDebug()) {
            _log.debug("Fragments begin at offset: " + offset + "; padding: " + padding);
        }
        try {
            while (offset < length) {
                int off = receiveFragment(preprocessed, offset, length);
                if (off < 0) {
                    _context.statManager().addRateData("tunnel.corruptMessage", 1);
                    if (_log.shouldWarn())
                        _log.warnThrottled("fh-corrupt-fragment",
                                           "Corrupt fragment received -> Fragment marker " + off +
                                           " * " + (_isInbound ? "Inbound" : "Outbound") + " tunnel endpoint");
                    return false;
                }
                offset = off;
            }
        } catch (ArrayIndexOutOfBoundsException aioobe) {
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
            if (_log.shouldDebug())
                _log.debug("Corrupt fragment received -> Offset: " + offset + " bytes", aioobe);
            else if (_log.shouldWarn())
                _log.warnThrottled("fh-corrupt-fragment-bounds",
                                   "Corrupt fragment received -> Stopped at offset " + offset + " bytes" +
                                   " * " + (_isInbound ? "Inbound" : "Outbound") + " tunnel endpoint");
            return false;
        } catch (NullPointerException npe) {
            if (_log.shouldDebug())
                _log.debug("Corrupt fragment received -> Offset: " + offset + " bytes", npe);
            else if (_log.shouldWarn())
                _log.warnThrottled("fh-corrupt-fragment-null",
                                   "Corrupt fragment received -> Null pointer at offset " + offset + " bytes" +
                                   " * " + (_isInbound ? "Inbound" : "Outbound") + " tunnel endpoint");
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
            return false;
        } catch (RuntimeException e) {
            if (_log.shouldWarn())
                _log.warn("Corrupt fragment received -> Runtime error at offset " + offset + " bytes" +
                          " * " + (_isInbound ? "Inbound" : "Outbound") + " tunnel endpoint" +
                          Log.errorWords(e));
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
            return false;
        } finally {
            // each of the FragmentedMessages populated make a copy out of the
            // payload, which they release separately, so we can release
            // immediately. This is certainly interesting, to wrap the
            // 1024-byte array in a new ByteArray in order to put it in the
            // pool, but it shouldn't cause any harm.
            _cache.release(new ByteArray(preprocessed));
        }
        return true;
    }

    /**
     * <p>Fragments received and complete.
     *
     * @return the number of fragments that completed
     */
    public int getCompleteCount() { return _completed.get(); }
    /**
     * <p>Fragments that failed.
     *
     * @return the number of fragments that failed
     */
    public int getFailedCount() { return _failed.get(); }

    /**
     * <p>Messages being reassembled right now, i.e. the entries in the map the
     * 128-message cap bounds. Package-visible for the tests that pin a refused
     * fragment leaving nothing behind.
     *
     * @return the number of partially reassembled messages
     * @since 0.9.72+
     */
    int getPendingCount() { return _fragmentedMessages.size(); }

    /**
     * <p>The two byte ranges the inbound verifier must hash, in the order they must
     * be fed to the digest: {payloadOffset, payloadLength, ivOffset, ivLength}.
     * <p>
     * The preprocessed buffer holds the IV at the front, but the spec hashes the
     * payload followed by the IV, so the IV range is returned second even though
     * it comes first in the buffer.  Hashing IV first would yield a different
     * digest and fail every message, so the order here is load-bearing.
     *
     * @param offset where this message's data starts within the buffer
     * @param validLength total number of bytes hashed, payload plus the IV
     * @param paddingEnd one past the final padding byte, i.e. where the payload starts
     * @return {payloadOffset, payloadLength, ivOffset, ivLength} in hash order
     * @since 0.9.71+
     */
    static int[] hashRanges(int offset, int validLength, int paddingEnd) {
        return new int[] { offset + paddingEnd, validLength - HopProcessor.IV_LENGTH,
                           0, HopProcessor.IV_LENGTH };
    }

    /**
     * <p>Verify that the preprocessed data hasn't been modified by checking the
     * H(payload+IV)[0:3] vs preprocessed[16:19], where payload is the data
     * after the padding.  Remember, the preprocessed data is formatted as
     * { IV + H[0:3] + padding + {instructions, fragment}* }.  The IV and the
     * payload are therefore not adjacent in the buffer, so the two ranges are
     * fed to the digest separately, payload first, avoiding a copy into a
     * contiguous staging buffer.
     *
     * @param preprocessed the preprocessed buffer holding this message's IV,
     *                     checksum, padding and fragment data
     * @param offset where this message's data starts within the buffer
     * @param length one past the last valid byte in the buffer
     * @return true if the recomputed H(payload+IV) matches the checksum stored
     *         in the buffer, false if it differs or the padding runs past the end
     * @throws RuntimeException if the SHA-256 digest computation fails
     */
    private boolean verifyPreprocessed(byte[] preprocessed, int offset, int length) {
        // now we need to verify that the message was received correctly
        int paddingEnd = HopProcessor.IV_LENGTH + 4;
        while (preprocessed[offset+paddingEnd] != (byte)0x00) {
            paddingEnd++;
            if (offset+paddingEnd >= length) {
                if (_log.shouldWarn())
                    _log.warn("Cannot verify the message -> The offset runs past the end"
                              + "\n* Offset: " + offset + " bytes * Length: " + length + " bytes"
                              + " * Padding end: " + paddingEnd + " bytes");
                return false;
            }
        }
        paddingEnd++; // skip the last

        int validLength = length - offset - paddingEnd + HopProcessor.IV_LENGTH;
        // The four digest ranges, inlined from hashRanges() - that helper allocates
        // an int[4] per tunnel message, and it stays for the unit test that pins
        // the ordering
        int payloadOff = offset + paddingEnd;
        int payloadLen = validLength - HopProcessor.IV_LENGTH;
        byte[] v = SimpleByteCache.acquire(Hash.HASH_LENGTH);
        MessageDigest digest = _context.sha().acquire();
        try {
            digest.update(preprocessed, payloadOff, payloadLen);
            digest.update(preprocessed, 0, HopProcessor.IV_LENGTH);
            digest.digest(v, 0, Hash.HASH_LENGTH);
        } catch (DigestException de) {
            throw new RuntimeException(de);
        } finally {
            _context.sha().release(digest);
        }

        boolean eq = DataHelper.eq(v, 0, preprocessed, offset + HopProcessor.IV_LENGTH, 4);
        if (!eq) {
            if (_log.shouldWarn()) {
                // One entry, not two: the two lines named the same event, and the
                // second claimed "no matching endpoint", which is a different
                // message from the dispatcher
                _log.warn("Corrupt tunnel message -> Verification fails"
                          + "\n* Checksum: " + Base64.encode(preprocessed, offset+HopProcessor.IV_LENGTH, 4)
                          + " != " + Base64.encode(v, 0, 4)
                          + " * Offset: " + offset + " bytes * Pad bytes: " + (paddingEnd-(HopProcessor.IV_LENGTH+4)-1)
                          + " * Length: " + length + " bytes");
            }
        }
        SimpleByteCache.release(v);

        if (eq) {
            int excessPadding = paddingEnd - (HopProcessor.IV_LENGTH + 4 + 1);
            if (excessPadding > 0) { // suboptimal fragmentation
                if (_smallFragmentsStat != null)
                    _smallFragmentsStat.addData(excessPadding);
            } else {
                if (_fullFragmentsStat != null)
                    _fullFragmentsStat.addData(1);
            }
        }

        return eq;
    }

    /** <p>Is this a follow-up byte? */
    static final byte MASK_IS_SUBSEQUENT = (byte)(1 << 7);
    /** <p>How this should be delivered. Shift right 5 to get TYPE_*. */
    static final byte MASK_TYPE = (byte)(3 << 5);
    /** <p>Is this the first fragment of a fragmented message? */
    static final byte MASK_FRAGMENTED = (byte)(1 << 3);
    /** <p>Are there follow-up headers? UNIMPLEMENTED. */
    static final byte MASK_EXTENDED = (byte)(1 << 2);
    /** <p>For subsequent fragments, which bits contain the fragment number? */
    private static final int MASK_FRAGMENT_NUM = (byte)((1 << 7) - 2); // 0x7E;

    /** <p>Local delivery. */
    static final short TYPE_LOCAL = 0;
    /** <p>Tunnel delivery. */
    static final short TYPE_TUNNEL = 1;
    /** <p>Router delivery. */
    static final short TYPE_ROUTER = 2;
    /** <p>Undefined delivery. */
    static final short TYPE_UNDEF = 3;

    /**
     * <p>The offset for the next byte after the received fragment, or -1 on error.
     *
     * @param preprocessed the preprocessed buffer holding the fragment
     * @param offset where the fragment starts within the buffer
     * @param length one past the last valid byte in the buffer
     * @return the offset for the next byte after the received fragment or -1 on error
     * @throws RuntimeException if a subsequent fragment carries a negative message id
     */
    private int receiveFragment(byte[] preprocessed, int offset, int length) {
        if (0 == (preprocessed[offset] & MASK_IS_SUBSEQUENT))
            return receiveInitialFragment(preprocessed, offset, length);
        else
            return receiveSubsequentFragment(preprocessed, offset, length);
    }

    /**
     * <p>Handle the initial fragment in a message (or a full message, if it fits).
     *
     * @param preprocessed the preprocessed buffer holding the fragment
     * @param offset where the fragment starts within the buffer
     * @param length one past the last valid byte in the buffer
     * @return offset after reading the full fragment or -1 on error
     */
    private int receiveInitialFragment(byte[] preprocessed, int offset, int length) {
        if (_log.shouldDebug())
            _log.debug("Initial fragment begins at " + offset + " for " + length + " bytes");
        int type = (preprocessed[offset] & MASK_TYPE) >>> 5;
        boolean fragmented = (0 != (preprocessed[offset] & MASK_FRAGMENTED));
        boolean extended = (0 != (preprocessed[offset] & MASK_EXTENDED));
        offset++;

        TunnelId tunnelId = null;
        Hash router = null;
        long messageId = -1;

        if (type == TYPE_TUNNEL) {
            if (offset + 4 > length)
                return -1;
            long id = DataHelper.fromLong(preprocessed, offset, 4);
            // i2pd 2.19 bug? 0 will throw IAE.
            // message checked and discarded below.
            // don't throw so we can process the other fragments if any, if they're from a different message
            if (id != 0)
                tunnelId = new TunnelId(id);
            offset += 4;
        }
        if ( (type == TYPE_ROUTER) || (type == TYPE_TUNNEL) ) {
            if (offset + Hash.HASH_LENGTH > length)
                return -1;
            router = Hash.create(preprocessed, offset);
            offset += Hash.HASH_LENGTH;
        }
        if (fragmented) {
            if (offset + 4 > length)
                return -1;
            messageId = DataHelper.fromLong(preprocessed, offset, 4);
            if (_log.shouldDebug())
                _log.debug("Reading a tunnel message -> MsgID: " + messageId + " * Offset: " + offset + " bytes"
                           + " * Type: " + type
                           + "\n* Router: "
                           + (router != null ? '[' + router.toShortBase64() + ']' : "n/a")
                           + " * Tunnel ID: " + tunnelId);
            offset += 4;
        }
        if (extended) {
            if (offset >= length)
                return -1;
            int extendedSize = preprocessed[offset] & 0xff;
            offset++;
            offset += extendedSize; // we don't interpret these yet, but skip them for now
            if (offset > length)
                return -1;
        }

        if (offset + 2 > length)
            return -1;
        int size = (int)DataHelper.fromLong(preprocessed, offset, 2);
        offset += 2;
        // A size that cannot fit in what is left of the message is refused here,
        // before any reassembly state exists. A fragment that gets as far as the
        // map and is then rejected leaves an entry no timer will ever clear, and
        // 128 of those close defragmentation at this endpoint for good.
        if (size <= 0 || size > length - offset)
            return -1;

        if (type == TYPE_UNDEF) {
            // do this after the above since we have to return offset
            // no uses for TYPE_LOCAL yet
            // OutboundTunnelEndpoint doesn't check for null Hash, passes it
            // to OutboundMessageDistributor.distribute() which will NPE
            if (_log.shouldWarn())
                _log.warnThrottled("fh-unsupported-delivery-type",
                                   "Dropping a message at the tunnel endpoint -> Unsupported delivery " +
                                   "instruction type " + type +
                                   "\n* Endpoint: " + (_isInbound ? "Inbound" : "Outbound"));
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
        } else if (type == TYPE_TUNNEL && tunnelId == null) {
            // do this after the above since we have to return offset
            // i2pd 2.19 bug? see above
            if (_log.shouldWarn())
                _log.warnThrottled("fh-delivery-to-tunnel-0",
                                   deliveryToTunnel0(router, fragmented, messageId, size, _isInbound));
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
        } else if (fragmented) {
            final long fMessageId = messageId;
            FragmentedMessage msg = getOrCreate((int) messageId, fMessageId);
            if (msg == null) {
                // too many messages reassembling at once; drop the fragment,
                // the sender will give up and retry
                if (_log.shouldDebug())
                    _log.debug("Dropping fragment of message " + messageId + "; " +
                               _fragmentedMessages.size() + " messages in progress");
            } else {
                // synchronized is required, fragments may be arriving in different threads
                synchronized(msg) {
                    // Arm the removal before the fragment is stored, so an entry in
                    // the map always has an event that will take it out again - the
                    // 45 second sweep is the only thing that bounds this map.
                    if (msg.getExpireEvent() == null) {
                        RemoveFailed evt = new RemoveFailed(msg);
                        msg.setExpireEvent(evt);
                        if (_log.shouldDebug())
                            _log.debug("The fragments will be dropped in " +
                                       DataHelper.formatDuration(MAX_DEFRAGMENT_TIME) +
                                       " (MsgID " + messageId + ")");
                        evt.schedule(MAX_DEFRAGMENT_TIME);
                    }
                    boolean ok = msg.receive(preprocessed, offset, size, false, router, tunnelId);
                    if (!ok) return -1;
                    if (msg.isComplete()) {
                        _fragmentedMessages.remove((int) messageId);
                        msg.getExpireEvent().cancel();
                        receiveComplete(msg);
                    }
                }
            }
        } else {
            // Unfragmented
            // synchronized not required
            // always complete, never an expire event
            receiveComplete(preprocessed, offset, size, router, tunnelId);
        }

        offset += size;

        return offset;
    }

    /**
     * <p>The warning for a delivery instruction that names tunnel 0, which no tunnel
     * has and no peer should send - the comment above the caller attributes it to
     * an i2pd 2.19 bug. It is throttled to one line per window, so what it prints
     * is all the operator gets.
     * <p>
     * The delivery type is left out on purpose: the caller only reaches here for
     * {@link #TYPE_TUNNEL}, so printing it says nothing, and printing the byte at
     * the current offset - which is what this used to do - prints whatever the
     * peer's payload happened to contain. The hash is the 6-character base64 form,
     * because that is the form the console log viewer links as a router; the
     * 8-character base32 form links as a lease set, which is a different object.
     * The label follows the endpoint: at an inbound gateway the hash is the
     * gateway we are delivering on behalf of, at an outbound endpoint it is the
     * destination we are delivering to.
     *
     * @param router the router the instruction names, never null here
     * @param fragmented whether the fragment carries a message id
     * @param messageId the reassembly id, only meaningful when fragmented
     * @param size the fragment's payload size in bytes
     * @param inbound true at an inbound gateway, false at an outbound endpoint
     * @return the two-line entry, with each line under 100 characters
     * @since 0.9.72+
     */
    static String deliveryToTunnel0(Hash router, boolean fragmented, long messageId, int size,
                                    boolean inbound) {
        return "Dropping messages at the tunnel endpoint -> Delivery instruction to tunnel 0" +
               "\n* " + (inbound ? "Gateway" : "Target") + ": [" + router.toShortBase64() + "]" +
               " * Fragmented: " + fragmented +
               (fragmented ? " * Message ID: " + messageId : "") +
               " * Size: " + size + " bytes";
    }

    /**
     * <p>Determine whether another message may begin reassembling given how many
     * are already in progress. Refused messages are dropped until older ones
     * complete or expire, which bounds the memory a single peer can pin.
     *
     * @param activeCount messages currently being reassembled
     * @return true if a new message may be started
     * @since 0.9.71+
     */
    static boolean mayStartNewFragmentedMessage(int activeCount) {
        return activeCount < MAX_FRAGMENTED_MESSAGES;
    }

    /**
     * <p>Get the message being reassembled for the given ID, starting it if this
     * is its first fragment. Refuses to start a new message while the map is
     * at its cap; fragments of messages already in progress are always accepted
     * so an existing reassembly can still finish.
     *
     * @param messageId the message ID
     * @param fMessageId the message ID as a long, for the new message
     * @return the message, or null if a new message may not be started
     * @since 0.9.71+
     */
    FragmentedMessage getOrCreate(int messageId, long fMessageId) {
        FragmentedMessage msg = _fragmentedMessages.get(messageId);
        if (msg != null) {return msg;}
        // The cap is checked inside the mapping function, not in front of it. The
        // fragments of one message arrive on different tunnel threads, so two
        // creators that both tested the size before inserting each added an entry
        // on top of the other's, and the map settles above the cap by however many
        // threads raced. computeIfAbsent runs the function under the map's own lock
        // for that bucket, and a null result records no mapping at all.
        return _fragmentedMessages.computeIfAbsent(messageId, k -> {
            if (!mayStartNewFragmentedMessage(_fragmentedMessages.size())) {
                // Registered in TunnelDispatcher.initializeStats(). The stat must be
                // declared with createRequiredRateStat, not createRateStat: the
                // latter is a no-op unless stat.full is set, and StatManager
                // silently discards addRateData for an unregistered stat.
                _context.statManager().addRateData("tunnel.fragmentMapFull", 1);
                return null;
            }
            return new FragmentedMessage(_context, fMessageId);
        });
    }

    /**
     * <p>Handle a fragment beyond the initial fragment in a message.
     *
     * @param preprocessed the preprocessed buffer holding the fragment
     * @param offset where the fragment starts within the buffer
     * @param length one past the last valid byte in the buffer
     * @return offset after reading the full fragment or -1 on error
     * @throws RuntimeException if the fragment's message id is negative
     */
    private int receiveSubsequentFragment(byte[] preprocessed, int offset, int length) {
        if (_log.shouldDebug())
            _log.debug("Subsequent fragment begins at " + offset + " for " + length + " bytes");
        // 1 flag byte, 4 message id bytes, 2 size bytes
        if (length - offset < 7)
            return -1;
        int fragmentNum = ((preprocessed[offset] & MASK_FRAGMENT_NUM) >>> 1);
        boolean isLast = (0 != (preprocessed[offset] & 1));
        offset++;

        long messageId = DataHelper.fromLong(preprocessed, offset, 4);
        offset += 4;

        int size = (int)DataHelper.fromLong(preprocessed, offset, 2);
        offset += 2;

        if (messageId < 0)
            throw new RuntimeException("Preprocessed message was invalid [messageId: " + messageId + "; size:"
                                       + size + "; offset: " + offset + "; fragment:" + fragmentNum);

        // Refused before the reassembly slot is created, so a fragment that
        // cannot be stored never leaves an entry behind that no timer will clear
        if (fragmentNum <= 0 || size <= 0 || size > length - offset)
            return -1;

        final long fMessageId = messageId;
        FragmentedMessage msg = getOrCreate((int) messageId, fMessageId);
        if (msg == null) {
            // too many messages reassembling at once; drop the fragment,
            // the sender will give up and retry
            if (_log.shouldDebug())
                _log.debug("Dropping fragment of message " + messageId + "; " +
                           _fragmentedMessages.size() + " messages in progress");
            offset += size;
            return offset;
        }

        // synchronized is required, fragments may be arriving in different threads
        synchronized(msg) {
            // Arm the removal before the fragment is stored, so an entry in the map
            // always has an event that will take it out again
            if (msg.getExpireEvent() == null) {
                RemoveFailed evt = new RemoveFailed(msg);
                msg.setExpireEvent(evt);
                if (_log.shouldDebug())
                    _log.debug("The fragments will be dropped in " +
                               DataHelper.formatDuration(MAX_DEFRAGMENT_TIME) +
                               " (MsgID " + msg.getMessageId() + "/" + fragmentNum + ")");
                evt.schedule(MAX_DEFRAGMENT_TIME);
            }
            boolean ok = msg.receive(fragmentNum, preprocessed, offset, size, isLast);
            if (!ok) return -1;

            if (msg.isComplete()) {
                _fragmentedMessages.remove((int) messageId);
                msg.getExpireEvent().cancel();
                _context.statManager().addRateData("tunnel.fragmentedComplete", msg.getFragmentCount(), msg.getLifetime());
                receiveComplete(msg);
            }
        }

        offset += size;
        return offset;
    }

    /**
     * <p>Handles a fully received message.
     *
     * @param msg the complete message
     */
    private void receiveComplete(FragmentedMessage msg) {
        if (msg == null)
            return;
        _completed.incrementAndGet();
        byte[] data = null;
        try {
            // toByteArray destroys the contents of the message completely
            data = msg.toByteArray();
            if (data == null) {
                if (_log.shouldDebug()) {
                    _log.debug("Reassembling the fragments produced no bytes -> Message dropped" +
                               msg.idString() + "\n* " + msg.detailString());
                } else if (_log.shouldWarn()) {
                    _log.warn("Reassembling the fragments produced no bytes -> Message dropped" +
                              msg.idString());
                }
                return;
            }
            if (_log.shouldDebug())
                _log.debug("Reassembled the fragments into a message -> Size: " + data.length +
                           " bytes" + msg.idString());

            I2NPMessage m;
            if (_isInbound) {
                m = _inboundHandler.get().readMessage(data);
            } else {
                int utype = data[0] & 0xff;
                m = new UnknownI2NPMessage(_context, utype);
                m.readBytes(data, utype, 1);
            }
            if (m == null) {
                if (_log.shouldDebug()) {
                    _log.debug("Reassembling the fragments produced no message -> Bytes dropped" +
                               msg.idString() + "\n* " + msg.detailString());
                } else if (_log.shouldWarn()) {
                    _log.warn("Reassembling the fragments produced no message -> Bytes dropped" +
                              msg.idString());
                }
                return;
            }
            _receiver.receiveComplete(m, msg.getTargetRouter(), msg.getTargetTunnel());
        } catch (I2NPMessageException ime) {
            // The reason is the finding here, so it is the arrow's target, and the
            // warn line stays on one line. The fragment tally is not: toByteArray()
            // above released the fragments, so it reports the slots empty, and the
            // message is complete by construction at this call site, so it would
            // also say "Completed" beside "Fragment 0: missing". It is debug
            // material, beside the dump.
            if (_log.shouldDebug()) {
                // The warn line, with the reassembly state and the dump below it.
                _log.debug(Log.packRow("Malformed defragmented message -> Dropping it",
                                       msg.idSegment(), Log.errorSegment(ime)) +
                           "\n* " + msg.detailString() +
                           "\n* DUMP:\n* " + HexDump.dump(data, 0, Math.min(data.length, 64)));
            } else if (_log.shouldWarn()) {
                // The reason is the finding, so it is a segment and not a parenthetical,
                // and it is of unknown length and may carry an arrow of its own - the packer
                // moves it to a continuation line instead of running the row past the page,
                // which is what 31 of these rows in 9h52m did at 162 characters.
                _log.warn(Log.packRow("Malformed defragmented message -> Dropping it",
                                      msg.idSegment(), Log.errorSegment(ime)));
            }
        }
    }

    /**
     * <p>Zero-copy reception of an unfragmented message.
     *
     * @param data the buffer holding the message payload, bad bounds drop it
     * @param offset where the payload starts in data, negative drops it
     * @param len the payload length in bytes, 0 or less drops it
     * @param router the destination router hash from the delivery instructions, null if none
     * @param tunnelId the destination tunnel id, null if none
     */
    private void receiveComplete(byte[] data, int offset, int len, Hash router, TunnelId tunnelId) {
        if (data == null || offset < 0 || len <= 0 || offset + len > data.length) {
            if (_log.shouldWarn())
                _log.warn("Receiving an unfragmented message" + (router != null ? " from [" +
                          router.toShortBase64() + "]" : "") +
                          " -> Bad data bounds, dropping it");
            _context.statManager().addRateData("tunnel.corruptMessage", 1);
            return;
        }
        _completed.incrementAndGet();
        try {
            if (_log.shouldDebug()) {
                _log.debug("Received unfragmented message (" + len + " bytes) " +
                           (router != null ? "from [" + router.toShortBase64() + "]" : ""));
            }

            I2NPMessage m;
            if (_isInbound) {
                I2NPMessageHandler h = _inboundHandler.get();
                h.readMessage(data, offset, len);
                m = h.lastRead();
            } else {
                int utype = data[offset++] & 0xff;
                m = new UnknownI2NPMessage(_context, utype);
                m.readBytes(data, utype, offset, len - 1);
            }
            if (m == null) {
                if (_log.shouldWarn())
                    _log.warn("Receiving an unfragmented message" + (router != null ? " from [" +
                              router.toShortBase64() + "]" : "") +
                              " -> The handler read no message, dropping the bytes");
                _context.statManager().addRateData("tunnel.corruptMessage", 1);
                return;
            }
            _receiver.receiveComplete(m, router, tunnelId);
        } catch (I2NPMessageException ime) {
            if (_log.shouldWarn()) {
                _log.warn("Receiving an unfragmented message" + (router != null ? " from [" +
                          router.toShortBase64() + "]" : "") +
                          " -> Malformed, dropping it (" + DataHelper.messageOf(ime) + ")");
            }
        }
    }

    /**
     * <p>Receive messages out of the tunnel endpoint.  There should be a single
     * instance of this object per tunnel so that it can tell what tunnel various
     * messages come in on (e.g. to prevent DataMessages arriving from anywhere
     * other than the client's inbound tunnels).
     *
     */
    public interface DefragmentedReceiver {
        /**
         * <p>Receive a fully formed I2NPMessage out of the tunnel.
         *
         * @param msg the reassembled I2NP message
         * @param toRouter where we are told to send the message (null means locally)
         * @param toTunnel where we are told to send the message (null means locally or to the specified router)
         */
        public void receiveComplete(I2NPMessage msg, Hash toRouter, TunnelId toTunnel);
    }

    /** <p>Removes a failed message after a delay. */
    private class RemoveFailed extends SimpleTimer2.TimedEvent {
        /** <p>The message to remove. */
        private final FragmentedMessage _msg;

        /**
         * <p>Schedules the removal of one message.
         *
         * @param msg the message to remove
         */
        public RemoveFailed(FragmentedMessage msg) {
            super(_context.simpleTimer2());
            _msg = msg;
        }

        public void timeReached() {
            boolean removed;
            removed = (null != _fragmentedMessages.remove((int) _msg.getMessageId()));
            synchronized (_msg) {
                if (removed && !_msg.getReleased()) {
                    _failed.incrementAndGet();
                    if (_log.shouldDebug())
                        _log.debug("Dropping incomplete fragmented message " + _msg);
                    else if (_log.shouldInfo())
                        _log.info("Dropping incomplete fragmented message (MsgID " + _msg.getMessageId() + ")");
                    _context.statManager().addRateData("tunnel.fragmentedDropped", _msg.getFragmentCount(), _msg.getLifetime());
                    _msg.failed();
                } else {
                    // succeeded before timeout
                }
            }
        }

    }
}
