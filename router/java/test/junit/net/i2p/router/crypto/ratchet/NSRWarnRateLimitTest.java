package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>What the router says about a run of NewSessionReply failures from one peer.
 * Every handshake attempt carries its own session tag, so every failed reply is a
 * separate event, and one row per event let a single peer write 568 WARN rows in
 * one minute - a third of everything the log ring held that minute - for a
 * finding the router cannot act on. The first failure of a kind for a peer is
 * written in full and the rest are counted onto the next row it writes.
 * <p>
 * The limiter is keyed on the peer and the reason together, because a peer that
 * cannot complete a handshake and a peer whose reply is too short are different
 * findings, and two peers failing at once must not hide each other.
 *
 * @since 0.9.72+
 */
public class NSRWarnRateLimitTest {

    /** <p>The failure the live router reports most: 22,477 rows in a 15 h ring. */
    private static final String MAC = "MAC check failed on part 1";

    /**
     * <p>A peer's first failure of a kind is written, with nothing counted away.
     */
    @Test
    public void firstFailureIsWritten() {
        assertEquals("", ECIESAEADEngine.nsrWarnSuffix("peerFirst", MAC, 1000));
    }

    /**
     * <p>A repeat of the same failure inside the interval is counted, not written.
     */
    @Test
    public void repeatInsideTheIntervalIsCountedNotWritten() {
        ECIESAEADEngine.nsrWarnSuffix("peerRepeat", MAC, 1000);
        assertNull(ECIESAEADEngine.nsrWarnSuffix("peerRepeat", MAC, 1001));
        long last = 1000 + ECIESAEADEngine.NSR_WARN_INTERVAL_MS - 1;
        assertNull(ECIESAEADEngine.nsrWarnSuffix("peerRepeat", MAC, last));
    }

    /**
     * <p>Exactly one interval later is due, not suppressed - the interval is a floor
     * on the gap, not a window that must fully expire twice over.
     */
    @Test
    public void intervalBoundaryIsDue() {
        ECIESAEADEngine.nsrWarnSuffix("peerEdge", MAC, 0);
        assertEquals("", ECIESAEADEngine.nsrWarnSuffix("peerEdge", MAC, ECIESAEADEngine.NSR_WARN_INTERVAL_MS));
    }

    /**
     * <p>Everything skipped since the last row rides on that row, once: the count is
     * spent when it is reported, so a later row never repeats it.
     */
    @Test
    public void skippedFailuresRideOnTheNextRow() {
        ECIESAEADEngine.nsrWarnSuffix("peerCount", MAC, 0);
        for (int i = 1; i < 10; i++) {
            assertNull(ECIESAEADEngine.nsrWarnSuffix("peerCount", MAC, i));
        }
        long due = ECIESAEADEngine.NSR_WARN_INTERVAL_MS;
        assertEquals(" (1/10 shown)", ECIESAEADEngine.nsrWarnSuffix("peerCount", MAC, due));
        assertNull(ECIESAEADEngine.nsrWarnSuffix("peerCount", MAC, due + 1));
        assertEquals(" (1/2 shown)", ECIESAEADEngine.nsrWarnSuffix("peerCount", MAC, due * 2));
    }

    /**
     * <p>A second peer is not hidden behind the first one's throttle. The burst this
     * replaces was one peer; other peers were failing beside it and their rows
     * were the only way to tell them apart.
     */
    @Test
    public void anotherPeerIsStillWritten() {
        ECIESAEADEngine.nsrWarnSuffix("peerOne", MAC, 2000);
        assertNull(ECIESAEADEngine.nsrWarnSuffix("peerOne", MAC, 2001));
        assertEquals("", ECIESAEADEngine.nsrWarnSuffix("peerTwo", MAC, 2002));
    }

    /**
     * <p>A second reason for the same peer is still written - a handshake state that
     * would not clone and a reply whose MAC check failed are different findings,
     * and neither may swallow the other.
     */
    @Test
    public void anotherReasonIsStillWritten() {
        ECIESAEADEngine.nsrWarnSuffix("peerReason", MAC, 3000);
        assertNull(ECIESAEADEngine.nsrWarnSuffix("peerReason", MAC, 3001));
        assertEquals("", ECIESAEADEngine.nsrWarnSuffix("peerReason", "State clone failed", 3002));
    }

    /**
     * <p>Handshaking with hundreds of peers that all fail must not grow the limiter
     * without bound.
     */
    @Test
    public void recordsAreBounded() {
        long now = 5_000_000L;
        for (int i = 0; i < 500; i++) {
            ECIESAEADEngine.nsrWarnSuffix("peerFlood" + i, MAC, now);
        }
        int held = ECIESAEADEngine.nsrWarnRecordCount();
        assertTrue("holding " + held + " records, cap is " + ECIESAEADEngine.NSR_WARN_MAX_RECORDS,
                   held <= ECIESAEADEngine.NSR_WARN_MAX_RECORDS);
    }

    /**
     * <p>A record that has not written a row for the whole TTL is dropped, so the map
     * holds the peers failing now and not every peer that ever failed.
     */
    @Test
    public void staleRecordsAreDropped() {
        long now = 500_000_000L;
        for (int i = 0; i < ECIESAEADEngine.NSR_WARN_MAX_RECORDS; i++) {
            ECIESAEADEngine.nsrWarnSuffix("peerStale" + i, MAC, now);
        }
        assertTrue(ECIESAEADEngine.nsrWarnRecordCount() > 1);
        ECIESAEADEngine.nsrWarnSuffix("peerFresh", MAC, now + ECIESAEADEngine.NSR_WARN_TTL_MS + 1);
        assertEquals(1, ECIESAEADEngine.nsrWarnRecordCount());
    }
}
