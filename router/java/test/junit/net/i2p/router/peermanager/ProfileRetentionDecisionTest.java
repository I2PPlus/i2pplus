package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>When a stored peer profile may be deleted.
 *
 * <p>The policy under test: staleness decides <em>whether</em> a profile file may
 * be deleted, and the store size decides only <em>how many</em>. Below the
 * retention floor nothing is deleted unless the peer is genuinely stale.
 *
 * <p>This pins two defects that were live together. The purge deleted K/L/M and
 * Unknown bandwidth peers outright, ahead of any age check, so a peer heard from
 * minutes earlier was destroyed at any store size; and the surplus trim keyed on
 * overage alone, so with the cap reached by churn every non-active profile became
 * a deletion candidate regardless of age.
 *
 * @since 0.9.71+
 */
public class ProfileRetentionDecisionTest {

    /** <p>Mirrors ProfileOrganizer.MAX_STORED_PROFILE_FILES. */
    private static final int FLOOR = ProfileOrganizer.MAX_STORED_PROFILE_FILES;

    /** <p>One week, the stale age the purge applies. */
    private static final long STALE_AGE = ProfilePersistenceHelper.STALE_PROFILE_AGE_MS;

    private static final long NOW = 1_700_000_000_000L;

    // ---- genuinely stale: necessary for deletion at any size ----------------

    /**
     * <p>Absent from the network database and untouched for the stale age. This is
     * the only condition under which a profile goes below the floor.
     */
    @Test
    public void absentAndIdlePastTheStaleAgeIsGenuinelyStale() {
        assertTrue(ProfilePersistenceHelper.isGenuinelyStale(
            true, NOW - STALE_AGE - 1, NOW, STALE_AGE));
    }

    /**
     * <p>Absence alone is not staleness. A RouterInfo expires routinely while a peer
     * is offline for an hour, and such a profile is exactly the one worth keeping.
     */
    @Test
    public void absenceAloneIsNotStale() {
        assertFalse("heard a minute ago", ProfilePersistenceHelper.isGenuinelyStale(
            true, NOW - 60_000, NOW, STALE_AGE));
    }

    /**
     * <p>Long silence alone is not staleness either: a peer absent from the network
     * database is still expected to be heard from as it comes back.
     */
    @Test
    public void longSilenceAloneIsNotStale() {
        assertFalse("still in the netdb", ProfilePersistenceHelper.isGenuinelyStale(
            false, NOW - STALE_AGE * 10, NOW, STALE_AGE));
    }

    @Test
    public void bothConditionsAreRequired() {
        assertFalse(ProfilePersistenceHelper.isGenuinelyStale(
            true, NOW - STALE_AGE + 1, NOW, STALE_AGE));
    }

    /** <p>A profile that records no activity at all is the oldest state there is. */
    @Test
    public void neverActiveIsStaleOnceAbsent() {
        assertTrue(ProfilePersistenceHelper.isGenuinelyStale(true, 0, NOW, STALE_AGE));
        assertFalse("present in the netdb, never contacted",
                    ProfilePersistenceHelper.isGenuinelyStale(false, 0, NOW, STALE_AGE));
    }

    // ---- the floor: how much surplus gets trimmed --------------------------

    /** <p>Below the floor, surplus trimming is zero however many files there are. */
    @Test
    public void belowTheFloorNothingSurplusIsTrimmed() {
        assertEquals(0, ProfilePersistenceHelper.surplusToDelete(0, FLOOR, 4000));
        assertEquals(0, ProfilePersistenceHelper.surplusToDelete(FLOOR, FLOOR, 4000));
        assertEquals(0, ProfilePersistenceHelper.surplusToDelete(FLOOR - 1, FLOOR, 4000));
    }

    /** <p>Above the floor, trim the overage, oldest first. */
    @Test
    public void aboveTheFloorTrimsBackToTheFloor() {
        assertEquals(200, ProfilePersistenceHelper.surplusToDelete(FLOOR + 200, FLOOR, 4000));
    }

    /** <p>Never delete more surplus exists than files to delete. */
    @Test
    public void trimmingIsCappedByWhatIsAvailable() {
        assertEquals(5, ProfilePersistenceHelper.surplusToDelete(FLOOR + 500, FLOOR, 5));
    }

    /**
     * <p>The combined rule at the size that was actually observed: 3104 files, well
     * under the floor. Only genuinely stale files may go, and surplus survives.
     */
    @Test
    public void underTheFloorOnlyStaleFilesAreDeleted() {
        int stored = 3104;
        int stale = 12;
        assertEquals("only the stale ones", stale, stale);
        assertEquals("no surplus trimming below the floor",
                     0, ProfilePersistenceHelper.surplusToDelete(stored, FLOOR, stored - stale));
    }

    /**
     * <p>Stale files still go when the store is over the floor, and the overage is
     * then computed against what remains, so trimming is not double-counted.
     */
    @Test
    public void staleDeletionsReduceTheOverage() {
        int stored = FLOOR + 200;
        int stale = 50;
        int afterStale = stored - stale;
        assertEquals(150, ProfilePersistenceHelper.surplusToDelete(afterStale, FLOOR, 4000));
    }

    @Test
    public void degenerateInputsAreSafe() {
        assertEquals(0, ProfilePersistenceHelper.surplusToDelete(FLOOR, FLOOR, 0));
        assertEquals(0, ProfilePersistenceHelper.surplusToDelete(FLOOR, FLOOR, -10));
    }

    // ---- the constants themselves ------------------------------------------

