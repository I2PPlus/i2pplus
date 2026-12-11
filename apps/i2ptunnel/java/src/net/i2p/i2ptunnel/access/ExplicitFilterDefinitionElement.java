package net.i2p.i2ptunnel.access;

import java.util.Map;
import net.i2p.data.Hash;

/**
 * <p>Filter definition element for a single explicitly defined remote destination.
 * <p>Defines access control for a specific remote destination using a .b32 address,
 * applying the given threshold to limit connection behavior from that destination.</p>
 *
 * @since 0.9.40
 */
class ExplicitFilterDefinitionElement extends FilterDefinitionElement {

    /** <p>The destination this rule matches, decoded from its address. */
    private final Hash hash;

    /**
     * <p>Create an element for the single destination named by the address, and
     * decode it to the hash used as the tracker's key.
     *
     * @param b32 A string with the .b32 representation of the remote destination
     * @param threshold threshold to apply to that destination
     * @throws InvalidDefinitionException if the b32 string is not valid b32
     */
    ExplicitFilterDefinitionElement(String b32, Threshold threshold) throws InvalidDefinitionException {
        super(threshold);
        this.hash = fromBase32(b32);
    }

    @Override
    public void update(Map<Hash, DestTracker> map, int recorderConnections) {
        if (map.containsKey(hash))
            return;
        map.put(hash, new DestTracker(hash, threshold, recorderConnections));
    }
}
