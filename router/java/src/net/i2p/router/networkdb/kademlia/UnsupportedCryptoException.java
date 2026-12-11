package net.i2p.router.networkdb.kademlia;

/**
 * <p>Signature verification failed because the
 * sig type is unknown or unavailable.
 *
 * @since 0.9.16
 */
public class UnsupportedCryptoException extends IllegalArgumentException {

    /**
     * <p>Builds an exception from the message naming the unverifiable signature type.
     *
     * @param msg the message naming the signature type that could not be verified
     */
    public UnsupportedCryptoException(String msg) {
        super(msg);
    }

    /**
     * <p>Builds an exception with the cause that made the signature type unavailable.
     *
     * @param msg the message naming the signature type that could not be verified
     * @param t the underlying failure that made the signature type unavailable
     */
    public UnsupportedCryptoException(String msg, Throwable t) {
        super(msg, t);
    }
}
