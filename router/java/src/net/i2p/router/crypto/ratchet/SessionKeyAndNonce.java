package net.i2p.router.crypto.ratchet;

import com.southernstorm.noise.protocol.HandshakeState;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;

/**
 * <p>
 * Session key with nonce and optional handshake state for ratchet message encryption and decryption operations, supporting nonces up to 65535
 * <p>
 * This is what is returned from {@link net.i2p.router.crypto.ratchet.RatchetTagSet#consume}.
 * RatchetSKM puts it in a RatchetEntry and returns it to ECIESAEADEngine.
 *
 * @since 0.9.44
 */
class SessionKeyAndNonce extends SessionKey {
    /** <p>The session's id. */
    private final int _id;
    /** <p>The nonce for the session's next message. */
    private final int _nonce;
    /** <p>The handshake state the keys came from. */
    private final HandshakeState _state;
    /** <p>The remote peer's key, for a reply. */
    private final PublicKey _remoteKey;

    /**
     * <p>For outbound Existing Session.
     *
     * @param data the AEAD session key, handed to the superclass
     * @param nonce message nonce, 0 to 65535
     */
    public SessionKeyAndNonce(byte[] data, int nonce) {
        this(data, 0, nonce, null);
    }

    /**
     * <p>For inbound Existing Session.
     *
     * @param data the AEAD session key, handed to the superclass
     * @param id index of the session within the inbound tag set
     * @param nonce message nonce, 0 to 65535
     * @param remoteKey the sender's static public key
     * @since 0.9.46
     */
    public SessionKeyAndNonce(byte[] data, int id, int nonce, PublicKey remoteKey) {
        super(data);
        _id = id;
        _nonce = nonce;
        _remoteKey = remoteKey;
        _state = null;
    }

    /**
     * <p>For New Session Replies.
     *
     * @param state the noise handshake state carried over into the new session
     */
    public SessionKeyAndNonce(HandshakeState state) {
        this(state, null);
    }

    /**
     * <p>For New Session Replies.
     *
     * @param state the noise handshake state carried over into the new session
     * @param remoteKey the static key of the peer we asked, known to us from the
     *                  session we started, or null if it is not known
     * @since 0.9.72+
     */
    public SessionKeyAndNonce(HandshakeState state, PublicKey remoteKey) {
        super();
        _id = 0;
        _nonce = 0;
        _remoteKey = remoteKey;
        _state = state;
    }

    /**
     * <p>For ES, else 0.
     * @return the message nonce in the range 0 to 65535 that this session key
     * is paired with, or 0 when no established session key is held yet
     */
    public int getNonce() {
        return _nonce;
    }

    /**
     * <p>For inbound ES, else 0.
     *
     * @return the session ID
     * @since 0.9.46
     */
    public int getID() {
        return _id;
    }

    /**
     * <p>The peer's static key. Set for inbound ES, and for an NSR from the session
     * we started - the reply has not proved a key of its own yet, so this is what
     * we asked. The remote <i>ephemeral</i> key of a handshake is on
     * {@link #getHandshakeState()}.getRemotePublicKey() instead.
     *
     * @return the remote key, or null if it is not known
     * @since 0.9.46
     */
    public PublicKey getRemoteKey() {
        return _remoteKey;
    }

    /**
     * <p>For inbound NSR only, else null.
     * MUST be cloned before processing NSR.
     * @return the handshake state
     */
    public HandshakeState getHandshakeState() {
        return _state;
    }

    /**
     * <p>The session as log fragments: which kind of session it is, the AEAD key's
     * size, never its bytes, and the nonce the key is paired with. The size is
     * reported so the fragments can be logged on a path a peer triggers.
     * <p>
     * Fragments rather than a bracketed block: they are composed into
     * {@link RatchetEntry}'s line, and the old form nested a second pair of
     * square brackets around a value the console log viewer cannot resolve,
     * printed a <code>Size:</code> that never said what was being sized, and
     * used the bare abbreviations NSR and ES for the two session kinds. A New
     * Session Reply carries no AEAD key and no nonce, so neither is printed for
     * one - the branch makes both of them constants.
     *
     * @return the fragments, on one line, never null
     */
    @Override
    public String toString() {
        if (_state != null)
            return "Session: New Session Reply * Key: not derived yet";
        StringBuilder buf = new StringBuilder(64);
        buf.append("Session: Established * Key: ");
        if (_data != null)
            buf.append(length()).append(" bytes");
        else
            buf.append("none");
        buf.append(" * Nonce: ").append(_nonce);
        return buf.toString();
    }
}
