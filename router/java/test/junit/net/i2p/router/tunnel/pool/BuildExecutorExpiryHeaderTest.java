package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests how an expired build names itself. The header used to write the pool in
 * brackets, and brackets in a log line are what the console linkifier parses as an
 * address: six base64 characters as a router, eight base32 as a lease set. A pool
 * name is neither - the live rows read <code>outbound [skank.i2p]</code> and
 * <code>outbound [I2PSnark - Pool 2]</code> - so every one of them carried a dead
 * link, and the hop count was prose glued to the name instead of a value a reader
 * can line up against the request ID beside it.
 *
 * <p>The helper is static and stateless: testable without a running router.
 *
 * @since 0.9.72+
 */
public class BuildExecutorExpiryHeaderTest {

    /** <p>Test case for the expiry header. No state, no router needed. */
    public BuildExecutorExpiryHeaderTest() {
    }

    /**
     * <p>The pool is named in prose and the hop count is its own segment, which is
     * what the row looks like for a client tunnel build.
     */
    @Test
    public void poolIsNamedInProseAndHopsAreASegment() {
        assertEquals("Build expired unanswered: outbound pool skank.i2p * Hops: 5",
                     BuildExecutor.expiredBuildHeader(false, "skank.i2p", 5));
    }

    /**
     * <p>A build with no pool behind it is exploratory, and that is said without
     * the brackets the old form used as a placeholder for "no name".
     */
    @Test
    public void exploratoryBuildIsNamedWithoutBrackets() {
        assertEquals("Build expired unanswered: inbound exploratory * Hops: 4",
                     BuildExecutor.expiredBuildHeader(true, null, 4));
    }

    /**
     * <p>Nothing in the header may be bracketed: the linkifier would read the
     * contents as a hash and render a link to an object that does not exist.
     */
    @Test
    public void noBracketsForTheLinkifier() {
        assertFalse(BuildExecutor.expiredBuildHeader(false, "skank.i2p", 5).contains("["));
        assertFalse(BuildExecutor.expiredBuildHeader(true, null, 4).contains("["));
        assertFalse(BuildExecutor.expiredBuildHeader(true, "ZzzOT", 1).contains("]"));
    }

    /**
     * <p>A nickname carrying spaces and a dash - the shipped pool names do, like
     * <code>I2PSnark - Pool 2</code> - survives intact, and the hop count is still
     * a separate segment rather than part of the name.
     */
    @Test
    public void spacedNicknameStaysIntact() {
        assertEquals("Build expired unanswered: outbound pool I2PSnark - Pool 2 * Hops: 4",
                     BuildExecutor.expiredBuildHeader(false, "I2PSnark - Pool 2", 4));
    }

    /**
     * <p>A one-hop tunnel reports the same segment as any other length. The old
     * form switched between "1 hop" and "N hops", prose that no other row in this
     * class writes.
     */
    @Test
    public void singleHopUsesTheSameSegment() {
        assertEquals("Build expired unanswered: inbound pool client 2 * Hops: 1",
                     BuildExecutor.expiredBuildHeader(true, "client 2", 1));
    }

    /**
     * <p>Direction leads the row, before the name, because it decides which hop is
     * the gateway and therefore how every continuation line below reads.
     */
    @Test
    public void directionPrecedesTheName() {
        String in = BuildExecutor.expiredBuildHeader(true, "susidns", 3);
        String out = BuildExecutor.expiredBuildHeader(false, "susidns", 3);
        assertTrue(in.startsWith("Build expired unanswered: inbound pool susidns"));
        assertTrue(out.startsWith("Build expired unanswered: outbound pool susidns"));
    }
}
