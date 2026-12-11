package net.i2p.router.tunnel;

/**
 * <p>Provide a generic interface for IV validation which may be implemented
 * through something as simple as a hashtable or more a complicated
 * bloom filter.
 *
 */
public interface IVValidator {
    /**
     * <p>Receive the IV for the tunnel message, returning true if it is valid,
     * or false if it has already been used (or is otherwise invalid).  To
     * prevent colluding attackers from successfully tagging the tunnel by
     * switching the IV and the first block of the message, the validator should
     * treat the XOR of the IV and the first block as the unique identifier,
     * not the IV alone (since the tunnel is encrypted via AES/CBC).  Thanks to
     * dvorak for pointing out that tagging!
     *
     * @param iv data will not be modified
     * @param ivOffset offset of the IV in the iv array
     * @param payload will not be modified
     * @param payloadOffset offset of the payload in the payload array
     * @return true if valid, false if already used or otherwise invalid
     */
    public boolean receiveIV(byte[] iv, int ivOffset, byte[] payload, int payloadOffset);
}
