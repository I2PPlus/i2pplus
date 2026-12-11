package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;

import org.junit.Test;

/**
 * <p>Splitting a message's lifetime into the wait before a transport took it and
 * the time it then spent on that transport's queue.
 *
 * <p>{@code transport.sendProcessingTime} records the whole lifetime, so a
 * controller that reads it cannot tell a runner shortage from a full transport
 * send queue, and the two have opposite fixes: one wants more runners, the other
 * wants fewer jobs handed to a queue that is already behind. The split is only
 * possible when the transport stamped the handoff, so the unknown case has to be
 * a value that cannot be mistaken for a measurement — a recorded 0 would read as
 * "did not wait at all".
 *
 * @since 0.9.72+
 */
public class TransportHandoffSplitTest {

    /**
     * <p>Calls the split; it holds nothing of its own.
     */
    public TransportHandoffSplitTest() {
    }

    /**
     * <p>The two halves add back up to the lifetime, which is the whole point of
     * recording one of them separately.
     */
    @Test
    public void theTwoHalvesAddUpToTheLifetime() {
        long lifetime = 4000;
        long queueTime = 3900;
        long handoff = TransportImpl.handoffDelay(lifetime, queueTime);
        assertEquals("a message that waited 100ms to be taken and 3900ms on the queue",
                     100, handoff);
        assertEquals("the halves must account for the whole lifetime",
                     lifetime, handoff + queueTime);
    }

    /**
     * <p>The two cases the composite cannot tell apart, and gets wrong in opposite
     * directions. Both report a 4s send delay; only one of them is a queue
     * problem a runner can answer.
     */
    @Test
    public void theSameSendDelayWithDifferentCausesSplitsDifferently() {
        assertTrue("a transport queue that is full is not a runner shortage",
                   TransportImpl.handoffDelay(4000, 3900) < 1000);
        assertTrue("a message that sat unclaimed before any transport took it is",
                   TransportImpl.handoffDelay(4000, 10) > 3000);
    }

    /**
     * <p>No handoff stamp is reported as unknown, not as zero. The caller passes
     * the lifetime as the queue time when no transport stamped the handoff, so
     * the difference would be 0 — and a 0 in a rate stat reads as a message that
     * was handed over instantly, which is the opposite of unmeasured.
     */
    @Test
    public void anUnstampedHandoffIsUnknownNotZero() {
        assertEquals("the caller marks the split unknown by passing the lifetime",
                     -1, TransportImpl.handoffDelay(4000, 4000));
        assertEquals("a lifetime of nothing is still not a measurement",
                     -1, TransportImpl.handoffDelay(0, 0));
    }

    /**
     * <p>A queue time past the lifetime, or below zero, is clock skew rather than
     * a negative wait, and a negative value in a rate stat is bucketed into the
     * past and silently skews the average.
     */
    @Test
    public void aSplitThatWouldBeNegativeIsUnknown() {
        assertEquals(-1, TransportImpl.handoffDelay(100, 101));
        assertEquals(-1, TransportImpl.handoffDelay(100, -1));
        assertEquals(-1, TransportImpl.handoffDelay(100, Long.MIN_VALUE));
    }

    /**
     * <p>A message taken at the instant the send completed waited its whole
     * lifetime before the handoff, and that is a real measurement, not a
     * missing one.
     */
    @Test
    public void aHandoffAtCompletionIsTheWholeLifetime() {
        assertEquals(4000, TransportImpl.handoffDelay(4000, 0));
    }

    /**
     * <p>The split has exactly the two measurements it is made of. A third input
     * would mean the number is no longer the difference between a lifetime and
     * a queue time, and the reason for recording it — that a runner can shorten
     * one half and not the other — would be lost.
     */
    @Test
    public void theSplitTakesOnlyTheTwoMeasurements() {
        int found = 0;
        for (Method m : TransportImpl.class.getDeclaredMethods()) {
            if ("handoffDelay".equals(m.getName())) {
                found++;
                Class<?>[] params = m.getParameterTypes();
                assertEquals("handoffDelay() takes the lifetime and the queue time",
                             2, params.length);
                for (Class<?> p : params) {
                    assertEquals("both halves are durations, not levels", long.class, p);
                }
            }
        }
        assertEquals("handoffDelay() is the decision that makes the split", 1, found);
    }
}
