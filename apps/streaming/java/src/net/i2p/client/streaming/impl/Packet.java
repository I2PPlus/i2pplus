package net.i2p.client.streaming.impl;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Date;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Signature;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.Log;

/**
 * <p>This contains solely the data that goes out on the wire,
 * including the local and remote port which is embedded in
 * the I2CP overhead, not in the packet itself.
 * This is the class used for inbound packets.
 * For local state saved for outbound packets, see the PacketLocal extension.
 * <p>
 * Contain a single packet transferred as part of a streaming connection.
 * The data format is as follows:<ul>
 * <li>{@link #getSendStreamId sendStreamId} [4 byte value]</li>
 * <li>{@link #getReceiveStreamId receiveStreamId} [4 byte value]</li>
 * <li>{@link #getSequenceNum sequenceNum} [4 byte unsigned integer]</li>
 * <li>{@link #getAckThrough ackThrough} [4 byte unsigned integer]</li>
 * <li>number of NACKs [1 byte unsigned integer]</li>
 * <li>that many {@link #getNacks NACKs}</li>
 * <li>{@link #getResendDelay resendDelay} [1 byte integer]</li>
 * <li>flags [2 byte value]</li>
 * <li>option data size [2 byte integer]</li>
 * <li>option data specified by those flags [0 or more bytes]</li>
 * <li>payload [remaining packet size]</li>
 * </ul>
 * <p>The flags field above specifies some metadata about the packet, and in
 * turn may require certain additional data to be included.  The flags are
 * as follows (with any data structures specified added to the options area
 * in the given order):</p><ol>
 * <li>{@link #FLAG_SYNCHRONIZE}: no option data</li>
 * <li>{@link #FLAG_CLOSE}: no option data</li>
 * <li>{@link #FLAG_RESET}: no option data</li>
 * <li>{@link #FLAG_SIGNATURE_INCLUDED}: {@link net.i2p.data.Signature}</li>
 * <li>{@link #FLAG_SIGNATURE_REQUESTED}: no option data</li>
 * <li>{@link #FLAG_FROM_INCLUDED}: {@link net.i2p.data.Destination}</li>
 * <li>{@link #FLAG_DELAY_REQUESTED}: 2 byte integer</li>
 * <li>{@link #FLAG_MAX_PACKET_SIZE_INCLUDED}: 2 byte integer</li>
 * <li>{@link #FLAG_PROFILE_INTERACTIVE}: no option data</li>
 * <li>{@link #FLAG_ECHO}: no option data</li>
 * <li>{@link #FLAG_NO_ACK}: no option data - set on the SYN and on every
 * retransmit of it, because there is nothing to acknowledge yet
 * ({@link #setAckThrough(long)} with a negative value sets it)</li>
 * </ol>
 * <p>If the signature is included, it uses the Destination's DSA key
 * to sign the entire header and payload with the space in the options
 * for the signature being set to all zeroes.</p>
 * <p>If the sequenceNum is 0 and the SYN is not set, this is a plain ACK
 * packet that should not be ACKed</p>
 * <p>
 * NOTE: All setters unsynchronized.
 */
class Packet {
    /**
     * <p>Session the packet travels over, set at construction.
     */
    protected final I2PSession _session;
    /** <p>Stream id used for sending. */
    private long _sendStreamId;
    /** <p>Stream id used for receiving. */
    private long _receiveStreamId;
    /** <p>Sequence number of the packet. */
    private long _sequenceNum;
    /** <p>Highest sequence number acknowledged. */
    private long _ackThrough;
    /**
     * <p>Sequence numbers the sender has not had acknowledged.
     */
    protected long[] _nacks;
    /** <p>Time to wait before resending, in ms. */
    private int _resendDelay;
    /** <p>The packet flags. */
    private int _flags;
    /** <p>The data carried by the packet. */
    private ByteArray _payload;
    /** <p>True once the signature was verified. */
    private boolean _sigVerified;
    /**
     * <p>Where the signature option's bytes sit inside the packet as it was signed,
     * always {@code _signedOffset} plus the fixed header and the option bytes that
     * precede the signature. Zero when the packet was not read from a buffer.
     */
    private int _sigRegionOffset;
    /**
     * <p>Buffer the packet was read from, the bytes we verify the signature against.
     * Null until {@link #readPacket} records it.
     */
    private byte[] _signedBuffer;
    /**
     * <p>Start of the packet inside {@link #_signedBuffer}.
     */
    private int _signedOffset;
    /**
     * <p>Byte count of the packet inside {@link #_signedBuffer}, from
     * {@link #_signedOffset}.
     */
    private int _signedLength;
    /**
     * <p>Destination's signature on the packet, when that option is included.
     */
    protected Signature _optionSignature;
    /**
     * <p>Number of option bytes the signature occupied in the packet we read,
     * or 0 when unknown (a locally built packet, where the signature length
     * follows from the signing key anyway).
     */
    private int _optionSigLen;
    /**
     * <p>Sending destination, when that option is included.
     */
    protected Destination _optionFrom;
    /** <p>Delay option requested by the peer. */
    private int _optionDelay;
    /** <p>Max payload option requested by the peer. */
    private int _optionMaxSize;
    /**
     * <p>The transient signing key of the peer, the three fields that
     * follow it are for offline signatures.
     * When the offline signature's transient key stops being valid.
     */
    protected long _transientExpires;
    /**
     * <p>Destination's signature made with the transient key of an offline block.
     */
    protected Signature _offlineSignature;
    /**
     * <p>Ephemeral signing public key taken from the offline signing block.
     */
    protected SigningPublicKey _transientSigningPublicKey;
    /** <p>The local streaming port. */
    private int _localPort;
    /** <p>The remote streaming port. */
    private int _remotePort;

    /**
     * <p>The receiveStreamId will be set to this when the packet doesn't know
     * what ID will be assigned by the remote peer (aka this is the initial
     * synchronize packet).
     */
    public static final long STREAM_ID_UNKNOWN = 0L;

    /**
     * <p>Largest stream ID the 32-bit field can carry.
     */
    public static final long MAX_STREAM_ID = 0xFFFFFFFFL;

    /**
     * <p>This packet is creating a new socket connection (if the receiveStreamId
     * is STREAM_ID_UNKNOWN) or it is acknowledging a request to
     * create a connection and in turn is accepting the socket.
     */
    public static final int FLAG_SYNCHRONIZE = (1 << 0);
    /**
     * <p>The sender of this packet will not be sending any more payload data.
     */
    public static final int FLAG_CLOSE = (1 << 1);
    /**
     * <p>This packet is being sent to signify that the socket does not exist
     * (or, if in response to an initial synchronize packet, that the
     * connection was refused).
     */
    public static final int FLAG_RESET = (1 << 2);
    /**
     * <p>This packet contains a DSA signature from the packet's sender.  This
     * signature is within the packet options.  All synchronize packets must
     * have this flag set.
     */
    public static final int FLAG_SIGNATURE_INCLUDED = (1 << 3);
    /**
     * <p>This packet wants the recipient to include signatures on subsequent
     * packets sent to the creator of this packet.
     */
    public static final int FLAG_SIGNATURE_REQUESTED = (1 << 4);
    /**
     * <p>This packet includes the full I2P destination of the packet's sender.
     * The initial synchronize packet must have this flag set.
     */
    public static final int FLAG_FROM_INCLUDED = (1 << 5);
    /**
     * <p>This packet includes an explicit request for the recipient to delay
     * sending any packets with data for a given amount of time.
     */
    public static final int FLAG_DELAY_REQUESTED = (1 << 6);
    /**
     * <p>This packet includes a request that the recipient not send any
     * subsequent packets with payloads greater than a specific size.
     * If not set and no prior value was delivered, the maximum value
     * will be assumed (approximately 32KB).
     */
    public static final int FLAG_MAX_PACKET_SIZE_INCLUDED = (1 << 7);
    /**
     * <p>If set, this packet is travelling as part of an interactive flow,
     * meaning it is more lag sensitive than throughput sensitive.  aka
     * send data ASAP rather than waiting around to send full packets.
     */
    public static final int FLAG_PROFILE_INTERACTIVE = (1 << 8);
    /**
     * <p>If set, this packet is a ping (if sendStreamId is set) or a
     * ping reply (if receiveStreamId is set).
     */
    public static final int FLAG_ECHO = (1 << 9);

