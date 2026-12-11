package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;

/**
 * <p>What the router says about the garlic config it builds for a client message.
 *
 * <p>The line used to print the recipient's public key in full, at info, once
 * per message: 17,950 records in an 18-minute ring on a router whose messages
 * were going out normally. The key is not the finding - the destination beside
 * it names the same recipient in eight characters the console can link - and the
 * path is already counted by the required stat {@code client.dispatchTime}.
 *
 * @since 0.9.72+
 */
public class GarlicConfigLineTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * job or router is needed.
     */
    public GarlicConfigLineTest() {
    }

    /** <p>A 32-byte hash, the form {@link Hash} requires. */
    private static Hash hash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) i;}
        return new Hash(data);
    }

    /** <p>A key of a known encryption type, sized for that type. */
    private static PublicKey key(String type) {
        EncType et = EncType.parseEncType(type);
        return new PublicKey(et, new byte[et.getPubkeyLen()]);
    }

    /**
     * <p>The line names the encryption type, not the key bytes, and names the
     * destination by its short hash.
     */
    @Test
    public void theLineNamesTheTypeAndDestinationNotTheKey() {
        String line = OutboundClientMessageJobHelper.garlicConfigLine(key("ECIES_X25519"), hash(), 2);
        assertTrue(line, line.startsWith("Building garlic config -> Encrypting to ECIES_X25519"));
        assertTrue(line, line.contains(" * Destination: [" + hash().toShortBase32() + "]"));
        assertEquals(8, hash().toShortBase32().length());
        assertFalse("the key bytes are not printed: " + line, line.contains(" -> ["));
        assertFalse(line, line.contains("Size:"));
    }

    /**
     * <p>The clove count is a value on the house separator, so a reader can tell a
     * bare data clove from a bundled ack or lease set.
     */
    @Test
    public void theCloveCountIsAValue() {
        String line = OutboundClientMessageJobHelper.garlicConfigLine(key("ECIES_X25519"), hash(), 3);
        assertTrue(line, line.endsWith(" * Cloves: 3"));
        assertEquals("Building garlic config -> Encrypting to ECIES_X25519 * Destination: [" +
                     hash().toShortBase32() + "] * Cloves: 3", line);
    }

    /**
     * <p>A key of a type this router does not know is named by its code rather than
     * rendered as the whole key or as a bare null.
     */
    @Test
    public void anUnknownKeyTypeIsNamedByItsCode() {
        PublicKey pk = new PublicKey(42, new byte[40]);
        String line = OutboundClientMessageJobHelper.garlicConfigLine(pk, hash(), 1);
        assertTrue(line, line.contains("Encrypting to unknown key type 42"));
        assertFalse(line, line.contains("null"));
    }

    /**
     * <p>A destination whose hash could not be computed is reported as unknown
     * rather than throwing on the way to the log line.
     */
    @Test
    public void aMissingHashDoesNotThrow() {
        String line = OutboundClientMessageJobHelper.garlicConfigLine(key("ECIES_X25519"), null, 0);
        assertTrue(line, line.contains(" * Destination: unknown * Cloves: 0"));
    }

    /**
     * <p>The only brackets on the line are the ones around the destination hash -
     * the form the console linkifier turns into a link.
     */
    @Test
    public void onlyTheHashIsBracketed() {
        String line = OutboundClientMessageJobHelper.garlicConfigLine(key("ECIES_X25519"), hash(), 1);
        assertEquals("Building garlic config -> Encrypting to ECIES_X25519 * Destination: [" +
                     hash().toShortBase32() + "] * Cloves: 1", line);
        assertEquals(1, line.length() - line.replace("[", "").length());
        assertFalse(line, line.contains("]]"));
    }
}
