package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.util.Log;

/**
 * <p>How the banlist reports a ban it has just recorded.
 *
 * <p>{@code Banning [x] for 60 minutes LU Router (0.9.68)} ran 232 times in an
 * eleven-minute log ring with no arrow and the cause glued to the duration; a
 * transport ban ran the two together as {@code on transport SSU2Blocklist: …},
 * and a blocklist ban of 181 days counted itself out as
 * {@code for 260640 minutes}.
 *
 * @since 0.9.72+
 */
public class BanMintedLineTest {

    /**
     * <p>Runs the cases. The line builder is static and takes the transports, the
     * duration and the reason directly, so no banlist or router is needed.
     */
    public BanMintedLineTest() {
    }

    /** <p>The peer tag as the log viewer renders it. */
    private static final String PEER = "[t~LroL]";

    /** <p>A reason in the form the banlist stores them. */
    private static final String REASON = "LU Router (0.9.68)";

    /** <p>A set of transport names. */
    private static Set<String> transports(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    /**
     * <p>The duration carries its units from the house formatter - the old record
     * divided the ms difference twice and printed minutes, so 181 days read as
     * 260,640 of them.
     */
    @Test
    public void theDurationCarriesItsUnits() {
        String s = Banlist.banMintedLine(PEER, null, 181L*24*60*60*1000L, REASON);
        assertTrue(s, s.contains("* Duration: 181d"));
        assertFalse(s, s.contains("minutes"));
        s = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON);
        assertTrue(s, s.contains("* Duration: 60m"));
    }

    /**
     * <p>The cause is labelled, not glued to what comes before it - the old record
     * wrote "for 60 minutes LU Router (0.9.68)", and with a transport named it
     * wrote "on transport SSU2Blocklist: 172.218.32.81".
     */
    @Test
    public void theCauseIsLabelled() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L,
                                         "Blocklist: 172.218.32.81");
        assertTrue(s, s.contains("* Reason: Blocklist: 172.218.32.81"));
        assertFalse(s, s.contains("SSU2Blocklist"));
    }

    /**
     * <p>A transport ban says which transport it stands on, and several transports
     * are all listed.
     */
    @Test
    public void aTransportBanNamesItsTransports() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L, REASON);
        assertTrue(s, s.contains("Covers SSU2"));
        s = Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"), 600_000L, REASON);
        assertTrue(s, s.contains("Covers NTCP2, SSU2") || s.contains("Covers SSU2, NTCP2"));
    }

    /**
     * <p>A ban with no transport list covers every transport, and so does one whose
     * list came out empty - and saying so is not worth a segment. Every ban this
     * row is written for covers every transport except the rare transport-named
     * one, so the scope clause is dropped and the cause takes the arrow's slot.
     */
    @Test
    public void anOrdinaryBanPutsTheCauseAfterTheArrow() {
        String s = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON);
        assertEquals("Ban recorded for " + PEER + " -> " + REASON + " * Duration: 60m", s);
        assertFalse(s, s.contains("every transport"));
        // an empty transport list is the same case, not a third form
        assertEquals(Banlist.banMintedLine(PEER, Collections.<String>emptySet(),
                                           3_600_000L, REASON), s);
    }

    /**
     * <p>A re-ban of a peer already on the list gets the same record as a fresh one.
     * Minting is idempotent - the standing ban's expiry and cause are what the
     * peer is serving either way - so the only thing a re-ban row could add is a
     * clause saying the ban was already there, and that is a line spent saying
     * nothing.
     */
    @Test
    public void aRebanGetsTheSameRecordAsAFreshBan() {
        String s = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON);
        assertEquals("Ban recorded for " + PEER + " -> " + REASON + " * Duration: 60m", s);
        assertFalse(s, s.contains("already standing"));
        assertFalse(s, s.contains("covering"));
    }

    /**
     * <p>The peer hash is the only bracketed value - the one value the console log
     * viewer resolves.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L, REASON);
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>Every emitted line fits the log budget, one arrow per record, and no arrow
     * dangles at the end of a line - with the widest values the fields carry. The
     * ordinary record is one line; only a record that has to name both a scope and
     * a cause wraps, and it wraps at the segment boundary.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String ordinary = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON);
        assertEquals("the ordinary record is one line", 1, ordinary.split("\n").length);
        String transportBan = Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"),
                                                    181L*24*60*60*1000L, REASON);
        for (String record : new String[] {ordinary, transportBan}) {
            assertEquals(record, 1, record.split("->", -1).length - 1);
            String[] parts = record.split("\n");
            assertTrue(record, parts.length <= 2);
            for (String part : parts) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }

    /**
     * <p>The row is written through a throttled call, so the collapsed-repeats
     * tally rides its end. The budget is measured with that tally on, at the
     * largest count one window has carried - 15,320 bans in a single ring file.
     */
    @Test
    public void theRecordFitsWithItsRepeatsTally() {
        String tally = Log.suppressedTally(15_320);
        String[] records = {Banlist.banMintedLine(PEER, null, 3_600_000L, REASON),
                            Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"),
                                                  181L*24*60*60*1000L, REASON)};
        for (String record : records) {
            String withTally = record + tally;
            for (String part : withTally.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            }
        }
    }
}
