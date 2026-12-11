package net.i2p.data;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.BindException;
import java.net.UnknownHostException;
import java.util.Calendar;
import java.util.Date;
import java.util.Random;
import java.util.TimeZone;

/**
 * <p>Basic unit tests for the DataHelper.
 *
 */
public class DataHelperTest {

    /**
     * <p>Test to/from/read/writeLong with every 1, 2, and 4 byte value, as
     * well as some 8 byte values.
     *
     * @throws Exception if a value cannot be written to, or read back from, the
     *                   in-memory byte stream
     */
    @Test
    public void testLong() throws Exception {
        for (int i = 0; i <= 0xFF; i += 4) checkLong(1, i);
        for (long i = 0; i <= 0xFFFF; i += 16) checkLong(2, i);
        for (long i = 0; i <= 0xFFFFFF; i += 128) checkLong(3, i);
        for (long i = 0; i <= 0xFFFFFFFFl; i += 512) checkLong(4, i);
        // i know, doesnt test (2^63)-(2^64-1)
        for (long i = Long.MAX_VALUE - 0xFFFFFFl; i < Long.MAX_VALUE; i++) checkLong(8, i);
    }

    private static void checkLong(int numBytes, long value) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(numBytes);
        DataHelper.writeLong(baos, numBytes, value);
        byte[] written = baos.toByteArray();
        byte[] extract = DataHelper.toLong(numBytes, value);
        assertTrue(extract.length == numBytes);
        assertTrue(DataHelper.eq(written, extract));
        byte[] extract2 = new byte[numBytes];
        DataHelper.toLong(extract2, 0, numBytes, value);
        assertTrue(DataHelper.eq(extract, extract2));

        long read = DataHelper.fromLong(extract, 0, numBytes);
        assertTrue(read == value);

