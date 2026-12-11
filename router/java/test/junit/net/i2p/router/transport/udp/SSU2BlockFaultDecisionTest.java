package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The two pure classifiers that decide whether a received payload block is worth
 * delivering to a callback at all.
 *
 * <p>Both decisions are made once, in the parser, so that every phase of the
 * protocol - handshake, Session Confirmed, HolePunch, the data phase - gets the
 * same answer, and so that the answer is testable without a session, a socket or
 * a context. What they reject is narrow on purpose: a value that cannot mean
 * anything, and a block too short to hold what the specification says it holds.
 * Anything the specification leaves open - whether an address is publicly
 * routable, what an option value should be - is left to the peer.
 */
public class SSU2BlockFaultDecisionTest {

    /**
     * <p>Test case for the block classifiers. Nothing is held, so each case calls a
     * static classifier directly.
     */
    public SSU2BlockFaultDecisionTest() {
    }

    /**
     * <p>An all-zeros IPv4 or IPv6 is a fault; a single bit set anywhere is a host
     * again.
     */
    @Test
    public void testZeroAddressIsAFault() {
        assertSame(PayloadFaultException.Fault.ZERO_ADDRESS,
                   SSU2Payload.addressFault(new byte[4], 1234));
        assertSame(PayloadFaultException.Fault.ZERO_ADDRESS,
                   SSU2Payload.addressFault(new byte[16], 1234));
        // A single bit set anywhere is a host again.
        byte[] v4 = new byte[4];
        v4[3] = 1;
        assertNull(SSU2Payload.addressFault(v4, 1234));
        byte[] v6 = new byte[16];
        v6[15] = (byte) 0xff;
        assertNull(SSU2Payload.addressFault(v6, 1234));
    }

    /**
     * <p>A port of zero, or a missing one, is a fault: there is no socket to send to.
     */
    @Test
    public void testZeroPortIsAFault() {
        assertSame(PayloadFaultException.Fault.NO_PORT,
                   SSU2Payload.addressFault(new byte[] {10, 0, 0, 1}, 0));
        // A missing port is reported as no port, the same finding either way.
        assertSame(PayloadFaultException.Fault.NO_PORT,
                   SSU2Payload.addressFault(new byte[] {10, 0, 0, 1}, -1));
        assertNull(SSU2Payload.addressFault(new byte[] {10, 0, 0, 1}, 1));
        assertNull(SSU2Payload.addressFault(new byte[] {10, 0, 0, 1}, 65535));
    }

    /**
     * <p>The port is judged before the address, so an all-zeros endpoint reports the
     * port - the value that says the peer wrote nothing at all - rather than
     * reading as a host problem.
     */
    @Test
    public void testZeroPortBeatsZeroAddress() {
        assertSame(PayloadFaultException.Fault.NO_PORT,
                   SSU2Payload.addressFault(new byte[4], 0));
    }

    /**
     * <p>A peer that named no host at all is not a fault here: an address reached
     * through introducers carries no host, and that is a normal RouterAddress, not
     * a bad block.
     */
    @Test
    public void testNoHostIsNotAFault() {
        assertNull(SSU2Payload.addressFault(null, 1234));
        assertNull(SSU2Payload.addressFault(null, 0));
    }

    /**
     * <p>Routability is deliberately not judged: a peer behind carrier-grade NAT
     * legitimately tells us a 100.64/10 address, and {@code i2np.allowLocal}
     * exists so a private address stays usable.
     */
    @Test
    public void testPrivateAndReservedAddressesAreNotFaults() {
        assertNull(SSU2Payload.addressFault(new byte[] {100, 64, 1, 2}, 1234));
        assertNull(SSU2Payload.addressFault(new byte[] {(byte) 192, (byte) 168, 1, 1}, 1234));
        assertNull(SSU2Payload.addressFault(new byte[] {127, 0, 0, 1}, 1234));
        assertNull(SSU2Payload.addressFault(new byte[] {(byte) 224, 0, 0, 1}, 1234));
    }

    /**
     * <p>Twelve option bytes is the floor the specification states; one less cannot be
     * read.
     */
    @Test
    public void testShortOptionsIsAFault() {
        // The block is defined to carry four padding limits, two dummy rates and
        // two delays; anything less cannot be read.
        assertNull(SSU2Payload.optionsFault(new byte[SSU2Payload.OPTIONS_MIN_BYTES]));
        assertNull(SSU2Payload.optionsFault(new byte[SSU2Payload.OPTIONS_MIN_BYTES + 1]));
        assertSame(PayloadFaultException.Fault.SHORT_OPTIONS,
                   SSU2Payload.optionsFault(new byte[SSU2Payload.OPTIONS_MIN_BYTES - 1]));
        assertSame(PayloadFaultException.Fault.SHORT_OPTIONS,
                   SSU2Payload.optionsFault(new byte[0]));
        assertNull(SSU2Payload.optionsFault(null));
    }

    /**
     * <p>Every fault is reported in words, never as a bare number or an enum name:
     * the log line is built from {@link PayloadFaultException.Fault#words()}, so a
     * member added without words would read as nothing to an operator.
     */
    @Test
    public void testEveryFaultHasWords() {
        for (PayloadFaultException.Fault f : PayloadFaultException.Fault.values()) {
            String words = f.words();
            assertNotNull(f.name(), words);
            assertTrue(f.name(), !words.isEmpty());
            // Capitalized like a sentence, and it names the block it is about.
            assertEquals(f.name(), words, words.trim());
            assertTrue(f.name(), Character.isUpperCase(words.charAt(0)));
        }
    }

    /**
     * <p>The exception carries the fault, says it in its message, and captures no
     * stack trace of its own - a peer can buy one of these per packet, and the
     * frames would be our own receive path.
     */
    @Test
    public void testExceptionCarriesTheFaultAndNoTrace() {
        PayloadFaultException pfe =
            new PayloadFaultException(PayloadFaultException.Fault.ZERO_ADDRESS);
        assertSame(PayloadFaultException.Fault.ZERO_ADDRESS, pfe.getFault());
        assertEquals(PayloadFaultException.Fault.ZERO_ADDRESS.words(), pfe.getMessage());
        assertNull(pfe.getCause());
        assertTrue(pfe.getStackTrace().length == 0);
    }
}