    /**
     * <p>If set, the sender does not want this packet acknowledged, and
     * {@link #getAckThrough()} reports -1 instead of 0. A SYN and its retransmits
     * set it, because at that point the sender has nothing of the peer's to
     * acknowledge.
     */
    public static final int FLAG_NO_ACK = (1 << 10);

    /**
     * <p>If set, an offline signing block is in the options.
     * @since 0.9.39
     */
    public static final int FLAG_SIGNATURE_OFFLINE = (1 << 11);

    /**
     * <p>DEFAULT_MAX_SIZE. 32768 is the value we advertise, matching mainline's
     * encodable 32768; the 2-byte max-size wire field itself carries up to
     * 65535 (read back unsigned), but a 16-bit-unfriendly value like 128K
     * would truncate to 0 on the way out.
     */
    public static final int DEFAULT_MAX_SIZE = 32*1024;

    /**
     * <p>Maximum number of NACKed sequence numbers in one packet. The NACK count
     * is a single byte on the wire, so a longer list wraps the count — 300
     * becomes 44 — and the receiver mis-parses the remaining NACK bytes as
     * options or payload. NACK generation caps itself here; the write path
     * asserts the same bound.
     * @since 0.9.72+
     */
    static final int MAX_NACKS = 255;
    /**
     * <p>Largest delay in milliseconds a peer may request before being choked.
     */
    protected static final int MAX_DELAY_REQUEST = 65535;
    /**
     * <p>Delay request at or above which the peer is treated as choked.
     */
    public static final int MIN_DELAY_CHOKE = 60001;
    /**
     * <p>Delay sent to a choked peer, asking it to pause roughly a minute.
     */
    public static final int SEND_DELAY_CHOKE = 61000;

    /**
     * <p>Smallest possible streaming packet - the fixed header, with no NACKs, no
     * options and no payload. A receive shorter than this cannot carry the fields
     * {@code readPacket()} reads, so it is a malformed packet, not a small one.
     */
    static final int MIN_HEADER_BYTES = 22;

    /**
     * <p>Does no initialization.
     * See {@link #readPacket} for inbound packets, and the setters for outbound packets.
     *
     * @param session the session this packet is sent or received on, or null
     *                before one is assigned
     */
    public Packet(I2PSession session) {_session = session;}

    /**
     * <p>Return the session this packet belongs to.
     *
     * @return the session the packet is sent or received on
     * @since 0.9.21
     */
    public I2PSession getSession() {return _session;}

    /** <p>True once the send stream id is set. */
    private boolean _sendStreamIdSet = false;

    /**
     * <p>Stream we send data to the peer on.
     * @return stream ID we use to send data
     */
    public long getSendStreamId() {return _sendStreamId;}

    /**
     * <p>Stream the peer will receive data on.
     * @param id the send stream ID to set
     * @throws RuntimeException if the send stream ID has already been set to a different value
     */
    public void setSendStreamId(long id) {
        // allow resetting to the same id (race)
        if ((_sendStreamIdSet) && (_sendStreamId > 0) && _sendStreamId != id)
            throw new RuntimeException("Send stream ID already set [" + _sendStreamId + ", " + id + "]");
        _sendStreamIdSet = true;
        _sendStreamId = id;
    }

    /** <p>True once the receive stream id is set. */
    private boolean _receiveStreamIdSet = false;

    /**
     * <p>
     * Stream the replies should be sent on. This should be 0 if the connection is still being built.
     * @return stream ID we use to get data, zero if the connection is still being built.
     */
    public long getReceiveStreamId() {return _receiveStreamId;}

    /**
     * <p>Stream the peer will send replies on.
     * @param id the receive stream ID to set
     * @throws RuntimeException if the receive stream ID has already been set to a different value
     */
    public void setReceiveStreamId(long id) {
        // allow resetting to the same id (race)
        if ((_receiveStreamIdSet) && (_receiveStreamId > 0) && _receiveStreamId != id)
            throw new RuntimeException("Receive stream ID already set [" + _receiveStreamId + ", " + id + "]");
        _receiveStreamIdSet = true;
        _receiveStreamId = id;
    }

    /**
     * <p>0-indexed sequence number for this Packet in the sendStream.
     * @return 0-indexed sequence number for current Packet in current sendStream
     */
    public long getSequenceNum() {return _sequenceNum;}

    /**
     * <p>Sequence number to set.
     * @param num the sequence number to set
     */
    public void setSequenceNum(long num) {_sequenceNum = num;}

    /**
     * <p>The highest packet sequence number that received on the receiveStreamId.
     * This field is ignored on the initial connection packet
     * (where receiveStreamId is the unknown id) or if FLAG_NO_ACK is set.
     *
     * @return The highest packet sequence number received on receiveStreamId, or -1 if FLAG_NO_ACK
     */
    public long getAckThrough() {
        if (isFlagSet(FLAG_NO_ACK)) {return -1;}
        else {return _ackThrough;}
    }

    /**
     * <p>ACK-through value to set; if &lt; 0, sets FLAG_NO_ACK.
     * @param id the ack through value to set, if &lt; 0 sets FLAG_NO_ACK
     */
    public void setAckThrough(long id) {
        if (id < 0) {setFlag(FLAG_NO_ACK);}
        _ackThrough = id;
    }

    /**
     * <p>List of packet sequence numbers below the {@link #getAckThrough()} value
     * have not been received.  this may be null.
     * <p>
     * Warning: This is different than getNACKs() in {@link PacketLocal}.
     *
     * @return List of packet sequence numbers not ACKed, or null if there are none.
     */
    public long[] getNacks() {return _nacks;}

    /**
     * <p>NACK list to set.
     * @param nacks list of packet sequence numbers not ACKed, or null if there are none.
     */
    public void setNacks(long[] nacks) {_nacks = nacks;}

    /**
     * <p>How long is the creator of this packet going to wait before
     * resending this packet (if it hasn't yet been ACKed).  The
     * value is seconds since the packet was created.
     * <p>
     * Unused.
     * Broken before release 0.7.8
     * Not to be used without sanitizing for huge values.
     * Setters from options did not divide by 1000, and the options default
     * is 1000, so the value sent in the 1-byte field was always
     * 1000 &amp; 0xff = 0xe8 = 232.
     *
     * @return Delay before resending a packet in seconds.
     */
    public int getResendDelay() {return _resendDelay;}

