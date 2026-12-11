package org.klomp.snark;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.util.UUID;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Tests for the staging-tree cleanup: <code>Storage.pruneEmptyDirs</code> removes
 * the folders a completed file leaves behind in the staging directory, and
 * <code>Storage.deleteIfEmpty</code> removes the torrent's own staging folder once
 * nothing is staged in it.
 *
 * <p>A multi-file torrent stages under a folder named for the torrent, with one
 * subfolder per folder in the torrent. Copying the last file out of a subfolder
 * used to leave that subfolder, and every folder above it, in the staging area for
 * the life of the router, so a router that had downloaded a hundred multi-file
 * torrents carried a hundred empty trees in its temp dir.
 */
public class StagingPruneTest {

    /**
     * <p>A fixture group for the staging-tree cleanup; it holds no state.
     */
    public StagingPruneTest() {}

    /** <p>The staging root built for each test, removed again afterwards. */
    private File _root;

    /**
     * <p>Create a staging root outside the repo, so the test never writes into the
     * workspace.
     */
    @Before
    public void setUp() {
        _root = new File(System.getProperty("java.io.tmpdir"),
                         "snarkprune-" + UUID.randomUUID().toString());
        if (!_root.mkdirs()) {
            throw new IllegalStateException("could not create " + _root);
        }
    }

    /**
     * <p>Remove whatever is left of the staging root, so a test that failed halfway
     * does not leave a tree behind in the temp dir.
     */
    @After
    public void tearDown() {
        deleteTree(_root);
    }

    /**
     * <p>The folders a moved file leaves behind go away, and the staging root itself
     * is left for the caller to remove once it is empty.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testEmptyFoldersAboveAMovedFileGoAway() throws IOException {
        File deep = mkdirs("album/disc1");
        File file = touch(deep, "track.flac");
        file.delete();
        assertEquals(2, Storage.pruneEmptyDirs(file.getParentFile(), _root));
        assertFalse(deep.exists());
        assertFalse(new File(_root, "album").exists());
        assertTrue(_root.exists());
    }

    /**
     * <p>A folder still holding an unfinished file is left alone, and so is its
     * parent: pruning stops at the first folder that is not empty.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testFolderWithAnUnfinishedFileIsKept() throws IOException {
        File done = mkdirs("album/disc1");
        File kept = mkdirs("album/disc2");
        touch(done, "track.flac").delete();
        touch(kept, "track2.flac");
        assertEquals(1, Storage.pruneEmptyDirs(done, _root));
        assertFalse(done.exists());
        assertTrue(kept.exists());
        assertTrue(new File(_root, "album").exists());
    }

    /**
     * <p>The staging root is never removed by the walk up from a file, so a torrent
     * that still has files to stage keeps its folder.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testPruneStopsAtTheStagingRoot() throws IOException {
        File deep = mkdirs("album/disc1");
        touch(deep, "track.flac").delete();
        assertEquals(2, Storage.pruneEmptyDirs(deep, _root));
        assertEquals(0, Storage.pruneEmptyDirs(_root, _root));
        assertTrue(_root.exists());
    }

    /**
     * <p>A folder outside this torrent's staging tree is not touched, so a path mixup
     * cannot delete the configured temp dir or a sibling torrent's folder.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testPruneDoesNotTouchAFolderOutsideTheRoot() throws IOException {
        File outside = mkdirs("sibling-torrent/folder");
        File other = new File(_root.getParentFile(),
                              "snarkprune-other-" + UUID.randomUUID().toString());
        try {
            assertTrue(other.mkdirs());
            File inside = new File(other, "folder");
            assertTrue(inside.mkdirs());
            assertEquals(0, Storage.pruneEmptyDirs(inside, _root));
            assertTrue(inside.exists());
            assertTrue(outside.exists());
        } finally {
            deleteTree(other);
        }
    }

    /**
     * <p>The staging root goes once it holds nothing, which is the last thing a
     * fully-moved torrent leaves behind.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testStagingRootGoesWhenEmpty() throws IOException {
        File deep = mkdirs("album/disc1");
        touch(deep, "track.flac").delete();
        Storage.pruneEmptyDirs(deep, _root);
        assertTrue(Storage.deleteIfEmpty(_root));
        assertFalse(_root.exists());
    }

    /**
     * <p>The whole staging tree of a torrent is gone after the last file is copied out
     * of it - the state the staging folder is left in today is a folder per folder
     * of the torrent, empty, for the life of the router.
     *
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testStagingTreeGoesAfterTheLastFileMoves() throws IOException {
        File first = touch(mkdirs("album/disc1"), "track.flac");
        File second = touch(mkdirs("album/disc2"), "track2.flac");
        first.delete();
        assertFalse(Storage.pruneStagingTree(first, _root));
        assertTrue(new File(_root, "album").exists());
        second.delete();
        assertTrue(Storage.pruneStagingTree(second, _root));
        assertFalse(_root.exists());
    }

    /**
     * <p>A folder that is not empty, or does not exist, is not deleted and the call
     * says so - several copy threads may ask about the same folder at once.
     * @throws IOException if a fixture file cannot be created
     */
    @Test
    public void testDeleteIfEmptyRefusesNonEmptyAndMissing() throws IOException {
        File kept = mkdirs("album");
        touch(kept, "track.flac");
        assertFalse(Storage.deleteIfEmpty(kept));
        assertTrue(kept.exists());
        assertFalse(Storage.deleteIfEmpty(new File(_root, "never-created")));
    }

    /**
     * <p>Create a folder tree under the staging root.
     *
     * @param path folders to create, separated by slashes
     * @return the deepest folder created
     */
    private File mkdirs(String path) {
        File dir = new File(_root, path);
        if (!dir.mkdirs()) {
            throw new IllegalStateException("could not create " + dir);
        }
        return dir;
    }

    /**
     * <p>Create an empty file.
     *
     * @param dir the folder to create it in
     * @param name the file's name
     * @return the file created
     * @throws IOException if a fixture file cannot be created
     */
    private File touch(File dir, String name) throws IOException {
        File file = new File(dir, name);
        if (!file.createNewFile()) {
            throw new IOException("could not create " + file);
        }
        return file;
    }

    /**
     * <p>Remove a folder and everything under it, deepest first.
     *
     * @param dir the folder to remove, ignored when null
     */
    private static void deleteTree(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        String[] names = dir.list();
        if (names != null) {
            for (String name : names) {
                File child = new File(dir, name);
                if (child.isDirectory()) {
                    deleteTree(child);
                } else {
                    child.delete();
                }
            }
        }
        dir.delete();
    }
}
