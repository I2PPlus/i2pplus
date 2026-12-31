package org.rrd4j.core.jrrd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Pins where a read of an RRD file lands when it is told to seek.
 *
 * <p>The reader takes a long offset and a {@code ByteBuffer} position is an int, so
 * the cast alone folded an out-of-range offset back into the file: {@code 2**32}
 * became 0 and the caller got the header it had asked to skip, with nothing
 * anywhere saying that the graph it was reading was nonsense. The range is checked
 * now, so a bad offset fails at the seek.
 *
 * <p>This reader takes the RRDtool layout, not the one this library writes, so the
 * fixture is a small file with that header - the float cookie at the offset the
 * reader identifies the layout by, and the two counts behind it - rather than a
 * database built by the writer.
 *
 * @since 0.9.72+
 */
public class RRDFileSeekTest {

    /**
     * <p>Runs one throwaway file at a time, written fresh for each test.
     */
    public RRDFileSeekTest() {}

    /** <p>Bytes of the RRDtool float cookie for a little-endian file.</p> */
    private static final byte[] COOKIE = {
        0x2F, 0x25, (byte) 0xC0, (byte) 0xC7, 0x43, 0x2B, 0x1F, 0x5B
    };

    /** <p>Length of the fixture file, in bytes.</p> */
    private static final int FILE_LEN = 64;

    /** <p>The file on disk, read by the class under test.</p> */
    private File file;
    /** <p>The reader under test.</p> */
    private RRDFile rrd;

    /**
     * <p>Writes a minimal RRDtool-layout file in the JVM's scratch directory and
     * opens it with the reader under test.
     *
     * @throws IOException if the file cannot be written or opened
     */
    @Before
    public void setUp() throws IOException {
        byte[] bytes = new byte[FILE_LEN];
        System.arraycopy("RRD0003".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0, 7);
        // the cookie at offset 12 is what tells the reader this is a 4-byte-aligned
        // file; the two counts that follow are the data source and archive counts
        System.arraycopy(COOKIE, 0, bytes, 12, COOKIE.length);
        bytes[20] = 1;
        bytes[24] = 1;
        file = File.createTempFile("rrd-file-seek-test", ".rrd");
        Files.write(file.toPath(), bytes);
        rrd = new RRDFile(file);
    }

    /**
     * <p>Closes the reader and removes the file.
     *
     * @throws IOException if the reader cannot be closed
     */
    @After
    public void tearDown() throws IOException {
        if (rrd != null) {
            rrd.close();
        }
        if (file != null) {
            file.delete();
        }
    }

    /** <p>An offset inside the file is the offset the next read starts at.</p> */
    @Test
    public void anOffsetInsideTheFileIsUsed() {
        rrd.seek(20);
        assertEquals(20, rrd.getFilePointer());
    }

    /** <p>The end of the mapped region is a legal offset - reading there just yields nothing.</p> */
    @Test
    public void theEndOfTheFileIsReachable() {
        rrd.seek(FILE_LEN);
        assertEquals(FILE_LEN, rrd.getFilePointer());
    }

    /** <p>One byte past the end is refused, not read as nothing.</p> */
    @Test
    public void oneBytePastTheEndThrows() {
        try {
            rrd.seek(FILE_LEN + 1);
            fail("a seek past the end was accepted");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("file " + FILE_LEN + " bytes"));
        }
    }

    /**
     * <p>An offset that only the long form can express does not fold back to the
     * start of the file. This is the regression: the cast turned {@code 2**32} into
     * 0 and the reader went back to the header.
     */
    @Test
    public void aWrappedOffsetDoesNotLandAtTheStart() {
        try {
            rrd.seek(1L << 32);
            fail("a wrapped offset was accepted");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Position " + (1L << 32)));
        }
    }

    /** <p>A negative offset is refused rather than taken as a position from the end.</p> */
    @Test
    public void aNegativeOffsetThrows() {
        try {
            rrd.seek(-1);
            fail("a negative offset was accepted");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Position -1"));
        }
    }

    /** <p>The failure names both numbers the caller needs to find the bad offset.</p> */
    @Test
    public void theFailureNamesBothNumbers() {
        try {
            rrd.seek(FILE_LEN + 4096);
            fail("a seek past the end was accepted");
        } catch (IllegalArgumentException e) {
            String msg = e.getMessage();
            assertTrue(msg, msg.contains("Position " + (FILE_LEN + 4096)));
            assertTrue(msg, msg.contains("file " + FILE_LEN + " bytes"));
        }
    }
}
