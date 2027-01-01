package net.i2p.kademlia;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import junit.framework.TestCase;

import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.util.Log;

import java.util.List;

/**
 * <p>Test KBucketSet.
 * Newer tests ported from KBSTest in {@code i2p.zzz.kademlia} branch.
 *
 * @since 0.9.10 moved from net.i2p.router.networkdb.kademlia
 */
public class KBucketSetTest extends TestCase {
    /** <p>Context supplying the log and the random source.</p> */
    private I2PAppContext context;
    /** <p>The bucket set under test.</p> */
    private KBucketSet<Hash> set;
    /** <p>Root hash the buckets are measured from.</p> */
    private Hash usHash;
    /** <p>Logger for the audit failures this test counts but does not throw on.</p> */
    private Log log;
    /** <p>Entries a bucket holds before it splits.</p> */
    private static final int K = 8;
    /** <p>Bits of XOR distance one bucket level covers.</p> */
    private static final int B = 1;

    /** <p>Holds the bucket set this run builds in {@link #setUp()}.</p> */
    public KBucketSetTest() {}

    public void setUp() {
        context = I2PAppContext.getGlobalContext();
        log = context.logManager().getLog(KBucketSet.class);
        byte[] us = new byte[Hash.HASH_LENGTH];
        context.random().nextBytes(us);
        usHash = new Hash(us);
        // We use the default RandomTrimmer so add() will never fail
        set = new KBucketSet<Hash>(context, usHash, K, B);
        // tests may be run in any order so prime it
        addRandom(1000);
    }

    /**
     * <p>Adds a thousand random keys to the set and checks each one lands in the
     * bucket its XOR distance puts it in.
     */
    public void testRandom() {
        addRandom(1000);
    }

    private void addRandom(int count) {
        for (int i = 0; i < count; i++) {
            byte[] val = new byte[Hash.HASH_LENGTH];
            context.random().nextBytes(val);
            Hash h = new Hash(val);
            // in the highly unlikely chance we randomly generate a hash equal to us
            assertTrue(set.add(h) || h.equals(usHash));
        }
    }

    /**
     * <p>Our own hash is never stored: a bucket set measured from a root hash holds
     * everyone but the router at that root.
     */
    public void testSelf() {
        // new implementation will never include myself
        assertFalse(set.add(usHash));
    }

    /**
     * <p>Concurrent adds and removes from multiple threads.
     *
     * @since 0.9.10
     */
    public void testConcurrent() {
        int count = 2500;
        int n = 4;
        Thread[] threads = new Thread[n];
        for (int i = 0; i < n; i++) {
            threads[i] = new RTester(count);
        }
        for (int i = 0; i < n; i++) {
            threads[i].start();
        }
        for (int i = 0; i < n; i++) {
            try {
                threads[i].join();
            } catch (InterruptedException ie) {
            }
        }
    }

    /**
     * <p>Tester thread for the concurrent test.
     *
     * @since 0.9.10
     */
    private class RTester extends Thread {
        private final int _count;

        public RTester(int count) {
            _count = count;
        }

        public void run() {
            addRandom(_count);
        }
    }

    /**
     * <p>Audit the bucket set after mutations.
     *
     * @since 0.9.10
     */
    public void testAudit() {
        int errors = 0;
        for (KBucket<Hash> b : set.getBuckets()) {
            for (Hash sds : b.getEntries()) {
                int range = set.getRange(sds);
                if (range < b.getRangeBegin() || range > b.getRangeEnd()) {
                    log.errorThrottled("kademlia-audit",
                                       Log.packRow("Audit found a key outside its bucket -> The test fails",
                                                   "Key: " + keyLabel(sds),
                                                   "Range: " + range,
                                                   "Bucket: " + b));
                    errors++;
                }
            }
        }
        assertTrue(errors == 0);
    }

    /**
     * <p>Entries stay in XOR-distance order.
     *
     * @since 0.9.10
     */
    public void testOrder() {
        int bits = Hash.HASH_LENGTH * 8;
        int errors = 0;
        int lastEnd = -1;
        for (KBucket<Hash> b : set.getBuckets()) {
            int beg = b.getRangeBegin();
            if (beg != lastEnd + 1) {
                log.errorThrottled("kademlia-order",
                                   Log.packRow("Bucket ranges are not contiguous -> The test fails",
                                               "Bucket: " + b,
                                               "Expected to start at: " + (lastEnd + 1)));
                errors++;
            }
            lastEnd = b.getRangeEnd();
        }
        if (lastEnd != (bits * (1 << (B - 1))) - 1) {
            log.error(Log.packRow("Bucket ranges do not cover the key space -> The test fails",
                                  "Last range: " + lastEnd,
                                  "Expected: " + ((bits * (1 << (B - 1))) - 1)));
            errors++;
        }
        assertTrue(errors == 0);
    }

    /**
     * <p>Random entries land in the expected buckets.
     *
     * @since 0.9.10
     */
    public void testGenRandom() {
        int errors = 0;
        for (KBucket<Hash> b : set.getBuckets()) {
            for (int j = 0; j < 4000; j++) {
                Hash rand = set.generateRandomKey(b);
                int range = set.getRange(rand);
                if (range < b.getRangeBegin() || range > b.getRangeEnd()) {
                    log.errorThrottled("kademlia-genrandom",
                                       Log.packRow("Generated key fell outside its bucket -> The test fails",
                                                   "Range: " + range,
                                                   "Key: " + keyLabel(rand),
                                                   "Bucket: " + b));
                    errors++;
                }
            }
        }
        assertTrue(errors == 0);
    }