    /**
     * <p>Unused.
     * Broken before release 0.7.8
     * See above.
     *
     * @param numSeconds the resend delay in seconds, ignored by this release
     */
    public void setResendDelay(int numSeconds) {_resendDelay = numSeconds;}

    /**
     * <p>Largest payload a streaming packet may carry, in bytes.
     */
    public static final int MAX_PAYLOAD_SIZE = 32*1024;

    /**
     * <p>Actual payload of the message, may be null.
     * @return the payload of the message, null if none.
     */
    public ByteArray getPayload() {return _payload;}

    /**
     * <p>Payload to set.
     * @param payload the payload to set, or null to clear
     * @throws IllegalArgumentException if the payload exceeds MAX_PAYLOAD_SIZE
     */
    public void setPayload(ByteArray payload) {
        _payload = payload;
        if ((payload != null) && (payload.getValid() > MAX_PAYLOAD_SIZE))
            throw new IllegalArgumentException("Too large payload: " + payload.getValid());
    }

    /**
     * <p>Payload size in bytes.
     * @return the size of the payload in bytes, or 0 if no payload
     */
    public int getPayloadSize() {
        return (_payload == null ? 0 : _payload.getValid());
    }

    /** <p>No-op, payload buffers are garbage-collected, not pooled. */
    public void releasePayload() { /* no-op */ }

    /**
     * <p>Allocate a MAX_PAYLOAD_SIZE buffer for this packet.
     * @return a new ByteArray of MAX_PAYLOAD_SIZE for this packet
     */
    public ByteArray acquirePayload() {
        _payload = new ByteArray(new byte[Packet.MAX_PAYLOAD_SIZE]);
        return _payload;
    }

    /**
     * <p>Is a particular flag set on this packet?
     * @param flag bitmask of any flag(s)
     * @return true if set, false if not.
     */
    public boolean isFlagSet(int flag) {return 0 != (_flags & flag);}

    /**
     * <p>Marks the flag(s) set.
     * @param flag bitmask of any flag(s)
     */
    public void setFlag(int flag) {_flags |= flag;}

    /**
     * <p>Marks the flag(s) set or clear.
     * @param flag bitmask of any flag(s)
     * @param set true to set, false to clear
     */
    public void setFlag(int flag, boolean set) {
        if (set) {_flags |= flag;}
        else {_flags &= ~flag;}
    }

    /**
     * <p>Replace the entire flag word.
     * @param flags the flags to set
     */
    private void setFlags(int flags) {_flags = flags;}

    /**
     * <p>The signature on the packet (only included if the flag for it is set)
     * <p>
     * Warning, may be typed wrong on incoming packets for EdDSA
     * before {@link #verifySignature} is called.
     *
     * @return signature on the packet if the flag for signatures is set
     */
    public Signature getOptionalSignature() {return _optionSignature;}

    /**
     * <p>This also sets flag FLAG_SIGNATURE_INCLUDED.
     *
     * @param sig the signature to attach to the packet, or null to clear it and
     * drop the flag
     */
    public void setOptionalSignature(Signature sig) {
        setFlag(FLAG_SIGNATURE_INCLUDED, sig != null);
        _optionSignature = sig;
    }

    /**
     * <p>Sender of the packet, only included if the flag for it is set.
     * @return the sending Destination
     */
    public Destination getOptionalFrom() {return _optionFrom;}

    /**
     * <p>Transient signing public key, only if an offline signing block was included, else null.
     *
     * @return the transient signing public key
     * @since 0.9.39
     */
    public SigningPublicKey getTransientSPK() {return _transientSigningPublicKey;}

    /**
     * <p>How many milliseconds the sender of this packet wants the recipient
     * to wait before sending any more data (only valid if the flag for it is
     * set).
     * @return How long the sender wants the recipient to wait before sending any more data in ms.
     */
    public int getOptionalDelay() {return _optionDelay;}

    /**
     * <p>Caller must also call setFlag(FLAG_DELAY_REQUESTED).
     *
     * @param delayMs how long the sender should be asked to wait in ms, clamped
     * to 0..MAX_DELAY_REQUEST
     */
    public void setOptionalDelay(int delayMs) {
        if (delayMs > MAX_DELAY_REQUEST) {_optionDelay = MAX_DELAY_REQUEST;}
        else if (delayMs < 0) {_optionDelay = 0;}
        else {_optionDelay = delayMs;}
    }

    /**
     * <p>What is the largest payload the sender of this packet wants to receive?
     *
     * @return Maximum payload size sender can receive (MRU) or zero if unset
     */
    public int getOptionalMaxSize() {return _optionMaxSize;}

    /**
     * <p>This also sets flag FLAG_MAX_PACKET_SIZE_INCLUDED.
     *
     * @param numBytes the largest payload the sender should be told it may
     * receive, or 0 to unset the flag
     */
    public void setOptionalMaxSize(int numBytes) {
        setFlag(FLAG_MAX_PACKET_SIZE_INCLUDED, numBytes > 0);
        _optionMaxSize = numBytes;
    }

    /**
     * <p>Local port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getLocalPort() {return _localPort;}

    /**
     * <p>Must be called to change the port, not set by readPacket()
     * as the port is out-of-band in the I2CP header.
     *
     * @param port the local port to record, I2PSession.PORT_UNSPECIFIED (0) for
     *             unspecified or PORT_ANY (0) for any
     * @since 0.8.9
     */
    public void setLocalPort(int port) {_localPort = port;}

    /**
     * <p>Remote port.
     * @return Default I2PSession.PORT_UNSPECIFIED (0) or PORT_ANY (0)
     * @since 0.8.9
     */
    public int getRemotePort() {return _remotePort;}

    /**
     * <p>Must be called to change the port, not set by readPacket()
     * as the port is out-of-band in the I2CP header.
     *
     * @param port the remote port to record, I2PSession.PORT_UNSPECIFIED (0) for
     *             unspecified or PORT_ANY (0) for any
     * @since 0.8.9
     */
    public void setRemotePort(int port) {_remotePort = port;}

    /**
     * <p>Write the packet to the buffer (starting at the offset) and return
     * the number of bytes written.
     *
     * @param buffer bytes to write to a destination
     * @param offset starting point in the buffer to send
     * @return Count actually written
     * @throws IllegalStateException if a required option is missing
     */
    public int writePacket(byte[] buffer, int offset) throws IllegalStateException {
        return writePacket(buffer, offset, 0);
    }

