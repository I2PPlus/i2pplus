package net.i2p.router.transport.ntcp;

import java.nio.ByteBuffer;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

/**
 * <p>Base class for NTCP connection establishment.
 * Provides common functionality for NTCP 2 handshake state machines,
 * including cryptographic operations, timing calculations, and
 * peer skew management. Inbound NTCP 2 only - OutboundNTCP2State does not extend this.
 *
 * @since 0.9.35 pulled out of EstablishState
 */
abstract class EstablishBase implements EstablishState {

    /**
     * <p>Shared instance marking a handshake that completed and verified successfully.
     */
    public static final VerifiedEstablishState VERIFIED = new VerifiedEstablishState();
    /**
     * <p>Shared instance marking a handshake that ended in corruption.
     */
    public static final FailedEstablishState FAILED = new FailedEstablishState();

    /**
     * <p>Router context, supplied to the subclass that constructs this.
     */
    protected final RouterContext _context;
    /**
     * <p>Log scoped to the subclass that constructs this.
     */
    protected final Log _log;

    /**
     * <p>Key block Bob receives and Alice sends, doubled as padding on inbound handshakes.
     */
    protected final byte[] _X;
    /**
     * <p>Key block Alice receives and Bob sends, null on outbound handshakes.
     */
    protected final byte[] _Y;
    /**
     * <p>OUR clock minus HIS clock, in seconds.
     * Inbound: tsB - tsA - rtt/2, Outbound: tsA - tsB - rtt/2.
     */
    protected long _peerSkew;

    /**
     * <p>The CBC IV taken from the tail of the last encrypted block received, and
     * used as the IV of the block written back to that peer. Inbound message 1
     * supplies it; the outbound state does not extend this class and never uses it.
     */
    protected byte[] _prevEncrypted;

    /** <p>Bytes received so far. */
    protected int _received;

    /**
     * <p>NTCP transport running this handshake.
     */
    protected final NTCPTransport _transport;
    /**
     * <p>Connection being established by this handshake.
     */
    protected final NTCPConnection _con;

    /**
     * <p>AES block and key size in bytes.
     */
    protected static final int AES_SIZE = 16;

    /**
     * <p>Monitor serialising every handshake state change.
     */
    protected final Object _stateLock = new Object();
    /**
     * <p>Current handshake state, replaced under the state lock.
     */
    protected volatile State _state;
    /** <p>Set when the handshake has failed for good. */
    private final AtomicBoolean _isCorrupt = new AtomicBoolean();
    /** <p>Set when the handshake has finished. */
    private final AtomicBoolean _isComplete = new AtomicBoolean();
    /**
     * <p>Why the handshake failed, or null while it is still viable.
     */
    protected String _failReason;

    /**
     * <p>States for NTCP connection establishment process.
     * Tracks the progression through various phases of the handshake.
     */
    protected enum State {
        /** <p>Outbound handshake, waiting for the responder's key. */
        OB_INIT,
        /** <p>Inbound handshake, waiting for the initiator's key. */
        IB_INIT,

        /**
         * <p>Next state IB_NTCP2_GOT_X.
         * @since 0.9.36
         */
        IB_NTCP2_INIT,
        /**
         * <p>Got X part of msg 1
         * Next state IB_NTCP2_GOT_MSG1 or IB_NTCP2_READ_RANDOM on fail.
         * @since 0.9.36
         */
        IB_NTCP2_GOT_X,
        /**
         * <p>Got Noise part of msg 1
         * Next state IB_NTCP2_GOT_PADDING or IB_NTCP2_READ_RANDOM on fail.
         * @since 0.9.36
         */
        IB_NTCP2_GOT_MSG1,
        /**
         * <p>Got msg 1 incl. padding
         * Next state IB_NTCP2_SENT_Y.
         * @since 0.9.36
         */
        IB_NTCP2_GOT_PADDING,
        /**
         * <p>Sent msg 2 and padding
         * Next state IB_NTCP2_GOT_RI.
         * @since 0.9.36
         */
        IB_NTCP2_SENT_Y,
        /**
         * <p>Got msg 3
         * Next state VERIFIED.
         * @since 0.9.36
         */
        IB_NTCP2_GOT_RI,
        /**
         * <p>Got msg 1 and failed AEAD
         * Next state CORRUPT.
         * @since 0.9.36
         */
        IB_NTCP2_READ_RANDOM,

        /** <p>OB: got and verified 4; IB: got and verified 3 and sent 4. */
        VERIFIED,
        /** <p>Handshake data failed verification. */
        CORRUPT
    }

