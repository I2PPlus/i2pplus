package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.*;

import net.i2p.data.Certificate;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

public class TransientDataStoreTest {

    private static RouterContext _context;
    private TransientDataStore _store;

    @BeforeClass
    public static void checkContext() {
        _context = RouterTestHelper.getContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
    }

    @Before
    public void setUp() {
        Assume.assumeTrue("No RouterContext available", _context != null);
        _store = new TransientDataStore(_context);
    }

    private Hash randomHash() {
        Hash h = new Hash();
        byte[] d = new byte[Hash.HASH_LENGTH];
        _context.random().nextBytes(d);
        h.setData(d);
        return h;
    }

    private RouterInfo createRouterInfo(int seed) {
        RouterInfo ri = new RouterInfo();
        RouterIdentity ident = new RouterIdentity();
        ident.setCertificate(new Certificate(Certificate.CERTIFICATE_TYPE_NULL, null));
        byte[] pk = new byte[PublicKey.KEYSIZE_BYTES];
        pk[pk.length - 1] = (byte) seed;
        ident.setPublicKey(new PublicKey(pk));
        byte[] spk = new byte[SigningPublicKey.KEYSIZE_BYTES];
        spk[0] = (byte) seed;
        spk[1] = (byte) (seed >> 8);
        ident.setSigningPublicKey(new SigningPublicKey(spk));
        ri.setIdentity(ident);
        ri.setPublished(_context.clock().now());
        return ri;
    }

    /**
     * <p>A single-lease LeaseSet whose sole lease ends at endDate.
     *
     * @param endDate absolute time in ms on the context clock when the lease
     *                expires; a value in the past makes the lease expired
     * @return a LeaseSet holding one lease on an all-zero gateway hash, with
     *         tunnel id 1234
     */
    private LeaseSet createLeaseSet(long endDate) {
        LeaseSet ls = new LeaseSet();
        Lease l = new Lease();
        l.setGateway(new Hash());
        l.setTunnelId(new TunnelId(1234));
        l.setEndDate(endDate);
        ls.addLease(l);
        return ls;
    }

    @Test
    public void testIsInitialized() {
        assertTrue(_store.isInitialized());
    }

    @Test
    public void testEmptyStore() {
        assertEquals(0, _store.size());
        assertNull(_store.get(randomHash()));
    }

    @Test
    public void testPutRouterInfo() {
        Hash key = randomHash();
        RouterInfo ri = createRouterInfo(1);
        assertTrue(_store.put(key, ri));
        assertEquals(1, _store.size());
    }

    @Test
    public void testGetRouterInfo() {
        Hash key = randomHash();
        RouterInfo ri = createRouterInfo(1);
        _store.put(key, ri);
        assertEquals(ri, _store.get(key));
    }

    @Test
    public void testGetNonexistent() {
        assertNull(_store.get(randomHash()));
    }

    @Test
    public void testGetNullKey() {
        assertNull(_store.get(null));
    }

    @Test
    public void testRemoveExisting() {
        Hash key = randomHash();
        RouterInfo ri = createRouterInfo(1);
        _store.put(key, ri);
        assertEquals(ri, _store.remove(key));
        assertEquals(0, _store.size());
        assertNull(_store.get(key));
    }

    @Test
    public void testRemoveNonexistent() {
        assertNull(_store.remove(randomHash()));
    }

    @Test
    public void testIsKnown() {
        Hash key = randomHash();
        assertFalse(_store.isKnown(key));
        _store.put(key, createRouterInfo(1));
        assertTrue(_store.isKnown(key));
    }

    @Test
    public void testStopClearsStore() {
        Hash key = randomHash();
        _store.put(key, createRouterInfo(1));
        assertEquals(1, _store.size());
        _store.stop();
        assertEquals(0, _store.size());
    }

    @Test
    public void testGetKeys() {
        Hash key1 = randomHash();
        Hash key2 = randomHash();
        _store.put(key1, createRouterInfo(1));
        _store.put(key2, createRouterInfo(1));
        assertTrue(_store.getKeys().contains(key1));
        assertTrue(_store.getKeys().contains(key2));
    }

    @Test(expected = UnsupportedOperationException.class)
    public void testGetKeysUnmodifiable() {
        _store.put(randomHash(), createRouterInfo(1));
        _store.getKeys().clear();
    }

    @Test
    public void testGetEntries() {
        RouterInfo ri = createRouterInfo(1);
        Hash key = randomHash();
        _store.put(key, ri);
        assertTrue(_store.getEntries().contains(ri));
    }

