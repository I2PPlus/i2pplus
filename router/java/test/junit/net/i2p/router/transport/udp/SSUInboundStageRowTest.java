package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.router.transport.udp.InboundEstablishState.InboundState;

/**
 * <p>The {@code State:} segment on a row about an inbound SSU2 handshake.
 *
 * <p>The corrupt-SessionConfirmed row named the stage on every one of its rows, and for the
 * common case the stage was the failed one, so the row read {@code -> Rejected, new
 * handshakes refused for 5m} and then {@code * State: Already failing the session} - the
 * arrow said over again. 80 rows in one 78-minute window were that pair, and the line that
 * actually named the fault sat below both of them.
 *
 * <p>Which stage a row is allowed to name is a second question, and the first answer hid it:
 * the rejection handler calls {@code fail()} before the row is written, so the stage the row
 * reads is the failed one for every rejection whatever the packet arrived in. On one live
 * router 197 of 198 corrupt-confirmation rows said {@code Already failing the session}, and
 * the one row whose stage was the finding - a confirmation that arrived after the session was
 * complete - read exactly like them. The row now takes the stage from before the teardown,
 * and the segment is printed only where the stage is the fault: not for the failed stage, and
 * not for the two stages a SessionConfirmed belongs in.
 *
 * @since 0.9.72+
 */
public class SSUInboundStageRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>Runs the cases; the segment is a static that takes the stage as an argument. */
    public SSUInboundStageRowTest() {}

    /**
     * <p>The failed stage buys nothing, because a refusal row has already said the session
     * was rejected. This is the case that wrote 80 rows of restatement.
     */
    @Test
    public void theFailedStageAddsNoSegment() {
        assertEquals("", InboundEstablishState2.stageSegment(InboundState.IB_STATE_FAILED));
    }

    /**
     * <p>A stage nobody knows is not a value either - "State: Unknown" under a label reads
     * as a finding and says nothing.
     */
    @Test
    public void anUnknownStageAddsNoSegment() {
        assertEquals("", InboundEstablishState2.stageSegment(null));
    }

    /**
     * <p>Every stage the row does not suppress is named, in the labelled form, with the first
     * word raised out of the lower-case clause the table returns. The clause is a fragment of
     * a sentence, so it has to be raised before it stands as a segment value.
     */
    @Test
    public void everyNamedStageIsCapitalized() {
        for (InboundState state : InboundState.values()) {
            if (InboundEstablishState2.stageSegment(state).isEmpty()) {
                continue;
            }
            String seg = InboundEstablishState2.stageSegment(state);
            assertTrue(state + " keeps its segment: " + seg,
                       seg.startsWith(" * State: "));
            String words = seg.substring(" * State: ".length());
            assertFalse(state + " names nothing: " + seg, words.isEmpty());
            Character first = words.charAt(0);
            assertTrue(state + " is not capitalized: " + seg,
                       Character.isUpperCase(first) || !Character.isLetter(first));
        }
    }

    /**
     * <p>The two stages a SessionConfirmed is valid in buy nothing either. A confirmation
     * that arrived on schedule says only that the handshake was on schedule, and the reason
     * beside the segment is the finding - 190 of the 198 corrupt-confirmation rows on one live
     * router in 3h19m were an address-family fault with a stage named beside them.
     */
    @Test
    public void anOnScheduleConfirmationAddsNoSegment() {
        assertEquals("", InboundEstablishState2.stageSegment(InboundState.IB_STATE_CREATED_SENT));
        assertEquals("", InboundEstablishState2.stageSegment(
                     InboundState.IB_STATE_CONFIRMED_PARTIALLY));
    }

    /**
     * <p>A confirmation that arrived after the session was complete is the case where the
     * stage is the fault, and the only one of the 198 that has to keep its segment - read
     * after {@code fail()}, it would have been suppressed along with the restatement.
     */
    @Test
    public void aConfirmationInTheWrongStageKeepsTheStage() {
        String seg = InboundEstablishState2.stageSegment(InboundState.IB_STATE_COMPLETE);
        assertTrue("the stage is the finding: " + seg, seg.contains("Session complete"));
    }

    /**
     * <p>The retry-waiting stage is the one a reader acts on - it says the peer had already
     * been sent a retry when the confirmation arrived - so it has to survive.
     */
    @Test
    public void theRetryWaitingStageSurvives() {
        String seg = InboundEstablishState2.stageSegment(InboundState.IB_STATE_RETRY_SENT);
        assertTrue(seg, seg.contains("Retry sent, waiting for a new request"));
    }

    /**
     * <p>The composed peer line for a handshake that was already failing: the address, and
     * nothing else. The measured row spent its second line on the peer and the restated
     * stage and put the reason on a third; without the stage the peer line is the address
     * alone and the reason moves up beside it.
     */
    @Test
    public void aFailedHandshakesPeerLineIsTheAddressAlone() {
        String peer = "Peer: 78.17.70.7:3339";
        String line = peer + InboundEstablishState2.stageSegment(InboundState.IB_STATE_FAILED);
        assertFalse("the arrow restated: " + line, line.contains("State:"));
        assertFalse("the stage words left over: " + line,
                    line.contains("failing the session"));
        assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
    }

    /**
     * <p>The width the restatement was costing. An IPv6 peer address carrying the longest
     * stage words in the table runs past the column the rest of the family keeps to, and the
     * address cannot be cut to make it fit - it is an indivisible value. Dropping the stage
     * a refusal row already states is what keeps the line inside, and the address stays
     * whole.
     */
    @Test
    public void anIPv6PeerFitsOnceTheRestatedStageIsGone() {
        String peer = "Peer: 2001:db8:1a2b:3c4d:5e6f:7a8b:9c0d:1e2f:15476";
        String longest = InboundEstablishState2.stageSegment(
                             InboundState.IB_STATE_REQUEST_RECEIVED);
        String withStage = peer + longest;
        assertTrue("the stage is what pushed it over: " + withStage,
                   withStage.length() > MAX_LINE);
        String line = peer + InboundEstablishState2.stageSegment(InboundState.IB_STATE_FAILED);
        assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        assertTrue("the address is not cut: " + line,
                   line.contains("2001:db8:1a2b:3c4d:5e6f:7a8b:9c0d:1e2f:15476"));
    }
}
