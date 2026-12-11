package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests when the concurrent-query cap is what holds an iterative search back.
 * <p>A search stops asking peers for two different reasons - every slot is busy,
 * or there is nobody left to ask - and only the first says the cap is too small.
 * Counting both sizes the cap from searches it never constrained.
 *
 * @since 0.9.72+
 */
public class SearchFanoutCapTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public SearchFanoutCapTest() {
    }

    /** <p>Queries filling the cap, with peers still queued: the cap is the constraint. */
    @Test
    public void capReachedWithPeersWaitingIsBinding() {
        assertTrue(IterativeSearchJob.fanoutCapped(16, 16, 3));
        assertTrue(IterativeSearchJob.fanoutCapped(64, 64, 1));
    }

    /**
     * <p>A search that has run out of candidates is held by its candidate list.
     * Raising the cap for it would change nothing.
     */
    @Test
    public void noPeersWaitingIsNotTheCap() {
        assertFalse(IterativeSearchJob.fanoutCapped(16, 16, 0));
        assertFalse(IterativeSearchJob.fanoutCapped(16, 16, -1));
    }

    /** <p>Room left under the cap is room the search is not using. */
    @Test
    public void roomUnderTheCapIsNotBinding() {
        assertFalse(IterativeSearchJob.fanoutCapped(15, 16, 4));
        assertFalse(IterativeSearchJob.fanoutCapped(0, 16, 4));
    }

    /**
     * <p>A cap lowered under the queries already out still holds the search - the
     * Tuner can lower it while a search is running.
     */
    @Test
    public void aCapLoweredMidSearchStillBinds() {
        assertTrue(IterativeSearchJob.fanoutCapped(20, 16, 2));
    }
}
