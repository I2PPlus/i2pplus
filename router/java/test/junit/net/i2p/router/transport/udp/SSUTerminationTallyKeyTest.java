package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * <p>The vocabulary a minute of SSU2 TERMINATION blocks is tallied under.
 *
 * <p>The tally row counts a window of blocks by reason, and it used to reuse the
 * sentence form of the reason - the words written for a row about one block. A sentence
 * used as a tally key puts the colon after a finished sentence, so the live rows read
 * {@code Timeout occurred: 143 * Resource limits exceeded: 5}, and nothing on the line
 * says what 143 counts. A house tally names the object it counts, so the keys are plural
 * noun phrases, and being shorter they let more reasons be named before the row has to
 * collapse the rest.
 *
 * <p>The cases run over every reason the protocol defines, taken from the REASON_*
 * constants themselves, so a reason added to {@link SSU2Util} without a tally key fails
 * here rather than printing its sentence form in the tally again.
 *
 * @since 0.9.72+
 */
public class SSUTerminationTallyKeyTest {

    /** <p>Runs the cases; each asks for its own reason code. */
    public SSUTerminationTallyKeyTest() {
        super();
    }

    /** <p>The longest a tally key may run, so a row can name several reasons. */
    private static final int MAX_KEY = 24;

    /**
     * <p>Every reason code the protocol defines, read out of {@link SSU2Util}'s REASON_*
     * constants, so this class cannot fall behind the protocol the way a hand-written
     * list does.
     *
     * @return the reason codes, in declaration order
     */
    private static List<Integer> reasonCodes() {
        List<Integer> codes = new ArrayList<Integer>();
        for (Field f : SSU2Util.class.getFields()) {
            if (f.getName().startsWith("REASON_") && f.getType() == int.class) {
                try {
                    codes.add(Integer.valueOf(f.getInt(null)));
                } catch (IllegalAccessException e) {
                    // a public static int field of a public class is always reachable
                    throw new AssertionError(f.getName(), e);
                }
            }
        }
        assertFalse("no reason codes found - the scan is broken", codes.isEmpty());
        return codes;
    }

    /**
     * <p>Every reason has a tally key, and the key is a noun phrase, not a sentence: it
     * starts capitalized, carries no colon - the tally puts one after the key - and it
     * does not end on the verb tail that made the old form a sentence.
     */
    @Test
    public void everyReasonHasANounPhraseKey() {
        for (Integer code : reasonCodes()) {
            String key = SSU2Util.terminationCodeToTallyKey(code.intValue());
            assertTrue("empty key for code " + code, key.length() > 0);
            assertTrue("key starts lowercase: " + key, Character.isUpperCase(key.charAt(0)));
            assertFalse("a colon in a tally key: " + key, key.contains(":"));
            assertFalse("a sentence tail left in the key: " + key,
                        key.contains(" occurred") || key.contains(" exceeded") ||
                        key.contains(" in progress") || key.contains(" requested") ||
                        key.contains(" failed"));
        }
    }

    /**
     * <p>Keys stay short. The row names reasons until the line is full and collapses the
     * rest into one total, so every character a key spends on prose is a reason that
     * goes unnamed - the live row at 01:56 on 2026-12-30 broke its second line with four
     * reasons on it.
     */
    @Test
    public void everyKeyIsShortEnoughToShareALine() {
        for (Integer code : reasonCodes()) {
            String key = SSU2Util.terminationCodeToTallyKey(code.intValue());
            assertTrue("key runs " + key.length() + " chars: " + key, key.length() <= MAX_KEY);
        }
    }

    /**
     * <p>Two reasons never share a key: the tally would merge two different findings into
     * one number and the reader could not tell which peer behaviour to act on.
     */
    @Test
    public void noTwoReasonsShareAKey() {
        Map<String, Integer> seen = new HashMap<String, Integer>();
        for (Integer code : reasonCodes()) {
            String key = SSU2Util.terminationCodeToTallyKey(code.intValue());
            Integer prior = seen.get(key);
            assertTrue("key " + key + " covers both " + prior + " and " + code,
                       prior == null || prior.equals(code));
            seen.put(key, code);
        }
    }

