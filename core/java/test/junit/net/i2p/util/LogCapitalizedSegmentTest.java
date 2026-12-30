package net.i2p.util;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for {@link Log#capitalized(String)}, the helper that raises a clause
 * when a call site puts it in a {@code * key: value} segment.
 * <p>The first word of every segment is capitalized, but several helpers return a
 * clause that is also used mid-sentence - an SSU2 establish state's words follow
 * "Rejected while" as well as a "State: " label - so the helper keeps the lower case
 * and the segment call site raises it. A live router logged 4,100-odd rows whose
 * segment values opened with a lowercase word: {@code * State: already failing the
 * session} 592 times, {@code * Retransmit stall: none} 607, {@code * Peer: none} 239.
 */
public class LogCapitalizedSegmentTest {

    /**
     * <p>Runs the cases; everything under test is a static function of its argument.
     */
    public LogCapitalizedSegmentTest() {}

    /**
     * <p>A clause put in a segment opens with a capital, which is what makes a row
     * read as a list of statements rather than a run of prose.
     */
    @Test
    public void aClauseIsRaisedToStartASegment() {
        assertEquals("Already failing the session",
                     Log.capitalized("already failing the session"));
        assertEquals("Creation sent, waiting for confirmation",
                     Log.capitalized("creation sent, waiting for confirmation"));
        assertEquals("None", Log.capitalized("none"));
    }

    /**
     * <p>Only the first letter changes. A camelCase field name, a protocol name or a
     * hash inside the clause keeps its own case, so raising a segment value cannot
     * mangle the identifiers a reader greps for.
     */
    @Test
    public void onlyTheFirstLetterChanges() {
        assertEquals("LeaseSet expired before the store arrived",
                     Log.capitalized("leaseSet expired before the store arrived"));
        assertEquals("NTCP2 handshake never completed",
                     Log.capitalized("NTCP2 handshake never completed"));
        assertEquals("Bad-token request received, sending a retry",
                     Log.capitalized("bad-token request received, sending a retry"));
    }

    /**
     * <p>Text already capitalized is returned unchanged - the same String, not a copy -
     * so a call site that raises a value from a helper that already raised it costs
     * nothing and cannot double-apply.
     */
    @Test
    public void alreadyCapitalizedTextIsReturnedUnchanged() {
        String once = Log.capitalized("retry sent, waiting for a new request");
        assertSame(once, Log.capitalized(once));
        assertEquals("No LeaseSet for destination",
                     Log.capitalized("No LeaseSet for destination"));
    }

    /**
     * <p>A null or empty clause is passed through: a state helper may return null for
     * an unknown value, and a segment call site must not have to guard before raising.
     */
    @Test
    public void nullAndEmptyPassThrough() {
        assertNull(Log.capitalized(null));
        assertEquals("", Log.capitalized(""));
    }

    /**
     * <p>A clause that does not start with a letter is left alone - a digit, a bracket
     * or a non-letter has no upper case form, and {@code Character.toUpperCase} on one
     * would silently change what the value means.
     */
    @Test
    public void aNonLetterStartIsLeftAlone() {
        assertEquals("4m ago", Log.capitalized("4m ago"));
        assertEquals("[Us]", Log.capitalized("[Us]"));
    }
}
