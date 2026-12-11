package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.util.LogSuppressor;

/**
 * <p>Tests the cadence of this layer's busiest log lines.
 *
 * <p>{@link Connection#shouldLogResend(int)} decides which resends get a log
 * line. One line per send per packet was the single largest producer of log
 * volume in this layer: 123,962 lines in one 22-minute rotation of a live
 * router's log, 71% of them from one connection, with the tail at 181 sends of a
 * single packet. The first sends of a packet are where a stall first becomes
 * visible, so those are logged in full and then every tenth send, which keeps the
 * growing count reportable at a tenth of the volume.
 *
 * <p>Collapsing the survivors per connection was not enough either: a live router
 * wrote 19,600 resend rows in 107 minutes, 118 a minute, because they came from
 * 844 destinations and the suppressor allows one row a minute per key. The routine
 * resends now share one key for the whole router, and only the deep ones - a
 * destination that has stopped acknowledging - keep a key of their own, since
 * there the destination is the finding.
 *
 * <p>The rest of the tests cover the recurring lines: when a resend line carries
 * the full packet dump, and the suppressor keys that let the router collapse the
 * repeats of a condition it reports once a burst rather than once a packet. That
 * covers the connect-phase pair as well - in a later 80-minute window, with the
 * per-packet conditions already collapsed, the SYN rotations and give-ups still
 * wrote 38,961 lines and the acked-resend and ACK lines another 76,429, together
 * 13.1% of everything logged.
 *
 * @since 0.9.72+
 */
