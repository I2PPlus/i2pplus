package org.klomp.snark;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The row for a client connection I2PSnark refuses at the acceptor.
 *
 * <p>The row used to name nobody on its first line: "Rejecting a client connection -&gt; Too
 * many failures from this client", with the client's hash two lines down under a
 * {@code Client:} label. 40 rows in one 78-minute window were that shape, so the head was a
 * dangling pointer and the one part of the row an operator can act on - which client - sat on
 * the line the head had to reach.
 *
 * <p>It also contradicted itself. The acceptor's gate is the failure cap <em>or</em> the
 * banlist, and a banlisted client with nothing counted against it was told it had "Too many
 * failures" and then shown "Failures: 0/3".
 *
 * @since 0.9.72+
 */
public class ConnectionAcceptorRejectRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>The acceptor's failure cap as shipped ({@code ConnectionAcceptor.MAX_BAD}). */
    private static final int CAP = 3;

    /** <p>A client destination, in the form the acceptor holds it. */
    private static final Hash CLIENT = hash((byte) 0x11);

    /** <p>Runs the cases; the row is a static that takes its parts as arguments. */
    public ConnectionAcceptorRejectRowTest() {}

    /**
     * <p>A 32-byte destination with every byte set, so its short form is stable and is not
     * the all-zero placeholder.
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        java.util.Arrays.fill(data, b);
        return Hash.create(data);
    }

    /**
     * <p>The client leads the row, in the bracketed eight-character base32 form the console
     * linkifier parses, and the head no longer points at an unnamed "this client".
     */
    @Test
    public void theClientLeadsTheRefusal() {
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, CAP, "Protocol error (bad protocol)");
        assertTrue("the client is on the head: " + row,
                   row.startsWith("[Snark] Rejecting a client connection from [" +
                                  CLIENT.toShortBase32() + "] -> Too many failures"));
        assertFalse("a dangling pointer: " + row, row.contains("this client"));
        assertFalse("the hash moved back down the row: " + row, row.contains("Client: ["));
    }

    /**
     * <p>The hash form is the one the log viewer turns into a link: eight characters of
     * base32, in brackets, because a destination is a lease set, not a router.
     */
    @Test
    public void theClientIsNamedInTheLinkableForm() {
        String tag = CLIENT.toShortBase32();
        assertEquals("a short destination tag is 8 characters: " + tag, 8, tag.length());
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, CAP, null);
        assertTrue("bracketed for the linkifier: " + row, row.contains("[" + tag + "]"));
    }

    /**
     * <p>A cap refusal carries its evidence: the count that tripped the gate, and what the
     * client did to earn each of those failures.
     */
    @Test
    public void aCapRefusalCarriesItsEvidence() {
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, CAP, "Protocol error (bad protocol)");
        assertTrue("the count that tripped the gate: " + row,
                   row.contains("Failures: " + CAP + '/' + CAP));
        assertTrue("what the client did: " + row,
                   row.contains("Reason: Protocol error (bad protocol)"));
    }

    /**
     * <p>Nothing recorded, nothing invented. The old row printed "Reason: Banlisted" as a
     * stand-in, which restated the cause under a label that promises what the client did.
     */
    @Test
    public void anUnrecordedReasonIsNotInvented() {
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, CAP, null);
        assertFalse("a stand-in reason: " + row, row.contains("Reason:"));
    }

    /**
     * <p>A banlisted client with an empty record is not told it failed too much, and no zero
     * count is printed to argue with the head.
     */
    @Test
    public void aBanlistedClientIsNotToldItFailedTooMuch() {
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, 0, null);
        assertTrue("the ban is the cause: " + row, row.contains("-> Banlisted"));
        assertFalse("a count that contradicts the head: " + row, row.contains("Failures:"));
        assertFalse("a bare zero: " + row, row.contains("0/"));
    }

    /**
     * <p>A banlisted client with a partial record still gets it: the count is the size of
     * its record, and it says the ban - not the cap - is what refused this one.
     */
    @Test
    public void aBanlistedClientKeepsItsRecord() {
        String row = ConnectionAcceptor.rejectClientRow(CLIENT, CAP - 1, "Incoming HTTP connection");
        assertTrue("the ban is the cause: " + row, row.contains("-> Banlisted"));
        assertTrue("the record it also has: " + row,
                   row.contains("Failures: " + (CAP - 1) + '/' + CAP));
        assertTrue("what the client did: " + row,
                   row.contains("Reason: Incoming HTTP connection"));
    }

    /**
     * <p>The measured row ran 89 columns on its second line. With the client on the head the
     * parts have to be re-laid out, and the packer is what keeps every emitted line inside
     * the page - including the longest reason the acceptor records.
     */
    @Test
    public void theRowStaysInsideTheColumn() {
        String row = ConnectionAcceptor.rejectClientRow(
                         CLIENT, CAP, "Protocol error (bad protocol)");
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue("the client and the reason are both on the row: " + row,
                   row.contains(CLIENT.toShortBase32()) &&
                   row.contains("Protocol error (bad protocol)"));
    }
}