    @Test
    public void testGetEntriesUnmodifiable() {
        _store.put(randomHash(), createRouterInfo(1));
        try {
            _store.getEntries().clear();
            fail("Should throw UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
        }
    }

    @Test
    public void testForcePut() {
        Hash key = randomHash();
        RouterInfo ri1 = createRouterInfo(1);
        RouterInfo ri2 = createRouterInfo(1);
        assertTrue(_store.forcePut(key, ri1));
        assertTrue(_store.forcePut(key, ri2));
        assertEquals(1, _store.size());
        assertEquals(ri2, _store.get(key));
    }

    @Test
    public void testPutNullDataReturnsFalse() {
        assertFalse(_store.put(randomHash(), null));
    }

    @Test
    public void testPutPersistThrows() {
        try {
            _store.put(randomHash(), createRouterInfo(1), true);
            fail("Should throw UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
        }
    }

    @Test
    public void testGetPersistThrows() {
        try {
            _store.get(randomHash(), true);
            fail("Should throw UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
        }
    }

    @Test
    public void testRemovePersistThrows() {
        try {
            _store.remove(randomHash(), true);
            fail("Should throw UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
        }
    }

    @Test
    public void testCountLeaseSetsEmpty() {
        assertEquals(0, _store.countLeaseSets());
    }

    @Test
    public void testCountLeaseSetsRouterInfosDontCount() {
        _store.put(randomHash(), createRouterInfo(1));
        _store.put(randomHash(), createRouterInfo(1));
        assertEquals(0, _store.countLeaseSets());
    }

    @Test
    public void testCountLeaseSets() {
        Hash key = randomHash();
        LeaseSet ls = new LeaseSet();
        assertTrue(_store.put(key, ls));
        assertEquals(1, _store.countLeaseSets());
    }

    @Test
    public void testReplaceWithNewer() {
        Hash key = randomHash();
        long now = _context.clock().now();
        LeaseSet stored = createLeaseSet(now + 60 * 1000);
        LeaseSet incoming = createLeaseSet(now + 120 * 1000);
        assertTrue(_store.put(key, stored));
        assertTrue("Newer copy must replace a current entry", _store.put(key, incoming));
        assertSame(incoming, _store.get(key));
    }

    @Test
    public void testRejectDuplicateWhileCurrent() {
        Hash key = randomHash();
        long end = _context.clock().now() + 300 * 1000;
        LeaseSet stored = createLeaseSet(end);
        LeaseSet incoming = createLeaseSet(end);
        assertTrue(_store.put(key, stored));
        assertFalse("Same-dated current copy must not clobber", _store.put(key, incoming));
        assertSame(stored, _store.get(key));
    }

    @Test
    public void testRejectOlderWhileCurrent() {
        Hash key = randomHash();
        long now = _context.clock().now();
        LeaseSet stored = createLeaseSet(now + 60 * 1000);
        LeaseSet incoming = createLeaseSet(now - 120 * 1000);
        assertTrue(_store.put(key, stored));
        assertFalse("Older copy must not clobber a current entry", _store.put(key, incoming));
        assertSame(stored, _store.get(key));
    }

    @Test
    public void testReplaceLapsedEqualDatedCopy() {
        Hash key = randomHash();
        long end = _context.clock().now() - 60 * 1000;
        LeaseSet stored = createLeaseSet(end);
        LeaseSet incoming = createLeaseSet(end);
        assertTrue(_store.put(key, stored));
        assertTrue("Same-dated copy must refresh a lapsed entry", _store.put(key, incoming));
        assertSame(incoming, _store.get(key));
    }

    @Test
    public void testReplaceLapsedOlderCopy() {
        Hash key = randomHash();
        long now = _context.clock().now();
        LeaseSet stored = createLeaseSet(now - 60 * 1000);
        LeaseSet incoming = createLeaseSet(now - 120 * 1000);
        assertTrue(_store.put(key, stored));
        assertTrue("Older-dated copy must refresh a lapsed entry", _store.put(key, incoming));
        assertSame(incoming, _store.get(key));
    }

    @Test
    public void testMultiplePuts() {
        for (int i = 0; i < 100; i++) {
            _store.put(randomHash(), createRouterInfo(1));
        }
        assertEquals(100, _store.size());
    }

    @Test
    public void testToString() {
        _store.put(randomHash(), createRouterInfo(1));
        String s = _store.toString();
        assertNotNull(s);
        assertTrue(s.contains("Transient DataStore"));
    }
}