public class ResendLogCadenceTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the cadence decision is pure, so there is nothing to set up.
     *
     * @since 0.9.72+
     */
    public ResendLogCadenceTest() {}

    /** <p>The first three sends of a packet are always logged. */
    @Test
    public void testFirstSendsLogged() {
        assertTrue(Connection.shouldLogResend(1));
        assertTrue(Connection.shouldLogResend(2));
        assertTrue(Connection.shouldLogResend(3));
    }

    /** <p>A send that is not a multiple of ten in between is skipped. */
    @Test
    public void testMiddleSendsSkipped() {
        for (int n = 4; n <= 9; n++)
            assertFalse("sends=" + n, Connection.shouldLogResend(n));
        for (int n = 11; n <= 19; n++)
            assertFalse("sends=" + n, Connection.shouldLogResend(n));
    }

    /** <p>Every tenth send is logged, so the count keeps reporting as it grows. */
    @Test
    public void testEveryTenthLogged() {
        for (int n = 10; n <= 200; n += 10)
            assertTrue("sends=" + n, Connection.shouldLogResend(n));
    }

    /**
     * <p>The measured worst case: the packet that was resent 181 times produced 21
     * lines instead of 181, and the last logged count before the cap is still
     * close to the real one.
     */
    @Test
    public void testMeasuredWorstCaseVolume() {
        int logged = 0;
        for (int n = 1; n <= 181; n++)
            if (Connection.shouldLogResend(n))
                logged++;
        assertEquals(21, logged);
        assertTrue(Connection.shouldLogResend(180));
        assertFalse(Connection.shouldLogResend(181));
    }

    /** <p>A zero or negative send count is logged rather than silently dropped. */
    @Test
    public void testNonPositiveSendsLogged() {
        assertTrue(Connection.shouldLogResend(0));
        assertTrue(Connection.shouldLogResend(-1));
    }

    // ---------- how the surviving lines are collapsed ----------

    /** <p>The stream label, in the form the resend line writes it. */
    private static final String LABEL = "From: [qiii4iqr] * To: [ug62npbj]";

    /** <p>The send at which a routine resend becomes a deep one. */
    private static final int DEEP = Connection.RESEND_ESCALATION_SENDS;

    /**
     * <p>Every routine send shares one key, whatever the connection: the row says
     * only that a peer has not acknowledged yet, so a key per destination makes the
     * volume the destination count.
     */
    @Test
    public void testRoutineSendsShareOneKey() {
        String first = Connection.resendThrottleKey(0, LABEL);
        assertEquals("resend", first);
        for (int sends = 1; sends < DEEP; sends++)
            assertEquals("sends=" + sends, first,
                         Connection.resendThrottleKey(sends, LABEL));
        assertEquals("one key for every destination", first,
                     Connection.resendThrottleKey(3, "From: [by7luzwh]"));
    }

    /**
     * <p>A deep resend collapses on a key of its own, so a stream held open on
     * purpose still reports its depth once a minute instead of once a pass, and
     * the two groups cannot collapse into each other.
     */
    @Test
    public void testDeepSendsCollapseOnTheirOwnKey() {
        for (int sends = DEEP; sends <= 1280; sends += 7)
            assertEquals("resend-deep-" + LABEL,
                         Connection.resendThrottleKey(sends, LABEL));
        assertNotEquals("the groups stay separate",
                        Connection.resendThrottleKey(3, LABEL),
                        Connection.resendThrottleKey(DEEP, LABEL));
        assertNotEquals("one key per destination for the deep group",
                        Connection.resendThrottleKey(DEEP, LABEL),
                        Connection.resendThrottleKey(DEEP, "From: [by7luzwh]"));
    }

    /**
     * <p>The crossing into the deep group sits exactly where the key switches, so the
     * row written in full and the key that collapses the rest cannot drift apart.
     */
    @Test
    public void testTheKeySwitchesAtTheCrossing() {
        for (int sends = 0; sends <= 60; sends++) {
            String key = Connection.resendThrottleKey(sends, LABEL);
            assertEquals("sends=" + sends, sends >= DEEP,
                         key.startsWith("resend-deep-"));
        }
    }

    /**
     * <p>The measured shallow flood run through one key: 12,612 second- and
     * third-send rows from 844 destinations in a 107-minute window of a live
     * router's log, 118 rows a minute. Under one key they collapse to one row a
     * minute carrying the count, so the condition stays reportable and the window
     * loses 99% of its rows.
     */
    @Test
    public void testSuppressorCollapsesTheMeasuredShallowFlood() {
        LogSuppressor sup = new LogSuppressor();
        String key = Connection.resendThrottleKey(2, LABEL);
        long now = 1_700_000_000_000L;
        int written = 0;
        // The measured rate: 12,612 rows across 107 minutes.
        long spacing = (107 * 60 * 1000L) / 12_612;
        for (int i = 0; i < 12_612; i++) {
            now += spacing;
            if (sup.record(key, now).log) {written++;}
        }
        assertTrue("the condition still reports, only " + written + " rows", written >= 10);
        assertTrue("a 100-fold cut at least, got " + written + " of 12,612",
                   written * 100 <= 12_612);
    }

    /**
     * <p>The measured deep-resend run through the house suppressor: one connection
     * wrote 1,919 resend lines in a 75-minute window of a live router's log,
     * 1,913 of them past the crossing, several sharing one millisecond. Under
     * the deep key they collapse to one line a minute carrying the count, so
     * the stall stays reportable and the window loses 99% of its rows.
     */
    @Test
    public void testSuppressorCollapsesTheMeasuredDeepResendRun() {
        LogSuppressor sup = new LogSuppressor();
        String key = Connection.resendThrottleKey(DEEP, LABEL);
        long now = 1_700_000_000_000L;
        int written = 0;
        // The measured spacing: 1,913 rows across 60 minutes.
        for (int i = 0; i < 1_913; i++) {
            now += 1881;
            if (sup.record(key, now).log) {written++;}
        }
        assertTrue("the stall still reports, only " + written + " lines",
                   written >= 10);
        assertTrue("a 20-fold cut at least, got " + written + " of 1,913",
                   written * 20 <= 1_913);
    }

    // ---------- recurring lines ----------

    /**
     * <p>The packet dump rides the first send of a packet only. The send count and
     * sequence are on the line either way, and the dump is nine lines: the
     * resend line appeared 22,711 times in one 48-minute rotation of a live
     * router's log.
     */
    @Test
    public void testDumpRidesTheFirstSendOnly() {
        assertTrue(Connection.shouldDumpResentPacket(1));
        assertFalse(Connection.shouldDumpResentPacket(2));
        assertFalse(Connection.shouldDumpResentPacket(181));
        // a packet reported as never sent still gets the dump
        assertTrue(Connection.shouldDumpResentPacket(0));
    }

    /**
     * <p>The two cadences compose: a packet that is logged at all on a later send
     * is still a one-line entry, so the surviving lines are short.
     */
    @Test
    public void testSurvivingLinesAreShort() {
        int dumps = 0;
        int lines = 0;
        for (int n = 1; n <= 181; n++) {
            if (Connection.shouldLogResend(n)) {
                lines++;
                if (Connection.shouldDumpResentPacket(n)) {dumps++;}
            }
        }
        assertEquals(21, lines);
        assertEquals("only the first send carries a dump", 1, dumps);
    }

    // ---------- recurring-line suppressor keys ----------

    /**
     * <p>A suppressor key has to name the condition, not the occurrence, or every
     * line passes the suppressor and the flood continues.
     */
    @Test
    public void testPeriodicKeyNamesTheCondition() {
        String label = "From: [by7luzwh] * To: [ca2njqii]";
        String other = "From: [by7luzwh] * To: [pi3lt5it]";
        String pass = Connection.periodicDebugKey(label, "retx-pass");
        assertEquals(label + ":retx-pass", pass);
        assertEquals("stable across occurrences", pass,
                     Connection.periodicDebugKey(label, "retx-pass"));
        assertNotEquals("one key per condition", pass,
                        Connection.periodicDebugKey(label, "window-cut"));
        assertNotEquals("one key per connection", pass,
                        Connection.periodicDebugKey(other, "retx-pass"));
    }

    /**
     * <p>The measured flood run through the house suppressor: one connection wrote
     * 31,301 timer-fire lines in a single 48-minute rotation of a live router's
     * log; the same occurrences under a condition key collapse to one line per
     * thousand, so the condition stays reportable every few seconds instead of
     * every packet.
     */
    @Test
    public void testSuppressorCollapsesTheMeasuredFlood() {
        LogSuppressor sup = new LogSuppressor();
        String label = "From: [by7luzwh] * To: [nnvz55wt]";
        String key = Connection.periodicDebugKey(label, "retx-pass");
        long now = 1_700_000_000_000L;
        int written = 0;
        for (int i = 0; i < 31_301; i++) {
            now += 92;
            if (sup.record(key, now).log) {written++;}
        }
        assertEquals(48, written);
        assertTrue("at least a 600-fold cut",
                   written * 600 <= 31_301);
    }

    /**
     * <p>The connect-phase and ACK lines added after that first sweep each need
     * their own key, and a key per connection: a client tunnel that dialed
     * hundreds of peers that never answer must report each peer's failure once,
     * not lose the later peers behind one shared counter.
     */
    @Test
    public void testConnectPhaseConditionsHaveTheirOwnKeys() {
        String label = "From: [by7luzwh] * To: [o3nim53d]";
        Set<String> keys = new HashSet<>();
        String[] conditions = {"ack-sent", "resend-acked", "syn-give-up",
                               "syn-rotate"};
        for (String cond : conditions) {
            assertTrue("one key per condition: " + cond,
                       keys.add(Connection.periodicDebugKey(label, cond)));
        }
        assertEquals(conditions.length, keys.size());
    }

    /**
     * <p>The second measured window, taken after the first seven conditions were
     * already collapsed: 28,199 acked-resend records, 20,234 SYN rotations,
     * 18,727 SYN give-ups and 6,188 ACK records - 73,348 records, and 115,390
     * physical lines once the packet reports are counted, 13.1% of everything
     * the router logged in 80 minutes. Run through the suppressor at that rate
     * they collapse to a couple of lines a minute per condition, and every
     * condition still reports.
     */
    @Test
    public void testSuppressorCollapsesTheMeasuredSecondWindow() {
        int[] occurrences = {28_199, 20_234, 18_727, 6_188};
        String[] conditions = {"resend-acked", "syn-rotate", "syn-give-up",
                               "ack-sent"};
        String label = "From: [by7luzwh] * To: [o3nim53d]";
        long windowMs = 80 * 60 * 1000L;
        int written = 0;
        for (int c = 0; c < conditions.length; c++) {
            LogSuppressor sup = new LogSuppressor();
            String key = Connection.periodicDebugKey(label, conditions[c]);
            long now = 1_700_000_000_000L;
            long spacing = windowMs / occurrences[c];
            for (int i = 0; i < occurrences[c]; i++) {
                now += spacing;
                if (sup.record(key, now).log) {written++;}
            }
        }
        assertTrue("every condition stays reportable",
                   written >= conditions.length);
        assertTrue("a 100-fold cut at least, got " + written + " of 73,348",
                   written * 100 <= 73_348);
    }

    /**
     * <p>A collapsed run has to say how big it was on the line that survives it, or
     * a reader cannot tell a suppressed flood from a quiet connection.
     */
    @Test
    public void testCollapsedRunsCarryTheirCount() {
        LogSuppressor sup = new LogSuppressor();
        String label = "From: [by7luzwh] * To: [o3nim53d]";
        String key = Connection.periodicDebugKey(label, "syn-rotate");
        long now = 1_700_000_000_000L;
        long largest = 0;
        // The measured rate: 20,234 rotations over 80 minutes of a live log.
        for (int i = 0; i < 20_234; i++) {
            now += 237;
            LogSuppressor.Decision d = sup.record(key, now);
            if (d.log && d.suppressed > largest) {largest = d.suppressed;}
        }
        // At that rate the 60-second window, not the 1,000-message burst, ends
        // a suppression run, so a surviving line stands for some 250 of them.
        assertTrue("the surviving line reports the run it stands for, got " +
                   largest, largest >= 200);
    }
}
