package com.mpatric.mp3agic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import org.junit.Test;

/**
 * <p>The region between the last MPEG frame and the end of the file, which mp3agic reads as a
 * custom tag.
 * <p>Its length was measured as a long and cast straight to the int that sizes the read, so a
 * file past two gigabytes asked for a negative number of bytes - the low-order half of 3GB -
 * and the load died on an IllegalArgumentException about a buffer rather than on anything about
 * the file. Every offset the library keeps is an int, so a region that large is not a tag it can
 * read at all, and it is now reported as no tag.
 *
 * @since 0.9.72+
 */
public class Mp3CustomTagLengthTest {

    /** <p>Bytes of one MPEG-1 Layer III frame at 128 kbps and 44.1 kHz. */
    private static final int FRAME = 417;

    /** <p>Two frames back to back, the least the parser accepts as an MP3 file. */
    private static final int FRAMES = 2 * FRAME;

    /** <p>Bytes of the ID3v1 tag a file may end in, which is not part of the region. */
    private static final int ID3V1 = 128;

    /**
     * <p>A fixture group for the custom tag region; it holds no state.
     *
     * @since 0.9.72+
     */
    public Mp3CustomTagLengthTest() {}

    /**
     * <p>A region past two gigabytes is not read at all. The wrap this replaces is pinned
     * beside it: the low-order half of 3GB is a negative byte count, which is what the read
     * used to be given.
     */
    @Test
    public void aRegionPastTwoGigabytesIsNotRead() {
        long threeGB = 3L * 1024 * 1024 * 1024;
        assertEquals(-1, Mp3File.customTagBytes(threeGB, FRAMES - 1, false));
        int wrapped = (int) (threeGB - FRAMES);
        assertTrue("the count that used to size the read: " + wrapped, wrapped < 0);
    }

    /**
     * <p>A region that fits is reported at its own length, right up to the ceiling of an int,
     * so the limit costs nothing to a file the library can walk.
     */
    @Test
    public void aRegionThatFitsIsReportedAtItsOwnLength() {
        assertEquals(100, Mp3File.customTagBytes(FRAMES + 100, FRAMES - 1, false));
        assertEquals(Integer.MAX_VALUE,
                     Mp3File.customTagBytes(Integer.MAX_VALUE + (long) FRAMES, FRAMES - 1,
                                            false));
        assertEquals(-1, Mp3File.customTagBytes(Integer.MAX_VALUE + 1L + FRAMES, FRAMES - 1,
                                                false));
    }

    /**
     * <p>An ID3v1 tag at the end of the file is not part of the region, and a tail shorter than
     * that tag is no region at all rather than a negative one.
     */
    @Test
    public void theId3v1TagIsNotPartOfTheRegion() {
        assertEquals(72, Mp3File.customTagBytes(FRAMES + 200, FRAMES - 1, true));
        assertEquals(-1, Mp3File.customTagBytes(FRAMES + 100, FRAMES - 1, true));
    }

    /**
     * <p>A file that ends where its last frame ends has no region, which is the same answer the
     * library gave before.
     */
    @Test
    public void aFileEndingAtItsLastFrameHasNoRegion() {
        assertEquals(-1, Mp3File.customTagBytes(FRAMES, FRAMES - 1, false));
    }

    /**
     * <p>A tag between the frames and the end of the file is still read, at its own length, on a
     * real file through the loader that uses this.
     *
     * @throws IOException if the test file cannot be written
     * @throws UnsupportedTagException if the file carries a tag this library cannot read
     * @throws InvalidDataException if the frames written here are not read as frames
     */
    @Test
    public void aTagBetweenTheFramesAndTheEndIsStillRead()
            throws IOException, UnsupportedTagException, InvalidDataException {
        File f = mp3(100);
        try {
            Mp3File mp3 = new Mp3File(f, 65536, true);
            assertEquals("the walk stops at the second frame", FRAMES - 1, mp3.getEndOffset());
            assertTrue("the bytes behind the frames are a tag", mp3.hasCustomTag());
            assertEquals(100, mp3.getCustomTag().length);
        } finally {
            f.delete();
        }
    }

    /**
     * <p>A file with nothing behind its last frame reports no tag, so the ceiling did not turn
     * the empty case into one.
     *
     * @throws IOException if the test file cannot be written
     * @throws UnsupportedTagException if the file carries a tag this library cannot read
     * @throws InvalidDataException if the frames written here are not read as frames
     */
    @Test
    public void aFileWithNothingBehindTheFramesHasNoTag()
            throws IOException, UnsupportedTagException, InvalidDataException {
        File f = mp3(0);
        try {
            Mp3File mp3 = new Mp3File(f, 65536, true);
            assertFalse("nothing behind the last frame: " + mp3.getEndOffset(),
                        mp3.hasCustomTag());
        } finally {
            f.delete();
        }
    }

    /**
     * <p>A file of two valid frames followed by {@code trailing} zero bytes. The zeros are not a
     * frame, so the walk stops at the second one and leaves the tail as the custom tag.
     *
     * @param trailing bytes after the last frame
     * @return the file written
     * @throws IOException if it cannot be written
     */
    private static File mp3(int trailing) throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "mp3agic-tag-length");
        dir.mkdirs();
        File f = File.createTempFile("mp3-tag", ".mp3", dir);
        try (OutputStream os = new FileOutputStream(f)) {
            for (int frame = 0; frame < 2; frame++) {
                os.write(new byte[] {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, (byte) 0x00});
                os.write(new byte[FRAME - 4]);
            }
            os.write(new byte[trailing]);
        }
        return f;
    }
}