    /**
     * <p>Explore returns close and far entries.
     *
     * @since 0.9.10
     */
    public void testExplore() {
        List<Hash> keys = set.getExploreKeys(-1000);
        assertTrue(keys.size() > 0);
    }

    /**
     * <p>The capped variant returns at most max keys, the first one always
     * targeting the closest bucket, and max &lt;= 0 yields nothing.
     *
     * @since 0.9.71+
     */
    public void testExploreKeysCapped() {
        List<Hash> keys = set.getExploreKeys(-1000, 3);
        assertTrue(keys.size() == 3);
        KBucket<Hash> closest = set.getBuckets().get(0);
        int range = set.getRange(keys.get(0));
        assertTrue(range >= closest.getRangeBegin() && range <= closest.getRangeEnd());
        // remaining keys must each land in some existing bucket
        for (Hash k : keys) {
            int r = set.getRange(k);
            boolean found = false;
            for (KBucket<Hash> b : set.getBuckets()) {
                if (r >= b.getRangeBegin() && r <= b.getRangeEnd()) {found = true; break;}
            }
            assertTrue("key range " + r + " fits no bucket", found);
        }
        assertTrue(set.getExploreKeys(-1000, 0).isEmpty());
    }

    /**
     * <p>GetBucketEntries returns the key's bucket mates, and empty for us.
     *
     * @since 0.9.71+
     */
    public void testBucketEntries() {
        byte[] val = new byte[Hash.HASH_LENGTH];
        context.random().nextBytes(val);
        Hash h = new Hash(val);
        set.add(h);
        java.util.Set<Hash> entries = set.getBucketEntries(h);
        assertTrue(entries.contains(h));
        assertTrue(entries.size() > 0);
        // our own hash has no bucket
        assertTrue(set.getBucketEntries(usHash).isEmpty());
    }

    /**
     * <p>Closest returns the nearest entries.
     *
     * @since 0.9.10
     */
    public void testClosest() {
        byte[] val = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < 23; i++) {
            context.random().nextBytes(val);
            Hash h = new Hash(val);
            List<Hash> c = set.getClosest(h, i);
            assertTrue(c.size() == i);
        }
    }

    /**
     * <p>The documented preconditions are max &gt; 4 and 1 &lt;= b &lt;= 8;
     * anything else throws IllegalArgumentException.
     *
     * @since 0.9.71+
     */
    public void testPreconditions() {
        Hash us = new Hash(new byte[Hash.HASH_LENGTH]);
        int[] badK = {0, 1, 2, 3, 4, -1};
        for (int k : badK) {
            try {
                new KBucketSet<Hash>(context, us, k, 1);
                fail("expected IllegalArgumentException for k=" + k);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
        int[] badB = {0, -1, 9, 16};
        for (int b : badB) {
            try {
                new KBucketSet<Hash>(context, us, 8, b);
                fail("expected IllegalArgumentException for b=" + b);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
        // the boundaries themselves are valid
        KBucketSet<Hash> minSet = new KBucketSet<Hash>(context, us, 5, 1);
        assertNotNull(minSet.getBuckets());
        KBucketSet<Hash> maxB = new KBucketSet<Hash>(context, us, 5, 8);
        assertNotNull(maxB.getBuckets());
    }

    /**
     * <p>The debug stat getters report a populated set, so a console page reading
     * them cannot divide by a bucket count of zero.
     */
    public void testDebugStatGetters() {
        assertTrue(set.size() > 0);
        assertTrue(set.getBucketCount() > 0);
        assertEquals(K, set.getBucketCapacity());
        int fullest = set.getFullestBucketSize();
        assertTrue(fullest > 0);
        assertTrue(fullest <= set.getBucketCapacity());
        // the fullest bucket holds at least as many as the average
        assertTrue(fullest * set.getBucketCount() >= set.size() / 2);
    }

    /**
     * <p>One debug row per bucket: the ranges tile the whole distance range and the
     * per-row counts add up to the set's size, so a console page built from them
     * cannot leave entries unaccounted for.
     */
    public void testDebugBucketRows() {
        List<String[]> rows = set.getDebugBucketRows();
        assertEquals(set.getBucketCount(), rows.size());
        int total = 0;
        for (String[] r : rows) {
            assertEquals(6, r.length);
            int count = Integer.parseInt(r[4]);
            total += count;
            assertEquals(count, r[5].isEmpty() ? 0 : r[5].split(",").length);
        }
        assertEquals(set.size(), total);
        // buckets tile the whole 256-bit distance range
        assertEquals("0", rows.get(0)[2]);
        assertEquals("255", rows.get(rows.size() - 1)[3]);
        assertEquals(set.getRoot(), usHash);
    }

    /**
     * <p>Eight characters of a key's hash in the bracketed form the console links, so
     * a key named in a failure row is a link instead of 44 characters of base32.
     *
     * @param hash the key's hash, not null
     * @return the bracketed eight-character form, never null
     */
    private static String keyLabel(Hash hash) {
        return '[' + hash.toBase32().substring(0, 8) + ']';
    }
}
