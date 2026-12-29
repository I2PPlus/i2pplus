package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Build requests refused because the previous hop is unusable: the row and the key
 * its repeats are collapsed under.
 *
 * <p>A banned or throttled peer does not send us one build request, it sends a stream of
 * them, and each one used to write its own WARN. A live router wrote 61 of the ban rows
 * from 3 peers in 10 minutes and 19 of the throttle rows beside them, all naming the same
 * handful of peers, while the finding - this peer is banned, this peer is throttled - was
 * one fact per peer. The rows now go through the house suppressor, which writes the first
 * occurrence and then one per window with the count of what it folded in.
 *
 * <p>What makes the suppression work is the key: it names the peer and the reason, and
 * nothing that varies per request. A key carrying the request id would give every
 * occurrence its own bucket and collapse nothing at all.
 *
 * @since 0.9.72+
 */
public class BuildHandlerRefusalRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases. The rows and keys are statics that take their inputs as
     * arguments, so no BuildHandler, context or tunnel pool is needed.
     */
    public BuildHandlerRefusalRowTest() {
    }

    /**
     * <p>A hash built from a known byte pattern, so two calls that mean the same peer
     * build the same hash and different fills mean different peers.
     *
     * @param fill the byte every element of the data is set to
     * @return a hash with 32 bytes of data, never null
     */
    private static Hash hash(byte fill) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {
            data[i] = fill;
        }
        return new Hash(data);
    }

    /**
     * <p>The key is stable for one peer, so the suppressor can fold its repeats together,
     * and it differs between peers, so one peer's flood does not hide another's.
     */
    @Test
    public void theKeyIsOnePerPeerAndStable() {
        Hash a = hash((byte) 1);
        Hash b = hash((byte) 2);
        assertEquals("the same peer must land in the same bucket",
                     BuildHandler.bannedSenderKey(a), BuildHandler.bannedSenderKey(a));
        assertFalse("two peers must not share a bucket",
                    BuildHandler.bannedSenderKey(a).equals(BuildHandler.bannedSenderKey(b)));
        assertEquals("the same peer must land in the same bucket",
                     BuildHandler.throttledHopKey(a), BuildHandler.throttledHopKey(a));
        assertFalse("two peers must not share a bucket",
                    BuildHandler.throttledHopKey(a).equals(BuildHandler.throttledHopKey(b)));
    }

    /**
     * <p>A ban and a throttle are different findings with different fixes - the ban is a
     * peer we refuse, the throttle is a limit to wait out - so they must not share one
     * suppression bucket, where a flood of one would hide the other.
     */
    @Test
    public void theTwoRefusalReasonsDoNotShareABucket() {
        Hash a = hash((byte) 3);
        assertFalse(BuildHandler.bannedSenderKey(a).equals(BuildHandler.throttledHopKey(a)));
    }

    /**
     * <p>The key carries no request id and no clock value: the throttle row has both, and
     * if the key were built from the row the collapse would never fire.
     */
    @Test
    public void theKeyCarriesNothingThatVariesPerRequest() {
        Hash a = hash((byte) 5);
        String row = BuildHandler.throttledHopRow(a, 12345L);
        String key = BuildHandler.throttledHopKey(a);
        assertFalse("a per-request value in the key defeats the collapse: " + key,
                    key.contains("12345") || key.contains("Request"));
        assertTrue("the row keeps the id the originator knows it by: " + row,
                   row.contains("Request ID: 12345"));
        assertFalse("the ban row has no per-request value to vary: " +
                    BuildHandler.bannedSenderRow(a),
                    BuildHandler.bannedSenderRow(a).contains("Request ID"));
    }

    /**
     * <p>Both rows name the peer in the bracketed six-character base64 the log viewer
     * resolves as a router - an unbracketed or lease-set-length tag is dead text in the
     * log page.
     */
    @Test
    public void bothRowsNameThePeerInTheLinkedRouterForm() {
        Hash a = hash((byte) 7);
        String tag = "[" + a.toShortBase64() + "]";
        assertEquals("a router tag is six characters", 6, a.toShortBase64().length());
        String ban = BuildHandler.bannedSenderRow(a);
        assertTrue(ban, ban.contains(tag));
        String throttled = BuildHandler.throttledHopRow(a, 9L);
        assertTrue(throttled, throttled.contains(tag));
    }

    /**
     * <p>The event comes first and the outcome after the arrow, in both rows, and neither
     * line runs past the column even with the longest request id.
     */
    @Test
    public void theSpineAndTheColumnHold() {
        Hash a = hash((byte) 11);
        String ban = BuildHandler.bannedSenderRow(a);
        String throttle = BuildHandler.throttledHopRow(a, Long.MAX_VALUE);
        assertTrue(ban, ban.startsWith("Dropping Tunnel Request -> Previous peer ["));
        assertTrue(ban, ban.endsWith("] is banned"));
        assertTrue(throttle, throttle.startsWith("Dropping tunnel request -> Previous hop ["));
        assertTrue(throttle, throttle.contains("] is being throttled"));
        assertTrue(throttle, throttle.contains("Request ID: " + Long.MAX_VALUE));
        assertTrue("ban row runs " + ban.length() + " chars: " + ban, ban.length() <= MAX_LINE);
        for (String line : throttle.split("\n")) {
            assertTrue("throttle line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}
