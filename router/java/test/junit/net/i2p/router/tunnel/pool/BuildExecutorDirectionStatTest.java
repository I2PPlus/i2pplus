package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import net.i2p.router.tunnel.pool.BuildExecutor.Result;

import org.junit.Test;

/**
 * <p>Contract tests for {@link BuildExecutor#buildOutcomeEvent(Result)} and
 * {@link BuildExecutor#buildDirectionStat(boolean, String)}.
 *
 * <p>The per-direction build stats exist to make inbound and outbound build
 * success comparable.  That only works if every completed build lands in
 * exactly one outcome bucket, so the failure branch has to be a catch-all: a
 * {@link Result} added later must be counted as failed rather than quietly
 * vanishing from the numerator or denominator.
 *
 * @since 0.9.71+
 */
public class BuildExecutorDirectionStatTest {

    /**
     * <p>JUnit fixture object; each test calls the stat helpers directly, so the
     * instance itself carries no state.
     */
    public BuildExecutorDirectionStatTest() {
    }

    /** <p>A successful build is the numerator of the direction's success rate. */
    @Test
    public void successLandsInTheSucceededBucket() {
        assertEquals("Succeeded", BuildExecutor.buildOutcomeEvent(Result.SUCCESS));
    }

    /**
     * <p>A build nobody answered is its own bucket, not folded into the refusals,
     * and its name carries no unit token - see
     * {@link #theDirectionCountersAreNotExportedAsDurations()}.
     */
    @Test
    public void timeoutIsItsOwnBucketNotAFailure() {
        assertEquals("timeouts must be separable from outright failures, or a slow "
                   + "network is indistinguishable from a broken one",
                   "Unanswered", BuildExecutor.buildOutcomeEvent(Result.TIMEOUT));
    }

    /** <p>The catch-all: anything unrecognised still counts as a failure. */
    @Test
    public void everyOtherResultIsAFailure() {
        Result[] notSuccessOrTimeout = {
            Result.REJECT, Result.BAD_RESPONSE, Result.DUP_ID,
            Result.OTHER_FAILURE, Result.NO_TUNNELS, Result.NO_NETDB
        };
        for (Result r : notSuccessOrTimeout) {
            assertEquals(r + " must be counted as Failed", "Failed",
                         BuildExecutor.buildOutcomeEvent(r));
        }
    }

    /** <p>Every {@link Result} maps to one of the three buckets, so a result added
     * later cannot slip out of both the numerator and the denominator. */
    @Test
    public void everyResultMapsToAKnownBucket() {
        for (Result r : Result.values()) {
            String ev = BuildExecutor.buildOutcomeEvent(r);
            assertTrue("unmapped result " + r + " -> " + ev,
                       "Succeeded".equals(ev) || "Unanswered".equals(ev) || "Failed".equals(ev));
        }
    }

    /**
     * <p>No per-direction name carries a unit token. The console's Prometheus
     * exporter names a metric family after the unit token in the stat name, so
     * <code>tunnel.buildInboundTimedOut</code> was exported as
     * <code>..._60s_seconds</code> with no <code>_count_total</code> at all while
     * <code>/stats</code> showed the same stat as an event count - and the
     * per-direction unanswered totals are the one number that separates a build
     * the network never answered from a build something refused.
     */
    @Test
    public void theDirectionCountersAreNotExportedAsDurations() {
        for (Result r : Result.values()) {
            for (boolean inbound : new boolean[] {true, false}) {
                String name = BuildExecutor.buildDirectionStat(inbound,
                                                               BuildExecutor.buildOutcomeEvent(r));
                for (String token : new String[] {"Time", "Duration", "Seconds", "Ms"}) {
                    assertFalse(name + " holds " + token, name.contains(token));
                }
            }
        }
    }

    /** <p>An event name is always qualified by the direction it counts, so the two
     * directions' counters cannot land in one stat. */
    @Test
    public void namesAreDirectionQualified() {
        assertEquals("tunnel.buildInboundFailed",
                     BuildExecutor.buildDirectionStat(true, BuildExecutor.buildOutcomeEvent(Result.REJECT)));
        assertEquals("tunnel.buildOutboundSucceeded",
                     BuildExecutor.buildDirectionStat(false, BuildExecutor.buildOutcomeEvent(Result.SUCCESS)));
    }

    /** <p>The same result counted inbound and outbound yields two different stat
     * names, whichever outcome bucket it lands in. */
    @Test
    public void theTwoDirectionsNeverCollide() {
        for (Result r : Result.values()) {
            String ev = BuildExecutor.buildOutcomeEvent(r);
            assertNotEquals(BuildExecutor.buildDirectionStat(true, ev),
                            BuildExecutor.buildDirectionStat(false, ev));
        }
    }
}
