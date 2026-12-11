package net.i2p.router.transport.ntcp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>The handshake state as words. Every NTCP handshake row carries the state, and
 * the enum names are a state machine's internal vocabulary - "IB_NTCP2_GOT_RI"
 * says nothing to a reader with no source open. These tests pin a label for
 * every constant, so a state added later cannot fall through to its name.
 */
public class EstablishBaseStateWordsTest {

    /** <p>Every state has words - none of them falls back to the enum name. */
    @Test
    public void testEveryStateHasProse() {
        for (EstablishBase.State state : EstablishBase.State.values()) {
            String words = EstablishBase.stateWords(state);
            assertNotNull(words);
            assertFalse("[" + state + " -> " + words + "]", words.equals(state.name()));
            assertFalse("[" + state + " -> " + words + "]", words.isEmpty());
            // a description, not a code: it reads as a phrase, in lower case
            assertFalse("[" + state + " -> " + words + "]", words.contains("_"));
            assertEquals("[" + state + " -> " + words + "]",
                         words, words.toLowerCase(java.util.Locale.ROOT));
        }
    }

    /**
     * <p>The two states a failed handshake most often reports say what happened,
     * not which branch of the machine was current.
     */
    @Test
    public void testTheCommonStatesSayWhatHappened() {
        assertEquals("third message received",
                     EstablishBase.stateWords(EstablishBase.State.IB_NTCP2_GOT_RI));
        assertEquals("first message failed to decrypt",
                     EstablishBase.stateWords(EstablishBase.State.IB_NTCP2_READ_RANDOM));
        assertEquals("corrupt", EstablishBase.stateWords(EstablishBase.State.CORRUPT));
        assertEquals("verified", EstablishBase.stateWords(EstablishBase.State.VERIFIED));
    }

    /**
     * <p>No two states share a label - a row that says "first message received"
     * must not also be the row for the state that has the padding.
     */
    @Test
    public void testLabelsAreDistinct() {
        EstablishBase.State[] all = EstablishBase.State.values();
        for (int i = 0; i < all.length; i++) {
            for (int j = i + 1; j < all.length; j++) {
                assertNotEquals(all[i] + "/" + all[j],
                                EstablishBase.stateWords(all[i]),
                                EstablishBase.stateWords(all[j]));
            }
        }
    }

    /**
     * <p>A label is short enough to ride a handshake row beside the peer's address
     * and a suppressed-count tally without passing the guide's width.
     */
    @Test
    public void testLabelsFitAHandshakeRow() {
        for (EstablishBase.State state : EstablishBase.State.values()) {
            String line = "* Inbound: 2001:db8:1234:5678::1:21234 ("
                          + EstablishBase.stateWords(state) + ") (1/1000 shown)";
            assertTrue("[" + line.length() + " " + line + "]", line.length() <= 100);
        }
    }
}
