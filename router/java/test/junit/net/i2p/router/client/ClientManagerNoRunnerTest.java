package net.i2p.router.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>What the client manager says when a destination has no runner.
 *
 * <p>"ClientManager received a NULL runner for [xxxxx]" ran at info - 2,647
 * records in an 18-minute ring - for a routine consequence of a client tunnel
 * going away. It named the sentinel instead of the condition, said nothing about
 * what the router did next (the caller falls back to the main netDb), and read
 * as an error to a reader who had no way to tell that it was not one.
 *
 * @since 0.9.72+
 */
public class ClientManagerNoRunnerTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * runner or client manager is needed.
     */
    public ClientManagerNoRunnerTest() {
    }

    /** <p>A destination hash with predictable bytes. */
    private static Hash dest() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) 3;}
        return new Hash(data);
    }

    /**
     * <p>The condition is named in words, not as the sentinel the code holds.
     */
    @Test
    public void theConditionIsNamedInWordsNotAsASentinel() {
        String line = ClientManager.noRunnerLine(dest());
        assertTrue(line, line.startsWith("No client runner for that destination"));
        assertFalse(line, line.contains("NULL"));
        assertFalse(line, line.contains("null"));
    }

    /**
     * <p>The line says what the router does about it - the lookup goes to the main
     * netDb - so a reader can tell a handled case from a failure.
     */
    @Test
    public void theLineNamesTheFallback() {
        String line = ClientManager.noRunnerLine(dest());
        assertTrue(line, line.contains("-> Using the main netDb for it"));
    }

    /**
     * <p>The destination is the bracketed eight-character base32 form the console
     * linkifier turns into a lease set link.
     */
    @Test
    public void theDestinationIsABracketedShortBase32Hash() {
        String line = ClientManager.noRunnerLine(dest());
        assertEquals("No client runner for that destination -> Using the main netDb for it" +
                     " * Destination: [" + dest().toShortBase32() + "]", line);
        assertEquals(8, dest().toShortBase32().length());
    }

    /**
     * <p>Two destinations produce two different lines - the hash is what tells a
     * reader which client lost its runner.
     */
    @Test
    public void differentDestinationsReadApart() {
        byte[] other = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < other.length; i++) {other[i] = (byte) 4;}
        String a = ClientManager.noRunnerLine(dest());
        String b = ClientManager.noRunnerLine(new Hash(other));
        assertFalse(a.equals(b));
        assertTrue(b, b.contains("[" + new Hash(other).toShortBase32() + "]"));
    }
}
