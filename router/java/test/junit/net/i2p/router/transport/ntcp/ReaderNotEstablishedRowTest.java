package net.i2p.router.transport.ntcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Checks how a read that found no read state behind its connection is reported.
 *
 * <p>The connection throws IllegalStateException from one line of
 * {@code recvEncryptedI2NP()} when it is closed while a read of it is already in
 * flight. The row used to pass that exception straight to the log, so every
 * occurrence printed the same eleven frames of reader harness - a fixed stack
 * naming nothing but the thread that caught it - under a message that said
 * "Illegal state". The decision under test is which exceptions lose that trace:
 * the known race does, anything thrown from deeper inside the receive does not.
 *
 * @since 0.9.72+
 */
public class ReaderNotEstablishedRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Builds nothing - both helpers are statics of {@link Reader} and take every
     * value they use as an argument.
     */
    public ReaderNotEstablishedRowTest() {
    }

    /**
     * <p>The known race is recognised by the message the connection throws with, so
     * the row can drop a trace that never varies.
     */
    @Test
    public void theKnownRaceIsRecognised() {
        assertTrue(Reader.notEstablishedFailure(new IllegalStateException(NTCPConnection.NOT_ESTABLISHED)));
    }

    /**
     * <p>Anything else keeps its trace: a different message means the exception came
     * from deeper inside the receive, and only the frames say where. A null message
     * is not the race either.
     */
    @Test
    public void anyOtherFailureKeepsItsTrace() {
        assertFalse(Reader.notEstablishedFailure(new IllegalStateException("cipher state reset")));
        assertFalse(Reader.notEstablishedFailure(new IllegalStateException()));
    }

    /**
     * <p>The row states the outcome and names the connection on a continuation line,
     * and neither line runs past the log page with a full NTCP2 address on it.
     */
    @Test
    public void theRowFitsTheLogPage() {
        String row = Reader.notEstablishedRow("Inbound: 2001:db8:0:0:0:0:0:1:23456 [rWIj4p]");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue("event then outcome: " + lines[0],
                   lines[0].startsWith("Decrypting an I2NP message failed -> "));
        assertTrue("outcome names the action: " + lines[0],
                   lines[0].contains("closing the connection"));
        assertTrue("continuation line: " + lines[1], lines[1].startsWith("* "));
        assertTrue("connection named: " + lines[1], lines[1].contains("[rWIj4p]"));
        for (String line : lines) {
            assertFalse("trailing space in: " + line, line.endsWith(" "));
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }
}