    /**
     * <p>The tally key is not the sentence form. They are two vocabularies for two rows -
     * one block, one minute - and if they ever came out equal the tally would be back to
     * counting sentences.
     */
    @Test
    public void theTallyKeyIsNotTheSentenceForm() {
        for (Integer code : reasonCodes()) {
            String key = SSU2Util.terminationCodeToTallyKey(code.intValue());
            String sentence = SSU2Util.terminationCodeToString(code.intValue());
            assertNotEquals("code " + code + " renders the same in both", key, sentence);
        }
    }

    /**
     * <p>Across the whole vocabulary the tally words are the compact ones. The row names
     * reasons until the line is full and collapses the rest into one total, so the tally
     * vocabulary has to buy its precision somewhere - it names the object counted and
     * spends fewer characters doing it.
     */
    @Test
    public void theTallyVocabularyIsTheCompactOne() {
        int keys = 0;
        int sentences = 0;
        for (Integer code : reasonCodes()) {
            keys += SSU2Util.terminationCodeToTallyKey(code.intValue()).length();
            sentences += SSU2Util.terminationCodeToString(code.intValue()).length();
        }
        assertTrue("tally words " + keys + " chars vs sentences " + sentences,
                   keys < sentences);
    }

    /**
     * <p>An unrecognised reason code still has a key, and it is one key for all of them:
     * the tally is a count of findings, and an unknown code number used as a key would
     * split one finding across as many segments as there are codes and print a bare
     * integer as a label.
     */
    @Test
    public void anUnknownCodeStillHasAWordKey() {
        String key = SSU2Util.terminationCodeToTallyKey(4242);
        assertEquals("Unknown reasons", key);
        assertFalse("no bare code number in the key: " + key, key.contains("4242"));
        // The sentence form keeps the number, because that row is where a code is debugged.
        assertTrue(SSU2Util.terminationCodeToString(4242).contains("4242"));
    }

    /**
     * <p>The row the transport actually writes names the counts as objects. This is the
     * live window from 02:02 on 2026-12-30: 111 blocks, 105 of them timeouts.
     */
    @Test
    public void theRowCountsObjectsNotSentences() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(4);
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_TIMEOUT), Long.valueOf(105));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_LIMITS), Long.valueOf(5));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_REPLACED), Long.valueOf(1));
        String row = EstablishmentManager.terminationTally(counts);
        assertTrue(row, row.contains("Timeouts: 105"));
        assertTrue(row, row.contains("Resource-limit refusals: 5"));
        assertTrue(row, row.contains("Replaced sessions: 1"));
        assertFalse("no sentence left in the tally: " + row, row.contains("Timeout occurred"));
        assertFalse("no sentence left in the tally: " + row,
                    row.contains("Resource limits exceeded"));
    }

    /**
     * <p>Every reason in a busy window is named rather than collapsed into the remainder:
     * the short keys are what keep the segments inside the line, and a reason that only
     * appears in "Remaining reasons: 4" is a finding the reader cannot act on.
     */
    @Test
    public void aBusyWindowNamesEveryReason() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>(6);
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_TIMEOUT), Long.valueOf(143));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_LIMITS), Long.valueOf(2));
        counts.put(SSU2Util.terminationCodeToTallyKey(SSU2Util.REASON_FRAME_TIMEOUT),
                   Long.valueOf(1));
        String row = EstablishmentManager.terminationTally(counts);
        assertTrue(row, row.contains("Timeouts: 143"));
        assertTrue(row, row.contains("Frame timeouts: 1"));
        assertFalse("nothing collapsed: " + row, row.contains("Remaining reasons"));
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= 100);
        }
    }
}
