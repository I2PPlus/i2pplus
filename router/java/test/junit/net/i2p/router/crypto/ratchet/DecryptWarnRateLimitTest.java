package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the router says about a run of decryption failures from one peer - a handshake
 * reply that will not decrypt, or an existing-session message whose MAC does not verify.
 * Every handshake attempt carries its own session tag, so every failed reply is a
 * separate event, and one row per event let a single peer write 568 WARN rows in
 * one minute - a third of everything the log ring held that minute - for a
 * finding the router cannot act on. The first failure of a kind for a peer is
 * written in full and the rest are counted onto the next row it writes.
 * <p>
 * The limiter is keyed on the peer and the reason together, because a peer that
 * cannot complete a handshake and a peer whose reply is too short are different
 * findings, and two peers failing at once must not hide each other.
 * <p>
 * It is one limiter for both message types, not one per type: an existing-session burst
 * measured 24 failures in under a second, and a per-type limiter would have let that
 * family write its own 24 rows beside the handshake family's.
 *
 * @since 0.9.72+
 */
public class DecryptWarnRateLimitTest {

    /**
     * <p>Runs the limiter cases. Every value under test is passed in - the peer, the reason
     * and the clock - so the instance itself holds no state.
     */
    public DecryptWarnRateLimitTest() {
    }

    /** <p>The failure the live router reports most: 22,477 rows in a 15 h ring. */
    private static final String MAC = "MAC check failed on part 1";

    /** <p>The existing-session form of the same finding, from aeadFailureWords(). */
    private static final String ES_MAC = "MAC check failed";

    /**
     * <p>A peer's first failure of a kind is written, with nothing counted away.
     */
    @Test
    public void firstFailureIsWritten() {
        assertEquals("", ECIESAEADEngine.decryptWarnSuffix("peerFirst", MAC, 1000));
    }

    /**
     * <p>A repeat of the same failure inside the interval is counted, not written.
     */
    @Test
    public void repeatInsideTheIntervalIsCountedNotWritten() {
        ECIESAEADEngine.decryptWarnSuffix("peerRepeat", MAC, 1000);
        assertNull(ECIESAEADEngine.decryptWarnSuffix("peerRepeat", MAC, 1001));
        long last = 1000 + ECIESAEADEngine.DECRYPT_WARN_INTERVAL_MS - 1;
        assertNull(ECIESAEADEngine.decryptWarnSuffix("peerRepeat", MAC, last));
    }

    /**
     * <p>Exactly one interval later is due, not suppressed - the interval is a floor
     * on the gap, not a window that must fully expire twice over.
     */
    @Test
    public void intervalBoundaryIsDue() {
        ECIESAEADEngine.decryptWarnSuffix("peerEdge", MAC, 0);
        assertEquals("", ECIESAEADEngine.decryptWarnSuffix("peerEdge", MAC, ECIESAEADEngine.DECRYPT_WARN_INTERVAL_MS));
    }

    /**
     * <p>Everything skipped since the last row rides on that row, once: the count is
     * spent when it is reported, so a later row never repeats it.
     */
    @Test
    public void skippedFailuresRideOnTheNextRow() {
        ECIESAEADEngine.decryptWarnSuffix("peerCount", MAC, 0);
        for (int i = 1; i < 10; i++) {
            assertNull(ECIESAEADEngine.decryptWarnSuffix("peerCount", MAC, i));
        }
        long due = ECIESAEADEngine.DECRYPT_WARN_INTERVAL_MS;
        assertEquals(" (1/10 shown)", ECIESAEADEngine.decryptWarnSuffix("peerCount", MAC, due));
        assertNull(ECIESAEADEngine.decryptWarnSuffix("peerCount", MAC, due + 1));
        assertEquals(" (1/2 shown)", ECIESAEADEngine.decryptWarnSuffix("peerCount", MAC, due * 2));
    }

    /**
     * <p>A second peer is not hidden behind the first one's throttle. The burst this
     * replaces was one peer; other peers were failing beside it and their rows
     * were the only way to tell them apart.
     */
    @Test
    public void anotherPeerIsStillWritten() {
        ECIESAEADEngine.decryptWarnSuffix("peerOne", MAC, 2000);
        assertNull(ECIESAEADEngine.decryptWarnSuffix("peerOne", MAC, 2001));
        assertEquals("", ECIESAEADEngine.decryptWarnSuffix("peerTwo", MAC, 2002));
    }

    /**
     * <p>A second reason for the same peer is still written - a handshake state that
     * would not clone and a reply whose MAC check failed are different findings,
     * and neither may swallow the other.
     */
    @Test
    public void anotherReasonIsStillWritten() {
        ECIESAEADEngine.decryptWarnSuffix("peerReason", MAC, 3000);
        assertNull(ECIESAEADEngine.decryptWarnSuffix("peerReason", MAC, 3001));
        assertEquals("", ECIESAEADEngine.decryptWarnSuffix("peerReason", "State clone failed", 3002));
    }

    /**
     * <p>Handshaking with hundreds of peers that all fail must not grow the limiter
     * without bound.
     */
    @Test
    public void recordsAreBounded() {
        long now = 5_000_000L;
        for (int i = 0; i < 500; i++) {
            ECIESAEADEngine.decryptWarnSuffix("peerFlood" + i, MAC, now);
        }
        int held = ECIESAEADEngine.decryptWarnRecordCount();
        assertTrue("holding " + held + " records, cap is " + ECIESAEADEngine.DECRYPT_WARN_MAX_RECORDS,
                   held <= ECIESAEADEngine.DECRYPT_WARN_MAX_RECORDS);
    }

    /**
     * <p>A record that has not written a row for the whole TTL is dropped, so the map
     * holds the peers failing now and not every peer that ever failed.
     */
    @Test
    public void staleRecordsAreDropped() {
        long now = 500_000_000L;
        for (int i = 0; i < ECIESAEADEngine.DECRYPT_WARN_MAX_RECORDS; i++) {
            ECIESAEADEngine.decryptWarnSuffix("peerStale" + i, MAC, now);
        }
        assertTrue(ECIESAEADEngine.decryptWarnRecordCount() > 1);
        ECIESAEADEngine.decryptWarnSuffix("peerFresh", MAC, now + ECIESAEADEngine.DECRYPT_WARN_TTL_MS + 1);
        assertEquals(1, ECIESAEADEngine.decryptWarnRecordCount());
    }

    /**
     * <p>The measured existing-session burst: 24 MAC failures from one peer in under a
     * second. The old code wrote 48 rows for them - two per failure, neither naming a peer -
     * and the family shares this limiter, so one row is written and the other 23 are counted
     * onto the next one that peer earns.
     */
    @Test
    public void anExistingSessionBurstWritesOneRow() {
        long t0 = 1_700_000_000_000L;
        assertEquals("", ECIESAEADEngine.decryptWarnSuffix("peerBurst", ES_MAC, t0));
        int written = 1;
        for (int i = 1; i < 24; i++) {
            if (ECIESAEADEngine.decryptWarnSuffix("peerBurst", ES_MAC, t0 + i * 30L) != null)
                written++;
        }
        assertEquals("24 failures inside 0.7s", 1, written);
        // The house tally counts the row it rides, so 23 counted away reads as 1/24.
        assertEquals(" (1/24 shown)",
                     ECIESAEADEngine.decryptWarnSuffix("peerBurst", ES_MAC, t0 + 61_000L));
    }
}
