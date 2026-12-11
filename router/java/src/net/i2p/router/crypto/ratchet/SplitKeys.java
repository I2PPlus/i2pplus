package net.i2p.router.crypto.ratchet;

import com.southernstorm.noise.protocol.HandshakeState;
import net.i2p.crypto.HKDF;
import net.i2p.data.SessionKey;

/**
 * <p>Container for Noise protocol split keys that prevents duplicate HKDF calculations by sharing
 * derived keys between engine and session key manager components.
 *
 * @since 0.9.46
 */
class SplitKeys {

    /**
     * <p>A shared empty array, so no allocation is needed for an empty
     * value
     */
    private static final byte[] ZEROLEN = new byte[0];
    /** <p>The chain key. */
    public final SessionKey ck;
    /** <p>The session key for direction {A to B}. */
    public final SessionKey k_ab;
    /** <p>The session key for direction {B to A}. */
    public final SessionKey k_ba;
    /**
     * <p>Derives ck, k_ab, k_ba from Noise handshake split stage.
     *
     * @param state the handshake state supplying the chaining key to be expanded
     * @param hkdf the HKDF expanding that key into the two directional session keys
     */

    public SplitKeys(HandshakeState state, HKDF hkdf) {
        byte[] ckd = state.getChainingKey();
        byte[] ab = new byte[32];
        byte[] ba = new byte[32];
        hkdf.calculate(ckd, ZEROLEN, ab, ba, 0);
        ck = new SessionKey(ckd);
        k_ab = new SessionKey(ab);
        k_ba = new SessionKey(ba);
    }
}
