package net.i2p.router.crypto.ratchet;

import net.i2p.data.SessionKey;

/**
 * <p>
 * Single-use tag set for handling inbound Existing Session messages in database replies with fixed
 * nonce of 0, designed for DSM/DSRM response processing.
 *
 * @since 0.9.46
 */
class SingleTagSet extends RatchetTagSet {

    /** <p>The one tag this set holds. */
    private final RatchetSessionTag _tag;
    /** <p>True once the tag has been used. */
    private boolean _isUsed;

    /**
     * <p>For outbound Existing Session.
     *
     * @param lsnr the listener that hands the tag back to the owning tunnel
     * @param key the session key the tag's inbound messages will be decrypted with
     * @param tag the single pre-generated tag to be sent with the Existing Session message
     * @param date creation time of the tag, in milliseconds since the epoch
     * @param timeout milliseconds after date at which the tag expires
     */
    public SingleTagSet(SessionTagListener lsnr, SessionKey key, RatchetSessionTag tag, long date, long timeout) {
        super(lsnr, key, date, timeout);
        _tag = tag;
        lsnr.addTag(tag, this);
    }

    @Override
    public int size() {
        return _isUsed ? 0 : 1;
    }

    @Override
    public int remaining() {
        return _isUsed ? 0 : 1;
    }

    @Override
    public SessionKeyAndNonce consume(RatchetSessionTag tag) {
        if (_isUsed || !tag.equals(_tag))
            return null;
        _isUsed = true;
        return new SessionKeyAndNonce(_key.getData(), 0);
    }

    /**
     * <p>The tag set as log fragments: the tag's fingerprint and the key's size,
     * never the key bytes. The tag is the symmetric key of one message, so all
     * twelve characters of it in a log line put a live key where anyone with
     * console access can read it.
     *
     * @return the fragments, on one line, never null
     */
    @Override
    public String toString() {
        return "Tag: " + _tag.fingerprint() + " * Key: " + _key.length() + " bytes";
    }
}
