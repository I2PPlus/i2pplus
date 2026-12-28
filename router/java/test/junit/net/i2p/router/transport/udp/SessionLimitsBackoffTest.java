package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The hold-off on dialling a peer that answered our handshake with TERMINATION /
 * resource limits exceeded.
 *
 * <p>A peer that is full said so, and we dialled it again: 5,470 outbound
 * handshakes ended this way in 25 hours on a live router, 18 of them to one peer,
 * each spending a full round trip to the token request before being refused
 * again. There was no branch for the reason at all, so nothing slowed the retry.
 *
 * <p>The hold-off is a retry time, not a ban: a ban would also refuse the
 * peer's inbound attempt, and they would read that as us banning them.
 *
 * @since 0.9.72+
 */
public class SessionLimitsBackoffTest {

    /** <p>The window under test, in ms. */
    private static final long WINDOW = 5 * 60 * 1000L;

    /** <p>A time to start from, away from 0 so an epoch bug cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>Runs the hold-off cases; holds no state.
     */
    public SessionLimitsBackoffTest() {}

    /**
     * <p>A peer that refused us is held off for the window, and the retry time is
     * measured from the refusal, not from when we first dialled them.
     */
    @Test
    public void aPeerAtTheirLimitsIsHeldOff() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash peer = hash((byte) 1);
        EstablishmentManager.markBackoff(backoff, peer, NOW, WINDOW, 512);
        assertEquals(NOW + WINDOW, EstablishmentManager.backoffRetryTime(backoff, peer, NOW));
    }

    /**
     * <p>The window is inclusive at its end: at the retry time itself the peer is
     * diallable again, one ms earlier they are not.
     */
    @Test
    public void theHoldOffExpiresAtTheEndOfTheWindow() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash peer = hash((byte) 2);
        EstablishmentManager.markBackoff(backoff, peer, NOW, WINDOW, 512);
        assertEquals(0, EstablishmentManager.backoffRetryTime(backoff, peer, NOW + WINDOW));
        assertEquals(NOW + WINDOW, EstablishmentManager.backoffRetryTime(backoff, peer, NOW + WINDOW - 1));
    }

    /**
     * <p>The hold-off is per peer: a peer that never refused us is dialled now, and
     * an unknown peer is not held off either.
     */
    @Test
    public void anotherPeerIsNotHeldOff() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash refused = hash((byte) 3);
        Hash other = hash((byte) 4);
        EstablishmentManager.markBackoff(backoff, refused, NOW, WINDOW, 512);
        assertEquals(0, EstablishmentManager.backoffRetryTime(backoff, other, NOW));
        assertEquals(0, EstablishmentManager.backoffRetryTime(backoff, null, NOW));
        assertEquals(0, EstablishmentManager.backoffRetryTime(new ConcurrentHashMap<Hash, Long>(),
                                                              refused, NOW));
    }

    /**
     * <p>A second refusal restarts the window from that refusal, so a peer that
     * stays full is not let in just because the first window elapsed.
     */
    @Test
    public void aSecondRefusalRestartsWithItsOwnWindow() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash peer = hash((byte) 5);
        EstablishmentManager.markBackoff(backoff, peer, NOW, WINDOW, 512);
        EstablishmentManager.markBackoff(backoff, peer, NOW + WINDOW, WINDOW, 512);
        assertEquals(NOW + 2 * WINDOW, EstablishmentManager.backoffRetryTime(backoff, peer, NOW + WINDOW));
    }

    /**
     * <p>A window of zero or less disables the hold-off rather than holding a peer
     * off for the value it was not given.
     */
    @Test
    public void aNonPositiveWindowHoldsNobodyOff() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash peer = hash((byte) 6);
        EstablishmentManager.markBackoff(backoff, peer, NOW, 0, 512);
        EstablishmentManager.markBackoff(backoff, peer, NOW, -WINDOW, 512);
        assertTrue(backoff.isEmpty());
    }

    /**
     * <p>A full map prunes the peers whose window has run out and keeps the ones
     * still held off, so the store cannot grow past its cap with live entries.
     */
    @Test
    public void aFullMapPrunesExpiredPeersAndKeepsLiveOnes() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        Hash stale = hash((byte) 7);
        Hash live = hash((byte) 8);
        EstablishmentManager.markBackoff(backoff, stale, NOW - WINDOW, WINDOW, 512);
        EstablishmentManager.markBackoff(backoff, live, NOW - 1000, WINDOW, 512);
        assertEquals(2, backoff.size());
        EstablishmentManager.markBackoff(backoff, hash((byte) 9), NOW, WINDOW, 2);
        assertEquals(0, EstablishmentManager.backoffRetryTime(backoff, stale, NOW));
        assertEquals(NOW - 1000 + WINDOW, EstablishmentManager.backoffRetryTime(backoff, live, NOW));
        assertEquals(2, backoff.size());
    }

    /**
     * <p>A refusal flood fills the map with hold-offs that have not run out, so
     * there is nothing to prune, and the cap still holds: the hold-off due to
     * expire first is the one dropped, and the new refusal is recorded.
     */
    @Test
    public void aFullMapOfLivePeersStillHoldsTheCap() {
        Map<Hash, Long> backoff = new ConcurrentHashMap<>();
        for (int i = 1; i <= 3; i++)
            EstablishmentManager.markBackoff(backoff, hash((byte) i), NOW, i * 1000L, 3);
        assertEquals(3, backoff.size());
        EstablishmentManager.markBackoff(backoff, hash((byte) 4), NOW, 9000L, 3);
        assertEquals(3, backoff.size());
        assertEquals(0, EstablishmentManager.backoffRetryTime(backoff, hash((byte) 1), NOW));
        assertEquals(NOW + 9000L, EstablishmentManager.backoffRetryTime(backoff, hash((byte) 4), NOW));
    }

    /**
     * <p>The shipped window is the five minutes the measurement argued for: long
     * enough to skip several dial attempts, short enough that a peer with free
     * slots is not lost for a tunnel-build cycle.
     */
    @Test
    public void theShippedWindowIsFiveMinutes() {
        assertEquals(5 * 60 * 1000L, EstablishmentManager.LIMITS_BACKOFF_MS);
    }

    /**
     * <p>A distinct 32-byte hash for each case.
     *
     * @param b the byte to vary the hash by
     * @return a hash no other case uses
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[32];
        data[0] = b;
        return new Hash(data);
    }
}
