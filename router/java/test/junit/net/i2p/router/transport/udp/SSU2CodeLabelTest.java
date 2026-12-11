package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for the SSU2 response-code wordings used in the logs:
 * {@link SSU2Util#testCodeToString(int)}, {@link SSU2Util#relayCodeToString(int)},
 * {@link EstablishmentManager#holePunchReason(int)} and
 * {@link PeerTestManager#statusCode(int)}.
 * <p>
 * A peer test and a hole punch both report why they stopped as a one-byte code.
 * Before the mapping existed the console showed {@code BAD HolePunch response: 999}
 * and {@code Charlie response 66}, and only the spec says what those numbers mean -
 * 999 is not even a protocol code, it is what this router records when the payload
 * carried no reason at all.
 */
public class SSU2CodeLabelTest {

    /**
     * <p>Every peer-test code this router defines has words, and they name the actor
     * that refused.
     */
    @Test
    public void testEveryPeerTestCodeHasWords() {
        assertEquals("Accepted", SSU2Util.testCodeToString(SSU2Util.TEST_ACCEPT));
        assertEquals("Rejected by Bob, no reason given", SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_BOB_UNSPEC));
        assertEquals("Rejected by Bob, no introducer available",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_BOB_NO_CHARLIE));
        assertEquals("Rejected by Bob, peer test limit reached",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_BOB_LIMIT));
        assertEquals("Rejected by Bob, signature failed", SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_BOB_SIGFAIL));
        assertEquals("Rejected by Bob, address mismatch", SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_BOB_ADDRESS));
        assertEquals("Rejected by the introducer, no reason given",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_UNSPEC));
        assertEquals("Rejected by the introducer, address mismatch",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_ADDRESS));
        assertEquals("Rejected by the introducer, introduction limit reached",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_LIMIT));
        assertEquals("Rejected by the introducer, signature failed",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_SIGFAIL));
        assertEquals("Rejected by the introducer, already connected",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_CONNECTED));
        assertEquals("Rejected by the introducer, peer is banned",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_BANNED));
        assertEquals("Rejected by the introducer, unknown requester",
                     SSU2Util.testCodeToString(SSU2Util.TEST_REJECT_CHARLIE_UNKNOWN_ALICE));
    }

    /**
     * <p>Every relay code this router defines has words.
     */
    @Test
    public void testEveryRelayCodeHasWords() {
        assertEquals("Accepted", SSU2Util.relayCodeToString(SSU2Util.RELAY_ACCEPT));
        assertEquals("Rejected by the relay, no reason given",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_UNSPEC));
        assertEquals("Rejected by the relay, target is banned",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_BANNED_CHARLIE));
        assertEquals("Rejected by the relay, relay limit reached",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_LIMIT));
        assertEquals("Rejected by the relay, signature failed",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_SIGFAIL));
        assertEquals("Rejected by the relay, no relay tag found",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_NO_TAG));
        assertEquals("Rejected by the relay, unknown requester",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_BOB_UNKNOWN_ALICE));
        assertEquals("Rejected by the introducer, no reason given",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_UNSPEC));
        assertEquals("Rejected by the introducer, address mismatch",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_ADDRESS));
        assertEquals("Rejected by the introducer, introduction limit reached",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_LIMIT));
        assertEquals("Rejected by the introducer, signature failed",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_SIGFAIL));
        assertEquals("Rejected by the introducer, already connected",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_CONNECTED));
        assertEquals("Rejected by the introducer, peer is banned",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_BANNED));
        assertEquals("Rejected by the introducer, unknown requester",
                     SSU2Util.relayCodeToString(SSU2Util.RELAY_REJECT_CHARLIE_UNKNOWN_ALICE));
    }

    /**
     * <p>The two families share their numbering but not their meanings: 5 is Bob
     * having no relay tag in a hole punch and Bob's address mismatching in a peer
     * test. Mapping them with one table would print the wrong reason for one of
     * them, so the mapping is pinned to disagree.
     */
    @Test
    public void testTheFamiliesDifferWhereTheNumbersOverlap() {
        assertNotEquals(SSU2Util.relayCodeToString(5), SSU2Util.testCodeToString(5));
        assertNotEquals(SSU2Util.relayCodeToString(2), SSU2Util.testCodeToString(2));
        assertNotEquals(SSU2Util.relayCodeToString(6), SSU2Util.testCodeToString(6));
    }

    /**
     * <p>A code this router does not define is named as undefined, and the raw byte
     * stays in the line for grepping.
     */
    @Test
    public void testUndefinedCodeIsNamedAndKept() {
        assertNull(SSU2Util.testCodeToString(42));
        assertEquals("Not a defined code (42)", SSU2Util.testCodeLabel(42));
        assertNull(SSU2Util.relayCodeToString(42));
        assertEquals("Not a defined code (42)", SSU2Util.relayCodeLabel(42));
    }

    /**
     * <p>A defined code keeps its number beside the words, so a log line stays
     * greppable by the value on the wire.
     */
    @Test
    public void testLabelKeepsTheNumber() {
        assertEquals("Rejected by the introducer, introduction limit reached (66)",
                     SSU2Util.relayCodeLabel(SSU2Util.RELAY_REJECT_CHARLIE_LIMIT));
        assertEquals("Rejected by Bob, no introducer available (2)",
                     SSU2Util.testCodeLabel(SSU2Util.TEST_REJECT_BOB_NO_CHARLIE));
    }

    /**
     * <p>The hole-punch sentinel is reported as the absence of a reason, not as a
     * code the peer sent.
     */
    @Test
    public void testHolePunchSentinel() {
        assertEquals("No relay response in the payload (999)",
                     EstablishmentManager.holePunchReason(EstablishmentManager.RESP_CODE_NONE));
        assertEquals("Rejected by the relay, no relay tag found (5)",
                     EstablishmentManager.holePunchReason(SSU2Util.RELAY_REJECT_BOB_NO_TAG));
    }

    /**
     * <p>The peer-test sentinel likewise says the message carried no status.
     */
    @Test
    public void testPeerTestSentinel() {
        assertEquals("No status in the message (999)", PeerTestManager.statusCode(PeerTestManager.STATUS_NONE));
        assertEquals("Accepted (0)", PeerTestManager.statusCode(SSU2Util.TEST_ACCEPT));
    }
}
