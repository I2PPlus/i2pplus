package net.i2p.router.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import net.i2p.data.i2cp.SessionId;

/**
 * <p>The rows a client's create-lease-set and blinding-info messages write when they are
 * rejected.
 * <p>The two rejections for a missing key used to be the same words, so the log could not tell the
 * LS1 revocation key apart from a message with no keys at all, and the two blinding rejections
 * were identical as well. All of them wrote the session as {@code [session SessionID 123]}:
 * brackets on a non-hash, which the log page renders as a broken link, and the word "session"
 * twice in nine characters.
 *
 * @since 0.9.72+
 */
public class ClientMessageEventListenerRowTest {

    /**
     * <p>A fixture group for the rejected client message rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public ClientMessageEventListenerRowTest() {}

    /**
     * <p>Each missing part is named, so the two create-lease-set rejections are two different
     * rows, and each says what the router did about it.
     */
    @Test
    public void eachMissingPartIsNamed() {
        String keys = ClientMessageEventListener.missingLeaseSetRow("private keys", 42);
        String revocation = ClientMessageEventListener.missingLeaseSetRow("revocation signing key",
                                                                         42);
        assertTrue(keys, keys.contains("-> Disconnecting the client"));
        assertTrue(revocation, revocation.contains("has no revocation signing key"));
        assertFalse(keys, keys.equals(revocation));
        assertTrue(keys, keys.contains("Session: 42"));
    }

    /**
     * <p>No row puts a non-hash in brackets - that is the one form the log page turns into a
     * link, so it renders as a broken one - and none repeats the word session around the id.
     */
    @Test
    public void noRowPutsANonHashInBrackets() {
        String row = ClientMessageEventListener.missingLeaseSetRow("LeaseSet", 42);
        assertFalse(row, row.contains("["));
        assertFalse(row, row.contains("[session"));
        assertFalse(row, row.contains("SessionID"));
        assertFalse(ClientMessageEventListener.noBlindingRow("blind data", 7).contains("["));
    }

    /**
     * <p>The two blinding rejections name the part that was absent, which is the only thing
     * telling them apart.
     */
    @Test
    public void theBlindingRowsTellTheTwoCasesApart() {
        String noData = ClientMessageEventListener.noBlindingRow("blind data", 7);
        String noKey = ClientMessageEventListener.noBlindingRow("unblinded public key", 7);
        assertEquals("BlindingInfo request has no blind data -> Ignored * Session: 7", noData);
        assertFalse(noData, noData.equals(noKey));
        assertTrue(noKey, noKey.contains("-> Ignored"));
    }

    /**
     * <p>The unknown-session row keeps the string sent to the client out of the log and names the
     * sessions that do exist, and every rendered line of every row here fits the log page.
     */
    @Test
    public void everyRowFitsThePage() {
        List<SessionId> current = Arrays.asList(new SessionId(1), new SessionId(2));
        String row = ClientMessageEventListener.unknownSessionRow(9, current);
        assertTrue(row, row.contains("-> Disconnecting the client"));
        assertTrue(row, row.contains("Session: 9"));
        assertTrue(row, row.contains("Sessions now: [SessionID 1, SessionID 2]"));
        // The session list is the one long value, so it gets a line to itself instead of pushing
        // the finding past the edge of the page.
        assertEquals(row, 2, row.split("\n").length);
        String[] rows = {ClientMessageEventListener.missingLeaseSetRow("LeaseSet", 42),
                         ClientMessageEventListener.noBlindingRow("blind data", 7),
                         row,
                         ClientMessageEventListener.unknownSessionRow(9,
                                                                     Collections.<SessionId>emptyList())};
        for (String each : rows) {
            for (String line : each.split("\n")) {
                assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
            }
        }
    }
}
