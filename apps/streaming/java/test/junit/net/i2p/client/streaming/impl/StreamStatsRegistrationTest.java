package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.SortedSet;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;

/**
 * <p>The whole streaming family exists before a single stream is opened.
 *
 * <p>Each streaming class registers its own stats when it is built, and the first
 * connection manager of a router run is built after every client app has been
 * loaded. A consumer that enumerates the stat manager once, rather than per read,
 * therefore never sees the family: measured on 2026-12-17 the Prometheus exporter
 * published 1,260 metric families and not one {@code stream.*} name among them,
 * while {@code streaming.duplicateCloseSent} - the one streaming stat the router
 * registers itself - was there.
 *
 * <p>{@link StreamStats} is the single call the router makes during startup. These
 * cases pin that it reaches every publisher, that what it registers is what an
 * enumerating consumer reads back, and that the streaming classes calling it again
 * later cannot restate a definition already in place.
 *
 * @since 0.9.72+
 */
public class StreamStatsRegistrationTest {

    /** <p>Runs the registration cases; it holds no state. */
    public StreamStatsRegistrationTest() {}

    /**
     * <p>One name from each class that registers stats. This is the list
     * {@link StreamStats} has to keep current: a publisher it stops naming drops
     * out of the router's early registration, and out of every consumer that
     * enumerates before the module starts.
     */
    private static final String[] FROM_EACH_PUBLISHER = {
        "stream.con.lifetimeRTT",
        "stream.ack.dup.sent",
        "stream.receiveBacklogged",
        "stream.packetReceiveFailure",
    };

    /**
     * <p>The names the backlog cannot be measured without - the resend volume of a
     * stream, the damping behind a stall mark, and the hold count the report ladder
     * stopped writing as one row per stall.
     */
    private static final String[] MEASURED_BY_THE_BACKLOG = {
        "stream.con.lifetimeDupBytesSent",
        "stream.con.stallHoldMarkSuppressed",
        "stream.con.stallHeld",
    };

    /**
     * <p>Both halves of the retransmission split the Tuner's loss input is now
     * built from. The data-phase pair is the pair it prefers, and the small-stream
     * pair is the population that gate excludes - a split is only checkable if both
     * halves are published, and a stat recorded without being registered is
     * invisible to every consumer that enumerates the stat manager.
     */
    private static final String[] LOSS_PAIR_POPULATIONS = {
        "stream.con.dataSendMessageSize",
        "stream.con.dataSendDuplicateSize",
        "stream.con.smallDuplicateSize",
    };

    /**
     * <p>The byte view of a stream's window: the largest window it held, the
     * message size it held it at, and the product. Every window figure in streaming
     * counts messages while the network carries bytes, so a ceiling can only be
     * compared with a bandwidth through these. They are read at the five-minute
     * period, which is the window the Tuner reads - a stat registered without that
     * period returns NaN to it and the decision silently falls back to a default.
     */
    private static final String[] WINDOW_BYTE_VIEW = {
        "stream.con.lifetimePeakWindowMsgs",
        "stream.con.lifetimeMaxMessageSize",
        "stream.con.lifetimeBytesInFlight",
    };

    /**
     * <p>A stat manager holding the family as the single call leaves it. Not a
     * router context, so the plain {@code createRateStat()} declarations are
     * honoured as they are on a client; a router without {@code stat.full} leaves
     * those out, as it always has.
     *
     * @return a manager with the streaming family registered, never null
     */
    private static StatManager registeredStats() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        StreamStats.register(stats);
        return stats;
    }

    /**
     * <p>The single call reaches every publisher class.
     */
    @Test
    public void everyPublisherIsCoveredByTheSingleCall() {
        StatManager stats = registeredStats();
        for (String name : FROM_EACH_PUBLISHER)
            assertNotNull(name + " is not registered by StreamStats.register()",
                          stats.getRate(name));
    }

    /**
     * <p>The names the backlog needs are registered, and carry the one-minute
     * period the console and the exporter read.
     */
    @Test
    public void theBacklogNamesAreRegistered() {
        StatManager stats = registeredStats();
        for (String name : MEASURED_BY_THE_BACKLOG) {
            assertNotNull(name, stats.getRate(name));
            assertNotNull(name + " must carry the one-minute rate",
                          stats.getRate(name).getRate(RateConstants.ONE_MINUTE));
        }
    }

    /**
     * <p>The two halves of the retransmission split are published, with the
     * one-minute period the Tuner's 60-second event counts read.
     */
    @Test
    public void bothHalvesOfTheLossSplitAreRegistered() {
        StatManager stats = registeredStats();
        for (String name : LOSS_PAIR_POPULATIONS) {
            assertNotNull(name, stats.getRate(name));
            assertNotNull(name + " must carry the one-minute rate",
                          stats.getRate(name).getRate(RateConstants.ONE_MINUTE));
        }
    }

    /**
     * <p>The byte view of a stream's window is registered and readable at the
     * five-minute period. The Tuner reads that period and nothing else; a stat it
     * cannot read there returns NaN and the decision falls back without saying so,
     * which is how a published-but-unreadable stat looks identical to a signal that
     * is simply absent.
     */
    @Test
    public void theWindowByteViewIsReadableAtTheTunerPeriod() {
        StatManager stats = registeredStats();
        for (String name : WINDOW_BYTE_VIEW) {
            assertNotNull(name + " is not registered by StreamStats.register()",
                          stats.getRate(name));
            assertNotNull(name + " must carry the five-minute rate the Tuner reads",
                          stats.getRate(name).getRate(RateConstants.FIVE_MINUTES));
        }
    }

    /**
     * <p>The family is visible in the group map - the view an enumerating consumer
     * reads once and never again. This is the exact call the Prometheus exporter
     * makes, so a name missing here is a name it can never export.
     */
    @Test
    public void theFamilyIsVisibleInTheGroupMap() {
        Map<String, SortedSet<String>> groups = registeredStats().getStatsByGroup();
        SortedSet<String> stream = groups.get("Stream");
        assertNotNull("no Stream group at all", stream);
        for (String name : FROM_EACH_PUBLISHER)
            assertTrue(name + " is missing from the Stream group", stream.contains(name));
        // A floor, not an exact count: the four publishers register 68 names
        // between them, and losing ConnectionManager's block alone costs 55 of
        // them. A dropped small class is caught by FROM_EACH_PUBLISHER above.
        assertTrue("only " + stream.size() + " stream names registered", stream.size() >= 60);
    }

    /**
     * <p>Registering twice changes nothing. The streaming classes still register
     * their own stats when they are built, after the router has already done it,
     * and a second definition that won would replace the periods the tuner reads.
     */
    @Test
    public void registeringTwiceKeepsTheFirstDefinition() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        StreamStats.register(stats);
        int first = stats.getStatsByGroup().get("Stream").size();
        long[] periods = stats.getRate("stream.con.lifetimeRTT").getPeriods();
        StreamStats.register(stats);
        assertEquals("a second pass added names", first,
                     stats.getStatsByGroup().get("Stream").size());
        assertEquals("a second pass replaced the periods", periods.length,
                     stats.getRate("stream.con.lifetimeRTT").getPeriods().length);
    }
}
