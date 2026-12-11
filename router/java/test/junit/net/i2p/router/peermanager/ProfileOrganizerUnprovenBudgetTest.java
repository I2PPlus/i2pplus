package net.i2p.router.peermanager;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How many never-asked peers one selection may take from the not-failing pool.
 * <p>
 * That pool is where exploratory builds profile new peers, and an uncapped
 * first pass filled every slot of a multi-hop draw with them. Measured on a
 * live router: once the startup gate lifted, 96% of exploratory selections drew
 * from this pool, and those builds answered at 31% against 58% for the tiered
 * draws the client pools make - both middle hops of a 3-hop tunnel were peers
 * we had never asked to build, so one build paid two unknowns' failure rate.
 *
 * @since 0.9.72+
 */
public class ProfileOrganizerUnprovenBudgetTest {

    /** <p>Runs the budget decisions; the class holds no state. */
    public ProfileOrganizerUnprovenBudgetTest() {
    }

    /** <p>A never-asked peer takes a slot for as long as the budget lasts. */
    @Test
    public void unprovenPeerTakesSlotWhileBudgetLasts() {
        assertTrue(ProfileOrganizer.takesUnprovenSlot(true, 0, 1));
        assertTrue(ProfileOrganizer.takesUnprovenSlot(true, 0, 3));
        assertTrue(ProfileOrganizer.takesUnprovenSlot(true, 2, 3));
    }

    /**
     * <p>A peer we have asked to build before is not what the first pass is for;
     * it is picked in the second pass, alongside everything else selectable.
     */
    @Test
    public void profiledPeerIsLeftForTheSecondPass() {
        assertFalse(ProfileOrganizer.takesUnprovenSlot(false, 0, 3));
        assertFalse(ProfileOrganizer.takesUnprovenSlot(false, 1, 3));
    }

    /** <p>Once the budget is spent, the remaining slots go to known peers. */
    @Test
    public void spentBudgetStopsTheUnprovenPass() {
        assertFalse(ProfileOrganizer.takesUnprovenSlot(true, 1, 1));
        assertFalse(ProfileOrganizer.takesUnprovenSlot(true, 2, 1));
    }

    /** <p>A zero budget - the hop next to us - takes no unknown peer at all. */
    @Test
    public void zeroBudgetTakesNoUnknowns() {
        assertFalse(ProfileOrganizer.takesUnprovenSlot(true, 0, 0));
        assertFalse(ProfileOrganizer.takesUnprovenSlot(false, 0, 0));
    }

    /**
     * <p>A budget as large as the draw is the old uncapped behaviour, kept for an
     * operator who wants every middle hop to be a new peer.
     */
    @Test
    public void fullBudgetFillsTheWholeDrawWithUnknowns() {
        assertTrue(ProfileOrganizer.takesUnprovenSlot(true, 0, 2));
        assertTrue(ProfileOrganizer.takesUnprovenSlot(true, 1, 2));
        assertFalse(ProfileOrganizer.takesUnprovenSlot(true, 2, 2));
    }
}
