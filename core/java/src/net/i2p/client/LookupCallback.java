package net.i2p.client;

/**
 * <p>Deferred callback for {@code IPSession.lookupNonblocking()}.
 *
 * @since 0.9.67
 */
public interface LookupCallback {
    /**
     * <p>Called when the lookup completes.
     *
     * @param result the lookup result
     */
    public void complete(LookupResult result);
}
