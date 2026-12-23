package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.regex.Pattern;

import org.junit.Test;

import net.i2p.I2PAppContext;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;

/**
 * <p>Every streaming stat says what unit it carries.
 *
 * <p>The Prometheus exporter enumerates the stat manager once, at its own startup,
 * and gets names only - no type, no unit - so it guesses the unit from the name and
 * then scales the value to match. Measured on this router, four streaming stats
 * were exported as seconds and divided by 1,000 when they are bytes and message
 * counts: {@code stream_con_lifetimeBytesSent_60s_seconds} published 2.090 for
 * 2,090.128 bytes, and {@code stream_con_lifetimeMessagesSent_60s_seconds}
 * published 0.0024 for 2.412 messages.
 *
 * <p>The registration is the only place in this tree that states a stat's unit, so
 * it has to state it in a form a consumer can read: a parenthesised unit token from
 * the fixed list below. These cases enumerate the family as
 * {@link StreamStats#register(StatManager)} leaves it, which is exactly what an
 * enumerating consumer sees, and fail with the list of names that do not carry one.
 *
 * @since 0.9.72+
 */
public class StreamStatUnitDescriptionTest {

    /** <p>Runs the description cases; it holds no state. */
    public StreamStatUnitDescriptionTest() {}

    /**
     * <p>The units a streaming stat may name, wrapped in parentheses by the
     * contract. A unit not in this list is a new unit to agree on, not a
     * description to widen the pattern for.
     * <p>{@code packets} was agreed for the close-backlog family, whose value is the
     * packets left unacknowledged at the close rather than a sample count. The tree
     * already states that unit for packet-valued controls - {@code ACK interval
     * (packets)} in the router's Tuner and {@code Starting congestion window
     * (packets)} in the tuning page - so the stat uses the words the rest of the tree
     * uses instead of a new one.
     */
    private static final String[] UNIT_WORDS = {
        "ms", "seconds", "bytes", "messages", "count", "packets", "per mille",
        "bytes/sec", "percent",
    };

    /** <p>One compiled pattern for the accepted parenthesised unit words.</p> */
    private static final Pattern UNIT_PATTERN =
        Pattern.compile("\\((?:" + String.join("|", UNIT_WORDS) + ")\\)");

    /**
     * <p>Pure decision: does this description name a unit the exporter can read?
     *
     * @param description the registered description, may be null
     * @return true when it carries one of the accepted unit tokens
     * @since 0.9.72+
     */
    static boolean namesUnit(String description) {
        return description != null && UNIT_PATTERN.matcher(description).find();
    }

    /**
     * <p>The whole family, as an enumerating consumer sees it. The failure message
     * lists every name without a unit, so the next pass has the work list rather
     * than one name at a time.
     */
    @Test
    public void everyStreamingStatNamesItsUnit() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        StreamStats.register(stats);
        SortedSet<String> names = stats.getStatsByGroup().get("Stream");
        assertNotNull("no Stream group at all", names);
        assertTrue("only " + names.size() + " stream names registered", names.size() >= 60);
        List<String> missing = new ArrayList<String>();
        int checked = 0;
        for (String name : names) {
            RateStat rs = stats.getRate(name);
            // A stat declared with createRateStat() rather than
            // createRequiredRateStat() has no RateStat unless stat.full is on,
            // though its name is still in the group map. Nothing to read a
            // description from, so it is counted, not failed.
            if (rs == null) {continue;}
            checked++;
            if (!namesUnit(rs.getDescription())) {
                missing.add(name + " -> " + rs.getDescription());
            }
        }
        assertTrue("only " + checked + " of " + names.size() +
                   " registered names have a stat to read", checked >= 50);
        assertTrue(missing.size() + " streaming stats name no unit:\n  " +
                   String.join("\n  ", missing), missing.isEmpty());
    }

    /**
     * <p>The contract itself, so a description cannot pass by containing the word
     * "ms" inside a longer word, and a bare word without parentheses is not the
     * agreed form.
     */
    @Test
    public void unitFormIsParenthesised() {
        assertTrue(namesUnit("Round trip time (ms)"));
        assertTrue(namesUnit("Retransmitted share of a stream's transmissions (per mille)"));
        assertTrue(namesUnit("Connections created (count)"));
        assertTrue(namesUnit("Established streams cut short by a hard disconnect with " +
                             "data still unacknowledged (packets)"));
        assertFalse(namesUnit("Final RTT when a stream closes"));
        assertFalse(namesUnit("Time in streams of bytes"));
        assertFalse(namesUnit(null));
    }

    /**
     * <p>The close-backlog family names packets, not count, because the value written
     * is the packets left unacknowledged at the close and the sample count is the
     * number of closes. A description that says "count" while the call site writes a
     * packet count makes the average read as a rate of streams, which is the wrong
     * question - how much was still on the wire when the stream was cut short.
     */
    @Test
    public void backlogFamilyNamesPacketsNotCount() {
        StatManager stats = new StatManager(I2PAppContext.getGlobalContext());
        StreamStats.register(stats);
        String[] names = {Connection.STAT_CLEAN_CLOSE_BACKLOG,
                          Connection.STAT_HARD_CLOSE_BACKLOG,
                          Connection.STAT_HARD_CLOSE_BACKLOG_PATH};
        for (String name : names) {
            RateStat rs = stats.getRate(name);
            assertNotNull(name + " is not registered", rs);
            String desc = rs.getDescription();
            assertTrue(name + " names no unit: " + desc, namesUnit(desc));
            assertTrue(name + " carries a packet count, so it must say packets: " + desc,
                       desc.endsWith("(packets)"));
        }
    }
}
