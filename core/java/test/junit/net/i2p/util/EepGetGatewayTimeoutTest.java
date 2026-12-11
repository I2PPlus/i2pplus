package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The wait eepget serves after the proxy refuses to reach the destination.
 * <p>A 504 is not a stalled transfer: the proxy gave up on the connect, and the
 * destination is sitting in streaming's connect cooldown. Measured on a live
 * router fetching a 185 MB file, five attempts in a row returned 504 having
 * written zero bytes each, then the next one moved 110 MB - the waits between the
 * refusals were shorter than the cooldown they were retrying through.
 */
public class EepGetGatewayTimeoutTest {

    /** <p>The handshake window a refused connect spends, as measured on a live router. */
    private static final long MEASURED_HANDSHAKE_MS = 16 * 1000L;

    /** <p>A refused attempt with no bytes waits at least the cooldown. */
    @Test
    public void aRefusedAttemptWaitsForTheCooldown() {
        assertEquals(EepGet.GATEWAY_TIMEOUT_COOLDOWN_MS,
                     EepGet.gatewayTimeoutDelayMs(5_000L, 504, 0));
        assertEquals("and the same when no response arrived at all under a 504",
                     EepGet.GATEWAY_TIMEOUT_COOLDOWN_MS,
                     EepGet.gatewayTimeoutDelayMs(0L, 504, 0));
    }

    /**
     * <p>The floor has to outlast the work the proxy already spent, or the retry
     * starts while the destination is still cooling down and the refusal repeats.
     */
    @Test
    public void theFloorOutlastsTheHandshakeItRetriesThrough() {
        assertTrue("floor " + EepGet.GATEWAY_TIMEOUT_COOLDOWN_MS +
                   "ms must exceed the measured " + MEASURED_HANDSHAKE_MS + "ms",
                   EepGet.GATEWAY_TIMEOUT_COOLDOWN_MS > MEASURED_HANDSHAKE_MS);
    }

    /** <p>A 504 that still wrote bytes is a working path, so the ordinary backoff stands. */
    @Test
    public void aRefusedAttemptThatMovedBytesKeepsTheOrdinaryBackoff() {
        assertEquals(5_000L, EepGet.gatewayTimeoutDelayMs(5_000L, 504, 31_565_964L));
    }

    /** <p>Every other status is priced by the ordinary backoff, which already knows the code. */
    @Test
    public void otherStatusesKeepTheOrdinaryBackoff() {
        assertEquals(5_000L, EepGet.gatewayTimeoutDelayMs(5_000L, 503, 0));
        assertEquals(5_000L, EepGet.gatewayTimeoutDelayMs(5_000L, 404, 0));
        assertEquals(5_000L, EepGet.gatewayTimeoutDelayMs(5_000L, 408, 0));
        assertEquals("and no response at all is not a proxy refusal",
                     5_000L, EepGet.gatewayTimeoutDelayMs(5_000L, -1, 0));
    }

    /** <p>A backoff that has already grown past the floor is left alone. */
    @Test
    public void aLongerBackoffIsNeverCutShort() {
        assertEquals(90_000L, EepGet.gatewayTimeoutDelayMs(90_000L, 504, 0));
    }

    /** <p>A negative wait is a caller's error, and never a negative sleep. */
    @Test
    public void aNegativeWaitIsClamped() {
        assertEquals(0, EepGet.gatewayTimeoutDelayMs(-1L, 404, 0));
        assertEquals(EepGet.GATEWAY_TIMEOUT_COOLDOWN_MS, EepGet.gatewayTimeoutDelayMs(-1L, 504, 0));
    }
}
