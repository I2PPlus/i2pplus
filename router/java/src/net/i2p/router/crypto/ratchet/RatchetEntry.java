package net.i2p.router.crypto.ratchet;

import java.util.List;

/**
 * <p>Container for outbound ratchet encryption data including tag, key, nonce, and optional next
 * session keys for message preparation
 * The object returned from {@code SKM.consumeNextAvailableTag()} to the engine encrypt.
 *
 * @since 0.9.44
 */
class RatchetEntry {
    /** <p>The session tag. */
    public final RatchetSessionTag tag;
    /** <p>The session key. */
    public final SessionKeyAndNonce key;
    /** <p>The key identifier. */
    public final int keyID;
    /** <p>The previous chain length. */
    public final int pn;
    /** <p>The next {forward} chain key. */
    public final NextSessionKey nextForwardKey;
    /** <p>The next {reverse} chain key. */
    public final NextSessionKey nextReverseKey;
    /** <p>ACKs queued for delivery with this entry, or null. */
    public final List<Integer> acksToSend;

    /**
     * <p>Outbound-calculated key.
     *
     * @param tag the session tag identifying the key being used
     * @param key the session key and nonce to encrypt with
     * @param keyID the key identifier recorded in the message
     * @param pn the length of the previous ratchet chain
     */
    public RatchetEntry(RatchetSessionTag tag, SessionKeyAndNonce key, int keyID, int pn) {
        this(tag, key, keyID, pn, null, null, null);
    }

    /**
     * <p>Full constructor with optional next keys and pending ACKs.
     *
     * @param tag the session tag identifying the key being used
     * @param key the session key and nonce to encrypt with
     * @param keyID the key identifier recorded in the message
     * @param pn the length of the previous ratchet chain
     * @param nextFwdKey the next forward chain key, or null if none was derived
     * @param nextRevKey the next reverse chain key, or null if none was derived
     * @param acksToSend the ACK sequence numbers queued for delivery with this
              entry, or null when none are pending
     */
    public RatchetEntry(RatchetSessionTag tag, SessionKeyAndNonce key, int keyID, int pn,
                        NextSessionKey nextFwdKey, NextSessionKey nextRevKey, List<Integer> acksToSend) {
        this.tag = tag;
        this.key = key;
        this.keyID = keyID;
        this.pn = pn;
        this.nextForwardKey = nextFwdKey;
        this.nextReverseKey = nextRevKey;
        this.acksToSend = acksToSend;
    }

    /**
     * <p>The entry as log fragments: the tag's fingerprint and the session key's
     * size, never the key bytes. The tag is the symmetric key of one message, so
     * its full Base 64 does not belong in a dump either.
     * <p>
     * Fragments rather than a bracketed block, and no class name: the caller's
     * line already names what is being used, and the brackets nested a second
     * pair around values the console log viewer cannot resolve.
     *
     * @return the fragments, on one line, never null
     */
    @Override
    public String toString() {
        return "Tag: " + tag.fingerprint() + " * " + key;
    }
}
