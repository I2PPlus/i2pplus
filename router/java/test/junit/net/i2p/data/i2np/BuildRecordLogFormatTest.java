package net.i2p.data.i2np;

import java.util.Properties;

import net.i2p.I2PAppContext;
import net.i2p.data.Hash;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>Build and lookup log text. The router log audit found the IBGW / OBEP
 * shorthands in build records and whole search keys at INFO in lookup
 * messages, both of which hide what a reader is looking for.
 */
public class BuildRecordLogFormatTest {

    /**
     * <p>Runs the checks on how a build record and a lookup message render in the
     * router log.
     */
    public BuildRecordLogFormatTest() {
    }

    /** <p>The hop role has to be readable without knowing the transport jargon. */
    @Test
    public void roleNamesTheHopInPlainWords() {
        assertEquals("inbound gateway", BuildRequestRecord.role(true, false));
        assertEquals("outbound endpoint", BuildRequestRecord.role(false, true));
        assertEquals("middle hop", BuildRequestRecord.role(false, false));
    }

    /** <p>A lease-set key is a destination: 8 base32 characters, bracketed. */
    @Test
    public void leaseSetKeyIsTruncatedToEightBase32Characters() {
        Hash key = hash(1);
        assertEquals('[' + key.toBase32().substring(0, 8) + ']',
                     DatabaseLookupMessage.shortKey(DatabaseLookupMessage.Type.LS, key));
    }

    /** <p>A router-info key is a router hash: 6 base64 characters, bracketed. */
    @Test
    public void routerInfoKeyIsTruncatedToSixBase64Characters() {
        Hash key = hash(2);
        assertEquals('[' + key.toBase64().substring(0, 6) + ']',
                     DatabaseLookupMessage.shortKey(DatabaseLookupMessage.Type.RI, key));
    }

    /** <p>Whatever the log level, the message dump must not carry the whole key. */
    @Test
    public void toStringOmitsTheFullSearchKey() {
        DatabaseLookupMessage msg = new DatabaseLookupMessage(I2PAppContext.getGlobalContext());
        Hash key = hash(3);
        msg.setSearchType(DatabaseLookupMessage.Type.RI);
        msg.setSearchKey(key);
        msg.setFrom(hash(4));
        String s = msg.toString();
        assertFalse("the full search key must not be logged: " + s, s.contains(key.toBase64()));
    }

    /** <p>The full key is still available, in its own DEBUG-only dump. */
    @Test
    public void keyStringCarriesTheFullSearchKey() {
        DatabaseLookupMessage msg = new DatabaseLookupMessage(I2PAppContext.getGlobalContext());
        Hash key = hash(5);
        msg.setSearchType(DatabaseLookupMessage.Type.RI);
        msg.setSearchKey(key);
        String keys = msg.toKeyString();
        assertTrue("the debug dump must carry the key: " + keys, keys.contains(key.toBase64()));
        assertTrue("the dump must name what it holds: " + keys, keys.contains("Full search key:"));
    }

    /**
     * <p>One record is one continuation line: the cipher, the role and both tunnel
     * ids fit together inside the line limit, so a caller that already has a
     * subject line spends two lines on a build, not three.
     */
    @Test
    public void recordDumpIsOneContinuationLine() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        BuildRequestRecord rec = new BuildRequestRecord(ctx, 4660L, 22136L, hash(6), 42L,
                                                        false, false, new Properties());
        String s = rec.toString();
        assertEquals("one continuation line: " + s, 1, s.chars().filter(c -> c == '\n').count());
        assertTrue("names the cipher and the role: " + s,
                   s.startsWith("\n* ECIES Short record, middle hop"));
        assertTrue(s, s.contains("Receive TunnelID: 4660"));
        assertTrue(s, s.contains("Next TunnelID: 22136"));
        assertTrue("the record line stays inside the limit: " + s.length(), s.length() <= 100);
    }

    /** <p>An outbound endpoint has no next tunnel id, and says so by omission. */
    @Test
    public void outboundEndpointRecordOmitsTheNextTunnelId() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        BuildRequestRecord rec = new BuildRequestRecord(ctx, 1L, 2L, hash(7), 3L,
                                                        false, true, new Properties());
        String s = rec.toString();
        assertTrue(s, s.contains("outbound endpoint"));
        assertFalse("no next tunnel id past the endpoint: " + s, s.contains("Next TunnelID"));
    }

    /**
     * <p>A hash with a known, distinct value, so the truncations and the full
     * encodings can be told apart.
     *
     * @param b byte value written to the first byte; the last byte gets b + 1, so
     *          each argument yields a different hash
     * @return a hash of Hash.HASH_LENGTH bytes whose first and last bytes come
     *         from the argument and whose remaining bytes are zero
     */
    private static Hash hash(int b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) b;
        data[Hash.HASH_LENGTH - 1] = (byte) (b + 1);
        return Hash.create(data);
    }
}
