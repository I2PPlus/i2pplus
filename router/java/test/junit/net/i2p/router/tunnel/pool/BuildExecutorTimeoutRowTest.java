package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Hash;
import net.i2p.router.TunnelInfo;

/**
 * <p>Unit tests for {@link BuildExecutor#buildTimeoutLine(long, String, Hash,
 * BuildExecutor.PathVerdict)} and the verdict behind it, the row a build writes when
 * nobody answered it.
 * <p>The row named the pool whose build failed and never the peer that failed to
 * answer it. A live router wrote 1,709 of these rows in 22 minutes across every
 * client pool, and the peer named in the row was nobody at all - so the timeout
 * storm could not be attributed to a gateway, even though that peer is exactly what
 * {@code penalizeTimeout()} charges and what a selection fix would have to exclude.
 * <p>Naming the peer is only half of it. The same router then wrote 1,207 of these
 * rows in 19 minutes across 321 distinct peers, no peer asked more than four times,
 * and the row still could not say whether the session that carried the request was
 * still there at the deadline - which is the difference between a hop to penalise and
 * a reply path to fix.
 *
 * @since 0.9.72+
 */
public class BuildExecutorTimeoutRowTest {

    /**
     * <p>Tests how the row names the peer that never replied, and what it says about
     * the path the request left on.
     */
    public BuildExecutorTimeoutRowTest() {}

    /** <p>A gateway peer, as a documentation value rather than a live one. */
    private static final Hash ASKED =
        SHA256Generator.getInstance().calculateHash("the gateway we asked".getBytes());

    /** <p>The build's own description, as its config writes it. */
    private static final String BUILD = "Inbound Client tunnel ZzzOT [by7luzwh]";

