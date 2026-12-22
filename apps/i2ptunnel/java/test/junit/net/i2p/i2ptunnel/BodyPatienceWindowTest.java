package net.i2p.i2ptunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How long a body transfer waits on a stream that is still trying.
 * <p>A 25 MB download was cut off at 1,231,701 bytes by a 30s read timeout while the
 * streaming connection underneath it was still retransmitting - streaming holds an
 * unacked packet for 90s by default and rotates the outbound tunnel partway through
 * that - and the resume that would have finished the body was refused because the
 * browser had hung up. The transfer was abandoned by the layer with the shortest
 * timer, not by the layer that knew whether the data could still arrive. These tests
 * pin the ordering: the body's patience comes from the transport's own budget, it
 * shrinks as the silence already observed grows, and it never exceeds the
 * first-response deadline.
 *
 * @since 0.9.72+
 */
public class BodyPatienceWindowTest {

    /** <p>Runs the rules; they hold no state. */
    public BodyPatienceWindowTest() {}

    /**
     * <p>Fresh silence gets the transport's whole budget plus the rotation margin, so a
     * stream that has not yet spent anything on retransmission is not given a shorter
     * lease than the transport has already agreed to.
     */
    @Test
    public void aFreshStallGetsTheTransportBudget() {
        assertEquals(I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS + I2PTunnelRunner.BODY_PATIENCE_MARGIN_MS,
                     I2PTunnelRunner.bodyPatienceWindowMs(
                         I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS, 0));
    }

    /**
     * <p>The window is what the transport has <i>left</i>: silence already spent on
     * retransmission is not budgeted twice, or the transfer would outlive the stream it
     * is waiting on.
     */
    @Test
    public void theWindowShrinksAsTheSilenceGrows() {
        long giveup = I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS;
        long margin = I2PTunnelRunner.BODY_PATIENCE_MARGIN_MS;
        assertEquals(giveup - 30000 + margin, I2PTunnelRunner.bodyPatienceWindowMs(giveup, 30000));
        assertTrue("shorter than the fresh window",
                   I2PTunnelRunner.bodyPatienceWindowMs(giveup, 60000) <
                   I2PTunnelRunner.bodyPatienceWindowMs(giveup, 0));
    }

    /**
     * <p>Past the budget plus the margin there is nothing left to wait for - the transport
     * has given up on the packet - so the transfer truncates immediately rather than
     * parking a runner thread on a dead stream.
     */
    @Test
    public void aSpentBudgetWaitsForNothing() {
        long giveup = I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS;
        long margin = I2PTunnelRunner.BODY_PATIENCE_MARGIN_MS;
        assertEquals(0, I2PTunnelRunner.bodyPatienceWindowMs(giveup, giveup + margin));
        assertEquals(0, I2PTunnelRunner.bodyPatienceWindowMs(giveup, giveup + margin + 60000));
    }

    /**
     * <p>A clock that went backwards cannot make the window longer than the budget, and a
     * transport with the give-up disabled (0 or less) means no waiting at all.
     */
    @Test
    public void negativeSilenceAndDisabledBudgetsAreSafe() {
        long giveup = I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS;
        assertEquals(giveup + I2PTunnelRunner.BODY_PATIENCE_MARGIN_MS,
                     I2PTunnelRunner.bodyPatienceWindowMs(giveup, -120000));
        assertEquals(0, I2PTunnelRunner.bodyPatienceWindowMs(0, 0));
        assertEquals(0, I2PTunnelRunner.bodyPatienceWindowMs(-1, 0));
    }

    /**
     * <p>A long operator-set budget cannot park the transfer past the first-response
     * deadline, the one bound the runner already promises the browser.
     */
    @Test
    public void theWindowNeverExceedsTheResponseDeadline() {
        long window = I2PTunnelRunner.bodyPatienceWindowMs(20 * 60 * 1000L, 0);
        assertEquals(I2PTunnelRunner.INITIAL_RESPONSE_TIMEOUT_MS, window);
        assertTrue("never past the deadline",
                   window <= I2PTunnelRunner.INITIAL_RESPONSE_TIMEOUT_MS);
    }

    /**
     * <p>The ordering that caused the truncation, pinned as an inequality: the body's
     * patience is never shorter than the transport's stall budget when the silence is
     * fresh, so the app layer cannot end a transfer the transport is still recovering.
     */
    @Test
    public void theBodyNeverGivesUpBeforeTheTransport() {
        long giveup = I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS;
        assertTrue("patience must cover the transport budget",
                   I2PTunnelRunner.bodyPatienceWindowMs(giveup, 0) >= giveup);
        assertTrue("the restated default matches streaming's",
                   I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS == 90 * 1000);
    }

