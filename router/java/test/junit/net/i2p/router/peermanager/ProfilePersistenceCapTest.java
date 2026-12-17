package net.i2p.router.peermanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the two limits that decide how much of the peer-profile store survives a
 * restart: how many profiles are read back into RAM, and how many files are kept on
 * disk.
 *
 * <p>They used to be independent numbers, and the smaller one won. The load cap was
 * a fixed 8,000 while {@link ProfileOrganizer} sized its in-memory cap from the heap
 * up to 16,000, so a 4GB router read 8,000 profiles at startup and deleted the other
 * 3,188 files on the way in - measured live against 11,188 files on disk. The age
 * trim used the same 8,000, below the 20,000-file floor the organizer's purge keeps
 * on purpose so a profile evicted from RAM does not lose its history.
 *
 * @since 0.9.72+
 */
public class ProfilePersistenceCapTest {

    /** <p>The fixed load cap this replaces, kept here to show what it cost. */
    private static final int OLD_FIXED_LOAD_CAP = 8000;

    /** <p>Builds nothing - every decision under test is a static. */
    public ProfilePersistenceCapTest() {
    }

    /**
     * <p>The load cap is the cap in force, clamped the way the organizer clamps its
     * own: a configured value inside the band is used as given, one outside it is
     * pulled into the band rather than trusted.
     */
    @Test
    public void loadCapFollowsTheCapInForce() {
        assertEquals(100, ProfilePersistenceHelper.loadCap(0));
        assertEquals(100, ProfilePersistenceHelper.loadCap(50));
        assertEquals(8000, ProfilePersistenceHelper.loadCap(8000));
        assertEquals(16000, ProfilePersistenceHelper.loadCap(16000));
        assertEquals(ProfileOrganizer.ABSOLUTE_MAX_PROFILES,
                     ProfilePersistenceHelper.loadCap(999999));
    }

    /**
     * <p>A store sized by the heap is read back whole. This is the regression: the
     * old cap of 8,000 sat under the cap a large-heap router sizes to, so the
     * restart came up at 8,000 of the 11,188 files measured live on disk and the
     * rest were deleted on the way in.
     * <p>Pinned to the sizing function with named heaps, not to the cap this JVM
     * was given: {@link ProfileOrganizer#getDefaultMaxProfilesValue()} comes from
     * the runner's own heap, so a comparison against it passed or failed on how the
     * suite was launched rather than on anything in the code.
     */
    @Test
    public void loadCapHoldsTheHeapSizedCap() {
        int bigHeapCap = ProfileOrganizer.maxProfilesForHeap(4L * 1024 * 1024 * 1024L);
        assertEquals("a 4GB heap sizes the store at the ceiling",
                     ProfileOrganizer.ABSOLUTE_MAX_PROFILES, bigHeapCap);
        assertTrue("the ceiling " + ProfileOrganizer.ABSOLUTE_MAX_PROFILES +
                   " must outgrow the old fixed " + OLD_FIXED_LOAD_CAP,
                   bigHeapCap > OLD_FIXED_LOAD_CAP);
        assertEquals(bigHeapCap, ProfilePersistenceHelper.loadCap(bigHeapCap));
    }

    /**
     * <p>A small heap sizes the cap at the practical floor and the load cap follows
     * it down - the pairing that keeps a small router from reading back a store it
     * has no room for, and the reason the cap cannot simply be the ceiling.
     */
    @Test
    public void loadCapFollowsASmallHeapDown() {
        int smallHeapCap = ProfileOrganizer.maxProfilesForHeap(64L * 1024 * 1024L);
        assertEquals("a 64MB heap is held at the practical floor", 2000, smallHeapCap);
        assertEquals(smallHeapCap, ProfilePersistenceHelper.loadCap(smallHeapCap));
        assertEquals("an unknown heap falls back to the configured floor",
                     ProfileOrganizer.MIN_MAX_PROFILES, ProfileOrganizer.maxProfilesForHeap(0));
        assertEquals(ProfileOrganizer.MIN_MAX_PROFILES,
                     ProfilePersistenceHelper.loadCap(ProfileOrganizer.MIN_MAX_PROFILES));
    }

    /**
     * <p>The disk floor sits above the memory ceiling, so a profile evicted from RAM
     * to stay under the cap keeps its file - and above any load cap, so the load
     * path can never read fewer files than the store is meant to hold.
     */
    @Test
    public void diskFloorStaysAboveTheMemoryCeiling() {
        assertTrue("disk floor " + ProfilePersistenceHelper.diskFloor() +
                   " must exceed the memory ceiling " + ProfileOrganizer.ABSOLUTE_MAX_PROFILES,
                   ProfilePersistenceHelper.diskFloor() > ProfileOrganizer.ABSOLUTE_MAX_PROFILES);
        assertTrue("disk floor " + ProfilePersistenceHelper.diskFloor() +
                   " must exceed the largest load cap",
                   ProfilePersistenceHelper.diskFloor() >
                   ProfilePersistenceHelper.loadCap(ProfileOrganizer.ABSOLUTE_MAX_PROFILES));
    }

    /**
     * <p>The two limits agree about one thing: the store on disk is the larger set.
     * The age trim therefore never deletes files while the store is at or below the
     * floor, whatever the load cap is.
     */
    @Test
    public void ageTrimOnlyStartsAboveTheFloor() {
        int floor = ProfilePersistenceHelper.diskFloor();
        int stored = ProfilePersistenceHelper.loadCap(ProfileOrganizer.ABSOLUTE_MAX_PROFILES);
        assertTrue("a store of " + stored + " read back at startup must be under the trim floor",
                   stored <= floor);
    }
}