    /**
     * <p>The two terminal states, VERIFIED and CORRUPT.
     */
    protected static final Set<State> STATES_DONE = EnumSet.of(State.VERIFIED, State.CORRUPT);

    /**
     * <p>A handshake state in words, for a log row a reader has no source open for.
     * <p>The enum names are a state machine's internal vocabulary - {@code
     * IB_NTCP2_GOT_RI} says nothing at 3am - and they are the value every
     * handshake row carries, so the words are printed and the name is not.
     *
     * @param state the handshake state, not null
     * @return the prose form of the state, never null
     * @since 0.9.72+
     */
    static String stateWords(State state) {
        switch (state) {
            case OB_INIT:              return "waiting for the responder's key";
            case IB_INIT:              return "waiting for the initiator's key";
            case IB_NTCP2_INIT:        return "waiting for the first message";
            case IB_NTCP2_GOT_X:       return "first message partly received";
            case IB_NTCP2_GOT_MSG1:    return "first message received";
            case IB_NTCP2_GOT_PADDING: return "first message and padding received";
            case IB_NTCP2_SENT_Y:      return "second message sent, waiting for the third";
            case IB_NTCP2_GOT_RI:      return "third message received";
            case IB_NTCP2_READ_RANDOM: return "first message failed to decrypt";
            case VERIFIED:             return "verified";
            case CORRUPT:              return "corrupt";
            default:                   return state.name();
        }
    }

    /** <p>Creates the instance used only for its constants, with no context. */
    private EstablishBase() {
        _context = null;
        _log = null;
        _X = null;
        _Y = null;
        _transport = null;
        _con = null;
    }

