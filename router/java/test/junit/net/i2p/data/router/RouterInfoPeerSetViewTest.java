package net.i2p.data.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Properties;
import java.util.Set;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The peer set a router info hands out. Its javadoc promises an unmodifiable
 * set and the getter returned the backing field, so a caller could add to a router
 * info's peer list through the getter, and a {@code setPeers()} landing during a
 * caller's iteration cleared and refilled the very set being walked - a
 * ConcurrentModificationException in the caller.
 *
 * @since 0.9.72+
 */
public class RouterInfoPeerSetViewTest {

    /** <p>Runs the cases; each builds its own router info. */
    public RouterInfoPeerSetViewTest() {}

    /**
     * <p>A peer hash whose first byte is {@code n}, so a case can name an entry it
     * put in.
     *
     * @param n the distinguishing byte
     * @return a 32-byte hash
     */
    private static Hash hash(int n) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) n;
        Hash h = new Hash();
        h.setData(data);
        return h;
    }

    /**
     * <p>An unsigned router info holding the peers {@code 0..count-1}. Unsigned, so
     * {@code setPeers()} may still change it.
     *
     * @param count peer hashes to install
     * @return the router info
     */
    private static RouterInfo withPeers(int count) {
        RouterInfo ri = new RouterInfo();
        ri.setOptions(new Properties());
        Set<Hash> peers = new HashSet<Hash>(count);
        for (int i = 0; i < count; i++) {
            peers.add(hash(i));
        }
        ri.setPeers(peers);
        return ri;
    }

    /** <p>The getter's set cannot be added to, removed from, or cleared.</p> */
    @Test
    public void testReturnedSetIsUnmodifiable() {
        RouterInfo ri = withPeers(3);
        Set<Hash> peers = ri.getPeers();
        try {
            peers.add(hash(99));
            fail("the peer set the getter returns accepted an add");
        } catch (UnsupportedOperationException expected) {
            // what the javadoc promises
        }
        try {
            peers.clear();
            fail("the peer set the getter returns accepted a clear");
        } catch (UnsupportedOperationException expected) {
            // likewise
        }
        assertEquals("the router info lost or gained a peer", 3, ri.getPeers().size());
    }

    /**
     * <p>Two getters do not alias: replacing the peers through one leaves the other's
     * contents alone, which is what makes walking a taken set safe.
     */
    @Test
    public void testReplacementLeavesATakenSetAlone() {
        RouterInfo ri = withPeers(3);
        Set<Hash> taken = ri.getPeers();
        Set<Hash> replacement = new HashSet<Hash>();
        replacement.add(hash(50));
        ri.setPeers(replacement);
        assertEquals("the taken set changed under the caller", 3, taken.size());
        assertTrue("the taken set no longer holds what it was given", taken.contains(hash(0)));
        assertEquals("the router info did not take the replacement", 1, ri.getPeers().size());
        assertTrue("the replacement is not what the router info holds", ri.getPeers().contains(hash(50)));
    }

    /**
     * <p>An iteration of the getter's set survives a {@code setPeers()} that runs
     * partway through it - the sequence that used to end the walk with a
     * ConcurrentModificationException.
     */
    @Test
    public void testIterationSurvivesAConcurrentReplacement() {
        RouterInfo ri = withPeers(8);
        Set<Hash> taken = ri.getPeers();
        Iterator<Hash> iter = taken.iterator();
        iter.next();
        Set<Hash> replacement = new HashSet<Hash>();
        replacement.add(hash(60));
        replacement.add(hash(61));
        ri.setPeers(replacement);
        while (iter.hasNext()) {
            iter.next();
        }
        assertEquals("the walk did not cover the eight peers it started with", 8, taken.size());
    }

    /** <p>A router info with no peers answers with an empty set, never null.</p> */
    @Test
    public void testNoPeersIsAnEmptySet() {
        RouterInfo ri = new RouterInfo();
        ri.setOptions(new Properties());
        assertTrue(ri.getPeers().isEmpty());
        ri.setPeers(null);
        assertTrue(ri.getPeers().isEmpty());
    }
}
