package net.i2p.router.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.Test;

import net.i2p.data.Base64;
import net.i2p.data.SessionTag;

/**
 * <p>How the found session tags are listed on a debug line. SessionTag.toString()
 * base64s all 32 bytes, so a line listing the tags found in one decrypted
 * block carried 44 characters per tag, and the shortened form the engine used
 * before wrapped each one in brackets - the shape the console log viewer parses
 * as a lease set, so every tag became a link to a destination that does not
 * exist.
 *
 * @since 0.9.72+
 */
public class ElGamalAESFoundTagsTest {

    /**
     * <p>Runs the cases. The helper under test is static and takes the tag set
     * directly, so no engine or key manager is needed.
     */
    public ElGamalAESFoundTagsTest() {
    }

    /**
     * <p>Builds a tag from a repeating byte so its Base 64 is predictable.
     *
     * @param b the byte to repeat, {@link SessionTag#BYTE_LENGTH} times
     * @return the tag, non-null
     */
    private static SessionTag tag(byte b) {
        byte[] data = new byte[SessionTag.BYTE_LENGTH];
        Arrays.fill(data, b);
        return new SessionTag(data);
    }

    /**
     * <p>Builds a set of tags in a fixed order.
     *
     * @param count how many tags to build, at least one
     * @return the set, in the order built, non-null
     */
    private static Set<SessionTag> tags(int count) {
        Set<SessionTag> set = new LinkedHashSet<>();
        for (int i = 1; i <= count; i++) {set.add(tag((byte) i));}
        return set;
    }

    /**
     * <p>Each tag is named by an eight-character fingerprint, never by the whole
     * 44-character Base 64 of the tag.
     */
    @Test
    public void eachTagIsNamedByAFingerprint() {
        Set<SessionTag> set = tags(1);
        SessionTag t = set.iterator().next();
        String out = ElGamalAESEngine.tagsToString(set);
        assertEquals(t.fingerprint(), out);
        assertEquals(8, out.length());
        assertFalse(out, out.contains(Base64.encode(t.getData())));
    }

    /**
     * <p>No brackets: a bracketed short string is what the console log viewer turns
     * into a link, and a session tag is neither a router nor a lease set.
     */
    @Test
    public void theListCarriesNoBrackets() {
        String out = ElGamalAESEngine.tagsToString(tags(2));
        assertFalse(out, out.contains("["));
        assertFalse(out, out.contains("]"));
    }

    /**
     * <p>Several tags are separated by a single space, with none before the first
     * or after the last, so the list stays one greppable segment.
     */
    @Test
    public void severalTagsAreSeparatedByOneSpace() {
        String out = ElGamalAESEngine.tagsToString(tags(3));
        assertEquals(3, out.split(" ").length);
        assertFalse(out, out.startsWith(" "));
        assertFalse(out, out.endsWith(" "));
    }

    /**
     * <p>An empty set renders as the empty string, so the caller's line does not
     * grow a dangling separator.
     */
    @Test
    public void noTagsRendersEmpty() {
        assertEquals("", ElGamalAESEngine.tagsToString(Collections.<SessionTag>emptySet()));
    }

    /**
     * <p>Three tags plus the label the engine writes stay inside the log budget on
     * one continuation line.
     */
    @Test
    public void threeTagsFitTheLogBudget() {
        String line = "* Tags: " + ElGamalAESEngine.tagsToString(tags(3));
        assertTrue(line + " (" + line.length() + ")", line.length() <= 100);
        assertFalse(line, line.contains("\n"));
    }
}
