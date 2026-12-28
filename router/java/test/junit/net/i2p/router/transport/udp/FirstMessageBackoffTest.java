package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The hold-off on dialling a peer again after a session with them died with its
 * first outbound message unacked.
 *
 * <p>That failure already cost the session - we sent a DESTROY and dropped the peer -
 * and the next message to them started the whole thing over. Measured over 13h30m on a
 * live router: 1,756 such drops across 187 peers, one peer 343 times, arriving in runs
 * exactly 30s apart, the longest run 105 drops across 52 minutes. The only suppression
 * after the drop was the 60s unreachable mark, which the path that starts these
 * sessions never reads, so nothing bounded the loop.
 *
 * <p>The hold-off is a retry time, not a ban: a ban would also refuse the peer's
 * inbound attempt, and they would read that as us banning them.
 *
 * @since 0.9.72+
 */
public class FirstMessageBackoffTest {

    /** <p>A time to start from, away from 0 so an epoch bug cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>Runs the hold-off cases; holds no state.
     */
    public FirstMessageBackoffTest() {}

    /**
     * <p>A peer whose first message went unacked is held off for the window, measured
     * from the drop, and the hold-off names the reason the outbound message fails and
     * the stat that counts it.
     */
    @Test
    public void aPeerWhoseFirstMessageFailedIsHeldOff() {
        Map<Hash, Long> firstFails = new ConcurrentHashMap<>();
        Hash peer = hash((byte) 1);
        EstablishmentManager.markBackoff(firstFails, peer, NOW,
                                        EstablishmentManager.FIRST_FAIL_BACKOFF_MS, 512);
        EstablishmentManager.HoldOff hold =
            EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(), firstFails,
                                                peer, NOW);
        assertNotNull(hold);
        assertEquals(NOW + EstablishmentManager.FIRST_FAIL_BACKOFF_MS, hold._until);
        assertEquals("Peer's first outbound message went unacked", hold._reason);
        assertEquals("udp.establishFirstFailBackoff", hold._stat);
    }

    /**
     * <p>Either hold-off on its own stops the dial. A peer held off for one reason is
     * not diallable because the other map is empty - the two maps are independent, so
     * clearing the session-limits hold-offs cannot release a first-failure hold-off.
     */
    @Test
    public void eitherHoldOffStopsTheDialOnItsOwn() {
        Hash peer = hash((byte) 2);
        Map<Hash, Long> limits = new ConcurrentHashMap<>();
        Map<Hash, Long> firstFails = new ConcurrentHashMap<>();
        EstablishmentManager.markBackoff(firstFails, peer, NOW,
                                         EstablishmentManager.FIRST_FAIL_BACKOFF_MS, 512);
        assertEquals("udp.establishFirstFailBackoff",
                     EstablishmentManager.holdOffForDial(limits, firstFails, peer, NOW)._stat);
        limits.clear();
        firstFails.clear();
        EstablishmentManager.markBackoff(limits, peer, NOW,
                                         EstablishmentManager.LIMITS_BACKOFF_MS, 512);
        assertEquals("udp.establishLimitsBackoff",
                     EstablishmentManager.holdOffForDial(limits, firstFails, peer, NOW)._stat);
    }

    /**
     * <p>A peer held off for both reasons reports the session-limits reason: they
     * answered a handshake we already sent, which is the more specific of the two
     * findings, and counting it as a first-message failure would hide the refusal.
     */
    @Test
    public void theLimitsHoldOffWinsWhenBothApply() {
        Hash peer = hash((byte) 3);
        Map<Hash, Long> limits = new ConcurrentHashMap<>();
        Map<Hash, Long> firstFails = new ConcurrentHashMap<>();
        EstablishmentManager.markBackoff(firstFails, peer, NOW,
                                         EstablishmentManager.FIRST_FAIL_BACKOFF_MS, 512);
        EstablishmentManager.markBackoff(limits, peer, NOW + 1000L,
                                         EstablishmentManager.LIMITS_BACKOFF_MS, 512);
        EstablishmentManager.HoldOff hold =
            EstablishmentManager.holdOffForDial(limits, firstFails, peer, NOW);
        assertEquals("udp.establishLimitsBackoff", hold._stat);
        assertEquals("Peer is at their session limits", hold._reason);
    }

    /**
     * <p>Past the window the peer is diallable again, and a peer with no entry in
     * either map - or no identity at all - is never held off. A healthy peer pays
     * nothing for the hold-offs other peers are under.
     */
    @Test
    public void anExpiredOrAbsentHoldOffDials() {
        Hash peer = hash((byte) 4);
        Map<Hash, Long> firstFails = new ConcurrentHashMap<>();
        EstablishmentManager.markBackoff(firstFails, peer, NOW,
                                         EstablishmentManager.FIRST_FAIL_BACKOFF_MS, 512);
        long expiry = NOW + EstablishmentManager.FIRST_FAIL_BACKOFF_MS;
        assertNull(EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(),
                                                       firstFails, peer, expiry));
        assertNotNull(EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(),
                                                          firstFails, peer, expiry - 1));
        assertNull(EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(),
                                                       firstFails, hash((byte) 5), NOW));
        assertNull(EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(),
                                                       firstFails, null, NOW));
    }

    /**
     * <p>The hold-off is a retry delay, not a ban, and its window is the same five
     * minutes the session-limits hold-off uses: long enough to break a 30s loop, short
     * enough that a peer who was merely having one bad round trip is dialled again
     * well inside the time a ban would have taken them out of rotation.
     */
    @Test
    public void theWindowBreaksTheLoopWithoutBanning() {
        long window = EstablishmentManager.FIRST_FAIL_BACKOFF_MS;
        assertTrue("window must cover many 30s retries: " + window, window >= 10 * 30 * 1000L);
        assertTrue("window must stay short of a ban: " + window, window < 60 * 60 * 1000L);
    }

    /**
     * <p>The hash the mark site holds a peer off by is the hash the dial site looks
     * up: the peer's, not the connection's. A direct session's host id is built from
     * the address and port and carries no peer hash at all, so asking it for one
     * answered null for every peer we dialed, the hold-off marked nobody, and
     * udp.establishFirstFailBackoff stayed at zero on a live router while the drop it
     * counts filled the log ring - 4,165 rows across seven files.
     */
    @Test
    public void markingByThePeerHashHoldsThePeerOff() {
        Hash peer = hash((byte) 6);
        RemoteHostId conn = new RemoteHostId(new byte[] { (byte) 192, 0, 2, 1 }, 12345);
        assertNull("a direct connection id carries a peer hash and is not the source of it",
                   conn.getPeerHash());
        Map<Hash, Long> firstFails = new ConcurrentHashMap<>();
        EstablishmentManager.markBackoff(firstFails, PeerState.knownPeerHash(peer, conn), NOW,
                                         EstablishmentManager.FIRST_FAIL_BACKOFF_MS, 512);
        assertNotNull("the peer was not held off by the hash the dial site looks up",
                      EstablishmentManager.holdOffForDial(new ConcurrentHashMap<Hash, Long>(),
                                                          firstFails, peer, NOW));
    }

    /**
     * <p>A peer this state has not identified yet falls back to the host id, which
     * does carry a hash for the indirect (relay) form, and stays unheld-off when
     * neither side knows who the peer is.
     */
    @Test
    public void anUnidentifiedPeerFallsBackToTheHostId() {
        Hash peer = hash((byte) 7);
        assertEquals(peer, PeerState.knownPeerHash(null, new RemoteHostId(peer)));
        RemoteHostId direct = new RemoteHostId(new byte[] { (byte) 192, 0, 2, 2 }, 555);
        assertNull(PeerState.knownPeerHash(null, direct));
        assertNull(PeerState.knownPeerHash(null, null));
    }

    /** <p>A peer hash built from one byte, distinct per value. */
    private static Hash hash(byte b) {
        byte[] data = new byte[32];
        data[0] = b;
        return new Hash(data);
    }
}
