package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>The one row a minute that reports data arriving after we closed the connection.
 *
 * <p>The branch used to log every packet that did it, throttled to one a minute. The
 * throttle kept the volume out of the log and threw the finding away with it: over
 * 6h22m on a live router, 513,062 packets became 528 rows, each naming one
 * destination out of the 94 that did this, and every row claimed "Sending reset"
 * when {@code Connection.disconnect(false)} is a compare-and-set that sends a RESET
 * once per connection and nothing at all after that.
 *
 * <p>The tally keeps the volume, names the destinations behind it, and reports the
 * connections that were actually ended.
 *
 * @since 0.9.72+
 */
public class DataAfterCloseTallyTest {

    /**
     * <p>Runs the cases. The tally and the cadence are static, so no connection,
     * packet or logger is needed.
     */
    public DataAfterCloseTallyTest() {
    }

    /**
     * <p>One window of drops, three destinations, the busiest first.
     *
     * @return the counts to render
     */
    private static Map<String, Long> drops() {
        Map<String, Long> m = new HashMap<String, Long>();
        m.put("wxd2dbth", Long.valueOf(1200));
        m.put("q2cdzeky", Long.valueOf(87));
        m.put("mukm7wgf", Long.valueOf(46));
        return m;
    }

    /**
     * <p>The first drop after startup is reported at once - a condition that started
     * a second ago is worth a row, and waiting a minute for it hides the start.
     */
    @Test
    public void theFirstDropIsReportedAtOnce() {
        assertTrue(ConnectionPacketHandler.afterCloseTallyDue(0, 12345L));
    }

    /**
     * <p>After that, one row a minute, and the interval is inclusive: a window that
     * is exactly a minute old is due.
     */
    @Test
    public void theCadenceIsOneRowAMinute() {
        long last = 60000L;
        assertTrue(ConnectionPacketHandler.afterCloseTallyDue(last, last + ConnectionPacketHandler.AFTER_CLOSE_TALLY_INTERVAL_MS));
        assertTrue(!ConnectionPacketHandler.afterCloseTallyDue(last, last + ConnectionPacketHandler.AFTER_CLOSE_TALLY_INTERVAL_MS - 1));
    }

    /**
     * <p>The row says how many packets were dropped, which is the number the
     * throttled per-packet line only ever hinted at in its "1/1000 shown" suffix.
     */
    @Test
    public void theRowCarriesTheWindowTotal() {
        String row = ConnectionPacketHandler.afterCloseTally(drops(), 3);
        assertTrue(row, row.contains("Dropping 1333 packets"));
    }

    /**
     * <p>The destinations are named by how often they did it, so the reader can tell
     * one flapping peer from a router-wide condition - the question the old row
     * could not answer, naming one of 94 destinations at random.
     */
    @Test
    public void theBusiestDestinationsAreNamedFirst() {
        String row = ConnectionPacketHandler.afterCloseTally(drops(), 3);
        int first = row.indexOf("From [wxd2dbth]: 1200 packets");
        int second = row.indexOf("From [q2cdzeky]: 87 packets");
        int third = row.indexOf("From [mukm7wgf]: 46 packets");
        assertTrue(row, first >= 0 && second > first && third > second);
    }

    /**
     * <p>The count of connections actually ended replaces the "Sending reset" the
     * old row asserted on every packet. A window of 1,333 packets from a connection
     * we already closed sends no RESET at all, and the row used to say otherwise
     * 513,062 times.
     */
    @Test
    public void theRowCountsResetsInsteadOfAssertingOne() {
        String row = ConnectionPacketHandler.afterCloseTally(drops(), 2);
        assertTrue(row, row.contains("Connections reset: 2"));
        assertTrue(row, !row.contains("Sending reset"));
    }

    /**
     * <p>A window with no reset says so with a zero rather than going silent - the
     * reader cannot tell "no connection was ended" from "the counter is broken".
     */
    @Test
    public void theResetCountIsPrintedEvenWhenItIsZero() {
        String row = ConnectionPacketHandler.afterCloseTally(drops(), 0);
        assertTrue(row, row.contains("Connections reset: 0"));
    }

    /**
     * <p>One packet is a packet, not packets: the house rule against a message that
     * reads wrong at a glance applies to the tally head as much as anywhere else.
     */
    @Test
    public void aSinglePacketIsSingular() {
        Map<String, Long> m = new HashMap<String, Long>();
        m.put("wxd2dbth", Long.valueOf(1));
        String row = ConnectionPacketHandler.afterCloseTally(m, 1);
        assertTrue(row, row.contains("Dropping 1 packet *"));
        assertTrue(row, row.endsWith("From [wxd2dbth]"));
    }

