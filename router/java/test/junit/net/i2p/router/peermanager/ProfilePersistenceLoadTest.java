package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;

import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests what a startup load does to the profile files it cannot fit into RAM.
 *
 * <p>The load used to delete them. The cap it read against was a fixed 8,000, not
 * the cap the running store actually uses, so a restart of a router holding 11,188
 * files loaded 8,000 and destroyed 3,188 - profiles of peers that were merely not
 * among the most recently written, several of them still active. The cap now comes
 * from the store's own configured maximum, and files past it stay on disk for the
 * purge job to judge by staleness rather than by count.
 *
 * @since 0.9.72+
 */
public class ProfilePersistenceLoadTest {

    /** <p>Builds nothing - each case builds its own context and profile store. */
    public ProfilePersistenceLoadTest() {
    }

    /** <p>Profiles written for the cases, enough to sit above the load cap below. */
    private static final int WRITTEN = 130;

    /** <p>Load cap used by the cases, passed explicitly so the past-cap path is reached. */
    private static final int CAP = 100;

    /** <p>Context the helper runs against, built per case. */
    private RouterContext _ctx;

    /** <p>Profile directory the case writes into, cleared before and after. */
    private File _dir;

    /**
     * <p>Builds a context and clears the profile directory under its router
     * directory. Skipped if no context can be created.
     */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        _dir = new File(_ctx.getRouterDir(), ProfilePersistenceHelper.DEFAULT_PEER_PROFILE_DIR);
        if (_dir.exists()) {deleteAll(_dir);}
    }

    /** <p>Removes the scratch profile directory so the run leaves nothing behind. */
    @After
    public void tearDown() {
        if (_dir != null && _dir.exists()) {deleteAll(_dir);}
    }

    /**
     * <p>A load that cannot fit the store keeps the files it did not read. The
     * profiles past the cap are the oldest-written tail, and deleting them discarded
     * peer history the disk floor exists to keep.
     */
    @Test
    public void pastCapFilesSurviveTheLoad() {
        ProfilePersistenceHelper helper = newHelperWithProfiles(WRITTEN);
        List<PeerProfile> loaded = helper.readProfiles(CAP);
        assertEquals("profiles read back", CAP, loaded.size());
        assertEquals("profile files still on disk", WRITTEN, countFiles(_dir));
        assertEquals("published on-disk count", WRITTEN, helper.getStoredProfileCount());
    }

    /**
     * <p>The published count is the store, not the load: the console page and the
     * peer.storedProfileCount gauge read the same field, and reporting the number of
     * profiles read back is what made 11,188 files look like 8,000.
     */
    @Test
    public void recountPublishesTheDiskCount() {
        ProfilePersistenceHelper helper = newHelperWithProfiles(WRITTEN);
        helper.readProfiles(CAP);
        assertEquals(WRITTEN, helper.recountStoredProfiles());
        assertEquals(WRITTEN, helper.getStoredProfileCount());
    }

    /**
     * <p>The age trim does not touch a store at or below the disk floor, so the
     * profiles a restart left unread are still there for the next one.
     */
    @Test
    public void ageTrimLeavesAStoreUnderTheFloorAlone() {
        ProfilePersistenceHelper helper = newHelperWithProfiles(WRITTEN);
        assertEquals("no age deletions below the floor", 0, helper.deleteOldProfiles(1));
        assertEquals(WRITTEN, countFiles(_dir));
    }

    /**
     * <p>A helper over a profile directory holding {@code count} written profiles.
     *
     * @param count profiles to write
     * @return the helper, over a directory holding {@code count} readable profiles
     */
    private ProfilePersistenceHelper newHelperWithProfiles(int count) {
        ProfilePersistenceHelper helper = new ProfilePersistenceHelper(_ctx);
        long now = _ctx.clock().now();
        for (int i = 0; i < count; i++) {
            PeerProfile prof = new PeerProfile(_ctx, hash(i));
            prof.setLastSendSuccessful(now - i);
            prof.setLastHeardFrom(now - i);
            assertTrue("profile " + i + " not written", helper.writeProfile(prof));
        }
        return helper;
    }

    /**
     * <p>A distinct peer hash per written profile.
     *
     * @param seed the distinguishing byte
     * @return the hash, never null
     */
    private static Hash hash(int seed) {
        byte[] b = new byte[32];
        b[0] = (byte) 0x7f;
        b[31] = (byte) seed;
        return Hash.create(b);
    }

    /**
     * <p>Profile files under a directory tree.
     *
     * @param root the directory to walk
     * @return the number of profile files found
     */
    private static int countFiles(File root) {
        int n = 0;
        File[] subs = root.listFiles();
        if (subs == null) {return 0;}
        for (File f : subs) {
            if (f.isDirectory()) {n += countFiles(f);}
            else if (f.getName().startsWith("profile-")) {n++;}
        }
        return n;
    }

    /**
     * <p>Deletes a directory tree.
     *
     * @param file the file or directory to remove
     */
    private static void deleteAll(File file) {
        File[] subs = file.listFiles();
        if (subs != null) {
            for (File f : subs) {deleteAll(f);}
        }
        file.delete();
    }
}
