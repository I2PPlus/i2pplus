package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.SortedSet;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.networkdb.HandleDatabaseLookupMessageJob;

/**
 * <p>The counters that carry the lookup reply rate once the per-reply record moves
 * to debug.
 *
 * <p>The router logged 728 AEAD and 31 AES reply records at info in the four ring
 * files covering 87 seconds, a second line for a lookup the accepted-lookup line
 * already reports. Moving that record to debug leaves the stats page holding the
 * rate instead, and a counter that was never registered is a missing row rather
 * than a zero one - the same failure the removed {@code netDb.lookupsMatched*}
 * counters left behind.
 *
 * <p>{@link RouterTestHelper#newContext()} is a router context with
 * {@code stat.full} unset, the default install, where {@code ignoreStat()} is true
 * and only {@code createRequiredRateStat()} puts a name in the table.
 *
 * @since 0.9.72+
 */
public class LookupReplyCounterTest {

    /**
     * <p>Runs the cases. The registration helper is static and takes the stat
     * manager directly, so no lookup, tunnel or job is needed.
     */
    public LookupReplyCounterTest() {
    }

    /** <p>Router context with {@code stat.full} unset, the default-install state. */
    private RouterContext _ctx;

    /** <p>Builds an isolated context. */
    @Before
    public void setUp() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
        FloodfillDatabaseLookupMessageHandler.registerLookupStats(_ctx.statManager());
    }

    /** <p>The premise of the rest of the class: optional stats are skipped here. */
    @Test
    public void contextSkipsOptionalStats() {
        assertTrue("a plain registration would be skipped in this context",
                   _ctx.statManager().ignoreStat(HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED));
    }

    /**
     * <p>The counter the lookup job writes is registered as a required one, so it is
     * in the table on a default install and the rate survives the record moving to
     * debug.
     */
    @Test
    public void theReplyCounterIsRegistered() {
        String name = HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED;
        assertNotNull(name + " must be registered with stat.full off", _ctx.statManager().getRate(name));
    }

    /**
     * <p>A write to the registered counter is counted, so the number on the stats
     * page is the number of replies we encrypted.
     */
    @Test
    public void theReplyCounterHoldsTheWrite() {
        String name = HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED;
        _ctx.statManager().addRateData(name, 1);
        _ctx.statManager().addRateData(name, 1);
        assertEquals(2, _ctx.statManager().getRate(name).getLifetimeEventCount());
    }

    /**
     * <p>The counter says what it counts, because the stats page shows the
     * description and a reader has no source open.
     */
    @Test
    public void theReplyCounterCarriesADescription() {
        String name = HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED;
        String desc = _ctx.statManager().getRate(name).getDescription();
        assertTrue(desc, desc.length() > 30);
        assertTrue(desc, desc.toLowerCase().contains("repl"));
        assertTrue(desc, desc.toLowerCase().contains("encrypt"));
    }

    /**
     * <p>The counters the health page and the graphs read are all required, so none
     * of them disappears on a default install.
     */
    @Test
    public void theLookupCountersAreRequired() {
        String[] required = {"netDb.lookupsHandled", "netDb.lookupsMatched", "netDb.lookupsMatchedLeaseSet",
                             HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED};
        for (String name : required)
            assertNotNull(name + " must be registered with stat.full off", _ctx.statManager().getRate(name));
    }

    /**
     * <p>The counters that are not required stay out of the table here, so the
     * required set stays small enough to be worth reading on the stats page.
     */
    @Test
    public void theOptionalLookupCountersStayUnregistered() {
        String[] optional = {"netDb.lookupsReceived", "netDb.lookupsDropped",
                             "netDb.lookupsMatchedReceivedPublished"};
        for (String name : optional)
            assertNull(name + " is optional and must be skipped with stat.full off",
                       _ctx.statManager().getRate(name));
    }

    /**
     * <p>The counter is grouped with the other lookup counters, which is what puts it
     * on the NetworkDatabase section of the stats page rather than in an ungrouped
     * tail.
     */
    @Test
    public void theReplyCounterIsGroupedWithTheLookups() {
        String name = HandleDatabaseLookupMessageJob.STAT_REPLIES_ENCRYPTED;
        assertEquals("NetworkDatabase", _ctx.statManager().getRate(name).getGroupName());
        SortedSet<String> names = _ctx.statManager().getStatsByGroup().get("NetworkDatabase");
        assertNotNull("the NetworkDatabase group is missing from the stats page", names);
        assertTrue("NetworkDatabase", names.contains(name));
    }
}
