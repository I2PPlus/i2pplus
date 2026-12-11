package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * <p>Who a floodfill lookup-ban row silences repeats of.
 *
 * <p>A peer over the lookup limit sends several lookups at once; they are
 * handled on different packet-handler threads inside the same millisecond, so
 * each one sees an unbanned peer and writes its own row. The ban is per peer and
 * the rate limits the row prints are global, so the second row adds nothing but
 * the type word - 20 ban rows in 27 minutes, 6 of them same-peer repeats. The
 * key therefore names the peer and nothing else.
 *
 * @since 0.9.72+
 */
public class LookupBanLogKeyTest {

    /**
     * <p>Runs the cases. The key builder is static and takes the identity string,
     * so no floodfill, banlist or lookup message is needed.
     */
    public LookupBanLogKeyTest() {
    }

    /**
     * <p>The key is a function of the peer alone - no clock, no message id - or
     * repeats would never land on the same key and nothing would collapse.
     */
    @Test
    public void theKeyIsStableAcrossCalls() {
        String peer = "L-0TADQw1mZ8QKx0VpJcYfLmQhE7nGk2rT9sB4dX6o";
        assertEquals(FloodfillDatabaseLookupMessageHandler.lookupBanLogKey(peer),
                     FloodfillDatabaseLookupMessageHandler.lookupBanLogKey(peer));
    }

    /**
     * <p>Two peers are two keys: silencing one peer's repeats must not hide another
     * peer getting banned.
     */
    @Test
    public void differentPeersAreDifferentKeys() {
        assertNotEquals(FloodfillDatabaseLookupMessageHandler.lookupBanLogKey("AbCdEf111111"),
                        FloodfillDatabaseLookupMessageHandler.lookupBanLogKey("AbCdEg111111"));
    }

    /**
     * <p>The key is the six characters the row itself shows, not the whole
     * identity: the suppressor keeps one entry per key and prunes past 4096, so
     * a key per full identity would be a key per peer the router ever met.
     */
    @Test
    public void theKeyIsTheSixCharactersTheRowShows() {
        String full = FloodfillDatabaseLookupMessageHandler.lookupBanLogKey("AbCdEf111111");
        String prefix = FloodfillDatabaseLookupMessageHandler.lookupBanLogKey("AbCdEf999999");
        assertEquals("only the six linked characters identify the peer", full, prefix);
    }
}