    /**
     * <p>One wait per transfer: the wait spends no resume attempt, so without this a
     * transfer that stalls every window would run forever.
     */
    @Test
    public void onlyOneWaitPerTransfer() {
        long window = I2PTunnelRunner.bodyPatienceWindowMs(
            I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS, 0);
        assertTrue(I2PTunnelRunner.mayWaitOutLiveStream(true, false, window));
        assertFalse("second stall in the same transfer truncates",
                    I2PTunnelRunner.mayWaitOutLiveStream(true, true, window));
    }

    /**
     * <p>A closed stream has nothing left to deliver and a zero window has no time on it,
     * so both fall through to the truncation row instead of blocking in a read.
     */
    @Test
    public void noWaitOnAClosedStreamOrAZeroWindow() {
        long window = I2PTunnelRunner.bodyPatienceWindowMs(
            I2PTunnelRunner.DEFAULT_STALL_GIVEUP_MS, 0);
        assertFalse(I2PTunnelRunner.mayWaitOutLiveStream(false, false, window));
        assertFalse(I2PTunnelRunner.mayWaitOutLiveStream(true, false, 0));
    }

    /**
     * <p>An operator who widens or narrows streaming's stall budget moves the body's
     * patience with it; an unset or unreadable value keeps the default this class restates.
     */
    @Test
    public void theBudgetComesFromTheSharedProperty() {
        assertEquals(45000, I2PTunnelRunner.stallGiveupMs("45000", 90000));
        assertEquals("whitespace tolerated", 45000, I2PTunnelRunner.stallGiveupMs(" 45000 ", 90000));
        assertEquals(90000, I2PTunnelRunner.stallGiveupMs(null, 90000));
        assertEquals(90000, I2PTunnelRunner.stallGiveupMs("ninety seconds", 90000));
    }

    /**
     * <p>The property name is the whole contract between the two modules - i2ptunnel does
     * not compile against streaming, so a typo here silently reverts the body's patience
     * to the default no matter what the operator configures.
     */
    @Test
    public void thePropertyNameMatchesStreamings() {
        assertEquals("i2p.streaming.stallGiveupMs", I2PTunnelRunner.PROP_STALL_GIVEUP_MS);
        assertEquals("the same name the IRC tunnel restates",
                     I2PTunnelIRCClient.PROP_STALL_GIVEUP_MS, I2PTunnelRunner.PROP_STALL_GIVEUP_MS);
    }

    /**
     * <p>A disabled budget is honoured as no waiting rather than falling back to the
     * default - the property is how streaming itself is told to stop recovering, and a
     * patience window invented here would outlive that decision.
     */
    @Test
    public void aDisabledBudgetIsNotReplacedByTheDefault() {
        assertEquals(0, I2PTunnelRunner.stallGiveupMs("0", 90000));
        assertEquals(0, I2PTunnelRunner.stallGiveupMs("-1", 90000));
        assertEquals(0, I2PTunnelRunner.bodyPatienceWindowMs(
            I2PTunnelRunner.stallGiveupMs("0", 90000), 0));
    }

    /**
     * <p>The silence is read when the resume is attempted, not when it comes back.
     *
     * <p>The regression: the caller measured the body's silence after {@code reconnect()}
     * returned, so the reconnect attempt - this proxy's own connect ladder, measured at up
     * to 51s for one request - was charged to the transport's stall budget. A stream quiet
     * for 30s against a 90s budget and a 15s margin should be given the whole 75s; measured
     * after a 45s attempt it was given 30s. On a live router the window came out at 29-37s
     * and 42 refused resumes were declined for 21 that were granted.
     */
    @Test
    public void theSilenceIsMeasuredWhenTheResumeStarts() {
        long lastByte = 1_700_000_000_000L;
        long whenAttempted = lastByte + 30 * 1000L;
        long whenItReturned = whenAttempted + 45 * 1000L;

        long atAttempt = I2PTunnelRunner.bodySilenceMs(lastByte, whenAttempted);
        long afterAttempt = I2PTunnelRunner.bodySilenceMs(lastByte, whenItReturned);
        assertEquals("the stream was silent for 30s when the resume began",
                     30 * 1000L, atAttempt);
        assertEquals(75 * 1000L, I2PTunnelRunner.bodyPatienceWindowMs(90 * 1000L, atAttempt));
        assertEquals("measuring after the attempt spends 45s of the window on the attempt",
                     30 * 1000L,
                     I2PTunnelRunner.bodyPatienceWindowMs(90 * 1000L, afterAttempt));
    }

    /**
     * <p>A transfer that has taken no body byte yet has no silence to be patient about, and
     * a clock that reads earlier than the stamp must not manufacture a negative one.
     */
    @Test
    public void noBodyBytesMeansNoSilence() {
        assertEquals(0, I2PTunnelRunner.bodySilenceMs(0, 1_700_000_000_000L));
        assertEquals(0, I2PTunnelRunner.bodySilenceMs(-1, 1_700_000_000_000L));
        assertEquals("a clock step backwards is no silence, not a negative one",
                     0, I2PTunnelRunner.bodySilenceMs(1_700_000_000_000L,
                                                      1_699_990_000_000L));
    }
}
