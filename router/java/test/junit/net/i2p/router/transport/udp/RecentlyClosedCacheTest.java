package net.i2p.router.transport.udp;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

/**
 * <p>Checks the recently-closed connection cache: the reader must not disturb the
 * LRU order, an ID already tracked keeps the older entry, and every entry that
 * stops being tracked has its timers killed, or the memory is never freed.
 */
public class RecentlyClosedCacheTest {

    /**
     * <p>Holds the cache cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public RecentlyClosedCacheTest() {
    }

    /** <p>Capacity used by the eviction tests - small enough to force one. */
    private static final int MAX = 2;

    /**
     * <p>A lookup on the receive path must not count as a use of the entry: the
     * cache is least-recently-used, so if a read re-ordered it, an attacker
     * spraying connection IDs would keep entries alive that the transport meant to
     * drop. The oldest entry by insertion is the one evicted, whatever was read.
     */
    @Test
    public void testGetDoesNotDisturbEvictionOrder() {
        UDPTransport.RecentlyClosed cache = new UDPTransport.RecentlyClosed(MAX);
        PeerStateDestroyed first = mock(PeerStateDestroyed.class);
        PeerStateDestroyed second = mock(PeerStateDestroyed.class);
        PeerStateDestroyed third = mock(PeerStateDestroyed.class);
        cache.put(1L, first);
        cache.put(2L, second);
        // read both, so a read that re-linked the LRU list would spare the first
        assertSame(first, cache.get(1L));
        assertSame(second, cache.get(2L));
        cache.put(3L, third);
        verify(first, times(1)).kill();
        verify(second, never()).kill();
        assertNull(cache.get(1L));
        assertSame(second, cache.get(2L));
        assertSame(third, cache.get(3L));
    }

    /**
     * <p>Two destroyed sessions can end up with the same receive connection ID.
     * The one already tracked keeps the ID and its armed timers, and the state
     * offered later is killed instead of replacing it.
     */
    @Test
    public void testPutKeepsTheOlderEntry() {
        UDPTransport.RecentlyClosed cache = new UDPTransport.RecentlyClosed(MAX);
        PeerStateDestroyed older = mock(PeerStateDestroyed.class);
        PeerStateDestroyed newer = mock(PeerStateDestroyed.class);
        cache.put(7L, older);
        cache.put(7L, newer);
        assertSame(older, cache.get(7L));
        verify(newer, times(1)).kill();
        verify(older, never()).kill();
        // and the ID is still tracked after the loser was killed
        cache.put(8L, mock(PeerStateDestroyed.class));
        assertSame(older, cache.get(7L));
    }

    /**
     * <p>A tracked connection stops being tracked when its own lifetime ends, and
     * an unknown connection ID is simply not found - neither kills anything, as
     * the state is left to expire on its own.
     */
    @Test
    public void testRemoveStopsTracking() {
        UDPTransport.RecentlyClosed cache = new UDPTransport.RecentlyClosed(MAX);
        PeerStateDestroyed peer = mock(PeerStateDestroyed.class);
        cache.put(3L, peer);
        cache.remove(3L);
        assertNull(cache.get(3L));
        verify(peer, never()).kill();
        // removing an ID that was never tracked, or already gone, changes nothing
        cache.remove(3L);
        assertNull(cache.get(3L));
    }

    /**
     * <p>At transport shutdown every tracked connection is dropped and its timers
     * killed, including the ones that were never looked up.
     */
    @Test
    public void testClearKillsEverything() {
        UDPTransport.RecentlyClosed cache = new UDPTransport.RecentlyClosed(MAX);
        PeerStateDestroyed first = mock(PeerStateDestroyed.class);
        PeerStateDestroyed second = mock(PeerStateDestroyed.class);
        cache.put(1L, first);
        cache.put(2L, second);
        cache.clear();
        verify(first, times(1)).kill();
        verify(second, times(1)).kill();
        assertNull(cache.get(1L));
        assertNull(cache.get(2L));
        // emptying an empty cache is not an error
        cache.clear();
    }

    /**
     * <p>A lookup of an ID that was never tracked returns null rather than the
     * entry stored next to it - the receive path decides a packet is not for a
     * closed connection on a null, so a wrong non-null would hand the packet to a
     * stranger's cipher state.
     */
    @Test
    public void testUnknownConnectionIdNotFound() {
        UDPTransport.RecentlyClosed cache = new UDPTransport.RecentlyClosed(MAX);
        cache.put(1L, mock(PeerStateDestroyed.class));
        assertNull(cache.get(2L));
        assertNull(cache.get(0L));
        assertNull(cache.get(-1L));
    }
}
