package net.i2p.sam.client;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>A SAM connection's statistics go away with the connection.
 *
 * <p>{@code SAMStreamSend} and {@code SAMStreamSink} each create three statistics
 * named after the connection id - bytes moved, when it started, how long it
 * lived - and nothing removed them. The id is unique per connection, so a client
 * process that talks to many peers accumulates three statistics for every peer it
 * ever had, held for the life of the process and listed on the stats page the
 * whole time.
 *
 * @since 0.9.72+
 */
public class SAMConnectionStatsRemovalTest {

    /**
     * <p>Builds a fixture with no state of its own - JUnit creates one instance
     * per test method, and the stat manager each test uses is built in
     * {@link #setUp()}.
     */
    public SAMConnectionStatsRemovalTest() {
    }

    /** <p>Context for the stat manager, which needs one to build its log.</p> */
    private I2PAppContext _ctx;

    /** <p>A stat manager of its own, so the test does not touch the global one.</p> */
    private StatManager _sm;

    /**
     * <p>Builds a stat manager that is not the context's, so the names created
     * here cannot collide with another test's.
     */
    @Before
    public void setUp() {
        _ctx = I2PAppContext.getGlobalContext();
        _sm = new StatManager(_ctx);
    }

    /** <p>Stops the stat manager's sample delivery thread.</p> */
    @After
    public void tearDown() {
        _sm.shutdown();
    }

    /**
     * <p>Creates the three send statistics under the names
     * {@code SAMStreamSend.openConnection()} uses.
     *
     * @param connectionId the connection the names carry
     */
    private void createSendStats(String connectionId) {
        _sm.createRateStat("send." + connectionId + ".totalSent", "Data size sent",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
        _sm.createRateStat("send." + connectionId + ".started", "When we start",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
        _sm.createRateStat("send." + connectionId + ".lifetime", "How long we talk to a peer",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
    }

    /**
     * <p>Creates the three sink statistics under the names
     * {@code SAMStreamSink} uses.
     *
     * @param connectionId the connection the names carry
     */
    private void createSinkStats(String connectionId) {
        _sm.createRateStat("sink." + connectionId + ".totalReceived", "Data size received",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
        _sm.createRateStat("sink." + connectionId + ".started", "When we start",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
        _sm.createRateStat("sink." + connectionId + ".lifetime", "How long we talk to a peer",
                           "swarm", new long[] {RateConstants.ONE_MINUTE});
    }

    /** <p>All three send statistics are gone once the connection closes.</p> */
    @Test
    public void closingASendRemovesItsStatistics() {
        createSendStats("peer-a");
        assertNotNull(_sm.getRate("send.peer-a.totalSent"));
        assertNotNull(_sm.getRate("send.peer-a.started"));
        assertNotNull(_sm.getRate("send.peer-a.lifetime"));
        SAMStreamSend.removeSendStats(_sm, "peer-a");
        assertNull(_sm.getRate("send.peer-a.totalSent"));
        assertNull(_sm.getRate("send.peer-a.started"));
        assertNull(_sm.getRate("send.peer-a.lifetime"));
    }

    /** <p>All three sink statistics are gone once the connection closes.</p> */
    @Test
    public void closingASinkRemovesItsStatistics() {
        createSinkStats("peer-b");
        assertNotNull(_sm.getRate("sink.peer-b.totalReceived"));
        assertNotNull(_sm.getRate("sink.peer-b.started"));
        assertNotNull(_sm.getRate("sink.peer-b.lifetime"));
        SAMStreamSink.removeSinkStats(_sm, "peer-b");
        assertNull(_sm.getRate("sink.peer-b.totalReceived"));
        assertNull(_sm.getRate("sink.peer-b.started"));
        assertNull(_sm.getRate("sink.peer-b.lifetime"));
    }

    /**
     * <p>The names carry the connection id, so dropping one connection's
     * statistics leaves another connection's in place - the removal is by name,
     * not by group.
     */
    @Test
    public void anotherConnectionsStatisticsStay() {
        createSendStats("peer-a");
        createSendStats("peer-b");
        SAMStreamSend.removeSendStats(_sm, "peer-a");
        assertNotNull(_sm.getRate("send.peer-b.totalSent"));
        assertNotNull(_sm.getRate("send.peer-b.lifetime"));
    }

    /**
     * <p>A name that was never created is not an error: a connection that failed
     * before it opened never created its statistics, and closing it still runs
     * the removal.
     */
    @Test
    public void removingAbsentStatisticsIsNotAnError() {
        SAMStreamSend.removeSendStats(_sm, "never-opened");
        SAMStreamSink.removeSinkStats(_sm, "never-opened");
        assertNull(_sm.getRate("send.never-opened.lifetime"));
    }
}