        ByteArrayInputStream bais = new ByteArrayInputStream(written);
        read = DataHelper.readLong(bais, numBytes);
        assertTrue(read == value);
        read = DataHelper.fromLong(written, 0, numBytes);
        assertTrue(read == value);
    }

    @Test
    public void testDate() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.set(Calendar.YEAR, 1970);
        cal.set(Calendar.MONTH, 0);
        cal.set(Calendar.DAY_OF_MONTH, 1);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        checkDate(cal.getTime());

        cal.set(Calendar.SECOND, 1);
        checkDate(cal.getTime());

        cal.set(Calendar.YEAR, 1999);
        cal.set(Calendar.MONTH, 11);
        cal.set(Calendar.DAY_OF_MONTH, 31);
        cal.set(Calendar.HOUR_OF_DAY, 23);
        cal.set(Calendar.MINUTE, 59);
        cal.set(Calendar.SECOND, 59);
        checkDate(cal.getTime());

        cal.set(Calendar.YEAR, 2000);
        cal.set(Calendar.MONTH, 0);
        cal.set(Calendar.DAY_OF_MONTH, 1);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        checkDate(cal.getTime());

        cal.setTimeInMillis(System.currentTimeMillis());
        checkDate(cal.getTime());

        cal.set(Calendar.SECOND, cal.get(Calendar.SECOND) + 10);
        checkDate(cal.getTime());

        cal.set(Calendar.YEAR, 1969);
        cal.set(Calendar.MONTH, 11);
        cal.set(Calendar.DAY_OF_MONTH, 31);
        cal.set(Calendar.HOUR_OF_DAY, 23);
        cal.set(Calendar.MINUTE, 59);
        cal.set(Calendar.SECOND, 59);
        boolean error = false;
        try {
            checkDate(cal.getTime());
        } catch (Exception e) {
            error = true;
        }
        assertTrue(error);
    }

    @SuppressWarnings("deprecation")
    private void checkDate(Date when) throws Exception {
        byte[] buf = new byte[DataHelper.DATE_LENGTH];
        DataHelper.toDate(buf, 0, when.getTime());
        byte[] tbuf = DataHelper.toDate(when);
        assertTrue(DataHelper.eq(tbuf, buf));
        Date time = DataHelper.fromDate(buf, 0);
        assertEquals(when.getTime(), time.getTime());
    }

    @Test
    public void testCompress() throws Exception {
        Random r = new Random();
        for (int size = 0; size < 32 * 1024; size += 32) { // Original had size++, changed value because
            // speed was a problem. -Comwiz
            byte[] data = new byte[size];
            r.nextBytes(data);
            byte[] compressed = DataHelper.compress(data);
            byte[] decompressed = DataHelper.decompress(compressed);
            assertTrue(DataHelper.eq(data, decompressed));
        }
    }

    @Test
    public void testSkip() throws Exception {
        final int sz = 256;
        TestInputStream tis = new TestInputStream(sz);
        DataHelper.skip(tis, sz);
        try {
            DataHelper.skip(tis, 1);
            fail();
        } catch (IOException ioe) {
        }

        DataHelper.skip(tis, 0);

        try {
            DataHelper.skip(tis, -1);
            fail("skipped negative?");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void testSplitBasic() {
        String[] result = DataHelper.split("a:b:c", ":");
        assertEquals(3, result.length);
        assertEquals("a", result[0]);
        assertEquals("b", result[1]);
        assertEquals("c", result[2]);
    }

    @Test
    public void testSplitWithLimit() {
        String[] result = DataHelper.split("a:b:c:d", ":", 2);
        assertEquals(2, result.length);
        assertEquals("a", result[0]);
        assertEquals("b:c:d", result[1]);
    }

    @Test
    public void testSplitEmptyString() {
        String[] result = DataHelper.split("", ",");
        assertEquals(1, result.length);
        assertEquals("", result[0]);
    }

    @Test
    public void testSplitPatternCaching() {
        String[] r1 = DataHelper.split("a,b,c", ",");
        String[] r2 = DataHelper.split("x,y,z", ",");
        assertEquals(3, r1.length);
        assertEquals(3, r2.length);
    }

    @Test
    public void testSplitConcurrentAccess() throws Exception {
        final String regex = "[,;]";
        final int threads = 8;
        final int iterations = 500;
        final java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            final int threadNum = t;
            new Thread(() -> {
                try {
                    for (int i = 0; i < iterations; i++) {
                        String input = "a" + threadNum + "," + "b" + threadNum + ";" + "c" + threadNum;
                        String[] result = DataHelper.split(input, regex);
                        if (result.length != 3) {
                            failures.incrementAndGet();
                        }
                    }
                } finally {
                    latch.countDown();
                }
            }).start();
        }
        latch.await();
        assertEquals(0, failures.get());
    }

    /**
     * <p>DataHelper.copyOfRange: happy path, full-copy, empty range,
     * and the invalid-bounds error paths.
     *
     * @throws Exception not expected; every invalid-bounds call is caught and asserted
     * @since 0.9.70+
     */
    @Test
    public void testCopyOfRange() throws Exception {
        byte[] src = new byte[10];
        for (int i = 0; i < src.length; i++) {src[i] = (byte) (i + 1);}

        // middle range
        assertTrue(DataHelper.eq(new byte[] {3, 4, 5}, DataHelper.copyOfRange(src, 2, 5)));
        // full copy
        assertTrue(DataHelper.eq(src, DataHelper.copyOfRange(src, 0, src.length)));
        // empty range is legal
        assertEquals(0, DataHelper.copyOfRange(src, 4, 4).length);
        // to end
        assertTrue(DataHelper.eq(new byte[] {9, 10}, DataHelper.copyOfRange(src, 8, 10)));

        try {
            DataHelper.copyOfRange(null, 0, 1);
            fail("null source accepted");
        } catch (DataFormatException expected) {}

        try {
            DataHelper.copyOfRange(src, -1, 3);
            fail("negative from accepted");
        } catch (DataFormatException expected) {}

        try {
            DataHelper.copyOfRange(src, 0, src.length + 1);
            fail("to past end accepted");
        } catch (DataFormatException expected) {}

        try {
            DataHelper.copyOfRange(src, 5, 2);
            fail("from > to accepted");
        } catch (DataFormatException expected) {}
    }

    private static class TestInputStream extends ByteArrayInputStream {
        private final Random r = new Random();

        public TestInputStream(int size) {
            super(new byte[size]);
            r.nextBytes(buf);
        }

        /** <p>Skip a little at a time, or sometimes zero. */
        @Override
        public long skip(long n) {
            return super.skip(Math.min(n, r.nextInt(4)));
        }
    }

    // ---- messageOf: null-safe throwable messages ----

    /** <p>A message-less throwable must not produce the string "null". */
    @Test
    public void testMessageLessThrowableFallsBackToClassName() {
        // The exact shape a stream produces when a peer resets mid-read.
        IOException noMsg = new IOException();
        assertNull("getMessage() really is null for this type", noMsg.getMessage());
        assertEquals("IOException", DataHelper.messageOf(noMsg));
        assertFalse("the log must say what failed, not 'null'",
                    "null".equals(DataHelper.messageOf(noMsg)));
    }

    /** <p>An ordinary message passes straight through, unstripped. */
    @Test
    public void testMessagePassesThroughUnchanged() {
        assertEquals("boom", DataHelper.messageOf(new IOException("boom")));
        assertEquals("spaces and : colons kept",
                     DataHelper.messageOf(new IOException("spaces and : colons kept")));
    }

    /**
     * <p>An empty message is as useless as a null one, and would render as an empty
     * log field. The class name is more informative than either.
     */
    @Test
    public void testEmptyMessageFallsBackToClassName() {
        assertEquals("IOException", DataHelper.messageOf(new IOException("")));
    }

    /** <p>Subclasses report their own name, which is the point of the fallback. */
    @Test
    public void testSubclassNameIsReported() {
        assertEquals("UnknownHostException",
                     DataHelper.messageOf(new UnknownHostException()));
        assertEquals("BindException",
                     DataHelper.messageOf(new BindException()));
    }

    /** <p>A null throwable yields the empty string rather than throwing. */
    @Test
    public void testNullThrowableYieldsEmptyString() {
        assertEquals("", DataHelper.messageOf(null));
    }

    /**
     * <p>The four call sites all call {@code indexOf} on the result, so the contract
     * is that the return is never null for any input - including the Throwable
     * itself being null, which the callers already guard but callers further out
     * do not.
     */
    @Test
    public void testNeverReturnsNull() {
        Throwable[] cases = {null, new IOException(), new IOException(""),
                             new IOException("msg"), new OutOfMemoryError(),
                             new RuntimeException(new IOException())};
        for (Throwable t : cases) {
            assertNotNull("must never return null for " + t, DataHelper.messageOf(t));
        }
    }

    /**
     * <p>The DNS branch tests the return with indexOf("Name or service not known").
     * A socket-level IOException must not match it, or every generic failure
     * would be misreported as a DNS problem.
     */
    @Test
    public void testDnsBranchDoesNotMatchGenericFailure() {
        assertTrue(DataHelper.messageOf(new IOException("Name or service not known"))
                   .indexOf("Name or service not known") >= 0);
        assertFalse("a message-less socket failure is not a DNS failure",
                    DataHelper.messageOf(new IOException())
                    .indexOf("Name or service not known") >= 0);
    }

}