    /**
     * <p>The peer the request was sent to is on the row, in the house 6-character
     * bracketed router-info form the console linkifier resolves.
     */
    @Test
    public void rowNamesThePeerThatNeverAnswered() {
        String row = BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED,
                                                    BuildExecutor.PathVerdict.SESSION_HELD);
        String tag = '[' + ASKED.toBase64().substring(0, 6) + ']';
        assertTrue(row, row.contains("Request sent to: " + tag));
        // a router hash is always the 6-character base64 form: an 8-character base32
        // string is parsed as a lease set and links to the wrong object
        assertFalse(row, row.contains(ASKED.toBase32().substring(0, 8)));
    }

    /** <p>A build that never reached a peer says so by not naming one. */
    @Test
    public void noPeerLeavesTheSegmentOff() {
        String row = BuildExecutor.buildTimeoutLine(20_000, BUILD, null,
                                                    BuildExecutor.PathVerdict.VIA_TUNNEL);
        assertFalse(row, row.contains("Request sent to:"));
        assertFalse(row, row.contains("[]"));
        // the path is still worth reporting when no peer was named for it
        assertTrue(row, row.contains("Session: Carried by our tunnel"));
    }

    /** <p>The reply deadline the build was held to is printed in seconds. */
    @Test
    public void deadlineCarriesItsUnit() {
        String row = BuildExecutor.buildTimeoutLine(45_000, BUILD, ASKED,
                                                    BuildExecutor.PathVerdict.SESSION_HELD);
        assertTrue(row, row.contains("Timeout (45s) waiting for tunnel build reply"));
    }

    /** <p>The finding and the pool stay on the first line; the peer is a segment. */
    @Test
    public void subjectStaysAheadOfThePeer() {
        String row = BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED,
                                                    BuildExecutor.PathVerdict.SESSION_HELD);
        assertTrue(row, row.startsWith(
                "Timeout (15s) waiting for tunnel build reply -> " + BUILD));
        assertTrue(row.indexOf(BUILD) < row.indexOf("Request sent to:"));
    }

    /** <p>Every emitted line stays inside the house limit. */
    @Test
    public void everyEmittedLineFitsTheLimit() {
        String[] rows = {
            BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED,
                                           BuildExecutor.PathVerdict.SESSION_DROPPED),
            BuildExecutor.buildTimeoutLine(45_000,
                                           "Outbound Client tunnel I2P IRC Network [ekmihxg5]",
                                           ASKED, BuildExecutor.PathVerdict.DURING_HANDSHAKE),
            BuildExecutor.buildTimeoutLine(5_000, BUILD, null,
                                           BuildExecutor.PathVerdict.VIA_TUNNEL),
        };
        for (String row : rows) {
            for (String emitted : row.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }

    // ---- what the deadline says about the path ----

    /**
     * <p>A request that left over a live session is judged on whether that session is
     * still up when the deadline passes: gone means the reply most likely died with
     * it, up means the hop answered nothing on a path that was working.
     */
    @Test
    public void aSessionSendIsJudgedOnWhetherTheSessionSurvived() {
        assertEquals(BuildExecutor.PathVerdict.SESSION_DROPPED,
                     BuildExecutor.classifyUnansweredBuild(
                         PooledTunnelCreatorConfig.REQUEST_PATH_SESSION, false));
        assertEquals(BuildExecutor.PathVerdict.SESSION_HELD,
                     BuildExecutor.classifyUnansweredBuild(
                         PooledTunnelCreatorConfig.REQUEST_PATH_SESSION, true));
    }

    /**
     * <p>A request sent while the session was still opening cannot be blamed on the
     * hop going silent, and one carried by one of our tunnels never used a session at
     * all - neither is judged on a session state they never had.
     */
    @Test
    public void aSendWithoutASessionIsNotJudgedOnOne() {
        assertEquals(BuildExecutor.PathVerdict.DURING_HANDSHAKE,
                     BuildExecutor.classifyUnansweredBuild(
                         PooledTunnelCreatorConfig.REQUEST_PATH_HANDSHAKE, true));
        assertEquals(BuildExecutor.PathVerdict.VIA_TUNNEL,
                     BuildExecutor.classifyUnansweredBuild(
                         PooledTunnelCreatorConfig.REQUEST_PATH_TUNNEL, false));
        assertEquals(BuildExecutor.PathVerdict.VIA_TUNNEL,
                     BuildExecutor.classifyUnansweredBuild(
                         PooledTunnelCreatorConfig.REQUEST_PATH_TUNNEL, true));
    }

    /**
     * <p>A build with no recorded send says nothing about any path, so it is UNKNOWN
     * rather than being folded into one of the counted verdicts.
     */
    @Test
    public void anUnrecordedSendIsNotAttributedToAnything() {
        assertEquals(BuildExecutor.PathVerdict.UNKNOWN,
                     BuildExecutor.classifyUnansweredBuild(0, true));
        assertEquals(BuildExecutor.PathVerdict.UNKNOWN,
                     BuildExecutor.classifyUnansweredBuild(0, false));
        assertNull(BuildExecutor.pathVerdictWords(BuildExecutor.PathVerdict.UNKNOWN));
        assertNull(BuildExecutor.pathVerdictWords(null));
    }

    /**
     * <p>Every verdict that is counted has its counter and its description, in the
     * enum's own order, and UNKNOWN is the last verdict precisely because it has
     * neither - so a verdict added to the enum cannot be silently uncounted.
     */
    @Test
    public void everyCountedVerdictHasAStatAndADescription() {
        BuildExecutor.PathVerdict[] verdicts = BuildExecutor.PathVerdict.values();
        assertEquals(BuildExecutor.PATH_VERDICT_STATS.length,
                     BuildExecutor.PATH_VERDICT_DESCRIPTIONS.length);
        assertEquals(verdicts.length - 1, BuildExecutor.PATH_VERDICT_STATS.length);
        assertEquals(BuildExecutor.PathVerdict.UNKNOWN, verdicts[verdicts.length - 1]);
        for (BuildExecutor.PathVerdict verdict : verdicts) {
            if (verdict == BuildExecutor.PathVerdict.UNKNOWN) {continue;}
            assertTrue("no words for " + verdict,
                       BuildExecutor.pathVerdictWords(verdict) != null);
        }
    }

    /**
     * <p>The counter names carry no unit token. The console's Prometheus exporter
     * names a metric family after the unit token in the stat name, so these four
     * event counts were exported as <code>..._60s_seconds</code> on 2026-12-23, one
     * day after they landed, while /stats showed them as counts - and a reader
     * joining the two surfaces adds seconds to a number of builds.
     */
    @Test
    public void theVerdictCountersAreNotExportedAsDurations() {
        for (String name : BuildExecutor.PATH_VERDICT_STATS) {
            assertTrue(name, name.startsWith("tunnel.buildUnanswered"));
            for (String token : new String[] {"Time", "Duration", "Seconds", "Ms"}) {
                assertFalse(name + " holds " + token, name.contains(token));
            }
        }
    }

    /**
     * <p>The verdict rides beside the peer it describes, on the same continuation
     * line, and a build with no verdict at all carries no session segment.
     */
    @Test
    public void theVerdictRidesBesideThePeerItDescribes() {
        String row = BuildExecutor.buildTimeoutLine(28_000, BUILD, ASKED,
                                                    BuildExecutor.PathVerdict.SESSION_DROPPED);
        assertTrue(row, row.contains("Request sent to: [") &&
                        row.contains(" * Session: Dropped mid-flight"));
        // one line, so the segment cannot be read as a separate finding
        assertEquals(row, 2, row.split("\n").length);
        for (BuildExecutor.PathVerdict verdict : new BuildExecutor.PathVerdict[] {
                BuildExecutor.PathVerdict.UNKNOWN, null}) {
            String bare = BuildExecutor.buildTimeoutLine(28_000, BUILD, ASKED, verdict);
            assertFalse(bare, bare.contains("Session:"));
        }
    }

    // ---------- what became of the tunnel that carried the request ----------

    /**
     * <p>A carrier that reached its own end at or before the deadline is the finding:
     * the request was riding a tunnel of ours that no longer exists, so the hop at the
     * far end never had the request. A carrier still inside its lifetime says the
     * opposite - the carrier was fine and the hop answered nothing.
     */
    @Test
    public void aCarrierThatEndedByTheDeadlineIsGone() {
        long now = 1_700_000_000_000L;
        assertTrue(BuildExecutor.carrierGone(carrierExpiringAt(now - 14_000L), now));
        assertTrue(BuildExecutor.carrierGone(carrierExpiringAt(now), now));
        assertFalse(BuildExecutor.carrierGone(carrierExpiringAt(now + 1L), now));
        assertFalse(BuildExecutor.carrierGone(carrierExpiringAt(now + 60_000L), now));
    }

    /** <p>No carrier is not a gone carrier - a direct send has no subject here. */
    @Test
    public void noCarrierIsNotReportedAsGone() {
        assertFalse(BuildExecutor.carrierGone(null, 1L));
        assertNull(BuildExecutor.carrierVerdictWords(null, 1L));
    }

    /** <p>The words carry an age, never the epoch end time the house rules retire. */
    @Test
    public void theCarrierWordsCarryAnAgeNotATimestamp() {
        long now = 1_700_000_000_000L;
        assertEquals("Ended 14s before the deadline",
                     BuildExecutor.carrierVerdictWords(carrierExpiringAt(now - 14_000L), now));
        assertEquals("Ended 90s before the deadline",
                     BuildExecutor.carrierVerdictWords(carrierExpiringAt(now - 90_000L), now));
        assertEquals("Still live at the deadline",
                     BuildExecutor.carrierVerdictWords(carrierExpiringAt(now + 45_000L), now));
    }

    /** <p>The carrier segment rides the row, and the four-argument form is unchanged. */
    @Test
    public void theCarrierSegmentRidesTheRow() {
        long now = 1_700_000_000_000L;
        BuildExecutor.PathVerdict via = BuildExecutor.PathVerdict.VIA_TUNNEL;
        long endedAt = now - 14_000L;
        String words = BuildExecutor.carrierVerdictWords(carrierExpiringAt(endedAt), now);
        String row = BuildExecutor.buildTimeoutLine(28_000, BUILD, ASKED, via, words);
        assertTrue(row, row.contains("Session: Carried by our tunnel"));
        assertTrue(row, row.contains("Carrier: Ended 14s before the deadline"));
        for (String line : row.split("\n")) {
            assertTrue(line + " (" + line.length() + ")", line.length() <= 100);
        }
        String bare = BuildExecutor.buildTimeoutLine(28_000, BUILD, ASKED, via);
        assertFalse(bare, bare.contains("Carrier:"));
    }

    /**
     * <p>A live carrier still gets its segment: "the carrier was fine" is the finding
     * that points the fix at the hop rather than at the carrier, and silence about it
     * would leave the reader to guess which of the two it was.
     */
    @Test
    public void aLiveCarrierStillGetsItsSegment() {
        long now = 1_700_000_000_000L;
        BuildExecutor.PathVerdict via = BuildExecutor.PathVerdict.VIA_TUNNEL;
        long livesUntil = now + 30_000L;
        String words = BuildExecutor.carrierVerdictWords(carrierExpiringAt(livesUntil), now);
        String row = BuildExecutor.buildTimeoutLine(28_000, BUILD, ASKED, via, words);
        assertTrue(row, row.contains("Carrier: Still live at the deadline"));
    }

    /**
     * <p>The carrier counters are a pair of counts, and neither name carries a unit
     * token the console's Prometheus exporter could read as a duration.
     */
    @Test
    public void theCarrierCountersAreACountPair() {
        assertEquals("tunnel.buildUnansweredCarrierGone",
                     BuildExecutor.STAT_UNANSWERED_CARRIER_GONE);
        assertEquals("tunnel.buildUnansweredCarrierLive",
                     BuildExecutor.STAT_UNANSWERED_CARRIER_LIVE);
        for (String name : new String[] {BuildExecutor.STAT_UNANSWERED_CARRIER_GONE,
                                         BuildExecutor.STAT_UNANSWERED_CARRIER_LIVE}) {
            for (String token : new String[] {"Time", "Duration", "Seconds", "Ms"}) {
                assertFalse(name + " holds " + token, name.contains(token));
            }
        }
    }

    /** <p>A carrier tunnel with only its end time set, the one fact this reads. */
    private static TunnelInfo carrierExpiringAt(long whenMs) {
        TunnelInfo carrier = mock(TunnelInfo.class);
        when(carrier.getExpiration()).thenReturn(whenMs);
        return carrier;
    }
}
