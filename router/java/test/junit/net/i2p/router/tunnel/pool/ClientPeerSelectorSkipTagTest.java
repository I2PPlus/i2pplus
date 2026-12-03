package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * The first-hop segment of the client pool's selection record: a count of the
 * candidates held back from the first hop only, and nothing at all when none
 * were, so the common selection does not carry an empty segment.
 *
 * @since 0.9.72+
 */
public class ClientPeerSelectorSkipTagTest {

    /** No filter at all - a pass with cooldowns in the base exclude set. */
    @Test
    public void noFilterIsNoSegment() {
        assertEquals("", ClientPeerSelector.firstHopSkipTag(null));
    }

    /** An empty filter is the common case and adds nothing to the record. */
    @Test
    public void emptyFilterIsNoSegment() {
        assertEquals("", ClientPeerSelector.firstHopSkipTag(Collections.<Hash>emptySet()));
        assertEquals("", ClientPeerSelector.firstHopSkipTag(new HashSet<Hash>()));
    }

    /** The segment names what it counts and carries its own separator. */
    @Test
    public void heldBackPeersAreCounted() {
        Set<Hash> skipped = new HashSet<Hash>();
        skipped.add(Hash.FAKE_HASH);
        assertEquals(" * Diversity: 1", ClientPeerSelector.firstHopSkipTag(skipped));
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = 1;
        skipped.add(new Hash(data));
        assertEquals(" * Diversity: 2", ClientPeerSelector.firstHopSkipTag(skipped));
    }
}
