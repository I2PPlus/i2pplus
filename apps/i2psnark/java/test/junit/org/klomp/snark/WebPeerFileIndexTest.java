package org.klomp.snark;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the bound on the file index a web seed walks while fetching a byte range
 * across the files of a multi-file torrent.
 *
 * <p>The "next file" branch of the fetch loop used to do {@code filenum++} with no
 * check at all, while the branch that finds the first file checks its index against
 * the file list. A range that ends exactly on a file boundary, so no bytes of the
 * next file are wanted, still advanced the index and then read
 * {@code lengths.get(filenum)} past the end — an {@code IndexOutOfBoundsException}
 * thrown from inside the loop, after part of the response body was already written.
 *
 * @since 0.9.72+
 */
public class WebPeerFileIndexTest {

    /**
     * <p>JUnit builds one instance per test method; the helper under test is static
     * and holds nothing between methods.
     */
    public WebPeerFileIndexTest() {
    }

    /**
     * <p>Middle of the list: the next index is simply the following one.
     */
    @Test
    public void middleFilesAdvance() {
        assertEquals(1, WebPeer.nextFileIndex(0, 3));
        assertEquals(2, WebPeer.nextFileIndex(1, 3));
    }

    /**
     * <p>The last file has no next file, and -1 is what the fetch loop turns into the
     * same {@code IllegalStateException} a bad first index already produces.
     */
    @Test
    public void lastFileHasNoNext() {
        assertEquals(-1, WebPeer.nextFileIndex(2, 3));
    }

    /**
     * <p>A single-file torrent never advances, and the entry point of the loop uses
     * -1 for "no file yet", so that value must advance to the only file.
     */
    @Test
    public void singleFileTorrentAdvancesFromTheUnsetIndexOnly() {
        assertEquals(0, WebPeer.nextFileIndex(-1, 1));
        assertEquals(-1, WebPeer.nextFileIndex(0, 1));
    }

    /**
     * <p>An empty file list cannot be advanced into, whatever the current index
     * claims.
     */
    @Test
    public void emptyFileListNeverAdvances() {
        assertEquals(-1, WebPeer.nextFileIndex(-1, 0));
        assertEquals(-1, WebPeer.nextFileIndex(0, 0));
    }
}
