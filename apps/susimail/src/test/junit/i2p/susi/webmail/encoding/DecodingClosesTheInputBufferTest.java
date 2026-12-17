package i2p.susi.webmail.encoding;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import i2p.susi.util.Buffer;
import i2p.susi.util.MemoryBuffer;
import net.i2p.data.DataHelper;
import org.junit.Test;

/**
 * <p>Decoding a buffer closes the buffer it read.
 *
 * <p>A buffer hands out an input stream and expects the top-level reader of that
 * stream to call {@link Buffer#readComplete} when it has finished, which is what
 * closes the stream. A file-backed buffer holds a real file descriptor until
 * then, and {@code Encoding.decode(Buffer, Buffer)} was not the one closing it,
 * so decoding a message body out of a file left that file open for as long as
 * the buffer was reachable.
 *
 * @since 0.9.72+
 */
public class DecodingClosesTheInputBufferTest {

    /**
     * <p>Builds nothing - the buffers each test decodes are built in the test.
     */
    public DecodingClosesTheInputBufferTest() {
    }

    /**
     * <p>A buffer over a byte array that records every readComplete call, so the
     * test can see whether the decoder closed what it opened.
     */
    private static class RecordingBuffer implements Buffer {

        /** <p>The bytes handed out by the stream, never modified. */
        private final byte[] _data;

        /** <p>How many times the reader reported it had finished. */
        private int _calls;

        /** <p>The success flag of the last report, or null if there was none. */
        private Boolean _last;

        /**
         * <p>A buffer over the given bytes.
         *
         * @param data the bytes a reader will get from the input stream
         */
        RecordingBuffer(byte[] data) {
            _data = data;
        }

        /**
         * <p>Whether the reader finished, and whether it said the read succeeded.
         *
         * @return the success flag of the last report, or null if none was made
         */
        Boolean lastReport() {
            return _last;
        }

        /**
         * <p>How many times the reader reported it had finished.
         *
         * @return the number of reports
         */
        int reports() {
            return _calls;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(_data);
        }

        @Override
        public OutputStream getOutputStream() {
            throw new UnsupportedOperationException("nothing writes here");
        }

        @Override
        public void readComplete(boolean success) {
            _calls++;
            _last = Boolean.valueOf(success);
        }

        @Override
        public void writeComplete(boolean success) {
        }

        /** <p>How many bytes this buffer holds.</p> */
        @Override
        public int getLength() {
            return _data.length;
        }

        /** <p>Where this buffer's data starts, always the front.</p> */
        @Override
        public int getOffset() {
            return 0;
        }
    }

    /**
     * <p>A successful decode reports completion once, as a success, and the
     * decoded bytes are the ones the test encoded.
     *
     * @throws IOException if the decode fails
     */
    @Test
    public void aSuccessfulDecodeClosesTheBuffer() throws IOException {
        byte[] encoded = DataHelper.getUTF8("aGVsbG8=");
        RecordingBuffer in = new RecordingBuffer(encoded);
        MemoryBuffer out = new MemoryBuffer(64);
        new Base64().decode(in, out);
        out.writeComplete(true);
        assertEquals(Boolean.TRUE, in.lastReport());
        assertEquals(1, in.reports());
        assertEquals("hello", new String(out.getContent(), out.getOffset(), out.getLength(),
                                         StandardCharsets.UTF_8));
    }

    /**
     * <p>A decode that fails part way through still closes the buffer, and says
     * the read failed, so a file-backed buffer does not keep its descriptor open
     * on the error path either.
     *
     * @throws IOException if the decode fails in an unexpected way
     */
    @Test
    public void aFailedDecodeClosesTheBufferToo() throws IOException {
        RecordingBuffer in = new RecordingBuffer(DataHelper.getUTF8("!!!!"));
        MemoryBuffer out = new MemoryBuffer(64);
        try {
            new Base64().decode(in, out);
            fail("invalid base64 should not decode");
        } catch (DecodingException e) {
            // expected
        }
        assertEquals(Boolean.FALSE, in.lastReport());
        assertEquals(1, in.reports());
    }

    /**
     * <p>The one-argument form, which builds its own output buffer, closes the
     * input as well - it goes through the same code.
     *
     * @throws IOException if the decode fails
     */
    @Test
    public void theSingleBufferFormClosesTheBuffer() throws IOException {
        RecordingBuffer in = new RecordingBuffer(DataHelper.getUTF8("aGVsbG8="));
        Buffer out = new Base64().decode(in);
        assertNotNull(out);
        assertEquals(Boolean.TRUE, in.lastReport());
        assertEquals(1, in.reports());
    }

    /**
     * <p>An empty input is a successful read of nothing: the buffer is still
     * closed, and the output is empty.
     *
     * @throws IOException if the decode fails
     */
    @Test
    public void anEmptyInputStillClosesTheBuffer() throws IOException {
        RecordingBuffer in = new RecordingBuffer(new byte[0]);
        MemoryBuffer out = new MemoryBuffer(16);
        new Base64().decode(in, out);
        out.writeComplete(true);
        assertEquals(Boolean.TRUE, in.lastReport());
        assertEquals(0, out.getLength());
    }
}
