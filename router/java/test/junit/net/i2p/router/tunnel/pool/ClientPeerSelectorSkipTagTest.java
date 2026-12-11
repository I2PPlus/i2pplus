package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The first-hop segment of the client pool's selection record: both guard
 * counts in one segment, and nothing at all when neither guard did anything,
 * so the common selection does not carry an empty segment.
 *
 * @since 0.9.72+
 */
public class ClientPeerSelectorSkipTagTest {

    /** <p>Neither guard acted - the common pass, and the record stays short. */
    @Test
    public void noGuardActivityIsNoSegment() {
        assertEquals("", ClientPeerSelector.firstHopTag(0, null));
        assertEquals("", ClientPeerSelector.firstHopTag(0, Collections.<Hash>emptySet()));
        assertEquals("", ClientPeerSelector.firstHopTag(0, new HashSet<Hash>()));
    }

    /** <p>A pass with no first-hop-only filter still reports the failures counted. */
    @Test
    public void failuresWithoutAFilterAreStillReported() {
        assertEquals(" * First-hop: 3 fails, 0 skipped",
                     ClientPeerSelector.firstHopTag(3, null));
    }

    /** <p>A filter with no failures behind it is reported on its own. */
    @Test
    public void heldBackPeersAreCounted() {
        Set<Hash> skipped = new HashSet<Hash>();
        skipped.add(Hash.FAKE_HASH);
        assertEquals(" * First-hop: 0 fails, 1 skipped",
                     ClientPeerSelector.firstHopTag(0, skipped));
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = 1;
        skipped.add(new Hash(data));
        assertEquals(" * First-hop: 0 fails, 2 skipped",
                     ClientPeerSelector.firstHopTag(0, skipped));
    }

    /** <p>Both counts ride in one segment, so the record stays on two lines. */
    @Test
    public void bothCountsShareOneSegment() {
        Set<Hash> skipped = new HashSet<Hash>();
        skipped.add(Hash.FAKE_HASH);
        assertEquals(" * First-hop: 7 fails, 1 skipped",
                     ClientPeerSelector.firstHopTag(7, skipped));
    }
}
