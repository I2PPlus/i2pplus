package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import net.i2p.data.Base64;
import net.i2p.data.Hash;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>The queued peer bans under a monitor. The blocklist fills one HashMap with
 * the router hashes it finds while reading its files, and the console's "unban
 * everything" clears that same map. The read runs under the blocklist's reload
 * monitor, the clear ran under no monitor at all, and the country-file read
 * fills the map under a third lock - so a clear could land in the middle of a
 * fill, and a HashMap written by two threads at once loses entries, throws
 * ConcurrentModificationException at whoever walks it next, or spins in get().
 *
 * <p>This pins the contract the fix gives: clearing while a read is in flight
 * throws nothing anywhere and leaves the map readable. The interleaving it is
 * guarding is not reproducible on purpose, so the case is run as a hammer, not
 * as a single scheduled race.
 *
 * @since 0.9.72+
 */
public class BlocklistPeerBanClearTest {

    /** <p>The feed file's name, as Blocklist names it in the feed directory. */
    private static final String FEED_NAME = "blocklist.txt";

    /** <p>Router-hash entries in the fixture feed. */
    private static final int ENTRIES = 200;

    /** <p>Context the blocklist and its feed directory come from. */
    private static RouterContext _ctx;

    /** <p>Builds the context, skipping the class when none can be created. */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>Holds no state beyond the context built for the class. */
    public BlocklistPeerBanClearTest() {}

    /**
     * <p>A console clear running against repeated feed reads: neither thread throws,
     * and the map is still readable and complete once the clearer has stopped.
     *
     * @throws Exception if the feed cannot be written or the reader cannot be joined
     */
    @Test
    public void testClearDuringReadLeavesTheMapReadable() throws Exception {
        File feed = writeFeed(ENTRIES);
        Blocklist bl = new Blocklist(_ctx);
        try {
            final Object blf = blocklistFile(feed, "feed");
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            Thread clearer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        for (int i = 0; i < 300; i++) {
                            bl.clearAll();
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }
            });
            clearer.start();
            try {
                for (int round = 0; round < 20; round++) {
                    read(bl, blf, new long[8], 0);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
            clearer.join(30000);
            assertNull("a thread threw while the map was shared: " + failure.get(), failure.get());

            // once nobody else is clearing, a read owns the map and it is complete
            read(bl, blf, new long[8], 0);
            Map<?, ?> peers = peerBlocklist(bl);
            assertEquals("router hashes in the map after the clears stopped", ENTRIES, peers.size());
            assertTrue("the map is not walkable", peers.containsKey(firstFeedHash()));
        } finally {
            feed.delete();
        }
    }

    /**
     * <p>The hash the fixture writes first, so the test can name an entry it knows
     * the feed contains.
     *
     * @return the hash of the feed's first entry
     */
    private static Hash firstFeedHash() {
        return feedHash(0);
    }

    /**
     * <p>The hash of fixture entry n, built the way the fixture writes it.
     *
     * @param n the entry number
     * @return a 32-byte hash distinct for each n
     */
    private static Hash feedHash(int n) {
        byte[] hb = new byte[Hash.HASH_LENGTH];
        hb[0] = (byte) (n >>> 8);
        hb[1] = (byte) n;
        hb[2] = (byte) 'z';
        return Hash.create(hb);
    }

    /**
     * <p>Writes a feed file of router-hash entries, each in the form the writer
     * emits: a reason, a colon, then the base64 hash.
     *
     * @param entries entries to write, each with a distinct hash
     * @return the feed file, in the place the blocklist reads it from
     * @throws IOException if the file cannot be written
     */
    private static File writeFeed(int entries) throws IOException {
        File feed = _ctx.feedFile(FEED_NAME);
        File dir = feed.getParentFile();
        dir.mkdirs();
        try (FileWriter w = new FileWriter(feed)) {
            w.write("# 2026-01-01T00:00:00Z\n");
            for (int i = 0; i < entries; i++) {
                w.write("Blocklist feed 2026-01-01:" + Base64.encode(feedHash(i).getData()) + "\n");
            }
        }
        feed.setLastModified(System.currentTimeMillis());
        return feed;
    }

    /**
     * <p>Names one blocklist file the way Blocklist does internally.
     *
     * @param f the feed file to name
     * @param id the identifier the blocklist records for that file
     * @return the BLFile instance
     */
    private static Object blocklistFile(File f, String id) {
        try {
            Class<?> blf = Class.forName("net.i2p.router.Blocklist$BLFile");
            Constructor<?> ctor = blf.getDeclaredConstructor(File.class, String.class);
            ctor.setAccessible(true);
            return ctor.newInstance(f, id);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * <p>Runs one private read of a blocklist file.
     *
     * @param bl the blocklist to read into
     * @param blf the file to read
     * @param blocks the array to place packed ranges in
     * @param count entries already in that array
     * @return the entry count the read reports
     * @throws InvocationTargetException if the read threw - the failure this case
     *                                   is watching for
     * @throws ReflectiveOperationException if the method could not be reached
     */
    private static int read(Blocklist bl, Object blf, long[] blocks, int count) throws ReflectiveOperationException {
        Method m = Blocklist.class.getDeclaredMethod("readBlocklistFile",
                                                     Class.forName("net.i2p.router.Blocklist$BLFile"),
                                                     long[].class, int.class);
        m.setAccessible(true);
        return ((Integer) m.invoke(bl, blf, blocks, count)).intValue();
    }

    /**
     * <p>The queued peer bans, as the blocklist holds them.
     *
     * @param bl the blocklist to read
     * @return the map of router hash to ban reason
     * @throws ReflectiveOperationException if the field could not be reached
     */
    private static Map<?, ?> peerBlocklist(Blocklist bl) throws ReflectiveOperationException {
        Field f = Blocklist.class.getDeclaredField("_peerBlocklist");
        f.setAccessible(true);
        return (Map<?, ?>) f.get(bl);
    }
}
