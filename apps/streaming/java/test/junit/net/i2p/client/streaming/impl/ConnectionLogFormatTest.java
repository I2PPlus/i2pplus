package net.i2p.client.streaming.impl;

import org.junit.Test;

import net.i2p.data.Destination;
import net.i2p.data.Hash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The entries a blocking connect writes as it goes. The old ones led with the
 * method name waitForConnect() and interpolated the whole Destination, several
 * hundred characters of base64, onto one line.
 */
public class ConnectionLogFormatTest {

    /** <p>Runs the cases; it holds no state of its own. */
    public ConnectionLogFormatTest() {
        super();
    }

    /** <p>The wait entry states the budget, in prose, with a truncated peer. */
    @Test
    public void waitEntryStatesTheBudgetInProse() {
        assertEquals("Waiting for the connection to open [abcdefgh] -> Timeout: 10s",
                     Connection.connectWaitLine("[abcdefgh]", 10000L));
    }

    /** <p>A 0 budget means the wait is unbounded, and the line has to say so. */
    @Test
    public void waitEntryNamesAnUnboundedWait() {
        assertEquals("Waiting for the connection to open [abcdefgh] -> No timeout",
                     Connection.connectWaitLine("[abcdefgh]", 0L));
    }

    /**
     * <p>How the wait ended is the part worth reading, so it goes after "-&gt; ". The
     * duration comes from the house formatter, so a wait over a second reads in seconds
     * with one decimal - "1.2s", not "1234ms" - which is the unit a reader wants for a
     * connect that took more than a second.
     */
    @Test
    public void doneEntrySeparatesConnectedFromGaveUp() {
        assertEquals("Connection opened while waiting [abcdefgh] -> Took: 1.2s",
                     Connection.connectDoneLine("[abcdefgh]", 1234L, false));
        assertEquals("Connection still not open [abcdefgh] -> Gave up after: 10s",
                     Connection.connectDoneLine("[abcdefgh]", 10000L, true));
    }

    /**
     * <p>The give-up entry carries the SYN send count - the number that says
     * whether the connect ran out of sends or out of wall-clock budget.
     */
    @Test
    public void synGiveUpEntryCountsTheUnansweredSends() {
        assertEquals("[abcdefgh] -> SYN not ACKed, closing" +
                     " * SYN sends: 12 * Soft resends: 3 * Age: 9s",
                     Connection.synGiveUpLine("[abcdefgh]", false, 12, 3, 9000L));
    }

    /**
     * <p>A connection the peer opened never sends a SYN, so its give-up cannot
     * report one as unanswered: the sequence-0 packet is the SYN-ACK, and
     * "SYN not acknowledged" reads as a failed outbound connect on what is a
     * server connection.
     */
    @Test
    public void synGiveUpEntryNamesTheSynAckOnAnInboundConnection() {
        assertEquals("[abcdefgh] -> SYN-ACK not ACKed, closing" +
                     " * SYN-ACK sends: 4 * Soft resends: 0 * Age: 13s",
                     Connection.synGiveUpLine("[abcdefgh]", true, 4, 0, 13000L));
    }

    /**
     * <p>The rotation entry's number is the budget left, because that is what says
     * whether a fresh tunnel could be used at all - a spare is instant, a build
     * is not.
     */
    @Test
    public void rotationEntryStatesTheBudgetLeft() {
        assertEquals("[abcdefgh] -> Rotating the outbound tunnel"
                     + "\n* Reason: SYN unanswered * Sends: 3 * Budget left: 6s",
                     Connection.synRotationLine("[abcdefgh]", false, 3, 6000L));
    }

    /**
     * <p>On a connection the peer opened, the packet the fresh outbound tunnel
     * exists to carry is our SYN-ACK, and saying "SYN" here describes the other
     * direction of connection.
     */
    @Test
    public void rotationEntryNamesTheSynAckOnAnInboundConnection() {
        assertEquals("[abcdefgh] -> Rotating the outbound tunnel"
                     + "\n* Reason: SYN-ACK unanswered * Sends: 2 * Budget left: 60s",
                     Connection.synRotationLine("[abcdefgh]", true, 2, 60000L));
    }

    /**
     * <p>The manager's result line names the outcome, then the reason, then how
     * long the attempt ran - never the method that wrote it. The elapsed value comes
     * from the house formatter, so a sub-minute attempt reads in seconds with one
     * decimal.
     */
    @Test
    public void managerResultLineSeparatesOpenedFromFailed() {
        assertEquals("Connect to [abcdefgh] opened * Elapsed: 1.2s",
                     ConnectionManager.connectResultLine("abcdefgh", null, 1234L));
        assertEquals("Connect to [abcdefgh] failed -> Connection timed out: SYN not acknowledged" +
                     " * Elapsed: 45s",
                     ConnectionManager.connectResultLine("abcdefgh",
                         "Connection timed out: SYN not acknowledged", 45000L));
    }

    /**
     * <p>The inactivity entry names the configured action instead of printing the
     * bare option number, so the reader sees what the router is about to do.
     */
    @Test
    public void inactivityActionNamesTheActionNotTheNumber() {
        assertEquals("No action",
                     Connection.inactivityActionName(ConnectionOptions.INACTIVITY_ACTION_NOOP));
        assertEquals("Disconnect",
                     Connection.inactivityActionName(ConnectionOptions.INACTIVITY_ACTION_DISCONNECT));
        assertEquals("Send keepalive",
                     Connection.inactivityActionName(ConnectionOptions.INACTIVITY_ACTION_SEND));
        // A value outside the set must not read as one of the three real actions.
        assertEquals("Unknown", Connection.inactivityActionName(-1));
        assertEquals("Unknown", Connection.inactivityActionName(3));
    }

