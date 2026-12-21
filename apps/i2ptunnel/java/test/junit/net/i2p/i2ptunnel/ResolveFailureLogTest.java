package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How the HTTP proxy reports a destination it could not resolve.
 * <p>
 * Two defects, both measured live. A destination that never resolves is retried by
 * the browser on every refresh, and the proxy wrote a WARN row per retry: one
 * destination wrote 16 identical rows in four minutes and three destinations wrote
 * 54 rows over the log window, with no backoff at all. And the row named the
 * address as its first 15 characters followed by an ellipsis - not the 8-character
 * bracketed base32 the console linkifier parses, so the one identifier a reader
 * would act on was dead text.
 * <p>
 * The lookup itself is never throttled here; only the row is. The counters beside
 * the row split the failure by cause, and the last two tests pin that split: a
 * base32 address failed is a missing LeaseSet, a nickname failed is a naming fault.
 *
 * @since 0.9.72+
 */
public class ResolveFailureLogTest {

    /** <p>A 63-character base32 hostname, as the proxy receives it. */
    private static final String B32_HOST =
        "bnn3nfwwm3f5jpe3t4bqhfq4d3yq5d6yq4d3yq5d6yq4d3yq5d6yq4d.b32.i2p";

    /** <p>A 74-character blinded hostname, the longer form of the same suffix. */
    private static final String B33_HOST =
        "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwxyz234567ab.b32.i2p";

    /** <p>Runs the rules; they hold no state. */
    public ResolveFailureLogTest() {}

    /**
     * <p>A base32 address is rendered in the house bracketed 8-character form, so
     * the console links it to the destination instead of printing dead text.
     */
    @Test
    public void aBase32AddressIsRenderedAsABracketedHash() {
        assertEquals("[bnn3nfww]", I2PTunnelHTTPClient.resolveFailureTarget(B32_HOST));
    }

    /**
     * <p>A blinded address gets the same treatment - it is a base32 address too, and
     * the reader has the same thing to look up.
     */
    @Test
    public void aBlindedAddressIsRenderedTheSameWay() {
        assertEquals("[abcdefgh]", I2PTunnelHTTPClient.resolveFailureTarget(B33_HOST));
    }

    /**
     * <p>A nickname is not a hash and is printed as written - the reader needs the
     * bookmark entry, and a truncated nickname would not identify it.
     */
    @Test
    public void aNicknameIsPrintedAsWritten() {
        String nickname = "deadbookmark.i2p";
        assertEquals(nickname, I2PTunnelHTTPClient.resolveFailureTarget(nickname));
        assertEquals("outproxy.example.com",
                     I2PTunnelHTTPClient.resolveFailureTarget("outproxy.example.com"));
    }

    /**
     * <p>A null destination still produces a name, never the string "null" and
     * never an index slip.
     */
    @Test
    public void aMissingDestinationStillNamesSomething() {
        assertEquals("an unknown destination", I2PTunnelHTTPClient.resolveFailureTarget(null));
    }

    /**
     * <p>The first failure for a destination is always reported.
     */
    @Test
    public void theFirstFailureIsReported() {
        assertTrue(I2PTunnelHTTPClient.shouldWarnResolveFailure(100_000L, 0L));
    }

    /**
     * <p>A repeat inside the interval is held back. The measured retry cadence is
     * one request every 15 to 22 seconds, so a browser refreshing a dead bookmark
     * writes one row per interval instead of one per refresh.
     */
    @Test
    public void aRepeatInsideTheIntervalIsHeldBack() {
        long first = 1_000_000L;
        assertFalse(I2PTunnelHTTPClient.shouldWarnResolveFailure(first + 15_000L, first));
        assertFalse(I2PTunnelHTTPClient.shouldWarnResolveFailure(first + 60_000L, first));
        assertFalse(I2PTunnelHTTPClient.shouldWarnResolveFailure(
                first + I2PTunnelHTTPClient.RESOLVE_WARN_INTERVAL_MS - 1, first));
    }

    /**
     * <p>Once the interval passes the state is restated, so a quiet log cannot be
     * read as the destination having become resolvable.
     */
    @Test
    public void aStandingFailureIsRestated() {
        long first = 1_000_000L;
        assertTrue(I2PTunnelHTTPClient.shouldWarnResolveFailure(
                first + I2PTunnelHTTPClient.RESOLVE_WARN_INTERVAL_MS, first));
        assertTrue(I2PTunnelHTTPClient.shouldWarnResolveFailure(
                first + I2PTunnelHTTPClient.RESOLVE_WARN_INTERVAL_MS * 4, first));
    }

    /**
     * <p>The interval is long enough that a real failure still says something new
     * each time, and short enough that a router with a broken naming service is
     * not silent about it for an hour.
     */
    @Test
    public void theIntervalIsABoundedRestatement() {
        long interval = I2PTunnelHTTPClient.RESOLVE_WARN_INTERVAL_MS;
        assertTrue("restates too often", interval >= 60_000L);
        assertTrue("restates too rarely", interval <= 30L * 60 * 1000);
    }

    /**
     * <p>The measured burst: 16 retries of one destination at 15 to 22 second
     * spacing. One row is written, and the destination stays remembered so the
     * next interval still restates it.
     */
    @Test
    public void aMeasuredRetryBurstWritesOneRow() {
        long now = 1_000_000L;
        long last = 0L;
        int rows = 0;
        for (int i = 0; i < 16; i++) {
            if (I2PTunnelHTTPClient.shouldWarnResolveFailure(now, last)) {
                rows++;
                last = now;
            }
            now += 15_000L + (i % 4) * 1_000L;
        }
        assertEquals(1, rows);
        // Four minutes on, the failure is still the one already reported.
        assertFalse(I2PTunnelHTTPClient.shouldWarnResolveFailure(now, last));
        // One restatement interval on, it is news again.
        assertTrue(I2PTunnelHTTPClient.shouldWarnResolveFailure(
                last + I2PTunnelHTTPClient.RESOLVE_WARN_INTERVAL_MS, last));
    }

    /**
     * <p>A base32 address needs no naming-service translation - the hash is the
     * address - so failing on one is counted as a missing LeaseSet, not as a naming
     * fault.
     */
    @Test
    public void aBase32FailureIsALeaseSetFailure() {
        assertTrue(I2PTunnelHTTPClient.isLeaseSetAddress(B32_HOST));
        assertTrue(I2PTunnelHTTPClient.isLeaseSetAddress(B33_HOST));
        assertTrue(I2PTunnelHTTPClient.isLeaseSetAddress(B32_HOST + ".alt"));
    }

    /**
     * <p>A nickname is a name the naming service is asked about, so it counts on the
     * other counter - a slow naming service must not read as dead eepsites.
     */
    @Test
    public void aNameFailureIsNotALeaseSetFailure() {
        assertFalse(I2PTunnelHTTPClient.isLeaseSetAddress("skank.i2p"));
        assertFalse(I2PTunnelHTTPClient.isLeaseSetAddress("postgres.i2p"));
        // A truncated base32 string is a name as far as the naming service is concerned.
        assertFalse(I2PTunnelHTTPClient.isLeaseSetAddress("bnn3nfwwm3f5.b32"));
        assertFalse(I2PTunnelHTTPClient.isLeaseSetAddress(null));
    }
}
