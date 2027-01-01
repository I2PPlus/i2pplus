package net.i2p.router.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * <p>The rows the bandwidth limiter writes when it serves a request.
 * <p>The grant row put the request in the middle of its sentence - "Granting inbound request
 * Req: 4211 priority: 5 12000/12000 bytes fully (waited 43ms) pending 7" - 118 columns, with the
 * wait and the queue size, the two numbers that say whether the limiter is the bottleneck, past
 * the end of the page. The request's own text was one 45-character run, so nothing could break
 * inside it, and the waits ran in bare milliseconds.
 *
 * @since 0.9.72+
 */
public class BandwidthGrantRowTest {

    /**
     * <p>A fixture group for the bandwidth grant rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public BandwidthGrantRowTest() {}

    /**
     * <p>The request as {@code SimpleRequest.segments()} labels it - the class is private to
     * the limiter, so the row test carries its segments.
     *
     * @return the three labelled segments, never null
     */
    private static List<String> request() {
        return Arrays.asList("Request: 4211", "Priority: 5",
                             "Granted: 12000 of 12000 bytes");
    }

    /**
     * <p>The live fixture: a full inbound grant, a 43ms wait and seven requests queued. The
     * finding and the wait share the head line, the request is labelled by its own parts, and
     * no line runs past the page.
     */
    @Test
    public void theMeasuredGrantRowStaysInsideThePage() {
        String row = FIFOBandwidthLimiter.fullGrantRow("inbound", request(), 43L, 7, -1);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Granting an inbound request in full"));
        assertTrue(row, row.contains("Waited: 43ms"));
        assertTrue(row, row.contains("Pending requests: 7"));
        assertTrue(row, row.contains("Granted: 12000 of 12000 bytes"));
        assertTrue(row, !row.contains("Req: "));
    }

    /**
     * <p>A wait over a minute is a duration with a unit, not a five-digit millisecond run,
     * and the longest wait in the queue rides beside the queue size only when the caller has
     * one to report.
     */
    @Test
    public void theWaitsCarryUnitsAndTheLongestIsOptional() {
        String with = FIFOBandwidthLimiter.fullGrantRow("outbound", request(), 92_000L, 3,
                                                        191_000L);
        assertTrue(with, with.contains("Waited: 92s"));
        assertTrue(with, with.contains("Longest wait: 3m"));
        String without = FIFOBandwidthLimiter.fullGrantRow("inbound", request(), 5L, 0, -1);
        assertTrue(without, !without.contains("Longest wait:"));
    }

    /**
     * <p>A partial grant says how much went and whether it finished the request; the two
     * cases used to differ only in a clause past the end of the line.
     */
    @Test
    public void aPartialGrantSaysWhetherItFinishedTheRequest() {
        String partial = FIFOBandwidthLimiter.partialGrantRow(4096, "inbound", false, request(),
                                                              120L, 4, 340L);
        String done = FIFOBandwidthLimiter.partialGrantRow(4096, "inbound", true, request(),
                                                           120L, 4, 340L);
        assertTrue(partial, partial.startsWith("Allocating 4096 bytes inbound as a partial grant"));
        assertTrue(done, done.startsWith("Allocating 4096 bytes inbound to finish a partial grant"));
        for (String line : partial.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(partial, partial.contains("Longest wait: 340ms"));
    }

    /**
     * <p>An aborted request is dropped by the limiter because the connection stopped wanting
     * it, and the row says how long it waited for nothing.
     */
    @Test
    public void anAbortedRequestReportsItsWait() {
        String row = FIFOBandwidthLimiter.abortRow("outbound", request(), 15_000L, 2);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Aborting an outbound request -> Dropping it"));
        assertTrue(row, row.contains("Waited: 15s"));
        assertTrue(row, row.contains("Pending requests: 2"));
    }
}
