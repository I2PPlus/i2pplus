package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.i2p.router.RouterContext;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.LogManager;

/**
 * <p>The per-cause counters for stores LeaseSet validation refused.
 *
 * <p>A refusal is counted against a stat whose name carries the cause, so the stat list
 * reads as a list of causes. That only works if the cause is part of the name and not a
 * value, and the first version of this counter got it backwards in a way the log could not
 * show: it registered the shared prefix as a stat of its own, so the live dump carried
 * {@code netDb.storeRefused_} with an empty cause and a count of zero beside the causes that
 * were actually happening. A cause-less row is worse than no row - it reads as the family
 * being measured when nothing in it is counted.
 *
 * <p>These cases run against a real {@link StatManager} rather than a facade, since the
 * registration and the read-back are the whole contract and a NetDb, a clock and a network
 * add nothing to them.
 *
 * @since 0.9.72+
 */
public class StoreRefusalStatTest {

    /** <p>The stat manager the cases write through and read back from. */
    private StatManager _stats;

    /** <p>Scratch config dir - only LogManager and the context mock need it. */
    private File _tmpDir;

    /**
     * <p>Runs the cases. Each builds its own manager, so a stat created by one case is not
     * visible to the next and a count cannot leak between them.
     */
    public StoreRefusalStatTest() {
        super();
    }

    /**
     * <p>Builds a context with a real {@code StatManager} and a real {@code LogManager} -
     * the registration and the read-back have to go the way production runs them, through
     * the same manager.
     */
    @Before
    public void setUp() {
        _tmpDir = new File(System.getProperty("java.io.tmpdir"),
                           "i2p-store-refused-" + System.nanoTime());
        assertTrue(_tmpDir.mkdirs());
        RouterContext ctx = mock(RouterContext.class);
        when(ctx.getConfigDir()).thenReturn(_tmpDir);
        when(ctx.getRouterDir()).thenReturn(_tmpDir);
        // LogManager reads the logger config path out of router.config; an unstubbed mock
        // returns null and new File(null) throws.
        when(ctx.getProperty(anyString(), anyString()))
                .thenReturn(new File(_tmpDir, "logger.config").getAbsolutePath());
        // Build the LogManager before stubbing: its constructor calls back into the
        // RouterContext mock, and doing that inside a thenReturn() argument leaves that
        // stubbing unfinished.
        LogManager logs = new LogManager(ctx);
        when(ctx.logManager()).thenReturn(logs);
        _stats = new StatManager(ctx);
        when(ctx.statManager()).thenReturn(_stats);
    }

    /** <p>Removes the scratch directory. */
    @After
    public void tearDown() {
        File[] children = _tmpDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        _tmpDir.delete();
    }

    /**
     * <p>A refusal creates a stat named for its cause and counts itself in it. A write to a
     * name nobody created is thrown away with only a DEBUG line, so a counter that reads as
     * working at the write site may be recording nothing at all.
     */
    @Test
    public void aRefusalCreatesAndCountsItsCauseStat() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "leaseset_expired");
        RateStat rs = _stats.getRate("netDb.storeRefused.leaseset_expired");
        assertNotNull(rs);
        assertEquals(1, rs.getLifetimeEventCount());
        assertEquals(1.0, rs.getLifetimeAverageValue(), 0.001);
    }

    /**
     * <p>The shared prefix is not itself a stat. This is the regression: registering it adds
     * a row named {@code netDb.storeRefused.} that no write site ever writes to, and it sits
     * in the dump and on the stats page looking like the family while counting nothing.
     */
    @Test
    public void thePrefixIsNeverAStatOfItsOwn() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "invalid_leaseset_signature");
        String prefix = KademliaNetworkDatabaseFacade.STAT_STORE_REFUSED_PREFIX;
        assertNull("the prefix registered as a cause-less counter", _stats.getRate(prefix));
        for (String name : _stats.getRateNames()) {
            if (name.startsWith(prefix)) {
                assertTrue("stat named for the prefix with no cause: " + name,
                           name.length() > prefix.length());
            }
        }
    }

    /**
     * <p>Two causes are two counters, each holding only its own refusals. A single counter
     * with the cause as its value would report one average over a mix, which is the number
     * that could not be read before this counter existed.
     */
    @Test
    public void eachCauseCountsSeparately() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "leaseset_expired");
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "key_mismatch");
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "leaseset_expired");
        assertEquals(2, _stats.getRate("netDb.storeRefused.leaseset_expired").getLifetimeEventCount());
        assertEquals(1, _stats.getRate("netDb.storeRefused.key_mismatch").getLifetimeEventCount());
    }

    /**
     * <p>A cause seen again reuses its stat instead of replacing it, or every refusal after
     * the first would restart the count and the row would never show more than one.
     */
    @Test
    public void aKnownCauseIsNotRecreated() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "clock_skew");
        RateStat first = _stats.getRate("netDb.storeRefused.clock_skew");
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "clock_skew");
        assertSame("the stat was replaced, dropping what it had counted",
                   first, _stats.getRate("netDb.storeRefused.clock_skew"));
        assertEquals(2, first.getLifetimeEventCount());
    }

    /**
     * <p>The description names the cause, since the stats page shows the description beside
     * the name and a reader comparing a graph with a log grep needs the same words in both.
     */
    @Test
    public void theDescriptionNamesTheCause() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "leaseset_expired");
        RateStat rs = _stats.getRate("netDb.storeRefused.leaseset_expired");
        assertTrue(rs.getDescription(), rs.getDescription().contains("leaseset_expired"));
        assertEquals("NetDb refusals belong beside the other NetDb counters",
                     "NetworkDatabase", rs.getGroupName());
    }

    /**
     * <p>The counter carries the same buckets as the rest of the NetDb stats, so a change
     * over an hour or ten minutes can be read off it rather than only a lifetime total.
     */
    @Test
    public void theCounterCarriesTheNetDbBuckets() {
        KademliaNetworkDatabaseFacade.addRefusedStat(_stats, "leaseset_expired");
        RateStat rs = _stats.getRate("netDb.storeRefused.leaseset_expired");
        for (long period : new long[] {RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES,
                                       RateConstants.ONE_HOUR }) {
            Rate rate = rs.getRate(period);
            assertNotNull("no " + period + "ms bucket", rate);
            assertEquals(1, rate.getCurrentEventCount());
        }
    }
}