    /**
     * <p>Write the packet to the buffer, leaving room for a fake signature if requested.
     * @param buffer bytes to write to a destination
     * @param offset starting point in the buffer to send
     * @param fakeSigLen if 0, include the real signature in _optionSignature;
     *                   if nonzero, leave space for that many bytes
     * @return the number of bytes written
     * @throws IllegalStateException if a required option is missing
     */
    protected int writePacket(byte[] buffer, int offset, int fakeSigLen) throws IllegalStateException {
        int cur = offset;
        DataHelper.toLong(buffer, cur, 4, (_sendStreamId >= 0 ? _sendStreamId : STREAM_ID_UNKNOWN));
        cur += 4;
        DataHelper.toLong(buffer, cur, 4, (_receiveStreamId >= 0 ? _receiveStreamId : STREAM_ID_UNKNOWN));
        cur += 4;
        DataHelper.toLong(buffer, cur, 4, _sequenceNum > 0 ? _sequenceNum : 0);
        cur += 4;
        DataHelper.toLong(buffer, cur, 4, _ackThrough > 0 ? _ackThrough : 0);
        cur += 4;
        if (_nacks != null) {
            // The count field is one byte; generation caps the list at
            // MAX_NACKS, and anything longer here would wrap the count and
            // corrupt the rest of the packet for the receiver.
            int nackCount = Math.min(_nacks.length, MAX_NACKS);
            buffer[cur++] = (byte) nackCount;
            for (int i = 0; i < nackCount; i++) {
                DataHelper.toLong(buffer, cur, 4, _nacks[i]);
                cur += 4;
            }
        } else {buffer[cur++] = 0;}
        buffer[cur++] = _resendDelay > 0 ? ((byte) _resendDelay) : 0;
        DataHelper.toLong(buffer, cur, 2, _flags);
        cur += 2;

        int optionSize = 0;
        if (isFlagSet(FLAG_DELAY_REQUESTED)) {optionSize += 2;}
        if (isFlagSet(FLAG_FROM_INCLUDED)) {optionSize += _optionFrom.size();}
        if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED)) {optionSize += 2;}
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
            optionSize += 6;
            optionSize += _transientSigningPublicKey.length();
            optionSize += _offlineSignature.length();
        }
        if (isFlagSet(FLAG_SIGNATURE_INCLUDED)) {
            if (fakeSigLen > 0) {optionSize += fakeSigLen;}
            else if (_optionSignature != null) {optionSize += _optionSignature.length();}
            else {throw new IllegalStateException();}
        }

        DataHelper.toLong(buffer, cur, 2, optionSize);
        cur += 2;

        if (isFlagSet(FLAG_DELAY_REQUESTED)) {
            DataHelper.toLong(buffer, cur, 2, _optionDelay > 0 ? _optionDelay : 0);
            cur += 2;
        }
        if (isFlagSet(FLAG_FROM_INCLUDED)) {cur += _optionFrom.writeBytes(buffer, cur);}
        if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED)) {
            DataHelper.toLong(buffer, cur, 2, _optionMaxSize > 0 ? _optionMaxSize : DEFAULT_MAX_SIZE);
            cur += 2;
        }
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
                DataHelper.toLong(buffer, cur, 4, _transientExpires / 1000);
                cur += 4;
                DataHelper.toLong(buffer, cur, 2, _transientSigningPublicKey.getType().getCode());
                cur += 2;
                int len = _transientSigningPublicKey.length();
                System.arraycopy(_transientSigningPublicKey.getData(), 0, buffer, cur, len);
                cur += len;
                len = _offlineSignature.length();
                System.arraycopy(_offlineSignature.getData(), 0, buffer, cur, len);
                cur += len;
            }
        if (isFlagSet(FLAG_SIGNATURE_INCLUDED)) {
            if (fakeSigLen == 0 && _optionSignature != null) {
                // we're signing (or validating)
                System.arraycopy(_optionSignature.getData(), 0, buffer, cur, _optionSignature.length());
                cur += _optionSignature.length();
            } else {
                Arrays.fill(buffer, cur, cur + fakeSigLen, (byte)0x0);
                cur += fakeSigLen;
            }
        }

        ByteArray payload = _payload;
        if (payload != null) {
            try {
                System.arraycopy(payload.getData(), payload.getOffset(), buffer, cur, payload.getValid());
            } catch (ArrayIndexOutOfBoundsException aioobe) {
                String error = "payload.length: " + payload.getValid() + " buffer.length: " + buffer.length + " cur: " + cur;
                I2PAppContext context = I2PAppContext.getCurrentContext();
                if (context != null) {
                    Log l = context.logManager().getLog(Packet.class);
                    l.log(Log.ERROR,error,aioobe);
                } else {
                    System.err.println(error);
                    aioobe.printStackTrace(System.out);
                }
                throw aioobe;
            }
            cur += payload.getValid();
        }

        return cur - offset;
    }

    /**
     * <p>Size of this packet if written to a buffer.
     *
     * @param keyType the signing key's type, or null when it is not known yet
     * @return How large the current packet would be
     *         the same way {@link #writePacket} will write it
     */
    int writtenSize(SigType keyType) {
        int size = 22;

        if (_nacks != null) {size += 4 * Math.min(_nacks.length, MAX_NACKS);} // matches the write path's cap
        if (isFlagSet(FLAG_DELAY_REQUESTED)) {size += 2;}
        if (isFlagSet(FLAG_FROM_INCLUDED)) {size += _optionFrom.size();}
        if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED)) {size += 2;}
        if (isFlagSet(FLAG_SIGNATURE_INCLUDED)) {size += signatureSpaceLen(keyType);}
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
            size += 6;
            size += _transientSigningPublicKey.length();
            size += _offlineSignature.length();
        }

        if (_payload != null) {size += _payload.getValid();}

        return size;
    }

    /**
     * <p>How many option bytes to reserve for the signature when this packet is
     * written, which is also how many bytes the signature covers.
     * <p>For a packet read from the network this is the number of option bytes
     * the signature really occupied. That can be more than the signature
     * length: without a FROM field the type is guessed from the option bytes
     * left over (streaming spec, "Flags and Option Data Fields"), so a sender
     * that padded the signature region makes the region look like a longer
     * signature type. The padding is not signature data, but it is covered by
     * the signature and has to be reproduced for verification to succeed.
     *
     * @param keyType the signing key's type, or null when it is not known yet
     * @return option bytes to reserve for the signature, 0 if there is none
     */
    int signatureSpaceLen(SigType keyType) {
        if (!isFlagSet(FLAG_SIGNATURE_INCLUDED)) {return 0;}
        if (_optionSigLen > 0) {return _optionSigLen;}
        if (keyType != null) {return keyType.getSigLen();}
        return _optionSignature != null ? _optionSignature.length() : 0;
    }

    /**
     * <p>Whether the router can sign with this key type.
     *
     * @param spk non-null
     * @return true if we have a crypto provider for the key's signature type
     */
    private static boolean keyTypeAvailable(SigningPublicKey spk) {
        SigType type = spk.getType();
        return type != null && type.isAvailable();
    }

    /**
     * <p>Recast the signature to the signing key's type when the bytes we read are
     * long enough to be a signature of that type.
     * <p>{@link #readPacket} cannot know the signature type when the packet
     * carries no FROM field - a stray CLOSE or RESET packet - and guesses it
     * from the option length. That guess is wrong whenever another type shares
     * the length (ECDSA_SHA256_P256 and all the EdDSA types are 64 bytes) and
     * whenever the sender padded the signature region, in which case the
     * signature is the leading {@code type.getSigLen()} bytes and the rest is
     * signed padding.
     *
     * @param type the signing key's type, non-null
     * @return true if {@link #_optionSignature} is of that type afterwards,
     *         false if the bytes read cannot be a signature of that type
     */
    boolean alignSignatureToType(SigType type) {
        if (_optionSignature == null || type == null) {return false;}
        if (_optionSignature.getType() == type) {return true;}
        byte[] data = _optionSignature.getData();
        int sigLen = type.getSigLen();
        if (data == null || data.length < sigLen) {return false;}
        _optionSignature = new Signature(type, Arrays.copyOf(data, sigLen));
        return true;
    }


    /**
     * <p>Read the packet from the buffer (starting at the offset) and return
     * the number of bytes read.
     *
     * @param buffer packet buffer containing the data
     * @param offset index into the buffer to start reading
     * @param length how many bytes within the buffer past the offset are
     *               part of the packet?
     *
     * @throws IllegalArgumentException if the buffer is too small for the
     *                                  declared length, or the header is shorter than the minimum
     * @throws IndexOutOfBoundsException if the data ends mid-packet
     */
    public void readPacket(byte[] buffer, int offset, int length) throws IllegalArgumentException {
        if (buffer.length - offset < length)
            throw new IllegalArgumentException("Buffer too short * Buffer: " + buffer.length +
                                               "B * Offset: " + offset + " * Packet: " + length + "B");
        if (length < MIN_HEADER_BYTES)
            throw new IllegalArgumentException("Too small for its " + MIN_HEADER_BYTES + "B header");
        // Remember where the packet came from, so verifySignature() can hash these
        // same bytes instead of rebuilding the packet in a scratch buffer.
        _signedBuffer = buffer;
        _signedOffset = offset;
        _signedLength = length;
        int cur = offset;
        setSendStreamId(DataHelper.fromLong(buffer, cur, 4));
        cur += 4;
        setReceiveStreamId(DataHelper.fromLong(buffer, cur, 4));
        cur += 4;
        setSequenceNum(DataHelper.fromLong(buffer, cur, 4));
        cur += 4;
        setAckThrough(DataHelper.fromLong(buffer, cur, 4));
        cur += 4;
        int numNacks = buffer[cur] & 0xff;
        cur++;
        if (length < MIN_HEADER_BYTES + numNacks * 4)
            throw new IllegalArgumentException("Too small for " + numNacks + " NACKs");
        if (numNacks > 0) {
            long[] nacks = new long[numNacks];
            for (int i = 0; i < numNacks; i++) {
                nacks[i] = DataHelper.fromLong(buffer, cur, 4);
                cur += 4;
            }
            setNacks(nacks);
        } else {setNacks(null);}
        setResendDelay(buffer[cur] & 0xff);
        cur++;
        setFlags((int)DataHelper.fromLong(buffer, cur, 2));
        cur += 2;

        int optionSize = (int)DataHelper.fromLong(buffer, cur, 2);
        cur += 2;

        if (length < MIN_HEADER_BYTES + numNacks * 4 + optionSize) {
            throw new IllegalArgumentException("Too small for " + numNacks + " NACKs and " +
                                               optionSize + "B of options");
        }

        int payloadBegin = cur + optionSize;
        // payloadBegin is an absolute index into buffer while length is the packet
        // length from offset, so the end of the packet is offset + length. Using
        // length alone truncates the payload by offset bytes for any read that
        // does not start at 0.
        int payloadSize = offset + length - payloadBegin;
        if ((payloadSize < 0) || (payloadSize > MAX_PAYLOAD_SIZE)) {
            throw new IllegalArgumentException("length: " + length + " offset: " + offset + " begin: " + payloadBegin);
        }

        // skip ahead to the payload
        _payload = new ByteArray(buffer, payloadBegin, payloadSize);

        // ok now let's go back and deal with the options.
        // Every read below is bounded by payloadBegin — the end of the
        // declared option region — so a hostile packet whose flags demand
        // options its optionSize cannot hold fails here instead of reading
        // payload bytes as option bytes or running off the packet end.
        if (isFlagSet(FLAG_DELAY_REQUESTED)) {
            if (cur + 2 > payloadBegin)
                throw new IllegalArgumentException("Options too small for delay");
            setOptionalDelay((int)DataHelper.fromLong(buffer, cur, 2));
            cur += 2;
        }
        if (isFlagSet(FLAG_FROM_INCLUDED)) {
            try (ByteArrayInputStream bais = new ByteArrayInputStream(buffer, cur, offset + length - cur)) {
                Destination optionFrom = Destination.create(bais);
                cur += optionFrom.size();
                if (cur > payloadBegin)
                    throw new IllegalArgumentException("FROM option exceeds option region");
                _optionFrom = optionFrom;
            } catch (IOException ioe) {
                throw new IllegalArgumentException("BAD from field", ioe);
            } catch (DataFormatException dfe) {
                throw new IllegalArgumentException("BAD from field", dfe);
            } catch (IndexOutOfBoundsException ioobe) {
                throw new IllegalArgumentException("BAD from field", ioobe);
            }
        }
        if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED)) {
            if (cur + 2 > payloadBegin)
                throw new IllegalArgumentException("Options too small for max size");
            setOptionalMaxSize((int)DataHelper.fromLong(buffer, cur, 2));
            cur += 2;
        }
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
            if (cur + 6 > payloadBegin)
                throw new IllegalArgumentException("Options too small for offline signature");
            _transientExpires = DataHelper.fromLong(buffer, cur, 4) * 1000;
            cur += 4;
            int itype = (int) DataHelper.fromLong(buffer, cur, 2);
            cur += 2;
            SigType type = SigType.getByCode(itype);
            if (type == null || !type.isAvailable()) {
                throw new IllegalArgumentException("Unsupported transient Signature Type: " + itype);
            }
            _transientSigningPublicKey = new SigningPublicKey(type);
            byte[] buf = new byte[_transientSigningPublicKey.length()];
            if (cur + buf.length > payloadBegin)
                throw new IllegalArgumentException("Options too small for transient key");
            System.arraycopy(buffer, cur, buf, 0, buf.length);
            _transientSigningPublicKey.setData(buf);
            cur += buf.length;
            if (_optionFrom != null) {type = _optionFrom.getSigningPublicKey().getType();}
            else {throw new IllegalArgumentException("Offline packet without FROM option");}
            _offlineSignature = new Signature(type);
            buf = new byte[_offlineSignature.length()];
            if (cur + buf.length > payloadBegin)
                throw new IllegalArgumentException("Options too small for offline signature");
            System.arraycopy(buffer, cur, buf, 0, buf.length);
            _offlineSignature.setData(buf);
            cur += buf.length;
        }
        if (isFlagSet(FLAG_SIGNATURE_INCLUDED)) {
            Signature optionSignature;
            int siglen;
            // Where the signature option's bytes sit inside the buffer being read -
            // the region verifySignature() zeroes before hashing.
            _sigRegionOffset = cur;
            if (_optionFrom != null) {
                SigType type;
                if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {type = _transientSigningPublicKey.getType();}
                else {type = _optionFrom.getSigningPublicKey().getType();}
                optionSignature = new Signature(type);
                siglen = optionSignature.length();
            } else {
                // super cheat for now, look for correct type,
                // assume no more options. If we add to the options
                // we will have to ask the manager.
                // We will get this wrong for Ed25519, same length as P256...
                // See verifySignature() below where we will recast the signature to
                // the correct type if necessary
                siglen = payloadBegin - cur;
                SigType type = null;
                for (SigType t : SigType.values()) {
                    if (t.getSigLen() == siglen) {
                        type = t;
                        break;
                    }
                }
                if (type == null) {
                    if (siglen < Signature.SIGNATURE_BYTES) {
                        throw new IllegalArgumentException("Unknown Signature Type (Size: " + siglen + " bytes)");
                    }
                    type = SigType.DSA_SHA1;
                }
                optionSignature = new Signature(type);
            }
            if (cur + siglen > payloadBegin)
                throw new IllegalArgumentException("Options too small for signature (" + siglen + " bytes)");
            byte[] buf = new byte[optionSignature.length()];
            System.arraycopy(buffer, cur, buf, 0, buf.length);
            optionSignature.setData(buf);
            setOptionalSignature(optionSignature);
            // Keep the option length separate from the signature length: the type
            // above is only a guess, and any bytes it did not account for are
            // still covered by the signature.
            _optionSigLen = siglen;
        }
    }

    /**
     * <p>Determine whether the signature on the data is valid.
     * Packet MUST have a FROM option or will return false.
     *
     * @param ctx the context supplying the DSA engine and logger
     * @param buffer data to validate with signature, or null to use our own buffer.
     * @return true if the signature exists and validates against the data,
     *         false otherwise.
     * @since 0.9.39
     */
    public boolean verifySignature(I2PAppContext ctx, byte[] buffer) {
        return verifySignature(ctx, null, buffer);
    }

    /**
     * <p>Determine whether the signature on the data is valid.
     *
     * @param ctx the context supplying the DSA engine and logger
     * @param altSPK Signing key to verify with, ONLY if there is no FROM field in this packet.
     *               May be the SPK from a FROM field or offline sig field from a previous packet on this connection.
     *               Ignored if this packet contains a FROM option block.
     *               Null ok if none available.
     * @param buffer data to validate with signature, or null to use our own buffer.
     * @return true if the signature exists and validates against the data,
     *         false otherwise.
     */
    public boolean verifySignature(I2PAppContext ctx, SigningPublicKey altSPK, byte[] buffer) {
        if (_sigVerified) {return true;}
        if (!isFlagSet(FLAG_SIGNATURE_INCLUDED)) {return false;}
        if (_optionSignature == null) {return false;}
        SigningPublicKey spk = _optionFrom != null ? _optionFrom.getSigningPublicKey() : altSPK;
        // prevent receiveNewSyn() ... !active ... sendReset() ... verifySignature ... NPE
        if (spk == null) {return false;}
        // checked up front, the offline signature is verified with this key too
        if (!keyTypeAvailable(spk)) {
            logNoKeyType(ctx, spk);
            return false;
        }
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
            if (!checkOfflineSignature(ctx, spk)) {return false;}
            // the transient key signs the packet, so it decides the signature
            // type - it need not be the type of the session key
            spk = _transientSigningPublicKey;
        }
        return verifyWithKey(ctx, spk, buffer);
    }

    /**
     * <p>Check the offline signature block, which the session key signs over the
     * expiry and the transient key.
     *
     * @param ctx the context supplying the clock and logger
     * @param spk the session's signing key, non-null
     * @return true if the offline signature is present, unexpired and valid
     */
    private boolean checkOfflineSignature(I2PAppContext ctx, SigningPublicKey spk) {
        if (_transientExpires < ctx.clock().now()) {
            Log l = ctx.logManager().getLog(Packet.class);
            if (l.shouldWarn()) {l.warn("Offline signature expired " + toString());}
            return false;
        }
        try (ByteArrayStream baos = new ByteArrayStream(6 + _transientSigningPublicKey.length())) {
            DataHelper.writeLong(baos, 4, _transientExpires / 1000);
            DataHelper.writeLong(baos, 2, _transientSigningPublicKey.getType().getCode());
            _transientSigningPublicKey.writeBytes(baos);
            if (!baos.verifySignature(ctx, _offlineSignature, spk)) {
                Log l = ctx.logManager().getLog(Packet.class);
                if (l.shouldWarn()) {l.warn("Offline signature failed on " + toString());}
                return false;
            }
            return true;
        } catch (IOException ioe) {return false;}
        catch (DataFormatException dfe) {return false;}
    }

    /**
     * <p>Can the signature be checked against the bytes we received, without
     * rebuilding the packet first?
     * <p>Only for a packet read off the wire, one that is actually signed, and
     * whose length matches what {@link #writtenSize} says we would write for it.
     * That last test is the same one the rebuild path applies when it compares
     * what it wrote with the size it counted, so a packet we cannot reproduce,
     * with more NACKs than {@link #MAX_NACKS} or an option block holding bytes we
     * do not parse, stays on the old path and is refused exactly as it was.
     *
     * @param size the byte count to hash, from {@link #writtenSize}
     * @param sigSpace the option bytes the signature occupies, from
     *                 {@link #signatureSpaceLen}
     * @return true to zero the received signature region and hash it where it lies
     */
    boolean canHashInPlace(int size, int sigSpace) {
        return _signedBuffer != null &&
               sigSpace > 0 &&
               size == _signedLength &&
               _sigRegionOffset >= _signedOffset &&
               _sigRegionOffset + sigSpace <= _signedOffset + _signedLength;
    }

    /**
     * <p>Rebuild the packet as it was signed and check the signature against it.
     * Split out of {@link #verifySignature} so that one is only about picking
     * the key to verify with.
     *
     * @param ctx the context supplying the DSA engine and logger
     * @param spk the key that signed the packet, non-null
     * @param buffer scratch space for the rebuild path, may be null; not used at
     *               all when the received bytes can be hashed where they lie
     * @return true if the signature is valid
     */
    private boolean verifyWithKey(I2PAppContext ctx, SigningPublicKey spk, byte[] buffer) {
        if (!keyTypeAvailable(spk)) {
            logNoKeyType(ctx, spk);
            return false;
        }
        SigType type = spk.getType();
        // Fixup of the signature if readPacket() guessed the type wrong, which is
        // what happens on a close or reset packet with no FROM option. Done
        // before anything is sized, since the guess decides the byte count.
        if (!alignSignatureToType(type)) {
            Log l = ctx.logManager().getLog(Packet.class);
            if (l.shouldWarn()) {l.warn("Signature of " + _optionSigLen + " option bytes is not a " + type
                                       + " signature, cannot verify " + toString());}
            return false;
        }

        int size = writtenSize(type);
        int sigSpace = signatureSpaceLen(type);
        byte[] buf;
        int off;
        byte[] saved = null;
        if (canHashInPlace(size, sigSpace)) {
            // Zero the region and hash the packet where it lies instead of writing
            // out a second copy of it: the bytes hashed are then exactly the ones
            // the peer signed, and up to MAX_PAYLOAD_SIZE bytes of copy and a
            // scratch buffer are saved on every verified data packet. The region
            // goes back before we return, so the packet is unchanged for whoever
            // reads its payload next.
            buf = _signedBuffer;
            off = _signedOffset;
            // The reader already copied these exact option bytes into the signature
            // it parsed, so that copy is the restore source and no scratch array is
            // needed. It only covers the whole region when the option length and the
            // signature length agree; any padding the type guess did not account for
            // is kept in a copy instead.
            byte[] sigBytes = _optionSignature.getData();
            if (sigBytes.length == sigSpace) {
                saved = sigBytes;
            } else {
                saved = new byte[sigSpace];
                System.arraycopy(buf, _sigRegionOffset, saved, 0, sigSpace);
            }
            Arrays.fill(buf, _sigRegionOffset, _sigRegionOffset + sigSpace, (byte) 0x0);
        } else {
            buf = buffer;
            if (buf == null || size > buf.length) {buf = new byte[size];}
            // Rebuild the packet with zeroes where the signature goes, which is what
            // the sender signed over. signatureSpaceLen() keeps this the same length
            // writtenSize() counted, including any option bytes the signature type
            // guess did not cover.
            int written = writePacket(buf, 0, sigSpace);
            if (written != size) {
                // Neither our bug nor the sender's: we cannot reproduce the option
                // block, so the range to hash is unknown. Refuse to verify rather than
                // hash the wrong bytes, and let the caller report the dropped packet.
                // A WARN, not an ERROR, because the input is untrusted and this
                // repeats for every packet from the same peer.
                Log l = ctx.logManager().getLog(Packet.class);
                if (l.shouldWarn()) {
                    l.warn(optionBlockRow(type, sigSpace, written, size, toString()));
                }
                return false;
            }
            off = 0;
        }

        boolean ok;
        try {
            ok = ctx.dsa().verifySignature(_optionSignature, buf, off, size, spk);
        } catch (IllegalArgumentException iae) {
            // sigtype mismatch
            Log l = ctx.logManager().getLog(Packet.class);
            l.warnThrottled("packet-signature-illegal-type",
                            signatureTypeRow(iae.getMessage(), toString()));
            ok = false;
        } finally {
            if (saved != null) {
                System.arraycopy(saved, 0, buf, _sigRegionOffset, sigSpace);
            }
        }
        if (ok) {_sigVerified = true;}
        else {
            Log l = ctx.logManager().getLog(Packet.class);
            l.warnThrottled("packet-signature-failed",
                            signatureFailRow(spk.toString(), toString()));
        }
        return ok;
    }

    /**
     * <p>The row for a packet whose option block we cannot rebuild, so the bytes the
     * sender signed over are unknown and the signature cannot be checked at all.
     * <p>Hand-joined the row named the sizes in prose - "Wrote 40 of 52 bytes for EdDSA
     * signature of 12 option bytes, cannot verify" - and glued the packet onto the end of
     * the sentence with no separator between them.
     *
     * @param sigType the signature type the packet declares
     * @param sigSpace the signature space that type implies, in bytes
     * @param written the length our rebuild came out at, in bytes
     * @param size the length the packet arrived at, in bytes
     * @param packet the packet itself, as {@code formatAsString()} renders it
     * @return the row, never null
     * @since 0.9.72+
     */
    static String optionBlockRow(SigType sigType, int sigSpace, int written, int size,
                                 String packet) {
        return Log.packRow("Cannot rebuild the option block of a received packet" +
                           " -> Refusing to verify its signature",
                           "Signature: " + sigType + " over " + sigSpace + " bytes",
                           "Rebuilt: " + written + " of " + size + " bytes",
                           packet);
    }

    /**
     * <p>The row for a signature the verifier rejected out of hand because the type the
     * packet declares does not fit the packet - a mismatch in the packet, not a bad key.
     * <p>The old row read "Signature failed" for both cases and left the reader with no
     * way to tell a malformed packet from a spoofed one.
     *
     * @param reason the verifier's own words, the exception's message
     * @param packet the packet itself, as {@code formatAsString()} renders it
     * @return the row, never null
     * @since 0.9.72+
     */
    static String signatureTypeRow(String reason, String packet) {
        return Log.packRow("Signature type in a received packet does not fit the packet" +
                           " -> Refusing to verify it",
                           "Reason: " + reason,
                           packet);
    }

    /**
     * <p>The row for a packet that failed verification against the key it names.
     * <p>The key's own text already opens with the words {@code SigningPublicKey}, so the
     * row that wrote them first printed them twice and ran 110 columns on a live router,
     * with the packet description glued to the key with no separator.
     *
     * @param key the signing public key the packet names, as its own text renders it
     * @param packet the packet itself, as {@code formatAsString()} renders it
     * @return the row, never null
     * @since 0.9.72+
     */
    static String signatureFailRow(String key, String packet) {
        return Log.packRow("Signature on a received packet does not match its key" +
                           " -> Dropping the packet",
                           "Key: " + key,
                           packet);
    }

    /**
     * <p>Log once that a signature key type is unavailable.
     *
     * @param ctx the context supplying the logger
     * @param spk the key with the unusable type, non-null
     */
    private void logNoKeyType(I2PAppContext ctx, SigningPublicKey spk) {
        Log l = ctx.logManager().getLog(Packet.class);
        l.warnThrottled("packet-unknown-key-type",
                        "Signature key type " + spk.getType() +
                        " is not available -> Cannot verify the packet" + toString());
    }

    /**
     * <p>String representation of this packet.
     */
    @Override
    public String toString() {
        StringBuilder str = formatAsString();
        return str.toString();
    }

    /**
     * <p>Format as a string builder for logging, full form.
     * <p>Not gated on the log level: every caller builds this from inside a log
     * message that has already passed its own shouldXxx() test, so gating the
     * description on INFO meant a WARN or ERROR about a packet logged an empty
     * string - the one thing that makes such a message useless. The bulky
     * parts (the NACK list, offline key material) stay behind shouldDebug().
     * The description is two lines: the header (stream IDs and sequence
     * number), then one {@code " * "} continuation line carrying the flags,
     * options and payload size together.
     *
     * @return a buffer holding the human readable form of this packet, ready to
     *         be appended to a log message
     */
    protected StringBuilder formatAsString() {
        return formatAsString(true);
    }

    /**
     * <p>Format as a string builder for logging.
     *
     * @param withContext when {@code false}, omit the facts the caller's own
     *                    message already carries - the stream-ID header and the sequence
     *                    number here, the send count and the connection pair in
     *                    {@link PacketLocal}: a caller that leads with the connection
     *                    prefix must not print them a second time
     * @return a buffer holding the human readable form of this packet, ready to
     *         be appended to a log message
     * @since 0.9.71+
     */
    protected StringBuilder formatAsString(boolean withContext) {
        StringBuilder buf = new StringBuilder(64);
        if (withContext) {
            buf.append("[Stream ").append(toId(_receiveStreamId))
               .append('/').append(toId(_sendStreamId)).append(']');
            if (_sequenceNum != 0 || isFlagSet(FLAG_SYNCHRONIZE)) {
                buf.append(" [").append(_sequenceNum).append(']');
            }
        }
        toFlagString(buf);
        ByteArray payload = _payload;
        if (payload != null && payload.getValid() > 0) {
            buf.append(" * Data: ").append(payload.getValid()).append(" bytes");
        }
        return buf;
    }

    /**
     * <p>The packet's own identity, on the caller's line: the stream-ID pair and the
     * sequence number as a labelled segment, with no line break. The sequence
     * number is labelled rather than printed as the bare {@code [N]} the
     * {@link #formatAsString(boolean)} header uses, because a bare number beside a
     * stream ID reads as a second ID - and a caller that drops the multi-line
     * header to keep its message on one line would otherwise drop the sequence
     * number with it. Pair it with {@link #formatInline()} for the flags.
     *
     * @return the identity tag, non-null, never containing a line break
     * @since 0.9.72+
     */
    protected String streamTag() {
        StringBuilder buf = new StringBuilder(32);
        buf.append("[Stream ").append(toId(_receiveStreamId))
           .append('/').append(toId(_sendStreamId)).append(']')
           .append(" * Sequence: ").append(_sequenceNum);
        return buf.toString();
    }

    /**
     * <p>Format as a string builder for logging, on the caller's own line: the flags,
     * the options and the payload size, joined to whatever precedes them with
     * {@code " * "} instead of opening a continuation line, and without the stream
     * context the caller already names. Use this for a message that has to stay on
     * one line; {@link #formatAsString(boolean)} opens its own continuation line
     * and is for a message that can afford one. The SYN-negotiated framing options
     * - the sender identity's size and the peer's maximum packet size - are left to
     * the full form: they belong to the handshake, and the inline form runs once
     * per packet, so repeating them repeats the handshake on every retransmit.
     *
     * @return a buffer holding the human readable form of this packet, ready to
     *         be appended to a log message, non-null
     * @since 0.9.72+
     */
    protected StringBuilder formatInline() {
        StringBuilder buf = new StringBuilder(48);
        toFlagString(buf, false);
        ByteArray payload = _payload;
        if (payload != null && payload.getValid() > 0) {
            buf.append(" * Data: ").append(payload.getValid()).append(" bytes");
        }
        return buf;
    }

    /**
     * <p>Format a stream ID for display.
     * @param id the stream ID to format
     * @return base64-encoded stream ID without trailing '='
     */
    static final String toId(long id) {
        return Base64.encode(DataHelper.toLong(4, id)).replace("==", "");
    }

    /**
     * <p>Appends the flag names to the buffer, opening a continuation line first.
     *
     * @param buf the buffer to append to
     */
    private final void toFlagString(StringBuilder buf) {
        toFlagString(buf, true);
    }

    /**
     * <p>Appends the flag names to the buffer.
     *
     * @param buf the buffer to append to
     * @param openLine start a {@code \n* } continuation line for the description,
     *                 or join it to the caller's own line with {@code " * "}
     */
    private final void toFlagString(StringBuilder buf, boolean openLine) {
        I2PAppContext ctx = I2PAppContext.getCurrentContext();
        boolean debug = ctx != null && ctx.logManager().getLog(Packet.class).shouldDebug();
        // Always describe the packet. This used to be gated on shouldInfo(),
        // which meant every WARN and ERROR that appended toString() to its
        // message logged an empty description - see formatAsString(). The NACK
        // list and the offline key material stay behind shouldDebug() because
        // they run to hundreds of bytes.
        // The continuation marker is inserted afterwards, and only if this packet
        // has something to say: a flagless packet used to leave a bare "\n*"
        // behind, which renders as an empty bullet in the log viewer.
        int mark = buf.length();
        if (isFlagSet(FLAG_SYNCHRONIZE)) {buf.append(" SYN");}
        if (isFlagSet(FLAG_CLOSE)) {buf.append(" CLOSE");}
        if (isFlagSet(FLAG_RESET)) {buf.append(" RESET");}
        if (isFlagSet(FLAG_ECHO)) {buf.append(" ECHO");}
        // NO-ACK, not NACK: this flag says the packet asks for no acknowledgement,
        // and the NACK list a few lines below is the packet's negative
        // acknowledgements. Printed as "NACK" the two collide - a client SYN, which
        // carries this flag and no NACK list, rendered as "SYN NACK" and read as the
        // receiver negatively acknowledging a SYN, the opposite of what it means.
        if (isFlagSet(FLAG_NO_ACK)) {buf.append(" NO-ACK");}
        else if (getAckThrough() > 0) {
            // An ACK of 0 acknowledges nothing, so printing it states an absence as
            // if it were a value - every RESET against a closed session carried
            // "ACK 0" for exactly that reason.
            buf.append(" ACK ").append(getAckThrough());
        }
        // The sender identity's size and the peer's maximum packet size frame the
        // stream, and they are negotiated once at the SYN. In a live router's log
        // all 103,762 packets carrying them were SYNs, and the two values were
        // 391 and 1812 bytes on 99% of them - reprinted on every retransmit of a
        // SYN that never opened, one destination re-describing the same SYN 3,342
        // times. They stay in the full description (openLine), which is what a
        // reader asks for when they want the packet's shape; the inline form is
        // what the per-packet DEBUG sites print, and it is where the repeat was.
        if (openLine) {
            if (isFlagSet(FLAG_FROM_INCLUDED) && _optionFrom != null && _optionFrom.size() > 0) {
                buf.append(" * Sender identity: ").append(_optionFrom.size()).append(" bytes");
            }
            if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED)) {
                buf.append(" * Max size: ").append(_optionMaxSize).append(" bytes");
            }
        }
        if (_nacks != null && debug) {
            buf.append(" * NACK");
            for (int i = 0; i < _nacks.length; i++) {buf.append(' ').append(_nacks[i]);}
        }
        // A requested delay of zero is no delay at all, so printing it states an
        // absence as if it were a value; every SYN in a live log carried
        // "Delay: 0ms" for exactly that reason.
        if (isFlagSet(FLAG_DELAY_REQUESTED) && _optionDelay > 0)
            buf.append(" * Delay: ").append(DataHelper.formatDuration(_optionDelay));
        if (isFlagSet(FLAG_PROFILE_INTERACTIVE)) buf.append(" * Interactive profile");
        if (isFlagSet(FLAG_SIGNATURE_REQUESTED)) buf.append(" * Signature requested");
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE) && debug) {
            if (_transientExpires != 0) {buf.append(" * Expires: ").append(new Date(_transientExpires));}
            else {buf.append(" (No expiration)");}
            if (_transientSigningPublicKey != null) {
                buf.append(" * Transient key: ").append(_transientSigningPublicKey.getType())
                   .append(':').append(_transientSigningPublicKey.toBase64());
            } else {buf.append(" (No key data)");}
            if (_offlineSignature != null) {buf.append(" * Offline Signature: ").append(_offlineSignature.getType());}
            else {buf.append(" (No offline signature data)");}
        }
        if (isFlagSet(FLAG_SIGNATURE_INCLUDED)) {
            if (_optionSignature != null) {
                // The algorithm is a property of the connection, not of this packet
                // or of the event being logged - every signed packet on a connection
                // prints the same string, so it made the second line of an otherwise
                // one-line warning. What is worth the space is the mismatch below.
                if (_optionSigLen > 0 && _optionSigLen != _optionSignature.length()) {
                    // the type guessed in readPacket() did not cover every option byte
                    buf.append(" * Signature ").append(_optionSignature.getType())
                       .append(" in ").append(_optionSigLen).append(" option bytes");
                } else if (debug) {
                    buf.append(" * Signature: ").append(_optionSignature.getType());
                }
            }
            else {buf.append(" (to be signed)");}
        }
        if (buf.length() > mark) {
            if (openLine) {buf.insert(mark, "\n*");}
            // The inline form runs on to the caller's sentence, so it is joined to
            // it with the house separator rather than a bare space: "Dropped:
            // Already closed * RESET", not "Already closed RESET".
            else {buf.insert(mark, " *");}
        }
    }

    /**
     * <p>Generate a pcap/tcpdump-compatible format,
     * so we can use standard debugging tools.
     *
     * @param con the connection, may be null for unknown connections
     */
    public void logTCPDump(Connection con) {
        try {I2PSocketManagerFull.pcapWriter.write(this, con);}
        catch (IOException ioe) {
            // Optional pcap debugging aid; never let a write failure halt packet processing.
            Log l = I2PAppContext.getCurrentContext().logManager().getLog(Packet.class);
            if (l.shouldDebug()) {l.debug("Pcap write failed on " + toString(), ioe);}
        }
    }
}
