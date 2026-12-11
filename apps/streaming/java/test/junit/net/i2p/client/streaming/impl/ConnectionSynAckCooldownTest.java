package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The cooldown a peer serves after it fails to acknowledge our SYN-ACK.
 * <p>A peer that never ACKs retries as soon as we close, and every retry buys the
 * whole handshake window again: measured on a live router, 1,036 SYN-ACK give-ups
 * in 30 minutes, 62 of them from a single peer, each one 8 sends over 16s, with
 * nothing learned between the attempts. Refusing the next SYN at the door moves
 * the pace to the peer's retry cadence instead of our resend budget - so the
 * window has to be at least as long as the handshake it replaces, and it has to
 * expire on its own.
 * <p>A single give-up does not arm it. 31 give-ups in a later 54-minute window
 * were spread over 30 different peers, one each, every one of them a peer this
 * router could reach and had just been sent data - a temporary hole on our side,
 * which refusing would turn into an outage we caused. Only a peer that fails
 * twice at the spacing {@link ConnectionManager#recordFailure} requires to call
 * them separate events is refused, and that is the peer that is stuck on a dead
 * return path or scanning us.
 */
public class ConnectionSynAckCooldownTest {

    /** <p>The configured base: {@code i2p.streaming.synAckCooldownMs}. */
    private static final long BASE_MS = 30 * 1000L;

    /** <p>The ceiling the escalating window may reach. */
    private static final long CEILING_MS = 10 * 60 * 1000L;

    /** <p>The measured handshake window a give-up spends. */
    private static final long MEASURED_WINDOW_MS = 16 * 1000L;

    private static final long NOW = 1_764_000_000_000L;

    /** <p>A peer with no failure record is never refused. */
    @Test
    public void aPeerThatHasNeverFailedIsAllowed() {
        assertFalse(ConnectionManager.synAckCooldownActive(null, NOW, BASE_MS));
    }

    /** <p>A disabled cooldown allows every handshake, whatever the record says. */
    @Test
    public void aDisabledCooldownAllowsEveryHandshake() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        record = ConnectionManager.recordFailure(record, NOW + BASE_MS, false, BASE_MS);
        assertFalse(ConnectionManager.synAckCooldownActive(record, NOW + BASE_MS, 0));
        assertFalse("and the same for a negative window",
                    ConnectionManager.synAckCooldownActive(record, NOW + BASE_MS, -1));
    }

    /**
     * <p>One give-up is a path problem, not a peer problem, so it refuses nothing:
     * the peer gets a full handshake window again on its next SYN.
     */
    @Test
    public void aSingleGiveUpRefusesNothing() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        assertEquals(1, record[1]);
        assertFalse("not immediately",
                    ConnectionManager.synAckCooldownActive(record, NOW, BASE_MS));
        assertFalse("and not at the end of the window either",
                    ConnectionManager.synAckCooldownActive(record, NOW + BASE_MS - 1, BASE_MS));
    }

    /**
     * <p>The second spaced give-up arms the cooldown for the base window, and the
     * refusal expires by itself at the end of it.
     */
    @Test
    public void theSecondGiveUpRefusesForOneBaseWindow() {
        long[] first = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        long[] second = ConnectionManager.recordFailure(first, NOW + BASE_MS, false, BASE_MS);
        assertEquals(2, second[1]);
        long now = NOW + BASE_MS;
        assertTrue(ConnectionManager.synAckCooldownActive(second, now, BASE_MS));
        assertTrue("still refused one ms before the window ends",
                   ConnectionManager.synAckCooldownActive(second, now + BASE_MS - 1, BASE_MS));
        assertFalse("and allowed once it has run",
                    ConnectionManager.synAckCooldownActive(second, now + BASE_MS, BASE_MS));
    }

    /**
     * <p>Two give-ups inside one spacing window are one event, and one event must not
     * refuse anybody: a browser whose six asset streams all died in the same stall
     * is a demonstrably alive peer.
     */
    @Test
    public void aBurstOfGiveUpsNeverArmsTheCooldown() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        for (int i = 1; i < 6; i++) {
            record = ConnectionManager.recordFailure(record, NOW + i * 1000L, false, BASE_MS);
        }
        assertEquals(1, record[1]);
        assertFalse(ConnectionManager.synAckCooldownActive(record, NOW + 5000L, BASE_MS));
    }

    /**
     * <p>The arm threshold is two, not one and not three: one punishes a temporary
     * hole on our own side, and three makes a peer buy three full handshake
     * windows before the refusal starts.
     */
    @Test
    public void theArmThresholdIsTwoGiveUps() {
        assertEquals(2, ConnectionManager.SYN_ACK_ARM_STRIKES);
    }

    /**
     * <p>The base has to cover the window the failure cost, or the cooldown is paid
     * back in full by the very next attempt and nothing is saved.
     */
    @Test
    public void theBaseWindowOutlastsTheHandshakeItReplaces() {
        assertTrue("base " + BASE_MS + "ms must exceed the measured " + MEASURED_WINDOW_MS + "ms",
                   BASE_MS > MEASURED_WINDOW_MS);
    }

    /** <p>Consecutive failures double the window, up to the ceiling. */
    @Test
    public void consecutiveGiveUpsDoubleTheWindow() {
        long[] first = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        long[] second = ConnectionManager.recordFailure(first, NOW + BASE_MS, false, BASE_MS);
        long[] third = ConnectionManager.recordFailure(second, NOW + 2 * BASE_MS, false, BASE_MS);
        assertEquals(3, third[1]);
        long window = ConnectionManager.destCooldownMs((int) third[1], BASE_MS, CEILING_MS);
        assertEquals(4 * BASE_MS, window);
        long now = NOW + 2 * BASE_MS;
        assertTrue("the third failure is still refused two base windows later",
                   ConnectionManager.synAckCooldownActive(third, now + 2 * BASE_MS, window));
        assertFalse("and no longer once the doubled window has run",
                    ConnectionManager.synAckCooldownActive(third, now + window, window));
    }

    /**
     * <p>A burst of give-ups is one failure, not several: six browser assets from one
     * page all die in the same stall, and counting each one would lock a
     * demonstrably alive peer out for minutes.
     */
    @Test
    public void aBurstOfGiveUpsIsOneFailure() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        for (int i = 1; i < 6; i++) {
            record = ConnectionManager.recordFailure(record, NOW + i * 1000L, false, BASE_MS);
        }
        assertEquals("six give-ups inside one window are one strike", 1, record[1]);
        assertEquals("so the window stays at the base", BASE_MS,
                     ConnectionManager.destCooldownMs((int) record[1], BASE_MS, CEILING_MS));
    }

    /**
     * <p>The record must stop being worth keeping once it can no longer arm any
     * window, or a peer that moved on is refused forever.
     */
    @Test
    public void aRecordOlderThanAnyWindowItCouldArmIsDropped() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        assertFalse(ConnectionManager.failureRecordExpired(record[0], NOW + BASE_MS, CEILING_MS));
        assertTrue(ConnectionManager.failureRecordExpired(record[0], NOW + CEILING_MS + 1,
                                                         CEILING_MS));
    }

    /**
     * <p>A handshake failure is not a stream death: the third element of the record
     * says a later connect success may forget it, which is what keeps one bad
     * handshake from pricing every future connect to that peer.
     */
    @Test
    public void aHandshakeFailureIsForgottenOnALaterSuccess() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        assertTrue(ConnectionManager.forgetsOnConnectSuccess(record));
        long[] streamDeath = ConnectionManager.recordFailure(null, NOW, true, BASE_MS);
        assertFalse("a stream that died after it established is not",
                    ConnectionManager.forgetsOnConnectSuccess(streamDeath));
    }
}
