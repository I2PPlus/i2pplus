package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;

/**
 * <p>What the router says when it schedules the job that handles an incoming reply.
 *
 * <p>The record ran 852 times in eleven minutes and reported the class of the
 * message registry's wrapper - {@code OutNetMessage}, the same word on every line
 * - instead of the message the router had sent and was waiting for. It also wrapped
 * the job in parentheses and its id in brackets, the one form the console log
 * viewer parses as a hash, so {@code ([Job 20724317] FloodOnlyLookupMatchJob)}
 * rendered as dead text with a broken link inside it.
 *
 * @since 0.9.72+
 */
public class ReplyJobLineTest {

    /** <p>The router context the job and the registry entry need. */
    private final RouterContext _ctx;

    /**
     * <p>Builds a context for the job and the outbound message.
     */
    public ReplyJobLineTest() {
        _ctx = RouterTestHelper.newContext();
    }

    /** <p>A job of a distinct class, as the job queue hands one over. */
    private static class MatchJob extends JobImpl {
        /**
         * <p>Registers the job with the context.
         *
         * @param ctx the router context
         */
        MatchJob(RouterContext ctx) {
            super(ctx);
        }

        /**
         * <p>Does nothing - the line is built before the job runs.
         */
        @Override
        public void runJob() {
        }

        /**
         * <p>Names the job for the job queue's own reports.
         *
         * @return the job's name
         */
        @Override
        public String getName() {
            return "MatchJob";
        }
    }

    /** <p>A peer hash with predictable bytes. */
    private static Hash peerHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i + 1);}
        return new Hash(data);
    }

    /**
     * <p>Builds the record under test.
     *
     * @param original the message we sent, wrapped as the registry holds it
     * @return the record for scheduling that message's reply job
     */
    private String line(OutNetMessage original) {
        I2NPMessage reply = new DatabaseStoreMessage(_ctx);
        reply.setUniqueId(98765L);
        return InNetMessagePool.replyJobLine(new MatchJob(_ctx), original, reply, peerHash());
    }

    /**
     * <p>The message we were waiting for is named by its own class, not by the class
     * of the registry's wrapper - a line that says {@code OutNetMessage} on every
     * pass says nothing at all.
     */
    @Test
    public void theOriginalMessageIsTheMessageNotTheWrapper() {
        DatabaseLookupMessage sent = new DatabaseLookupMessage(_ctx);
        String s = line(new OutNetMessage(_ctx, sent, 0, 0, null));
        assertTrue(s, s.contains("* Original message: DatabaseLookupMessage"));
        assertFalse(s, s.contains("OutNetMessage"));
    }

    /**
     * <p>A registry placeholder with no message says so instead of printing the
     * wrapper's class or a bare null.
     */
    @Test
    public void aPlaceholderSaysThereIsNoMessage() {
        String s = line(new OutNetMessage(_ctx));
        assertTrue(s, s.contains("* Original message: null"));
        assertFalse(s, s.contains("OutNetMessage"));
    }

    /**
     * <p>The job is named by its id and its class, with no brackets around either -
     * the console log viewer reads a bracketed value as a hash and renders this as
     * a broken link.
     */
    @Test
    public void theJobIsNamedWithoutBrackets() {
        String s = line(new OutNetMessage(_ctx));
        String first = s.split("\n")[0];
        assertTrue(first, first.startsWith("Setting a reply job -> Job "));
        assertTrue(first, first.contains("MatchJob is scheduled"));
        assertFalse(first, first.contains("["));
        assertFalse(first, first.contains("("));
    }

    /**
     * <p>The only brackets on the record are the sender's hash, the one value the log
     * viewer resolves, and it is the six characters of a router hash, not a full
     * base64 key.
     */
    @Test
    public void onlyTheSenderHashIsBracketed() {
        String s = line(new OutNetMessage(_ctx));
        assertEquals(s, 1, s.chars().filter(c -> c == '[').count());
        assertEquals(s, 1, s.chars().filter(c -> c == ']').count());
        assertTrue(s, s.matches("(?s).* \\* From: \\[[A-Za-z0-9~_-]{6}]$"));
    }

    /**
     * <p>The reply's class and its message id are named values on their own lines, not
     * prose run on after the job - the old line read "for original message class X
     * with reply message class Y" with no separator between the two classes.
     */
    @Test
    public void theValuesAreNamedSegments() {
        String s = line(new OutNetMessage(_ctx));
        String[] parts = s.split("\n");
        assertEquals("three lines", 3, parts.length);
        assertTrue(parts[1], parts[1].startsWith("* Original message: ") &&
                               parts[1].contains(" * Reply message: DatabaseStoreMessage"));
        assertTrue(parts[2], parts[2].startsWith("* MsgID: 98765"));
    }

    /**
     * <p>Every emitted line fits the log budget, with the longest class names and the
     * widest message id the fields can carry.
     */
    @Test
    public void everyEmittedLineFitsTheBudget() {
        String s = line(new OutNetMessage(_ctx));
        for (String part : s.split("\n")) {
            assertTrue(part + " (" + part.length() + ')', part.length() <= 100);
            assertFalse("dangling arrow: " + part, part.endsWith("->"));
        }
    }
}