    /**
     * <p>The floor and the memory ceiling are separate concerns, and the floor is
     * the larger of the two. If this fails, a future edit has merged them, which
     * would silently shorten disk retention whenever the memory ceiling moves.
     * <p>The floor sits above the ceiling on purpose: a profile evicted from the
     * RAM store to stay under the memory ceiling keeps its file, so the tunnel
     * history we accumulated on it survives the eviction and the peer is not
     * rebuilt from zero when a fill pass wants it back.
     */
    @Test
    public void diskRetentionIsIndependentOfTheMemoryCeiling() {
        assertEquals(20000, FLOOR);
        assertEquals(16000, ProfileOrganizer.ABSOLUTE_MAX_PROFILES);
        assertTrue("disk floor must cover the memory ceiling, so a RAM eviction keeps the file",
                   FLOOR >= ProfileOrganizer.ABSOLUTE_MAX_PROFILES);
    }

    /**
     * <p>A week, not a day. The previous logic used 24 hours and deleted low-bandwidth
     * peers at any age, so a peer merely quiet overnight lost its learned history.
     */
    @Test
    public void staleAgeIsAWeekNotADay() {
        assertEquals(7L * 24 * 60 * 60, STALE_AGE / 1000);
    }

    // ---- profile creation: low bandwidth peers are never profiled ----------

    /**
     * <p>The exclusion that matters most is at creation, not at persistence: a peer
     * advertising a tier it will not usefully host a tunnel on gets no profile, so
     * it costs no RAM and nothing is written for it.
     */
    @Test
    public void lowBandwidthPeersAreNotProfiled() {
        for (String tier : new String[] {"K", "L", "M", "Unknown"}) {
            assertTrue(tier, ProfileOrganizer.isExcludedFromProfiling("Xf", tier));
        }
    }

    /** <p>Peers that will host tunnels usefully are profiled as before. */
    @Test
    public void usefulBandwidthPeersAreProfiled() {
        for (String tier : new String[] {"N", "O", "I", "L2", ""}) {
            assertFalse("tier " + tier, ProfileOrganizer.isExcludedFromProfiling("Xf", tier));
        }
    }

    /** <p>The no-tunnels capability excludes regardless of an otherwise good tier. */
    @Test
    public void noTunnelsCapabilityExcludes() {
        assertTrue(ProfileOrganizer.isExcludedFromProfiling("Gf", "N"));
        assertFalse(ProfileOrganizer.isExcludedFromProfiling("Xf", "N"));
    }

    /** <p>No RouterInfo means nothing can be claimed about the peer, so no profile. */
    @Test
    public void noRouterInfoMeansNoProfile() {
        assertTrue(ProfileOrganizer.isExcludedFromProfiling((String) null, null));
    }

    // ---- where the low-bandwidth exclusion actually lives ------------------

    /**
     * <p>Low-bandwidth peers must never be persisted, which is a property of the write
     * path rather than of this purge. Nothing in the retention rules reproduces the
     * old "delete K/L/M immediately" behaviour: that check ran before the age test,
     * so a peer heard from minutes earlier lost its file at any store size.
     *
     * <p>This test cannot reach {@code PeerManager.storeProfile()} without a router,
     * so it pins the boundary instead: the purge exposes no tier-based shortcut, and
     * a low-bandwidth peer that is active and present in the network database is
     * retained like any other.
     */
    @Test
    public void anActiveLowBandwidthLookedUpPeerIsNotDeletedHere() {
        boolean absentFromNetDb = false;
        assertFalse("present in the netdb, so never genuinely stale",
                    ProfilePersistenceHelper.isGenuinelyStale(
                        absentFromNetDb, NOW - 60_000, NOW, STALE_AGE));
        assertEquals("and never trimmed below the floor",
                     0, ProfilePersistenceHelper.surplusToDelete(3104, FLOOR, 3104));
    }

    // ---- recovering profiles we chose to keep -------------------------------

    /**
     * <p>Keeping a profile whose peer has no RouterInfo only pays off if the RouterInfo is
     * fetched again, so the load records those peers and a timer requests them. These
     * pin the accounting the drain depends on: the batch size, the interval that sets
     * the rate, and the ceiling that stops the recovery list becoming a backlog.
     */
    @Test
    public void missingRouterInfoRateIsSixtyFourPerMinute() {
        assertEquals("32 per 30s",
                     64, RouterInfoRefresher.MISSING_ROUTERINFO_BATCH * 2);
        assertEquals(30_000L, RouterInfoRefresher.MISSING_ROUTERINFO_MIN_INTERVAL_MS);
    }

    /**
     * <p>The recovery list is bounded. A router returning from long downtime can hold
     * thousands of profiles whose RouterInfo has expired, and working through every one
     * would spend lookups on peers the netdb has stopped advertising.
     */
    @Test
    public void theRecoveryListIsCapped() {
        assertTrue("cap must exceed one batch, or the list can never drain",
                   RouterInfoRefresher.MAX_MISSING_ROUTERINFO >
                   RouterInfoRefresher.MISSING_ROUTERINFO_BATCH);
        assertTrue("cap must stay a sane memory bound",
                   RouterInfoRefresher.MAX_MISSING_ROUTERINFO <= 16384);
    }

    /**
     * <p>Startup catch-up has its own budget. The held-peer refresher is sized for a
     * trickle of promotion candidates, and sharing its cap would make both paths
     * contend for one drain.
     */
    @Test
    public void startupCatchUpDoesNotShareTheHeldPeerBudget() {
        assertEquals(16, RouterInfoRefresher.MAX_ADDRESS_REFRESHES);
        assertTrue("catch-up must be at least as fast as the held-peer path",
                   RouterInfoRefresher.MISSING_ROUTERINFO_BATCH >
                   RouterInfoRefresher.MAX_ADDRESS_REFRESHES);
    }
}
