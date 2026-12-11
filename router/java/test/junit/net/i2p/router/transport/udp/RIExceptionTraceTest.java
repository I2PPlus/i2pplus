package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import java.io.IOException;

import org.junit.Test;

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
     * are still there for the reader.
     */
    @Test
    public void testRejectionCarriesNoTrace() {
        InboundEstablishState2.RIException rie =
                new InboundEstablishState2.RIException("SSU2 network ID mismatch",
                                                       SSU2Util.REASON_NETID);
        assertEquals(0, rie.getStackTrace().length);
        assertNull(rie.getCause());
        assertEquals("Code " + SSU2Util.REASON_NETID + ": SSU2 network ID mismatch",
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
        assertEquals("Code " + SSU2Util.REASON_BANNED + ": RouterInfo store fail",
                     rie.getMessage());
    }
}
