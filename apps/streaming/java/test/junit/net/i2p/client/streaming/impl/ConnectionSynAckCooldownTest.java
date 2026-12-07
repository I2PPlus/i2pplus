package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The cooldown a peer serves after it fails to acknowledge our SYN-ACK.
 * <p>A peer that never ACKs retries as soon as we close, and every retry buys the
 * whole handshake window again: measured on a live router, 1,036 SYN-ACK give-ups
 * in 30 minutes, 62 of them from a single peer, each one 8 sends over 16s, with
 * nothing learned between the attempts. Refusing the next SYN at the door moves
 * the pace to the peer's retry cadence instead of our resend budget - so the
 * window has to be at least as long as the handshake it replaces, and it has to
 * expire on its own.
 */
public class ConnectionSynAckCooldownTest {

    /** The configured base: {@code i2p.streaming.synAckCooldownMs}. */
    private static final long BASE_MS = 30 * 1000L;

    /** The ceiling the escalating window may reach. */
    private static final long CEILING_MS = 10 * 60 * 1000L;

    /** The measured handshake window a give-up spends. */
    private static final long MEASURED_WINDOW_MS = 16 * 1000L;

    private static final long NOW = 1_764_000_000_000L;

    /** A peer with no failure record is never refused. */
    @Test
    public void aPeerThatHasNeverFailedIsAllowed() {
        assertFalse(ConnectionManager.synAckCooldownActive(null, NOW, BASE_MS));
    }

    /** A disabled cooldown allows every handshake, whatever the record says. */
    @Test
    public void aDisabledCooldownAllowsEveryHandshake() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        assertFalse(ConnectionManager.synAckCooldownActive(record, NOW, 0));
        assertFalse("and the same for a negative window",
                    ConnectionManager.synAckCooldownActive(record, NOW, -1));
    }

    /**
     * The first give-up refuses the next handshake for the base window, and the
     * refusal expires by itself at the end of it.
     */
    @Test
    public void theFirstGiveUpRefusesForOneBaseWindow() {
        long[] record = ConnectionManager.recordFailure(null, NOW, false, BASE_MS);
        assertTrue(ConnectionManager.synAckCooldownActive(record, NOW, BASE_MS));
        assertTrue("still refused one ms before the window ends",
                   ConnectionManager.synAckCooldownActive(record, NOW + BASE_MS - 1, BASE_MS));
        assertFalse("and allowed once it has run",
                    ConnectionManager.synAckCooldownActive(record, NOW + BASE_MS, BASE_MS));
    }

    /**
     * The base has to cover the window the failure cost, or the cooldown is paid
     * back in full by the very next attempt and nothing is saved.
     */
    @Test
    public void theBaseWindowOutlastsTheHandshakeItReplaces() {
        assertTrue("base " + BASE_MS + "ms must exceed the measured " + MEASURED_WINDOW_MS + "ms",
                   BASE_MS > MEASURED_WINDOW_MS);
    }

    /** Consecutive failures double the window, up to the ceiling. */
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
     * A burst of give-ups is one failure, not several: six browser assets from one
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
     * The record must stop being worth keeping once it can no longer arm any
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
     * A handshake failure is not a stream death: the third element of the record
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
