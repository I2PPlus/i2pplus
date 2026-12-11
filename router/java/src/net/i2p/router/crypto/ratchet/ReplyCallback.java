package net.i2p.router.crypto.ratchet;

/**
 * <p>Callback interface for ratchet acknowledgment notifications with expiration support.
 *
 * @since 0.9.46
 */
public interface ReplyCallback {

    /**
     * <p>When does this callback expire?
     *
     * @return when the callback expires, in milliseconds since the context
     *         clock's epoch
     */
    public long getExpiration();

    /**
     * <p>A reply was received.
     */
    public void onReply();
}
