package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row written when the netdb bans a router whose address advertises more introducers
 * than the SSU2 spec allows.
 *
 * <p>This family put 283 rows on a live router in 3h19m, naming 551 routers over 13h30m, and
 * the term was a literal beside a {@code banDuration} handed to the ban list three statements
 * later. Retuning the term would have left the console claiming a duration the ban list had
 * never granted, so the row takes the term from the value the ban is written with.
 *
 * @since 0.9.72+
 */
public class IntroducerBanRowTest {

    /**
     * <p>Runs the row cases; every value under test is passed in, so the instance holds no
     * state.
     */
    public IntroducerBanRowTest() {
    }

    /** <p>The longest a rendered log line may run, as the house rules set it. */
    private static final int MAX_LINE = 100;

    /** <p>A 6-character base64 hash, the form the console linkifier parses. */
    private static final String HASH = "abc123";

    /** <p>Four hours, the term the handshake ban for the same finding uses. */
    private static final long FOUR_HOURS = 4 * 60 * 60 * 1000L;

    /**
     * <p>The shipped term, in words, with the limit named rather than the check's name, and
     * the router removed rather than merely disconnected - the netdb drops it from the store.
     */
    @Test
    public void theRowNamesTheTermTheLimitAndTheRemoval() {
        String row = KademliaNetworkDatabaseFacade.introducerBanRow(HASH, FOUR_HOURS);
        assertEquals("Banning for 4h and removing Router [" + HASH +
                     "] -> More than 5 introducers on one address", row);
        assertTrue("one line: " + row, !row.contains("\n"));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }

    /**
     * <p>The term follows the duration handed to the ban list, which is the whole point of
     * passing it in. Ninety minutes renders as minutes, not as a truncated "1h" or a bare
     * {@code 5400000}, so a retuned term cannot drift away from the ban.
     */
    @Test
    public void theTermFollowsTheDurationNotALiteral() {
        assertEquals("Banning for 90m and removing Router [" + HASH +
                     "] -> More than 5 introducers on one address",
                     KademliaNetworkDatabaseFacade.introducerBanRow(HASH, 90 * 60 * 1000L));
        assertEquals("Banning for 5m and removing Router [" + HASH +
                     "] -> More than 5 introducers on one address",
                     KademliaNetworkDatabaseFacade.introducerBanRow(HASH, 5 * 60 * 1000L));
    }

    /**
     * <p>The count of introducers is the spec's limit, named in the same words the ban log
     * file and the SSU2 handshake row use, so one finding reads the same in all three places.
     */
    @Test
    public void theLimitIsTheSpecSlotCount() {
        String row = KademliaNetworkDatabaseFacade.introducerBanRow(HASH, FOUR_HOURS);
        assertTrue("the limit is the spec's: " + row,
                   row.contains("More than " + KademliaNetworkDatabaseFacade.MAX_INTRO_SLOTS +
                                " introducers"));
    }
}
