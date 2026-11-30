package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * How the banlist reports a ban it has just recorded.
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
     * Runs the cases. The line builder is static and takes the transports, the
     * duration and the reason directly, so no banlist or router is needed.
     */
    public BanMintedLineTest() {
    }

    /** The peer tag as the log viewer renders it. */
    private static final String PEER = "[t~LroL]";

    /** A reason in the form the banlist stores them. */
    private static final String REASON = "LU Router (0.9.68)";

    /** A set of transport names. */
    private static Set<String> transports(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    /**
     * The duration carries its units from the house formatter - the old record
     * divided the ms difference twice and printed minutes, so 181 days read as
     * 260,640 of them.
     */
    @Test
    public void theDurationCarriesItsUnits() {
        String s = Banlist.banMintedLine(PEER, null, 181L*24*60*60*1000L, REASON, false);
        assertTrue(s, s.contains("* Duration: 181d"));
        assertFalse(s, s.contains("minutes"));
        s = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON, false);
        assertTrue(s, s.contains("* Duration: 60m"));
    }

    /**
     * The cause is labelled, not glued to what comes before it - the old record
     * wrote "for 60 minutes LU Router (0.9.68)", and with a transport named it
     * wrote "on transport SSU2Blocklist: 172.218.32.81".
     */
    @Test
    public void theCauseIsLabelled() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L,
                                         "Blocklist: 172.218.32.81", false);
        assertTrue(s, s.contains("* Reason: Blocklist: 172.218.32.81"));
        assertFalse(s, s.contains("SSU2Blocklist"));
    }

    /**
     * A transport ban says which transport it stands on, and several transports
     * are all listed.
     */
    @Test
    public void aTransportBanNamesItsTransports() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L, REASON, false);
        assertTrue(s, s.contains("Covers SSU2"));
        s = Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"), 600_000L, REASON, false);
        assertTrue(s, s.contains("Covers NTCP2, SSU2") || s.contains("Covers SSU2, NTCP2"));
    }

    /**
     * A ban with no transport list covers every transport, and so does one whose
     * list came out empty.
     */
    @Test
    public void aBanWithNoTransportListCoversEveryTransport() {
        assertTrue(Banlist.banMintedLine(PEER, null, 600_000L, REASON, false)
                   .contains("Covers every transport"));
        assertTrue(Banlist.banMintedLine(PEER, Collections.<String>emptySet(), 600_000L, REASON, false)
                   .contains("Covers every transport"));
    }

    /**
     * A re-ban of a peer already on the list says the record is about the ban
     * already standing - the merge may have kept the older expiry and cause, and
     * the old record reported the values this call had just thrown away.
     */
    @Test
    public void aRebanSaysItJoinedTheStandingBan() {
        String s = Banlist.banMintedLine(PEER, null, 3_600_000L, REASON, true);
        assertTrue(s, s.contains("-> Joined the ban already standing, covering every transport"));
        assertFalse(s, s.equals(Banlist.banMintedLine(PEER, null, 3_600_000L, REASON, false)));
    }

    /**
     * The peer hash is the only bracketed value - the one value the console log
     * viewer resolves.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        String s = Banlist.banMintedLine(PEER, transports("SSU2"), 600_000L, REASON, false);
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
    }

    /**
     * Every emitted line fits the log budget, one arrow per record, and no arrow
     * dangles at the end of a line - with the widest values the fields carry.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String fresh = Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"),
                                             181L*24*60*60*1000L, REASON, false);
        String again = Banlist.banMintedLine(PEER, transports("SSU2", "NTCP2"),
                                             181L*24*60*60*1000L, REASON, true);
        for (String record : new String[] {fresh, again}) {
            assertEquals(record, 1, record.split("->", -1).length - 1);
            String[] parts = record.split("\n");
            assertEquals("two lines", 2, parts.length);
            for (String part : parts) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
