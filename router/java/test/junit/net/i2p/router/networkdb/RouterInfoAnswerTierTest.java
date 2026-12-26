package net.i2p.router.networkdb;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Which RouterInfo lookups a router answers, and which it answers with the
 * nearest routers instead.
 *
 * <p>A RouterInfo belongs to whoever published it: a floodfill holds every
 * RouterInfo it is told about and is the network's authority for them, while an
 * ordinary router holds a peer's RouterInfo by chance, and that copy goes stale
 * in hours rather than the days a floodfill's stays good for. Answering for it
 * anyway makes the router a de-facto floodfill, hands the asker an entry it
 * cannot republish, and leaks who is looking for whom. The entitlement is
 * checked before either freshness tier, so the cascade below is what pins it.
 *
 * @since 0.9.72+
 */
public class RouterInfoAnswerTierTest {

    /**
     * <p>Runs the cases. The decision is static and takes the five inputs
     * directly, so no job, netDb or router is needed.
     */
    public RouterInfoAnswerTierTest() {
    }

    /**
     * <p>A non-floodfill never answers for an ordinary peer's RouterInfo, however
     * fresh that copy is and however fast the peer is. This is the case the gate
     * exists for: before it, a current and fast RouterInfo was answered by
     * whoever happened to hold it.
     */
    @Test
    public void aNonFloodfillDeclinesAnOrdinaryPeersRouterInfo() {
        // current, fast, held by a non-floodfill -> declined
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_NONE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(false, false, true, true, true));
        // the stale tier does not rescue it either
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_NONE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(false, false, true, false, true));
    }

    /**
     * <p>A floodfill's RouterInfo is public information: any router that holds it
     * may hand it out, which is what keeps lookups working for a router that is
     * not itself a floodfill.
     */
    @Test
    public void anyRouterAnswersForAFloodfill() {
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_FRESH,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(false, true, true, true, true));
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_STALE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(false, true, true, false, true));
    }

    /**
     * <p>A router acting as a floodfill answers for every peer it holds, which is
     * the service it is paid for.
     */
    @Test
    public void aFloodfillAnswersForAnyPeer() {
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_FRESH,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, false, true, true, true));
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_STALE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, false, true, false, true));
    }

    /**
     * <p>The fresh tier needs both halves: a current RouterInfo whose peer is not
     * reachable-and-fast falls to the stale tier, and one that is not current
     * never gets the fresh tier.
     */
    @Test
    public void theFreshTierNeedsCurrentAndFast() {
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_STALE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, false, false, true, true));
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_STALE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, false, true, false, true));
    }

    /**
     * <p>Past both windows there is nothing to answer with, floodfill or not, and
     * the reply is the nearest routers.
     */
    @Test
    public void nothingIsAnsweredPastBothWindows() {
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_NONE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, false, true, false, false));
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_NONE,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, true, true, false, false));
    }

    /**
     * <p>The fresh tier wins wherever both tiers would apply, so a caller
     * branching on the tier cannot answer with the stale RouterInfo for a lookup
     * the current one already covers.
     */
    @Test
    public void theFreshTierWinsOverTheStaleTier() {
        assertEquals(HandleDatabaseLookupMessageJob.ANSWER_FRESH,
                     HandleDatabaseLookupMessageJob.routerInfoAnswerTier(true, true, true, true, true));
    }
}