    /**
     * <p>Binds the context, transport and connection, sizing the padding buffer.
     * @param ctx the router context, supplying the log manager
     * @param transport the NTCP transport this handshake runs under
     * @param con the connection being established, whose inbound flag sizes the padding buffer
     */
    protected EstablishBase(RouterContext ctx, NTCPTransport transport, NTCPConnection con) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _transport = transport;
        _con = con;
        if (_con.isInbound()) {
            // _X holds message 1, then gets reused from offset 0 for its
            // padding, so it only has to be as large as the larger of the two,
            // not the sum. Sized from our configured intro version, which is
            // the version an inbound peer must use for its PQ frame; PQ off is
            // a version 2 session, and 880 bytes of padding headroom is the
            // same buffer as before the PQ work.
            int v = NTCPTransport.PQ_INT_VERSION < 3 ? 2 : NTCPTransport.PQ_INT_VERSION;
            _X = SimpleByteCache.acquire(OutboundNTCP2State.msg1BufSize(v));
            _Y = null;
        } else {
            // OutboundNTCP2State does not extend this,
                throw new IllegalStateException();
        }
    }

    /**
     * <p>Change the handshake state and update completion/corruption flags.
     *
     * @param state the new state
     */
    protected void changeState(State state) {
        synchronized (_stateLock) {
            _state = state;
            _isCorrupt.set(state == State.CORRUPT);
            _isComplete.set(state == State.VERIFIED);
        }
        // The shared VERIFIED singleton below has no connection and no context, so
        // only a real handshake's completion is measured.
        if (state == State.VERIFIED && _con != null)
            noteHandshakeRtt(_context, _con, _context.clock().now());
    }

    /**
     * <p>Records the latency of a handshake that just became usable - the one
     * moment an NTCP2 link cost is known. Both establishment directions call it:
     * inbound from {@link #changeState(State)}, outbound from
     * {@link OutboundNTCP2State}, which does not extend this class. The value is
     * the interval from connection creation to VERIFIED, the same interval both
     * paths already measure for clock skew, so there is one sample per session
     * without either direction having to remember to report.
     * <p>The connection keeps it as the transport's latency reading. The peer
     * profile gets it through the Organizer so the calibrated bounds are consulted
     * at one point and a transport does not reach into peer-management state
     * directly; NTCP2 has no later measurement to refresh it, so recording it here
     * is what lets the profile carry the sample's age and expire it honestly.
     *
     * @param ctx the router context, supplying the profile organizer
     * @param con the connection whose handshake completed, ignored when null, as
     *            for the shared VERIFIED singleton that has no connection
     * @param measuredAt when the handshake reached VERIFIED, on the router clock
     * @since 0.9.72+
     */
    static void noteHandshakeRtt(RouterContext ctx, NTCPConnection con, long measuredAt) {
        if (con == null)
            return;
        int rtt = (int) Math.min(Integer.MAX_VALUE, measuredAt - con.getCreated());
        con.noteEstablishmentRtt(rtt);
        RouterIdentity id = con.getRemotePeer();
        if (id == null)
            return;
        Hash peer = id.calculateHash();
        if (!peer.equals(ctx.routerHash()))
            ctx.profileOrganizer().noteFirstHopRtt(peer, rtt, measuredAt);
    }

    /**
     * <p>Parse the contents of the buffer as part of the handshake.
     * <p>
     * All data must be copied out of the buffer as {@link net.i2p.router.transport.ntcp.Reader#processRead}
     * will return it to the pool.
     * <p>
     * If there are additional data in the buffer after the handshake is complete,
     * the EstablishState is responsible for passing it to NTCPConnection.
     */
    public synchronized void receive(ByteBuffer src) {
        synchronized(_stateLock) {
            if (STATES_DONE.contains(_state))
                throw new IllegalStateException("Stray data after handshake");
        }
        if (_log.shouldDebug())
            _log.debug(receivingRow(prefix(), src.remaining(), _received));
    }

    /**
     * <p>The row for one handshake read - how many bytes came in and how many this
     * state has now put together. The state leads, as it does on every row both
     * establish states write, and the two counts are segments the packer places.
     *
     * @param state this establish state, as {@link #prefix()} renders it
     * @param read bytes in the buffer just read
     * @param total bytes this state has received so far
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String receivingRow(String state, int read, int total) {
        return Log.packRow(state, "Read: " + read + " bytes", "Received: " + total + " bytes");
    }

    /**
     * <p>Does nothing. Outbound (Alice) must override.
     * We are establishing an outbound connection, so prepare ourselves by
     * queueing up the write of the first part of the handshake.
     */
    public void prepareOutbound() { /* no-op */ }

    /** <p>Did the handshake fail for some reason? */
    public boolean isCorrupt() {
        return _isCorrupt.get();
    }

    /**
     * <p>If synchronized on this, fails with
     * deadlocks from all over via {@code CSFI.isEstablished()}.
     * Also {@code CSFI.getFramedAveragePeerClockSkew()}.
     *
     * @return is the handshake complete and valid?
     */
    public boolean isComplete() {
        return _isComplete.get();
    }

    /**
     * <p>Release resources on timeout.
     * @param e may be null
     * @since 0.9.16
     */
    public synchronized void close(String reason, Exception e) {
        fail(reason, e);
    }

    /**
     * <p>Fail the handshake. Caller must synch.
     * @param reason the text logged with the warning and returned by
     *               {@link #getFailReason}
     */
    protected void fail(String reason) { fail(reason, null); }

    /**
     * <p>Fail the handshake with exception. Caller must synch.
     * @param reason the text logged with the warning and returned by
     *               {@link #getFailReason}
     * @param e the exception cause, may be null, logged with the failure row
     */
    protected void fail(String reason, Exception e) { fail(reason, e, false); }

    /**
     * <p>Fail the handshake optionally suppressing skew stat. Caller must synch.
     * @param reason the text logged with the warning and returned by
     *               {@link #getFailReason}
     * @param e the exception cause, may be null, logged with the failure row
     * @param bySkew true to suppress the skew stat, as when we caused the skew ourselves
     */
    protected void fail(String reason, Exception e, boolean bySkew) {
        _failReason = reason;
        synchronized(_stateLock) {
            if (STATES_DONE.contains(_state))
                return;
            changeState(State.CORRUPT);
        }
        if (_log.shouldInfo())
            _log.info(handshakeFailRow(reason, _con.shortTag(), errorText(e)));
        if (!bySkew)
            _context.statManager().addRateData("ntcp.receiveCorruptEstablishment", 1);
        releaseBufs(false);
    }

    /**
     * <p>Failure reason if the handshake failed, or null if not failed/corrupt.
     * @return failure reason string or null
     */
    public String getFailReason() {
        if (_failReason != null) { return _failReason; }
        if (_isCorrupt.get()) {
            return "State: " + Log.capitalized(stateWords(_state));
        }
        // If we're closing but not corrupt, still return state info
        if (_state != State.VERIFIED) {
            return "State: " + Log.capitalized(stateWords(_state));
        }
        return null;
    }

    /**
     * <p>Only call once. Caller must synch.
     * @param isVerified true when the handshake completed and was not marked corrupt
     * @since 0.9.16
     */
    protected void releaseBufs(boolean isVerified) {
        // null or longer for OB
        if (_prevEncrypted != null && _prevEncrypted.length == AES_SIZE)
            SimpleByteCache.release(_prevEncrypted);
    }

    /**
     * <p>Logging prefix string.
     * @return string representation of this state
     */
    protected String prefix() { return toString(); }

    /**
     * <p>String representation of this state: the connection on one line and the
     * handshake state in words. This is the head of every row both establish
     * states write, through {@link #prefix()} as well as directly, so it stays on
     * one line - {@link NTCPConnection#toString()} adds four continuation lines of
     * traffic counters, which describe a session that has not finished starting.
     */
    @Override
    public String toString() {
        // The shared VERIFIED singleton has no connection to name, and a log path
        // that throws is a bug nobody notices until the row it should have written
        // is missing.
        return (_con != null ? _con.shortTag() : "no connection") + " (" + stateWords(_state) + ')';
    }

    /**
     * <p>The row for a handshake that failed - the reason, the connection, and the
     * cause when there is one. Both establish states write this row and used to build
     * it by hand, each with its own spacing around the same three parts.
     *
     * @param reason the failure in words, also returned by {@link #getFailReason}
     * @param subject the connection, as its short tag or the state's own rendering
     * @param error the cause as a segment, from {@link #errorText(Exception)}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String handshakeFailRow(String reason, String subject, String error) {
        return Log.packRow("[NTCP] Handshake failed -> " + reason, subject, error);
    }

    /**
     * <p>A cause as a labelled segment for a failure row: its class and its message,
     * with no trace, because the trace of a failed handshake is the establish job's own
     * frames. The segment carries no continuation marker - {@link Log#packRow} decides
     * which line it lands on.
     *
     * @param e the cause, null when the failure has no exception behind it
     * @return the labelled segment, or an empty string if there is no cause
     * @since 0.9.72+
     */
    static String errorText(Exception e) {
        if (e == null) {return "";}
        return "Error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    /**
     * <p>Establish state that passed signature verification.
     *
     * @since 0.9.8
     */
    private static class VerifiedEstablishState extends EstablishBase {

        /**
         * <p>Starts in the verified state, for a handshake that already succeeded.
         */
        public VerifiedEstablishState() {
            super();
            changeState(State.VERIFIED);
        }

        /**
         * <p>Reject any data received after the handshake verified.
         *
         * @throws IllegalStateException always; the state is already verified
         */
        @Override
        public void receive(ByteBuffer src) {
            throw new IllegalStateException("Stray data on an already verified connection");
        }

        /**
         * <p>Reject handshake preparation after verification.
         *
         * @throws IllegalStateException always; the state is already verified
         */
        @Override
        public void prepareOutbound() {
            throw new IllegalStateException("prepareOutbound() on verified state, doing nothing!");
        }

        /**
         * <p>String representation of the verified state. No connection is attached
         * to this placeholder, so the form names the state alone.
         */
        @Override
        public String toString() { return "VerifiedEstablishState";}
    }

    /**
     * <p>Establish state that failed, to retry later.
     *
     * @since 0.9.16
     */
    private static class FailedEstablishState extends EstablishBase {

        /**
         * <p>Starts in the corrupt state, for a handshake that already failed.
         */
        public FailedEstablishState() {
            super();
            changeState(State.CORRUPT);
        }

        /**
         * <p>Reject any data received after the handshake failed.
         *
         * @throws IllegalStateException always; the state is already corrupt
         */
        @Override
        public void receive(ByteBuffer src) {
            throw new IllegalStateException("Stray data on an already failed connection");
        }

        /**
         * <p>Reject handshake preparation after failure.
         *
         * @throws IllegalStateException always; the state is already corrupt
         */
        @Override
        public void prepareOutbound() {
            throw new IllegalStateException("prepareOutbound() on failed state, doing nothing!");
        }

        /**
         * <p>String representation of the failed state. No connection is attached
         * to this placeholder, so the form names the state alone.
         */
        @Override
        public String toString() { return "FailedEstablishState";}
    }

    /**
     * <p>The bare cause from a netdb store rejection, stripped of the
     * "Invalid NetDbStore attempt" wrapper, capability flags and router ID.
     *
     * @param iae the rejection from the netdb
     * @return the cause, for log output
     * @since 0.9.71+
     */
    static String storeFailCause(IllegalArgumentException iae) {
        String reason = iae.getMessage();
        if (reason == null)
            return "Unknown";
        String prefix = "Invalid NetDbStore attempt - ";
        if (reason.startsWith(prefix))
            reason = reason.substring(prefix.length());
        int arrow = reason.indexOf(" -> ");
        if (arrow > 0)
            reason = reason.substring(arrow + 4);
        return reason;
    }

    /**
     * <p>Marker function for i18n, returns the string unchanged.
     *
     * @param s the string to mark for translation
     * @return the same string passed in
     */
    protected static final String _x(String s) { // NOSONAR S1845 i18n marker convention
        return s;
    }

}
