package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import java.io.IOException;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Pins that an {@link InboundEstablishState2.RIException} carries no stack trace
 * of its own. Every one of them is raised while handling a packet from a peer
 * that has not proved itself yet, the message names the reason, and the catch
 * site answers with a SessionDestroy carrying {@code getReason()} - so the trace
 * is a walk of the establish job's frames on every attempt, and a hostile peer
 * decides how many attempts there are. The cause keeps its own trace, because
 * that is the one that says where the real failure happened.
 *
 * @since 0.9.72+
 */
public class RIExceptionTraceTest {

    /**
     * <p>Test instance; each test builds one rejection and reads back what a log
     * line about it would carry.
     */
    public RIExceptionTraceTest() {
    }

    /**
     * <p>A rejection with no cause has no frames, and the reason code and the words
     * are still there for the reader - the words first, since they are the finding,
     * and the code beside them as the grep handle.
     */
    @Test
    public void testRejectionCarriesNoTrace() {
        InboundEstablishState2.RIException rie =
                new InboundEstablishState2.RIException("SSU2 network ID mismatch",
                                                       SSU2Util.REASON_NETID);
        assertEquals(0, rie.getStackTrace().length);
        assertNull(rie.getCause());
        assertEquals("SSU2 network ID mismatch (Code: " + SSU2Util.REASON_NETID + ')',
                     rie.getMessage());
    }

    /**
     * <p>Wrapping a cause leaves the cause's own trace intact - suppressing the
     * outer trace hides where we decided to reject, never where the failure was.
     */
    @Test
    public void testCauseKeepsItsOwnTrace() {
        IOException iae = new IOException("disk full");
        InboundEstablishState2.RIException rie =
                new InboundEstablishState2.RIException("RouterInfo store fail",
                                                       SSU2Util.REASON_BANNED, iae);
        assertEquals(0, rie.getStackTrace().length);
        assertSame(iae, rie.getCause());
        assertTrue("the cause must still say where it happened",
                   iae.getStackTrace().length > 0);
        assertEquals("RouterInfo store fail (Code: " + SSU2Util.REASON_BANNED + ')',
                     rie.getMessage());
    }

    /**
     * <p>The words lead and the code trails. A row that opens "Code 17: " makes the
     * reader decode a number before reaching what happened, and the code is a bare int
     * with no words of its own - it is a grep handle, not a finding.
     */
    @Test
    public void theWordsLeadAndTheCodeTrails() {
        InboundEstablishState2.RIException rie =
                new InboundEstablishState2.RIException("Too many introducers [AbC123]",
                                                       SSU2Util.REASON_BANNED);
        String msg = rie.getMessage();
        assertTrue(msg, msg.startsWith("Too many introducers "));
        assertTrue(msg, msg.endsWith("(Code: " + SSU2Util.REASON_BANNED + ')'));
    }

    /**
     * <p>A peer named in a rejection takes the bracketed six-character base64 the log
     * viewer links as a router. A bare {@code Hash} is the full 43-character base64 with
     * nothing around it: dead text in the log page, too long for the line, and the same
     * value on every row for that peer. A hash with no data degrades to a word, never to
     * "null" or an empty pair of brackets the linkifier would misread.
     */
    @Test
    public void aPeerIsNamedInTheLinkedRouterForm() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        String tag = InboundEstablishState2.routerTag(Hash.create(bytes));
        assertEquals("brackets around a six-character base64 prefix", 8, tag.length());
        assertTrue(tag, tag.charAt(0) == '[' && tag.charAt(tag.length() - 1) == ']');
        assertEquals(tag, InboundEstablishState2.routerTag(Hash.create(bytes)));
        assertEquals("[unknown]", InboundEstablishState2.routerTag(null));
        assertEquals("[unknown]", InboundEstablishState2.routerTag(new Hash()));
    }
}
