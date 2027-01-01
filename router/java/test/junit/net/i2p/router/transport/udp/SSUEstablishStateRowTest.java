package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The rows an outbound SSU2 handshake writes when a packet arrives that its state has
 * no use for.
 * <p>Each of them used to concatenate the peer and the handshake stage onto the end of the
 * finding. That pair is 65 characters on its own - a bracketed hash and a state named in
 * words - so on one live router 28 of the duplicate-SessionCreated rows ran to 111
 * characters, past the log page, and the Retry row printed its token as a signed decimal
 * ({@code Token: -7151825711813521182}), which reads as an error rather than an identifier.
 *
 * @since 0.9.72+
 */
public class SSUEstablishStateRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>A peer and stage as {@link OutboundEstablishState2#toShortString()} renders them. */
    private static final String PEER_AND_STATE =
            "Router: [RH4cvg] * State: Creation received, sending confirmation";

    /**
     * <p>Runs the cases. Every row under test is a static of {@link OutboundEstablishState2},
     * so no transport, peer or handshake is needed.
     */
    public SSUEstablishStateRowTest() {
    }

    /**
     * <p>The finding is readable before the peer: the head line carries the event and what
     * the router did, and the peer and stage move to a continuation line rather than pushing
     * the row past the page.
     */
    @Test
    public void theDuplicateSessionCreatedRowPutsTheFindingFirst() {
        String row = OutboundEstablishState2.duplicateSessionCreatedRow(PEER_AND_STATE);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.equals("[SSU] Received SessionCreated -> Ignoring it"));
        assertFalse("no peer in the sentence: " + head, head.contains("RH4cvg"));
        assertTrue("the peer is still named: " + row, row.contains(PEER_AND_STATE));
    }

    /**
     * <p>A token is an identifier, not a quantity: hex, the same form the connection ids
     * use, so a value with the sign bit set does not read as a negative number.
     */
    @Test
    public void theIgnoredRetryRowPrintsTheTokenAsHex() {
        String row = OutboundEstablishState2.ignoredRetryRow(-7151825711813521182L, PEER_AND_STATE);
        assertTrue(row, row.contains("Token: 0x9cbf9c6837d990e2"));
        assertFalse("no signed decimal token: " + row, row.contains("-7151825711813521182"));
        assertTrue(row, row.startsWith("[SSU] Received a Retry -> Ignoring it"));
    }

    /**
     * <p>The accepted-RetryToken row carries the token and the peer as segments. The
     * form it replaces named the token inside the sentence and then handed the whole
     * establish state to a continuation line, so it spent two lines whatever the
     * values held.
     */
    @Test
    public void theRetryTokenRowPacksTheTokenAndThePeer() {
        String row = OutboundEstablishState2.retryTokenRow(42L, PEER_AND_STATE);
        assertTrue(row, row.startsWith("[SSU] Accepted a RetryToken -> Waiting for SessionCreated"));
        assertTrue("the token is hex: " + row, row.contains("Token: 0x000000000000002a"));
        assertFalse("no token inside the sentence: " + row, row.contains("RetryToken 42"));
        assertTrue("the peer is still named: " + row, row.contains(PEER_AND_STATE));
        assertEquals(row, 2, row.split("\n").length);
    }

    /**
     * <p>The skew is the reason, so it stays in the sentence with its unit; the peer and the
     * stage are what gets moved down.
     */
    @Test
    public void theSkewRowKeepsTheReasonOnTheHeadLine() {
        String row = OutboundEstablishState2.skewFailureRow("5m", PEER_AND_STATE);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.endsWith("-> Clock skew: 5m"));
        assertTrue("the peer is still named: " + row, row.contains(PEER_AND_STATE));
    }

    /**
     * <p>No emitted line runs past the page, for any of these rows, with the longest
     * stage name the state machine has.
     */
    @Test
    public void noLineRunsPastThePage() {
        String[] rows = {OutboundEstablishState2.duplicateSessionCreatedRow(PEER_AND_STATE),
                         OutboundEstablishState2.ignoredRetryRow(42L, PEER_AND_STATE),
                         OutboundEstablishState2.retryTokenRow(-7151825711813521182L,
                                                               PEER_AND_STATE),
                         OutboundEstablishState2.skewFailureRow("288027ms", PEER_AND_STATE)};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }
}
