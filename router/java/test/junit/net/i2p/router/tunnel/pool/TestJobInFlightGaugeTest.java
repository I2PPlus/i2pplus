package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <p>Tests for the exactness of the in-flight counters.  A round registers itself
 * while it holds its permits, a release from before a batch reset cannot charge
 * a round that is still on the wire, and the reconcile pass repairs a gauge that
 * has drifted from the armed rounds — in both directions — without reacting to
 * a reserve or release that lands between the gauge read and the registry walk.
 *
 * @since 0.9.72+
 */
public class TestJobInFlightGaugeTest {

    /** <p>Pool identity used by every token and gauge in these tests. */
    private static final String POOL = "client-dest-inbound";

    /** <p>Reply deadline carried by every token, irrelevant to the counters. */
    private static final long EXPIRATION = 2_000_000L;

    /**
     * <p>A round of this pool, ready to reserve or release.
     *
     * @param generation round generation, for identity only
     * @return the token, never null
     */
    private static TestJob.RoundToken token(long generation) {
        return new TestJob.RoundToken(generation, POOL, EXPIRATION);
    }

    @Test
    public void testReserveRegistersTheArmedRound() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);

        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 2, round));

        assertTrue("an armed round must carry its registry key", round.permitId != 0);
        assertEquals(1, state.armedRounds.size());
        assertSame("the registry holds the round itself, not a copy",
                   round, state.armedRounds.get(round.permitId));
    }

    @Test
    public void testRefusedReserveRegistersNothing() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);

        assertFalse(TestJob.tryReserveInFlight(state, 0, POOL, 2, round));

        assertEquals(0, state.armedRounds.size());
        assertEquals("a refused round never became armed", 0, round.permitId);
    }

    @Test
    public void testReleaseLeavesNoArmedRound() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 2, round));

        TestJob.releaseTokenPermits(state, round);

        assertEquals(0, state.armedRounds.size());
        assertEquals(0, round.permitId);
        assertEquals(0, state.inFlight.get());
        assertTrue("an emptied pool gauge is unlinked", state.poolInFlight.isEmpty());
    }

    @Test
    public void testDoubleReleaseDeregistersOnce() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken first = token(1);
        TestJob.RoundToken second = token(2);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, first));
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, second));

        TestJob.releaseTokenPermits(state, first);
        TestJob.releaseTokenPermits(state, first);

        assertEquals(1, state.inFlight.get());
        assertEquals(1, state.armedRounds.size());
        assertSame(second, state.armedRounds.get(second.permitId));
    }

    @Test
    public void testStaleGenerationReleaseCannotChargeALiveRound() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken before = token(1);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, before));

        // What a batch reset does to the counters, without the mock context.
        state.inFlight.set(0);
        state.poolInFlight.clear();
        state.armedRounds.clear();
        state.batchGeneration.incrementAndGet();

        TestJob.RoundToken after = token(2);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, after));
        TestJob.releaseTokenPermits(state, before);

        assertEquals("the round still on the wire keeps its permit", 1, state.inFlight.get());
        assertEquals(1, state.poolInFlight.get(POOL).get());
        assertEquals(1, state.armedRounds.size());
    }

    @Test
    public void testDriftRepairedOnlyWhenSeenTwice() {
        TestJob.BatchState state = new TestJob.BatchState();
        state.inFlight.set(5);

        assertNull("a first sighting is not repaired", TestJob.reconcileInFlight(state));
        assertEquals(5, state.inFlight.get());
        assertNotNull(TestJob.reconcileInFlight(state));
        assertEquals("the gauge is set to the armed rounds", 0, state.inFlight.get());
    }

    @Test
    public void testTransientRaceIsNotRepaired() {
        TestJob.BatchState state = new TestJob.BatchState();
        state.inFlight.set(1);
        assertNull(TestJob.reconcileInFlight(state));

        // The permit that caused the mismatch is released before the next pass,
        // so the error is gone and the memory of it must be gone too.
        state.inFlight.set(0);
        assertNull(TestJob.reconcileInFlight(state));
        state.inFlight.set(1);
        assertNull("the same error one pass apart is not two passes in a row",
                   TestJob.reconcileInFlight(state));
        assertEquals(1, state.inFlight.get());
    }

    @Test
    public void testUnderCountIsRepairedUpwards() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, round));
        state.inFlight.set(0);

        assertNull(TestJob.reconcileInFlight(state));
        assertNotNull(TestJob.reconcileInFlight(state));
        assertEquals("a round on the wire must still hold its slot", 1, state.inFlight.get());
    }

    @Test
    public void testPoolGaugesRebuiltFromArmedRounds() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, round));
        // A per-pool permit that leaked and was never returned.
        state.poolInFlight.put("client-stale", new AtomicInteger(3));

        assertNull(TestJob.reconcileInFlight(state));
        assertNotNull(TestJob.reconcileInFlight(state));

        assertEquals(1, state.poolInFlight.get(POOL).get());
        assertNull("the stale pool gauge is replaced, not kept",
                   state.poolInFlight.get("client-stale"));
        assertEquals("the global gauge was exact and stays put", 1, state.inFlight.get());
    }

    @Test
    public void testExactGaugesAreLeftAlone() {
        TestJob.BatchState state = new TestJob.BatchState();
        TestJob.RoundToken round = token(1);
        assertTrue(TestJob.tryReserveInFlight(state, 4, POOL, 4, round));

        assertNull(TestJob.reconcileInFlight(state));
        assertNull(TestJob.reconcileInFlight(state));

        assertEquals(1, state.inFlight.get());
        assertEquals(1, state.poolInFlight.get(POOL).get());
        assertEquals(0, state.inFlightDrift.get());
        assertEquals(0, state.poolInFlightDrift.get());
    }
}
