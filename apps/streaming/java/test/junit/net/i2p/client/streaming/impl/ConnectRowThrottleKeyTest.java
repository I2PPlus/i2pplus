package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The throttle keys for the two rows a blocking connect writes per attempt.
 *
 * <p>A destination that never answers is retried over and over, and both rows were
 * written once per attempt with no throttle at all: measured on a live router on
 * 2026-12-23, one unreachable peer wrote 294 connect-wait rows and 116 connect-result
 * rows in 20 minutes, every attempt ending the same way. Throttling per destination
 * keeps one row and counts the rest - but only if the key does not carry anything that
 * varies per attempt, which is how a throttle becomes a no-op while still reading as a
 * throttle in the source.
 *
 * <p>The result key also carries the outcome. A destination that both works and fails
 * needs both facts on the page: with one budget per destination, its successes are
 * collapsed by its own failures and the row set reads as a destination that never
 * opened anything.
 *
 * @since 0.9.72+
 */
public class ConnectRowThrottleKeyTest {

    /** <p>A destination's short base32 tag, as the call sites render it. */
    private static final String PEER_A = "6a4kxkg5";

    /** <p>A second destination, to pin that the key is per peer. */
    private static final String PEER_B = "qiii4iqr";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class holds no per-test state, only the two tags.
     */
    public ConnectRowThrottleKeyTest() {}

    /**
     * <p>Both keys are functions of the destination and the outcome alone, so every
     * attempt to one peer that ends the same way collides on one key and a repeat is
     * actually collapsed.
     */
    @Test
    public void testKeysArePerDestinationAndStable() {
        assertEquals(Connection.connectWaitKey(PEER_A), Connection.connectWaitKey(PEER_A));
        assertEquals(ConnectionManager.connectResultKey(PEER_A, true),
                     ConnectionManager.connectResultKey(PEER_A, true));
        assertFalse("the wait key must separate peers",
                    Connection.connectWaitKey(PEER_A).equals(Connection.connectWaitKey(PEER_B)));
        assertFalse("the result key must separate peers",
                    ConnectionManager.connectResultKey(PEER_A, true)
                            .equals(ConnectionManager.connectResultKey(PEER_B, true)));
    }

    /**
     * <p>The key must not carry the values the row varies per attempt - the wait
     * budget, which is recomputed from the Tuner multiplier on every call, and the
     * elapsed time. A key built from either never repeats, and the throttle silently
     * stops collapsing.
     */
    @Test
    public void testKeysCarryNoPerAttemptValue() {
        for (long budget : new long[] {0L, 16_000L, 99_000L, 153_000L}) {
            String row = Connection.connectWaitLine("[" + PEER_A + "]", budget);
            String key = Connection.connectWaitKey(PEER_A);
            String budgetText = Long.toString(budget);
            assertFalse("the key carries the raw budget: " + key, key.contains(budgetText));
            // Anything the row renders as a duration is a per-attempt value too.
            for (String rendered : new String[] {"99s", "16s", "2m33s", "No timeout"}) {
                if (row.contains(rendered)) {
                    assertFalse("the key carries the rendered budget " + rendered + ": " + key,
                                key.contains(rendered));
                }
            }
        }
        for (long elapsed : new long[] {0L, 16_000L, 50_900L}) {
            String row = ConnectionManager.connectResultLine(PEER_A, "SYN not acknowledged",
                                                             elapsed);
            String key = ConnectionManager.connectResultKey(PEER_A, false);
            assertFalse("the key carries the error: " + key, key.contains("SYN"));
            for (String rendered : new String[] {"16s", "50.9s", "0ms"}) {
                if (row.contains(rendered)) {
                    assertFalse("the key carries the elapsed " + rendered + ": " + key,
                                key.contains(rendered));
                }
            }
        }
    }

    /**
     * <p>The two keys are distinct from each other and from the existing connect
     * backoff key, so collapsing one row cannot collapse the other: the wait entry says
     * an attempt started, the result entry says how it ended, and the backoff entry says
     * it was refused before starting.
     */
    @Test
    public void testTheThreeConnectKeysDoNotCollide() {
        String wait = Connection.connectWaitKey(PEER_A);
        String result = ConnectionManager.connectResultKey(PEER_A, false);
        String backoff = "connect-backoff-" + PEER_A;
        assertFalse(wait.equals(result));
        assertFalse(wait.equals(backoff));
        assertFalse(result.equals(backoff));
        assertTrue(wait, wait.startsWith("connect-wait-"));
        assertTrue(result, result.startsWith("connect-result-"));
    }

    /**
     * <p>An opened connect and a failed connect to the same destination do not share a
     * throttle budget. One destination measured 159 streams accepted against 55 failed
     * connects on 2026-12-23 while its result rows read one opened and 55 failed - the
     * successes were collapsed by the destination's own failures, so the page said the
     * destination was not working and the ratio that would have shown it could not be
     * printed.
     */
    @Test
    public void testOpensAreNotCollapsedByFailures() {
        String opened = ConnectionManager.connectResultKey(PEER_A, true);
        String failed = ConnectionManager.connectResultKey(PEER_A, false);
        assertFalse("opens and failures share a budget", opened.equals(failed));
        assertTrue(opened, opened.startsWith("connect-result-opened-"));
        assertTrue(failed, failed.startsWith("connect-result-failed-"));
        // Two outcomes is the whole set - the key must not vary per attempt.
        assertEquals(opened, ConnectionManager.connectResultKey(PEER_A, true));
        assertEquals(failed, ConnectionManager.connectResultKey(PEER_A, false));
    }

    /**
     * <p>Collapsing the rows must not lose the fact they carry: the wait entry still
     * states the budget it is waiting out, and the result entry still states the error
     * and the elapsed time.
     */
    @Test
    public void testTheRowsStillCarryTheirFacts() {
        String wait = Connection.connectWaitLine("[" + PEER_A + "]", 99_000L);
        assertTrue(wait, wait.contains("Timeout: 1m39s") || wait.contains("Timeout: 99s"));
        assertTrue("no timeout stated",
                   Connection.connectWaitLine("[" + PEER_A + "]", 0).contains("No timeout"));
        String result = ConnectionManager.connectResultLine(PEER_A, "SYN not acknowledged",
                                                            16_000L);
        assertTrue(result, result.contains("Connect to [" + PEER_A + "] failed"));
        assertTrue(result, result.contains("SYN not acknowledged"));
        assertTrue(result, result.contains("Elapsed: 16s"));
    }
}
