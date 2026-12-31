package i2p.susi.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;

import org.junit.Test;

/**
 * <p>The length a file-backed buffer reports, in the int the Buffer interface returns.
 * <p>A length measured as a long was cast straight to that int, so a buffer past two
 * gigabytes reported its low-order half: a 3GB mail file reported a negative number, which
 * no read call accepts, and a 5GB one reported just over 1GB, four fifths of the message
 * gone with nothing to show it. The ceiling is reported instead, because no caller of this
 * interface can read a buffer that large whole and a length that is too small is a
 * silently truncated message.
 *
 * @since 0.9.72+
 */
public class BufferLengthTest {

    /** <p>Bytes written into a test file, big enough to compress but small enough to hold. */
    private static final int PAYLOAD = 5_000;

    /**
     * <p>A fixture group for the length a buffer reports; it holds no state.
     *
     * @since 0.9.72+
     */
    public BufferLengthTest() {}

    /**
     * <p>A buffer over a whole file reports what the file holds.
     *
     * @throws IOException if the test file cannot be written
     */
    @Test
    public void aFileBufferReportsTheFileLength() throws IOException {
        File f = writeFile(PAYLOAD);
        try {
            assertEquals(PAYLOAD, new FileBuffer(f).getLength());
        } finally {
            f.delete();
        }
    }

    /**
     * <p>A buffer over part of a file reports the part, not the file, since that is the
     * number its caller reads bytes with.
     *
     * @throws IOException if the test file cannot be written
     */
    @Test
    public void aSublenWinsOverTheFileLength() throws IOException {
        File f = writeFile(PAYLOAD);
        try {
            assertEquals(10, new FileBuffer(f, 0, 10).getLength());
        } finally {
            f.delete();
        }
    }

    /**
     * <p>A file that is not there reports no bytes, which is what a caller reading a
     * deleted mail file gets today.
     */
    @Test
    public void aMissingFileReportsNoBytes() {
        File f = new File(scratchDir(), "never-written-" + System.nanoTime() + ".eml");
        assertEquals(0, new FileBuffer(f).getLength());
    }

    /**
     * <p>A length past an int is reported at the ceiling. The two wraps this replaces are
     * pinned beside it: 3GB read as a negative count that no read call accepts, and 5GB
     * read as just over 1GB, four fifths of the message lost with nothing to show it.
     */
    @Test
    public void aLengthPastAnIntIsReportedAtTheCeiling() {
        long threeGB = 3L * 1024 * 1024 * 1024;
        long fiveGB = 5L * 1024 * 1024 * 1024;
        assertEquals(Integer.MAX_VALUE, FileBuffer.intLength(threeGB));
        assertEquals(Integer.MAX_VALUE, FileBuffer.intLength(fiveGB));
        // what the bare cast used to report, and why it was a defect and not a rounding
        assertTrue("3GB cast to an int is negative: " + (int) threeGB, (int) threeGB < 0);
        assertEquals(1_073_741_824, (int) fiveGB);
    }

    /**
     * <p>Everything that fits is reported exactly, the boundary of an int included, so
     * the ceiling costs nothing to a mail folder under two gigabytes.
     */
    @Test
    public void aLengthThatFitsIsReportedExactly() {
        assertEquals(0, FileBuffer.intLength(0));
        assertEquals(PAYLOAD, FileBuffer.intLength(PAYLOAD));
        assertEquals(Integer.MAX_VALUE, FileBuffer.intLength(Integer.MAX_VALUE));
        assertEquals(Integer.MAX_VALUE, FileBuffer.intLength(Integer.MAX_VALUE + 1L));
    }

    /**
     * <p>A gzip buffer reports the bytes it wrote, uncompressed, which is the length the
     * webmail uses to serve the message back.
     *
     * @throws IOException if the test file cannot be written
     */
    @Test
    public void aGzipBufferReportsWhatItWrote() throws IOException {
        File f = new File(scratchDir(), "gz-len-" + System.nanoTime() + ".gz");
        GzipFileBuffer buf = new GzipFileBuffer(f);
        OutputStream os = buf.getOutputStream();
        os.write(new byte[PAYLOAD]);
        buf.writeComplete(true);
        try {
            assertEquals(PAYLOAD, buf.getLength());
        } finally {
            f.delete();
        }
    }

    /**
     * <p>A file that really is three gigabytes long is reported at the ceiling. The file is
     * sparse - only its length is set - so the test costs nothing to make, and the length
     * the buffer used to return, the low-order half of 3GB, is pinned as the negative
     * number it was.
     *
     * @throws IOException if the sparse file cannot be made
     */
    @Test
    public void aThreeGigabyteFileIsNotReportedAsANegativeLength() throws IOException {
        long threeGB = 3L * 1024 * 1024 * 1024;
        File f = new File(scratchDir(), "sparse-" + System.nanoTime() + ".eml");
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.setLength(threeGB);
        }
        try {
            assertEquals("the file is as long as the test claims: " + f.length(),
                         threeGB, f.length());
            assertEquals(Integer.MAX_VALUE, new FileBuffer(f).getLength());
        } finally {
            f.delete();
        }
    }

    /**
     * <p>The scratch directory, under the JVM's temp dir and created on demand.
     *
     * @return a directory to write test files into
     */
    private static File scratchDir() {
        File dir = new File(System.getProperty("java.io.tmpdir"), "susimail-buffer-length");
        dir.mkdirs();
        return dir;
    }

    /**
     * <p>A file of {@code bytes} zero bytes, named as a mail file is named.
     *
     * @param bytes how many bytes to write
     * @return the file written
     * @throws IOException if it cannot be written
     */
    private static File writeFile(int bytes) throws IOException {
        File f = File.createTempFile("buf-len", ".eml", scratchDir());
        try (OutputStream os = new java.io.FileOutputStream(f)) {
            os.write(new byte[bytes]);
        }
        return f;
    }
}
