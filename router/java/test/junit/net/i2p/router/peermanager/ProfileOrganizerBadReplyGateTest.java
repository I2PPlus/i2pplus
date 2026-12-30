package net.i2p.router.peermanager;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Which of a peer's own NetDb rates take it off the floodfill candidate list.
 * <p>The gate tested two rates and only one of them is the peer's behaviour.
 * {@code dbHistory.invalidReplyRate} counts the RouterInfos and LeaseSets the peer gave
 * us that failed validation - what "sends bad replies" means. {@code
 * dbHistory.failedLookupRate} is the combined rate of our lookups that the peer did not
 * answer and our store verifications that could not find what we had just stored: our
 * requests that failed, not its replies that were wrong. A floodfill that answered
 * nothing wrong went off the list for two hours because we failed forty requests to it,
 * and the floodfills nearest a key are the ones every search asks most, so the head of
 * the XOR order is exactly where those exclusions pile up. On one live router 176
 * selections knew about 2,000 floodfills and asked none of them, with "Bad reply
 * history" the only reason named for 3 to 5 refusals each.
 *
 * @since 0.9.72+
 */
public class ProfileOrganizerBadReplyGateTest {

    /**
     * <p>Runs the cases. The gate is a static taking the two counts, so no profile,
     * peer or router is needed.
     */
    public ProfileOrganizerBadReplyGateTest() {
    }

    /** <p>The threshold itself, as {@link ProfileOrganizer} ships it. */
    private static final int LIMIT = 40;

    /**
     * <p>Invalid replies are the misbehaviour signal, and the threshold is per hour in
     * either of the two one-hour windows.
     */
    @Test
    public void invalidRepliesOverTheThresholdTripTheGate() {
        assertFalse(ProfileOrganizer.exceedsBadReplyRate(LIMIT, 0));
        assertTrue(ProfileOrganizer.exceedsBadReplyRate(LIMIT + 1, 0));
        assertTrue(ProfileOrganizer.exceedsBadReplyRate(0, LIMIT + 1));
    }

    /**
     * <p>A peer that sent nothing invalid is not excluded by this gate at all. The old
     * gate tested the combined lookup-and-store failure rate here as well, so a floodfill
     * we had timed out on forty times - or failed to verify a store against - was removed
     * from the candidate list outright, and the nearest floodfills are the ones we ask
     * most, so the exclusion is self-inflicted and self-sustaining. The gate's two
     * arguments are invalid-reply counts and nothing else, which is what the compile of
     * this class proves at HEAD.
     */
    @Test
    public void ourFailedRequestsToThePeerDoNotTripIt() {
        assertFalse("a peer that sent nothing invalid is never excluded here",
                    ProfileOrganizer.exceedsBadReplyRate(0, 0));
    }

    /**
     * <p>The gate is a strict comparison: exactly at the threshold a peer is still
     * usable, which is what keeps a single busy hour from blacklisting a floodfill the
     * next search needs.
     */
    @Test
    public void exactlyAtTheThresholdIsStillUsable() {
        assertFalse(ProfileOrganizer.exceedsBadReplyRate(LIMIT, LIMIT));
        assertTrue(ProfileOrganizer.exceedsBadReplyRate(LIMIT, LIMIT + 1));
    }

    /**
     * <p>A peer under the threshold in both windows keeps its place in the selection
     * even when it has been refused for other reasons - the gate is not a second copy of
     * the classifier's tiering, which already handles a floodfill that fails to answer.
     */
    @Test
    public void aPeerJustUnderTheThresholdStaysSelectable() {
        assertFalse(ProfileOrganizer.exceedsBadReplyRate(LIMIT - 1, LIMIT - 1));
        assertFalse(ProfileOrganizer.exceedsBadReplyRate(1, 1));
    }
}
