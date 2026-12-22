package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Hash;

/**
 * <p>Unit tests for {@link BuildExecutor#buildTimeoutLine(long, String, Hash)}, the
 * row a build writes when nobody answered it.
 * <p>The row named the pool whose build failed and never the peer that failed to
 * answer it. A live router wrote 1,709 of these rows in 22 minutes across every
 * client pool, and the peer named in the row was nobody at all - so the timeout
 * storm could not be attributed to a gateway, even though that peer is exactly what
 * {@code penalizeTimeout()} charges and what a selection fix would have to exclude.
 *
 * @since 0.9.72+
 */
public class BuildExecutorTimeoutRowTest {

    /**
     * <p>Tests how the row names the peer that never replied.
     */
    public BuildExecutorTimeoutRowTest() {}

    /** <p>A gateway peer, as a documentation value rather than a live one. */
    private static final Hash ASKED =
        SHA256Generator.getInstance().calculateHash("the gateway we asked".getBytes());

    /** <p>The build's own description, as its config writes it. */
    private static final String BUILD = "Inbound Client tunnel ZzzOT [by7luzwh]";

    /**
     * <p>The peer the request was sent to is on the row, in the house 6-character
     * bracketed router-info form the console linkifier resolves.
     */
    @Test
    public void rowNamesThePeerThatNeverAnswered() {
        String row = BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED);
        String tag = '[' + ASKED.toBase64().substring(0, 6) + ']';
        assertTrue(row, row.contains("Request sent to: " + tag));
        // a router hash is always the 6-character base64 form: an 8-character base32
        // string is parsed as a lease set and links to the wrong object
        assertFalse(row, row.contains(ASKED.toBase32().substring(0, 8)));
    }

    /** <p>A build that never reached a peer says so by not naming one. */
    @Test
    public void noPeerLeavesTheSegmentOff() {
        String row = BuildExecutor.buildTimeoutLine(20_000, BUILD, null);
        assertFalse(row, row.contains("Request sent to:"));
        assertFalse(row, row.contains("[]"));
    }

    /** <p>The reply deadline the build was held to is printed in seconds. */
    @Test
    public void deadlineCarriesItsUnit() {
        String row = BuildExecutor.buildTimeoutLine(45_000, BUILD, ASKED);
        assertTrue(row, row.contains("Timeout (45s) waiting for tunnel build reply"));
    }

    /** <p>The finding and the pool stay on the first line; the peer is a segment. */
    @Test
    public void subjectStaysAheadOfThePeer() {
        String row = BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED);
        assertTrue(row, row.startsWith(
                "Timeout (15s) waiting for tunnel build reply -> " + BUILD));
        assertTrue(row.indexOf(BUILD) < row.indexOf("Request sent to:"));
    }

    /** <p>Every emitted line stays inside the house limit. */
    @Test
    public void everyEmittedLineFitsTheLimit() {
        String[] rows = {
            BuildExecutor.buildTimeoutLine(15_000, BUILD, ASKED),
            BuildExecutor.buildTimeoutLine(45_000,
                                           "Outbound Client tunnel I2P IRC Network [ekmihxg5]",
                                           ASKED),
            BuildExecutor.buildTimeoutLine(5_000, BUILD, null),
        };
        for (String row : rows) {
            for (String emitted : row.split("\n")) {
                assertTrue("over 100 (" + emitted.length() + "): " + emitted,
                           emitted.length() <= 100);
            }
        }
    }
}
