package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the hard retransmit budget decision for resend give-up.
 *
 * <p>{@link Connection#hardResendBudgetExceeded(int, int, int)} decides whether
 * a packet has been sent enough times to give up. Resends tagged as
 * soft-failure-triggered (NO_TUNNELS / EXPIRED / LOCAL) are subtracted from the
 * total because such a message never reached the tunnel fabric and is therefore
 * not evidence of on-wire loss. Without the exemption, a tunnel handover that
 * outlives {@code maxResends} router-side soft failures aborts a healthy long
 * stream (the 30-storm kill observed on long-lived transfers).
 * <p>{@link Connection#fastRetxClosesConnection(boolean, int, int, boolean, int)}
 * applies the same exemption to the fast-retransmit path and adds the resume rule:
 * a stream that has acknowledged data is not closed there, only re-sent.
 *
 * @since 0.9.71+
 */
public class ConnectionHardResendBudgetTest {

    // ---- hardResendBudgetExceeded ----

    /** <p>Exactly the budget of hard sends is not exceeded (strict inequality). */
    @Test
    public void testAtBudgetBoundaryNotExceeded() {
        assertFalse(Connection.hardResendBudgetExceeded(30, 0, 30));
        assertFalse(Connection.hardResendBudgetExceeded(1, 0, 1));
        assertFalse(Connection.hardResendBudgetExceeded(0, 0, 30));
    }

    /** <p>One past the budget is exceeded. */
    @Test
    public void testBeyondBudgetExceeded() {
        assertTrue(Connection.hardResendBudgetExceeded(31, 0, 30));
        assertTrue(Connection.hardResendBudgetExceeded(6, 0, 5));
    }

    /** <p>Soft-failure resends do not consume the hard budget. */
    @Test
    public void testSoftResendsOffsetBudget() {
        // a pure soft storm never gives up regardless of total sends
        assertFalse(Connection.hardResendBudgetExceeded(100, 70, 30));
        assertFalse(Connection.hardResendBudgetExceeded(60, 31, 30));
        // 60 sends, 30 of them soft -> 30 hard sends, exactly at budget
        assertFalse(Connection.hardResendBudgetExceeded(60, 30, 30));
    }

    /** <p>Hard sends past the budget still give up even with many soft resends. */
    @Test
    public void testHardSendsBeyondBudgetExceeded() {
        // 31 hard sends among 61 total (30 soft) exceeds the budget
        assertTrue(Connection.hardResendBudgetExceeded(61, 30, 30));
    }

    /** <p>Soft accounting clamped at zero: soft &gt; total cannot undercount below 0. */
    @Test
    public void testSoftOvercountClampedToZero() {
        assertFalse(Connection.hardResendBudgetExceeded(5, 6, 30));
        assertFalse(Connection.hardResendBudgetExceeded(5, 500, 30));
    }

    /** <p>Degenerate budgets: any positive hard send exceeds a zero/negative budget. */
    @Test
    public void testDegenerateBudget() {
        assertTrue(Connection.hardResendBudgetExceeded(1, 0, 0));
        assertTrue(Connection.hardResendBudgetExceeded(1, 0, -1));
        assertFalse(Connection.hardResendBudgetExceeded(0, 0, 0));
        assertFalse(Connection.hardResendBudgetExceeded(0, 1, 0));
    }

    /** <p>First send is not soft: hard count equals total when nothing soft occurred. */
    @Test
    public void testNoSoftSendsHardEqualsTotal() {
        for (int n = 0; n <= 3; n++) {
            assertEquals(n > 30, Connection.hardResendBudgetExceeded(n, 0, 30));
        }
    }

    // ---- fastRetxClosesConnection ----

    /**
     * <p>An established stream is not closed by the fast-retransmit path once its
     * budget is used up. The retransmit pass deliberately keeps such a stream
     * alive - an acknowledged byte means a hole in one path, not a dead
     * destination - and the fast path closed it anyway: 7 hard closes in 60 minutes
     * on a live router, each after 5-28 tunnel rotations had already been spent
     * trying to recover it.
     */
    @Test
    public void testEstablishedStreamResumesPastBudget() {
        assertFalse(Connection.fastRetxClosesConnection(false, 31, 0, true, 30));
        assertFalse(Connection.fastRetxClosesConnection(false, 500, 0, true, 30));
    }

    /** <p>A connect that has acknowledged nothing has nothing to resume, so it ends. */
    @Test
    public void testConnectPhaseStillGivesUp() {
        assertTrue(Connection.fastRetxClosesConnection(false, 31, 0, false, 30));
        assertFalse(Connection.fastRetxClosesConnection(false, 30, 0, false, 30));
    }

    /**
     * <p>Resends the router asked for after a soft failure never reached the fabric,
     * so they do not consume the budget here either - the same exemption the
     * retransmit pass and the SYN give-up already apply.
     */
    @Test
    public void testSoftResendsDoNotConsumeTheFastPathBudget() {
        assertFalse(Connection.fastRetxClosesConnection(false, 100, 70, false, 30));
        // 31 hard sends among 61, connect phase: the budget is what binds
        assertTrue(Connection.fastRetxClosesConnection(false, 61, 30, false, 30));
    }

    /**
     * <p>A CLOSE packet keeps the old behaviour: teardown must terminate, and the
     * dedicated close-resend cap at the call site is what bounds it.
     */
    @Test
    public void testClosePacketStillTearsDown() {
        assertTrue(Connection.fastRetxClosesConnection(true, 31, 0, true, 30));
        // but not before the budget is used up
        assertFalse(Connection.fastRetxClosesConnection(true, 30, 0, true, 30));
    }

    /** <p>Under budget nothing closes, whatever else is true. */
    @Test
    public void testUnderBudgetNeverCloses() {
        assertFalse(Connection.fastRetxClosesConnection(false, 0, 0, false, 30));
        assertFalse(Connection.fastRetxClosesConnection(true, 1, 0, false, 30));
        assertFalse(Connection.fastRetxClosesConnection(true, 2, 5, true, 30));
    }
}
