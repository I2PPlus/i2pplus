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
 * <p>How the banlist reports a ban ending - by expiry, by a lift, or by the cleanup
 * pass that clears a whole sweep of them at once.
 *
 * <p>{@code Removing expired ban from [t~LroL]} was the second largest source of
 * info records in an eleven-minute log ring, 761 of them, and 754 of those came
 * from a single cleanup pass, one line per entry. The record was a gerund that
 * named neither the ban, its length, nor the reason for it; it called an early
 * lift an expiry; and the explicit-lift path wrote it twice per call, once before
 * the entry had been removed.
 *
 * @since 0.9.72+
 */
public class BanLiftLineTest {

    /**
     * <p>Runs the cases. The line builders are static and take the tag, the reason
     * and the durations directly, so no banlist or router is needed.
     */
    public BanLiftLineTest() {
    }

    /** <p>The peer tag as the log viewer renders it. */
    private static final String PEER = "[t~LroL]";

    /** <p>A reason in the form the banlist stores them. */
    private static final String REASON = "LU Router (0.9.68)";

    /** <p>A ban entry with a stored reason. */
    private static Banlist.Entry entry(String cause) {
        Banlist.Entry e = new Banlist.Entry();
        e.cause = cause;
        return e;
    }

    /** <p>A set of transport names. */
    private static Set<String> transports(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    /**
     * <p>An expiry names the reason the peer was banned and how long the banlist
     * actually held them - the old record named neither.
     */
    @Test
    public void anExpiryNamesTheReasonAndTheTimeServed() {
        String s = Banlist.banExpiredLine(PEER, REASON, 3_600_000L);
        assertTrue(s, s.contains("* Reason: " + REASON));
        assertTrue(s, s.contains("* Banned for: 60m"));
    }

    /**
     * <p>A lift is not an expiry: the ban still had time to run, and the record says
     * how much.
     */
    @Test
    public void aLiftReportsTheTimeTheBanHadLeft() {
        String s = Banlist.banLiftedLine(PEER, "Cleared the bans on every transport", REASON, 2_460_000L);
        assertTrue(s, s.startsWith("Ban lifted for " + PEER + " -> Cleared the bans on every transport"));
        assertTrue(s, s.contains("* Time left: 41m"));
        assertFalse(s, s.contains("expired"));
    }

    /**
     * <p>A ban that had already run out has no time left, and "none" is what the
     * reader needs - not a negative duration.
     */
    @Test
    public void aBanWithNoTimeLeftSaysNone() {
        String s = Banlist.banLiftedLine(PEER, "Cleared the bans on every transport", REASON, -5_000L);
        assertTrue(s, s.contains("* Time left: none"));
        assertFalse(s, s.contains("Time left: -"));
    }

    /**
     * <p>A lift of one transport's ban says which transport went and which still
     * bans the peer - the old record wrote "transport" with no scope at all, so a
     * partial lift read as a release.
     */
    @Test
    public void aPartialLiftNamesWhatIsStillBanned() {
        String scope = Banlist.liftScope("SSU2", transports("SSU2", "NTCP2"), transports("NTCP2"));
        String s = Banlist.banLiftedLine(PEER, scope, REASON, 60_000L);
        assertTrue(s, s.contains("Cleared the ban on SSU2, still banned on NTCP2"));
    }

    /**
     * <p>Lifting the last transport's ban says so, lifting a ban stored with no
     * transport list covers every transport, and a lift with no transport named
     * lists the ones it cleared.
     */
    @Test
    public void everyLiftScopeSaysWhatItCovered() {
        assertEquals("Cleared the ban on SSU2, the last one recorded",
                     Banlist.liftScope("SSU2", transports("SSU2"), Collections.<String>emptySet()));
        assertEquals("Cleared the bans on every transport",
                     Banlist.liftScope("SSU2", null, Collections.<String>emptySet()));
        assertEquals("Cleared the bans on every transport",
                     Banlist.liftScope(null, null, Collections.<String>emptySet()));
        String s = Banlist.liftScope(null, transports("SSU2"), Collections.<String>emptySet());
        assertTrue(s, s.equals("Cleared the bans on SSU2"));
    }

    /**
     * <p>An entry with no reason stored says so instead of printing null or an empty
     * label.
     */
    @Test
    public void aBanWithNoStoredReasonSaysSo() {
        assertEquals("no reason recorded", Banlist.banReason(null));
        assertEquals("no reason recorded", Banlist.banReason(entry(null)));
        assertEquals("no reason recorded", Banlist.banReason(entry("")));
        assertEquals(REASON, Banlist.banReason(entry(REASON)));
    }

    /**
     * <p>A cause written for translation carries {@code {0}} and keeps the value in
     * the entry's code, so a log line or a build-rejection diagnostic fills it
     * the way the console's banlist page does - the operator does not read
     * {@code {0}}. A cause stored across two lines is collapsed onto one.
     */
    @Test
    public void aTranslatedCauseFillsItsPlaceholder() {
        Banlist.Entry e = entry("Excessive clock skew\n   ({0})");
        e.causeCode = "1m";
        assertEquals("Excessive clock skew (1m)", Banlist.banReason(e));
        // no code stored: the placeholder is all there is, and it stays
        assertEquals("Excessive clock skew ({0})", Banlist.banReason(entry("Excessive clock skew ({0})")));
        // a code that is not a placeholder value stays a code
        Banlist.Entry f = entry("Floodfill overload");
        f.causeCode = "FLOOD";
        assertEquals("Floodfill overload", Banlist.banReason(f));
    }

    /**
     * <p>The cleanup pass reports what it did to the list as a whole - how many bans
     * it cleared and how many stand - with both counts naming what they count.
     * This one record replaces the 754 the pass used to write.
     */
    @Test
    public void theSweepReportsTheWholePassInOneRecord() {
        String s = Banlist.banSweepLine(754, 210);
        String[] parts = s.split("\n");
        assertEquals("two lines", 2, parts.length);
        assertTrue(parts[0], parts[0].equals("Banlist sweep -> Cleared the expired bans"));
        assertTrue(parts[1], parts[1].equals("* Expired bans: 754 * Bans still standing: 210"));
    }

    /**
     * <p>The peer hash is the only bracketed value on every record - the one value
     * the console log viewer resolves.
     */
    @Test
    public void onlyThePeerHashIsBracketed() {
        for (String s : new String[] {Banlist.banExpiredLine(PEER, REASON, 60_000L),
                                      Banlist.banLiftedLine(PEER, "Cleared the bans on every transport",
                                                            REASON, 60_000L)}) {
            assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
            assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
        }
    }

    /**
     * <p>Every emitted line fits the log budget, with the widest values the fields
     * carry, one arrow per record, and no arrow dangling at the end of a line.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String scope = Banlist.liftScope("SSU2", transports("SSU2", "NTCP2"), transports("NTCP2"));
        for (String record : new String[] {Banlist.banExpiredLine(PEER, REASON, 1_000_000_000L),
                                           Banlist.banLiftedLine(PEER, scope, REASON, 1_000_000_000L),
                                           Banlist.banSweepLine(1234567, 9999999)}) {
            assertEquals(record, 1, record.split("->", -1).length - 1);
            for (String part : record.split("\n")) {
                assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
                assertFalse("dangling arrow: " + part, part.endsWith("->"));
            }
        }
    }
}