    /**
     * <p>A stalled established stream says what it measured and what it does about
     * it: the run length and firing count say whether one packet was lost or the
     * tunnel is carrying nothing, and the fresh tunnel is the answer to the
     * second case.
     */
    @Test
    public void stallEntryStatesTheStallAndTheRotation() {
        assertEquals("[abcdefgh] -> Rotating the outbound tunnel"
                     + "\n* Reason: no forward ACK progress * Age: 30s * Retransmits: 16",
                     Connection.stallRotationLine("[abcdefgh]", 30000L, 16));
    }

    /**
     * <p>The rotation rows are throttled tallies, so the repeat count rides the row
     * as well - with a real connection label and a "(1/1000 shown)" tail, every
     * emitted line still has to stay inside the guide's width.
     */
    @Test
    public void rotationEntriesStayInsideTheLogWidth() {
        String label = "Connection [abcdefgh] to [ijklmno]";
        for (String line : Connection.synRotationLine(label, true, 12, 4000L).split("\n")) {
            assertTrue("[" + line.length() + " " + line + "]", line.length() <= 100);
        }
        for (String line : Connection.stallRotationLine(label, 185000L, 999).split("\n")) {
            assertTrue("[" + line.length() + " " + line + "]", line.length() <= 100);
        }
    }

    /**
     * <p>The connection's one-line label names the object and orders the two ends by who
     * opened the stream. It used to be two segments, "From: [x] * To: [y]", and a row that
     * opens with segments has no subject - 33 rows in a 21-minute window led with two
     * identifiers and then pointed an arrow at the outcome.
     */
    @Test
    public void labelNamesTheConnectionAndOrdersTheEndsByDirection() {
        assertEquals("Connection [ab12cd34] to [ef56gh78]",
                     Connection.shortLabel("[ab12cd34]", "[ef56gh78]", false));
        assertEquals("an inbound stream is named from the peer who opened it: ",
                     "Connection [ef56gh78] to [ab12cd34]",
                     Connection.shortLabel("[ab12cd34]", "[ef56gh78]", true));
        assertFalse("no segment marker inside the subject: ",
                    Connection.shortLabel("[ab12cd34]", "[ef56gh78]", true).contains("*"));
    }

    /**
     * <p>Our end of the connection takes the same bracketed form as the peer's end
     * beside it. The local tag used to be a bare eight characters, so a label read
     * "Connection ia55kcrv to [phfia6hx]" - two identifiers, one of them dead text in
     * the log page - and the console linkifier only parses the bracketed form. A
     * destination with no readable hash degrades to a word, never to "null" or an empty
     * pair of brackets the linkifier would misread.
     */
    @Test
    public void bothEndsOfTheLabelTakeTheLinkedForm() {
        String tag = Connection.destTag(null);
        assertEquals("a missing destination is a word inside brackets", "[unknown]", tag);
        assertEquals("an empty destination has no hash to render", "[unknown]",
                     Connection.destTag(new Destination()));
        assertFalse("never an empty pair of brackets: " + tag, tag.equals("[]"));
        assertFalse("never the bare word: " + tag, tag.equals("unknown"));
        Destination dest = org.mockito.Mockito.mock(Destination.class);
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        org.mockito.Mockito.when(dest.calculateHash()).thenReturn(Hash.create(bytes));
        String real = Connection.destTag(dest);
        assertEquals("brackets around an eight-character base32 prefix", 10, real.length());
        assertTrue(real, real.charAt(0) == '[' && real.charAt(real.length() - 1) == ']');
    }

    /**
     * <p>The run length comes from the unit formatter, not from dividing by 1000:
     * a stall of minutes has to read as minutes, where the arithmetic form
     * printed 185s.
     */
    @Test
    public void stallEntryFormatsTheRunLengthInItsOwnUnits() {
        assertEquals("[abcdefgh] -> Rotating the outbound tunnel"
                     + "\n* Reason: no forward ACK progress * Age: 3m * Retransmits: 24",
                     Connection.stallRotationLine("[abcdefgh]", 185000L, 24));
    }

    /**
     * <p>The per-stream stall entry, the one line the throttle collapses. It is
     * 350 lines during one pool collapse because every parallel stream to one
     * peer reports its own edge, so the entry itself has to stay exactly as
     * informative as it was - the collapse is in the count, not the text.
     */
    @Test
    public void stallEntryNamesTheStreamAndTheGraceThatExpired() {
        assertEquals("Connection [ab12cd34] to [ef56gh78] -> Stream stalled, " +
                     "nothing acknowledged for 30s",
                     Connection.stallLine("Connection [ab12cd34] to [ef56gh78]", 30000L));
    }

    /**
     * <p>The throttle key is one per remote destination, and it must not vary per
     * occurrence - a key that moved would let every stream through and collapse
     * nothing.
     */
    @Test
    public void stallKeyIsStablePerDestinationAndSeparateBetweenDestinations() {
        assertEquals(Connection.stallKey("zseit3qy"), Connection.stallKey("zseit3qy"));
        assertFalse(Connection.stallKey("zseit3qy").equals(Connection.stallKey("p47lbhth")));
        // A peer not yet known still gets one key, not a fresh one per stall.
        assertEquals(Connection.stallKey("Unknown"), Connection.stallKey("Unknown"));
    }
}
