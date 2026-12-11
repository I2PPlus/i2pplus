package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import net.i2p.I2PAppContext;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>The two stats that report a connect the router could not route for want of a
 * LeaseSet must be registered, not just written.
 *
 * <p>{@link StatManager#addRateData(String, long)} looks the name up in the stat
 * table and drops the sample when the name was never created. An undeclared stat
 * therefore records nothing at all: it is absent from the stats page and from
 * every rate query, indistinguishable from a condition that never happened. The
 * control below pins that failure mode, because it is how a counter can be
 * written on every event and still answer no question.
 *
 * <p>The live case: 154 of 267 failed connects in one 62-minute window were
 * status 21 repeating, and the counters meant to show that after the fix are
 * {@code stream.con.noLeaseSetStatus} and {@code stream.con.noLeaseSetAbandoned}.
 *
 * @since 0.9.72+
 */
public class NoLeaseSetStatRegistrationTest {

    /** <p>Refused sends. */
    private static final String STATUS = "stream.con.noLeaseSetStatus";

    /** <p>Connects ended after the router said so twice. */
    private static final String ABANDONED = "stream.con.noLeaseSetAbandoned";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the class carries no per-test state.
     *
     * @since 0.9.72+
     */
    public NoLeaseSetStatRegistrationTest() {}

    /**
     * <p>Both names are registered, with a rate at each period the stats page and
     * the Tuner sample. A stat registered without a period reads null at that
     * period, which looks the same as never having been written.
     */
    @Test
    public void bothNamesAreRegisteredAtEveryPeriod() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionManager.registerNoLeaseSetStats(sm);
        long[] periods = {60 * 1000L, 10 * 60 * 1000L, 60 * 60 * 1000L};
        for (String name : new String[] {STATUS, ABANDONED}) {
            RateStat rs = sm.getRate(name);
            assertNotNull("stat must be registered: " + name, rs);
            for (long period : periods) {
                Rate rate = rs.getRate(period);
                assertNotNull(name + " must carry the " + period + "ms period", rate);
            }
        }
        assertNull("an unrelated name must not be registered by this call",
                   sm.getRate("stream.con.notAStat"));
    }

    /**
     * <p>Why registration matters: a sample against an unregistered name is dropped,
     * so the rate stays empty, while the same sample against a registered name is
     * counted. Without this control the test above would only prove that a name
     * exists, not that the writes reach it.
     */
    @Test
    public void anUnregisteredNameDropsTheSample() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        String missing = "stream.con.noLeaseSetUnregistered";
        sm.addRateData(missing, 1);
        assertNull("an undeclared write must not create the stat", sm.getRate(missing));
        ConnectionManager.registerNoLeaseSetStats(sm);
        sm.addRateData(STATUS, 1);
        RateStat rs = sm.getRate(STATUS);
        assertNotNull(rs);
        assertEquals("the registered stat must count the sample", 1,
                     rs.getRate(60 * 1000L).getCurrentEventCount());
    }
}
