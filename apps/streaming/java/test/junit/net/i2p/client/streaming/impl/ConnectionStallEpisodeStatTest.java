package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>A stall episode is counted, so the rotations it asks for can be read.
 * <p>{@code stream.con.stallRotation} counts rotation decisions and is capped per
 * episode at {@link Connection#STALL_ROTATION_MAX}, so its total says nothing about
 * how many streams were involved: a live router logged 6,891 rotations in 38
 * minutes, which the cap puts at no more than 1,148 streams, while
 * {@code stream.con.stallDetected} reported 10 events. Those two numbers are not a
 * ratio of anything - {@code stallDetected} is the byte-level rule in
 * {@code Connection.evaluateFloor()}, which never sees a stream that is acknowledged
 * but not advancing, and the stall that drives the rotations is the second rule.
 * <p>These cases pin the counter that closes the gap: its name, the group it sits in
 * so the console and the graphs can find it, and that it is declared required, since
 * a plain {@code createRateStat()} is a no-op unless {@code stat.full} is set and
 * its default is false - the same trap that left the batching counters dark on a
 * stock router.
 *
 * @see Connection#STAT_NO_ACK_PROGRESS
 * @since 0.9.72+
 */
public class ConnectionStallEpisodeStatTest {

    /** <p>Runs the registration cases; it holds no state. */
    public ConnectionStallEpisodeStatTest() {}

    /**
     * <p>The family as the router registers it at startup, in a stat manager of the
     * test's own so the cases cannot depend on what another test registered.
     */
    private static StatManager registeredStats() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        StreamStats.register(stats);
        return stats;
    }

    /**
     * <p>The name is the one the stats page, the graphs and a saved URL search for.
     * <p>The write site and the registration read it from one constant, so a rename
     * cannot land on one side alone and recreate the unregistered-name fault.
     */
    @Test
    public void theNameIsTheDocumentedOne() {
        assertEquals("stream.con.noAckProgress", Connection.STAT_NO_ACK_PROGRESS);
    }

    /**
     * <p>It is declared required, so it exists on a stock router.
     * <p>{@code createRateStat()} registers nothing unless {@code stat.full} is on,
     * and its default is off, so a stat that is only declared plain is invisible in
     * exactly the situation this counter was added for - measuring a live router.
     */
    @Test
    public void theCounterIsDeclaredRequired() {
        RateStat rs = registeredStats().getRate(Connection.STAT_NO_ACK_PROGRESS);
        assertNotNull("not registered at all with stat.full off", rs);
    }

    /**
     * <p>It sits with the other streaming counters, and carries the unit token the
     * enumerating consumers read - a stat in the wrong group is a stat nobody looks
     * for, and a description without a unit is a value an exporter scales wrongly.
     */
    @Test
    public void theCounterSitsInTheStreamGroupWithItsUnit() {
        StatManager stats = registeredStats();
        RateStat rs = stats.getRate(Connection.STAT_NO_ACK_PROGRESS);
        assertNotNull(rs);
        assertEquals("must sit with the other stream counters",
                     "Stream", rs.getGroupName());
        assertNotNull("must carry the one-minute rate the console reads",
                      rs.getRate(RateConstants.ONE_MINUTE));
        assertTrue("description names no unit: " + rs.getDescription(),
                   StreamStatUnitDescriptionTest.namesUnit(rs.getDescription()));
    }

    /**
     * <p>The pair is registered together, since neither number means anything alone:
     * rotations without episodes cannot be divided, and episodes without rotations
     * cannot show whether the cadence is doing anything.
     */
    @Test
    public void theRotationCounterItDividesIsRegisteredToo() {
        StatManager stats = registeredStats();
        assertNotNull("the numerator is gone", stats.getRate("stream.con.stallRotation"));
        assertNotNull("the denominator is gone", stats.getRate(Connection.STAT_NO_ACK_PROGRESS));
    }
}