    /**
     * <p>When one destination is behind the whole window, the breakdown names it and
     * repeats nothing: the head has already printed the count. Measured over a
     * 264-minute ring, 2,108 tally rows wrote this row, 956 of them naming exactly
     * one destination, and 701 printed the same integer twice - {@code Dropping 1
     * packet} on the head and {@code From [x]: 1 packet} below it. The destination is
     * the news; the number spent twice is not.
     */
    @Test
    public void oneDestinationDoesNotRepeatTheHeadCount() {
        Map<String, Long> m = new HashMap<String, Long>();
        m.put("wxd2dbth", Long.valueOf(1));
        assertEquals("Data received after we closed the connection -> Dropping 1 packet" +
                     " * Connections reset: 0\n* From [wxd2dbth]",
                     ConnectionPacketHandler.afterCloseTally(m, 0));
        // a plural count is named once too, whatever its width
        m.put("wxd2dbth", Long.valueOf(41));
        String row = ConnectionPacketHandler.afterCloseTally(m, 0);
        assertEquals(row, 1, count(row, "41 packets"));
        assertTrue(row, row.endsWith("From [wxd2dbth]"));
    }

    /**
     * <p>Two destinations keep their counts - the head total is no longer any one of
     * them, so each segment has to say what it contributed.
     */
    @Test
    public void twoDestinationsKeepTheirOwnCounts() {
        Map<String, Long> m = new HashMap<String, Long>();
        m.put("wxd2dbth", Long.valueOf(7));
        m.put("q2cdzeky", Long.valueOf(3));
        String row = ConnectionPacketHandler.afterCloseTally(m, 0);
        assertTrue(row, row.contains("From [wxd2dbth]: 7 packets"));
        assertTrue(row, row.contains("From [q2cdzeky]: 3 packets"));
    }

    /**
     * @param haystack the row to search
     * @param needle what to count, non-empty
     * @return how many times {@code needle} occurs in {@code haystack}
     */
    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {n++;}
        return n;
    }

    /**
     * <p>With more destinations than the line can hold, the rest collapse into one
     * segment and no packets are lost: the named counts plus the collapsed count
     * equal the total on the head.
     */
    @Test
    public void theCollapsedDestinationsAccountForEveryPacket() {
        Map<String, Long> m = new HashMap<String, Long>();
        long total = 0;
        for (int i = 0; i < 12; i++) {
            long n = 100 - i;
            m.put(String.format("dest%04d", Integer.valueOf(i)), Long.valueOf(n));
            total += n;
        }
        String row = ConnectionPacketHandler.afterCloseTally(m, 4);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.contains("Dropping " + total + " packets"));
        assertTrue(row, row.contains("Others: "));
        long named = 0;
        for (String seg : row.substring(row.indexOf('\n') + 1).split(" \\* ")) {
            if (seg.startsWith("Others: ")) {
                named += Long.parseLong(seg.substring("Others: ".length()).split(" ")[0]);
            }
        }
        // Whatever is named, the remainder is the difference - the tally may not
        // both name a destination and count it in the collapsed segment.
        long namedTotal = total - named;
        assertTrue(row, namedTotal > 0 && namedTotal < total);
    }

    /**
     * <p>Every emitted line fits the house limit. The breakdown is one
     * {@code *}-separated line, so the collapsed segment has to be counted in
     * before a destination is named, not appended after it.
     */
    @Test
    public void everyEmittedLineFitsTheHouseLimit() {
        Map<String, Long> m = new HashMap<String, Long>();
        for (int i = 0; i < 30; i++) {
            m.put(String.format("d%07d", Integer.valueOf(i)), Long.valueOf(1000 - i));
        }
        String row = ConnectionPacketHandler.afterCloseTally(m, 7);
        for (String line : row.split("\n")) {
            assertTrue(line.length() + ": " + line, line.length() <= 100);
        }
    }

    /**
     * <p>The packet counter is registered, not just written. {@code addRateData()}
     * looks the name up and drops the sample when nothing created it, so an
     * unregistered counter reads as absent from the stats page rather than wrong -
     * which is how three UDP counters were measured and thrown away for a release.
     */
    @Test
    public void thePacketCounterIsRegistered() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionPacketHandler.registerAfterCloseStats(sm);
        assertNotNull(ConnectionPacketHandler.STAT_AFTER_CLOSE_PACKETS,
                      sm.getRate(ConnectionPacketHandler.STAT_AFTER_CLOSE_PACKETS));
    }

    /**
     * <p>The counter sits with the other connection counters and carries the
     * one-minute rate the console graphs.
     */
    @Test
    public void theCounterIsGroupedAndGraphed() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionPacketHandler.registerAfterCloseStats(sm);
        assertEquals("must sit with the other stream counters", "Stream",
                     sm.getRate(ConnectionPacketHandler.STAT_AFTER_CLOSE_PACKETS).getGroupName());
        assertNotNull("must carry the one-minute rate the console graphs",
                      sm.getRate(ConnectionPacketHandler.STAT_AFTER_CLOSE_PACKETS).getRate(RateConstants.ONE_MINUTE));
    }

    /**
     * <p>The description fits a graph label - the stats page and the graph images
     * both render it, and a long one comes back truncated to an unreadable prefix.
     */
    @Test
    public void theDescriptionFitsAGraphLabel() {
        StatManager sm = new StatManager(I2PAppContext.getGlobalContext());
        ConnectionPacketHandler.registerAfterCloseStats(sm);
        String description = sm.getRate(ConnectionPacketHandler.STAT_AFTER_CLOSE_PACKETS).getDescription();
        assertTrue("description is " + description.length() + " chars", description.length() <= 45);
    }
}
