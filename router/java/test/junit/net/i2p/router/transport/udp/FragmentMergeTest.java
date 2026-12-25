package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import net.i2p.router.transport.udp.PacketBuilder2.Fragment;

/**
 * <p>When a retransmit reuses a packet number, the fragments of both sends have to
 * be tracked under that one number. Keeping only the first list leaves the second
 * set with nothing to acknowledge or negatively acknowledge them, so their buffers
 * are not released until the whole message expires.
 */
public class FragmentMergeTest {

    /**
     * <p>Holds the merge cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public FragmentMergeTest() {
    }

    /**
     * <p>Both sets are kept, in send order: the already-tracked fragments first,
     * because they were put on the wire first.
     */
    @Test
    public void testBothSetsAreKeptInOrder() {
        List<Fragment> existing = Arrays.asList(new Fragment(null, 0), new Fragment(null, 1));
        List<Fragment> added = Arrays.asList(new Fragment(null, 2));
        List<Fragment> merged = PeerState2.mergeFragments(existing, added);
        assertEquals(3, merged.size());
        assertSame(existing.get(0), merged.get(0));
        assertSame(existing.get(1), merged.get(1));
        assertSame(added.get(0), merged.get(2));
    }

    /**
     * <p>The result is a new list. An ACK or an expiry sweep may already have
     * taken the old one out of the map and be walking it, and a list that changes
     * under such a reader loses entries or throws.
     */
    @Test
    public void testNeitherInputIsTouched() {
        List<Fragment> existing = new ArrayList<Fragment>(Arrays.asList(new Fragment(null, 0)));
        List<Fragment> added = new ArrayList<Fragment>(Arrays.asList(new Fragment(null, 1)));
        List<Fragment> merged = PeerState2.mergeFragments(existing, added);
        assertNotSame(existing, merged);
        assertNotSame(added, merged);
        assertEquals(1, existing.size());
        assertEquals(1, added.size());
    }

    /**
     * <p>Merging nothing into a set leaves that set tracked on its own, and an
     * empty existing set does not lose the retransmit.
     */
    @Test
    public void testEmptySides() {
        List<Fragment> one = Arrays.asList(new Fragment(null, 0));
        assertEquals(1, PeerState2.mergeFragments(new ArrayList<Fragment>(), one).size());
        List<Fragment> merged = PeerState2.mergeFragments(one, new ArrayList<Fragment>());
        assertEquals(1, merged.size());
        assertTrue(merged.containsAll(one));
    }
}
