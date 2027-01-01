package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>The row written when no streaming scheduler accepts a connection and the null
 * scheduler takes it instead.
 *
 * <p>The row used to be {@code "No scheduler matched connection: " + con}, the
 * connection's own {@code toString()}. That form opens with a bracketed local tag, and
 * eight bracketed characters are what the console log viewer parses as a lease-set link,
 * so the tag linked at a lease set that does not exist; the stream IDs it also printed sat
 * behind a colon, and nothing on the row said what had happened to the connection. 11 of
 * them in 73 minutes on a live router read as a note about an object rather than a finding
 * about a stream whose retransmits, acks and closes had all stopped running.
 *
 * <p>The row is now throttled per peer. Written once per event on a connection no scheduler
 * accepts, it filled a live router's ring with 883 rows, 708 of them naming one peer, spread
 * over connections that each asked two to five times: the volume buried every other
 * streaming row in the window while repeating a fact the first row had already established.
 *
 * @since 0.9.72+
 */
public class SchedulerChooserRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>A destination in the form the log linkifier parses. */
    private static final String PEER = "[clddaaal]";

    /** <p>A stream-ID pair in the form {@link Connection#streamIds()} prints. */
    private static final String STREAM = "3oAw1g/1rIpTQ";

    /** <p>The widest state this site can name, for the line-length case. */
    private static final String WIDEST_STATE =
            "Established, no scheduler covers this profile";

    /**
     * <p>Builds nothing - the row is a static that takes its inputs as arguments.
     */
    public SchedulerChooserRowTest() {
    }

    /**
     * <p>The finding is that the connection's tasks stop running, and it sits after the
     * arrow: the old row named the object and left the consequence to the reader.
     */
    @Test
    public void theRowSaysWhatStopsRunning() {
        String row = SchedulerChooser.noSchedulerRow(PEER, STREAM, "Handshake never completed");
        assertTrue(row, row.startsWith("No streaming scheduler matched this connection -> " +
                                       "Every task it queues is dropped"));
        assertEquals("one arrow on the row: " + row, row.indexOf("->"), row.lastIndexOf("->"));
    }

    /**
     * <p>The connection is identified by its peer and its stream IDs, not by the local
     * tag: a bracketed eight-character tag is parsed as a lease-set link, and the stream
     * IDs are what a reader greps the rest of the log with.
     */
    @Test
    public void theConnectionIsNamedByPeerAndStreamNotByItsTag() {
        String row = SchedulerChooser.noSchedulerRow(PEER, STREAM, "Handshake never completed");
        assertTrue("the peer is a bracketed hash: " + row, row.contains("* Peer: " + PEER));
        assertTrue("the stream IDs ride unbracketed: " + row, row.contains("* Stream: " + STREAM));
        assertTrue("no toString() tag on the row: " + row, !row.contains("Connection ["));
    }

    /**
     * <p>The row names the state that left the connection unmatched. The old row asserted
     * that every queued task is dropped - true, and useless on its own, because it did not
     * say whether the stream had stopped working or the connection was already finished.
     * Measured live, both rows in a 71-minute window were the second kind, each beside a
     * handshake failure or a "data received after we closed" row, and both read as the
     * first.
     */
    @Test
    public void theRowNamesTheStateThatMissed() {
        String row = SchedulerChooser.noSchedulerRow(PEER, STREAM,
                                                     "Handshake never completed");
        assertTrue(row, row.contains("\n* State: Handshake never completed"));
        String other = SchedulerChooser.noSchedulerRow(PEER, STREAM,
                                                       "Closed 5m ago, past the teardown window");
        assertTrue(other, other.contains("\n* State: Closed 5m ago, past the teardown window"));
    }

    /**
     * <p>Two rendered lines without the throttle tally, both inside the log page,
     * with the widest values this site can produce. Hand-broken, the row spent three
     * before the tally was ever considered: the state on one line and the peer with
     * the stream IDs on another, each half empty.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = SchedulerChooser.noSchedulerRow(PEER, "3oAw1g/1rIpTQ", WIDEST_STATE);
        assertEquals(row, 2, row.split("\n").length);
        assertInsidePage(row);
    }

    /**
     * <p>The throttle tally rides the line it counts, and where it would push that
     * line over the page the logger re-wraps at the last segment boundary - so the
     * widest row with its tally is three lines, none of them over.
     */
    @Test
    public void theRowStillFitsWithItsThrottleTally() {
        String row = Log.placeTally(SchedulerChooser.noSchedulerRow(PEER, "3oAw1g/1rIpTQ",
                                                                   WIDEST_STATE),
                                    Log.suppressedTally(999));
        assertEquals(row, 3, row.split("\n").length);
        assertTrue(row, row.endsWith("(1/1000 shown)"));
        assertInsidePage(row);
    }

    /**
     * <p>Every rendered line of the row inside the log page.
     *
     * @param row the row to measure
     */
    private static void assertInsidePage(String row) {
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>The throttle key names the peer, not the connection: a key per stream would let
     * every new connection to a busy peer open a fresh burst, which is how 708 rows for one
     * destination were produced.
     */
    @Test
    public void theThrottleKeyIsPerPeerNotPerConnection() {
        String bare = PEER.substring(1, PEER.length() - 1);
        assertEquals("the same peer shares one key: ",
                     SchedulerChooser.noSchedulerKey(bare),
                     SchedulerChooser.noSchedulerKey(bare));
        String other = SchedulerChooser.noSchedulerKey("zzzzzzzz");
        assertTrue("a different peer gets a different key: ",
                   !SchedulerChooser.noSchedulerKey(bare).equals(other));
    }

    /**
     * <p>The key is a plain identifier: the brackets the row needs in order to link the
     * hash are left out of it, so the key stays greppable and does not vary with the row's
     * formatting.
     */
    @Test
    public void theThrottleKeyCarriesNoBracketsOrStreamIds() {
        String key = SchedulerChooser.noSchedulerKey("clddaaal");
        assertTrue(key, key.startsWith("streaming-no-scheduler-"));
        assertTrue("no brackets: " + key, key.indexOf('[') < 0 && key.indexOf(']') < 0);
        assertTrue("no stream ids: " + key, key.indexOf('/') < 0);
    }
}
