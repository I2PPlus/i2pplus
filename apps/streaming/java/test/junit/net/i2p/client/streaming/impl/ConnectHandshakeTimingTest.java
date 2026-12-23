package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

/**
 * <p>Tests that a connect's reported time is the handshake, not the handshake plus
 * whatever the destination's cooldown made this attempt sit out.
 *
 * <p>The defect: the attempt is timed from entering {@code connect()} to the end of
 * the handshake, and the cooldown wait is charged inside that window, before the SYN
 * is queued. The wait was given its own stat ({@code stream.connectCooldownMs}) so
 * the failure figure would not blend it, but the blending was never taken out of the
 * figure itself, and the success side was never touched at all. Measured live on
 * 2026-12-22: {@code stream.connectTime} averaged 50.9s and
 * {@code stream.connectFailed} 16.2s, while the cooldown wait averaged 50.5s and a
 * handshake opened 2.35s after an outbound tunnel rotation - so the number that
 * every connect budget and cooldown is sized from was reporting the penalty for a
 * previous failure rather than the cost of the connect.
 *
 * <p>Pure, so no router is required.
 *
 * @since 0.9.72+
 */
public class ConnectHandshakeTimingTest {

    /** <p>Runs the timing cases; it holds no state. */
    public ConnectHandshakeTimingTest() {}

    /** <p>The measured cooldown wait, in ms, from the 2026-12-22 sample. */
    private static final long MEASURED_WAIT_MS = 50_500;

    /** <p>The measured blended connect time, in ms, from the same sample. */
    private static final long MEASURED_BLENDED_MS = 50_900;

    /**
     * <p>The measured case: an attempt that spent almost all of its wall clock in
     * the cooldown reports the handshake alone, which is the part that says anything
     * about the path.
     */
    @Test
    public void testTheCooldownWaitIsTakenBackOut() {
        assertEquals(MEASURED_BLENDED_MS - MEASURED_WAIT_MS,
                     ConnectionManager.connectHandshakeMs(MEASURED_BLENDED_MS, MEASURED_WAIT_MS));
    }

    /** <p>An attempt that never waited reports exactly what it took. */
    @Test
    public void testAnAttemptThatNeverWaitedIsUnchanged() {
        assertEquals(16_000, ConnectionManager.connectHandshakeMs(16_000, 0));
    }

    /**
     * <p>A clock that moved between the wait and the sample can leave the wait
     * larger than the total. Clamping at zero keeps a negative duration out of the
     * stat, where it would pull an average below every real sample in it.
     */
    @Test
    public void testTheHandshakeIsNeverNegative() {
        assertEquals(0, ConnectionManager.connectHandshakeMs(1_000, 5_000));
    }

    /**
     * <p>A helper no caller consults reads green in unit tests and changes nothing
     * on the console: both connect stats and the result line have to be handed the
     * unblended figure.
     *
     * @throws Exception if the source cannot be read back from disk
     */
    @Test
    public void testTheCallSitesReportTheUnblendedFigure() throws Exception {
        String rel = "apps/streaming/java/src/net/i2p/client/streaming/impl/" +
                     "ConnectionManager.java";
        java.io.File src = new java.io.File(rel);
        if (!src.isFile()) {
            src = new java.io.File("src/net/i2p/client/streaming/impl/ConnectionManager.java");
        }
        Assume.assumeTrue("source not available", src.isFile());
        String body = new String(java.nio.file.Files.readAllBytes(src.toPath()), "UTF-8");
        int derived = body.indexOf("long handshakeMs = connectHandshakeMs(");
        assertTrue("the figure must be derived once, from the wait this attempt paid",
                   derived >= 0);
        for (String stat : new String[] {"stream.connectFailed", "stream.connectTime"}) {
            int at = body.indexOf("addRateData(\"" + stat + "\"", derived);
            assertTrue(stat + " must be reported", at > derived);
            String args = body.substring(at, body.indexOf(';', at));
            assertTrue(stat + " must not report the blended window",
                       args.contains("handshakeMs") && !args.contains("connectElapsed"));
        }
        int line = body.indexOf("connectResultLine(destHash.toShortBase32()", derived);
        assertTrue("the log line must not report the blended window either",
                   line > derived &&
                   body.substring(line, body.indexOf(';', line)).contains("handshakeMs"));
    }
}
