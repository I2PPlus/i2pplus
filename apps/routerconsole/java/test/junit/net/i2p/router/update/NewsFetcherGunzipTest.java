package net.i2p.router.update;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * <p>Who closes the file a news feed is gunzipped from. The decompressor takes a
 * pooled stream and hands it back with {@code release()}, which parks it for reuse
 * without closing what it was reading, and the next {@code initialize()} replaces
 * that source without closing it either. A fetch of a gzipped news file therefore
 * left its file open - up to the eight streams the pool holds, for as long as the
 * console runs.
 *
 * <p>All fixtures are built under a temporary folder, never the source tree.
 *
 * @since 0.9.72+
 */
public class NewsFetcherGunzipTest {

    /** <p>Runs one decompression case; it holds no state of its own.</p> */
    public NewsFetcherGunzipTest() {}

    /** <p>A data directory to write the fixtures into.</p> */
    @Rule
    public final TemporaryFolder _tmp = new TemporaryFolder();

    /**
     * <p>Compresses bytes the way a gzipped news file arrives.
     *
     * @param data the plain bytes
     * @return one gzip member holding them
     * @throws IOException if the compression fails
     */
    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 32);
        GZIPOutputStream gz = new GZIPOutputStream(out);
        gz.write(data);
        gz.close();
        return out.toByteArray();
    }

    /**
     * <p>A source stream that records whether anyone closed it.
     *
     * @param data the bytes to hand out
     * @param closed flipped by the first close
     * @return a stream over those bytes, watching its own close
     */
    private static InputStream trackingStream(byte[] data, final AtomicBoolean closed) {
        return new FilterInputStream(new ByteArrayInputStream(data)) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
    }

    /**
     * <p>The decompressed bytes land in the output file.
     *
     * @throws IOException if a fixture file cannot be written or read
     */
    @Test
    public void testDecompresses() throws IOException {
        byte[] plain = "<news>hello</news>".getBytes(StandardCharsets.UTF_8);
        File to = _tmp.newFile("news-out.xml");
        NewsFetcher.gunzip(new ByteArrayInputStream(gzip(plain)), to);
        assertArrayEquals(plain, Files.readAllBytes(to.toPath()));
    }

    /**
     * <p>The source is closed on the way out.
     *
     * @throws IOException if a fixture file cannot be written
     */
    @Test
    public void testSourceIsClosed() throws IOException {
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream src = trackingStream(gzip("x".getBytes(StandardCharsets.UTF_8)), closed);
        NewsFetcher.gunzip(src, _tmp.newFile("news-out2.xml"));
        assertTrue("the source stream was left open", closed.get());
    }

    /**
     * <p>A source that is not gzip is closed too - the leak was on the failure path
     * as well.
     *
     * @throws IOException if a fixture file cannot be written
     */
    @Test
    public void testSourceIsClosedWhenTheDataIsNotGzip() throws IOException {
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream src = trackingStream("not gzip at all".getBytes(StandardCharsets.UTF_8), closed);
        try {
            NewsFetcher.gunzip(src, _tmp.newFile("news-out3.xml"));
            fail("a source that is not gzip must not decompress");
        } catch (IOException expected) {
            // the header check rejects it
        }
        assertTrue("the source was left open after a failed decompress", closed.get());
    }
}
