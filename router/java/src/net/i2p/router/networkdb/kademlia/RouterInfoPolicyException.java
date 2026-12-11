package net.i2p.router.networkdb.kademlia;

/**
 * <p>The netdb declined to store a RouterInfo that was well-formed on the wire,
 * because this router's own policy rejects it: the peer is banlisted, its
 * capability combination is one we ban (LU, XG), it is stale, slow or
 * unreachable, published in the future, below the version floor, or in a
 * blocked country.
 * <p>
 * Thrown in place of the plain IllegalArgumentException the store used to
 * raise, so a caller deciding whether to blame the peer can tell this apart
 * from a wire-format failure by type. That distinction matters: a transport
 * handling a rejected RouterInfo must not charge the peer a bad packet for a
 * decision our own netdb made about an entry it had already parsed and
 * verified.
 * <p>
 * Typed rather than matched against the message text because the reasons are
 * built in eight places in {@code validate()} and most of them are prefixed
 * with the peer's own capability letters, so a text allowlist only covers the
 * names someone thought to write down. One router's log held nine distinct
 * rejection reasons behind a single catch block; an allowlist naming two of
 * them left 39% of the events still striking the peer.
 * <p>
 * Extends IllegalArgumentException, so every existing caller that catches that
 * type is unaffected, and the message keeps the "Invalid NetDbStore attempt - "
 * wrapper the log renderers strip.
 *
 * @since 0.9.72+
 */
public class RouterInfoPolicyException extends IllegalArgumentException {

    /**
     * <p>Builds the rejection from the reason the netdb gave.
     *
     * @param msg the rejection message, naming the policy that declined the entry
     */
    public RouterInfoPolicyException(String msg) {
        super(msg);
    }

    /**
     * <p>Builds the rejection with the failure that made the entry unacceptable.
     *
     * @param msg the rejection message, naming the policy that declined the entry
     * @param t the underlying failure, or null
     */
    public RouterInfoPolicyException(String msg, Throwable t) {
        super(msg, t);
    }
}
