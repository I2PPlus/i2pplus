package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>What the banlist remembers about a peer it has already banned, and what that
 * costs the peer.
 *
 * <p>The pressure relief shortens bans once the list passes a few thousand, and it
 * made no distinction between a peer seen once and a peer seen seven times - so on
 * a router holding 16,000 bans it cut an 8-hour policy ban to about 1.5 hours, and
 * the peer was back before the next netdb scan. Measured over one session: 33,660
 * LU records from 16,058 peers, one peer banned 7 times in 8 hours, each one a
 * lookup, a handshake refused and a record written.
 *
 * <p>An expired entry is now kept for its strike count instead of being thrown
 * away, a repeat offender is exempt from the shortening, and each repeat buys the
 * peer a longer term, capped. No new map: the strike count is one field on the
 * entry the banlist already held.
 *
 * @since 0.9.72+
 */
public class BanlistRepeatOffenderTest {

    /** <p>Test context shared by every case; null when one cannot be built. */
    private static RouterContext _context;
    /** <p>The context's banlist, the instance under test. */
    private Banlist _banlist;

    /**
     * <p>Runs against the test context's own banlist, so the entry written is the
     * one every caller reads.
     */
    public BanlistRepeatOffenderTest() {
    }

    /**
     * <p>Builds the test context once; the banlist under test is the context's own.
     */
    @BeforeClass
    public static void checkContext() {
        _context = RouterTestHelper.getContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
    }

    /**
     * <p>Takes the context's banlist, the same instance every caller in the router
     * reads.
     */
    @Before
    public void setUp() {
        Assume.assumeTrue("No RouterContext available", _context != null);
        _banlist = _context.banlist();
    }

    /** <p>A peer hash with no RouterInfo behind it. */
    private Hash randomHash() {
        Hash h = new Hash();
        byte[] d = new byte[Hash.HASH_LENGTH];
        _context.random().nextBytes(d);
        h.setData(d);
        return h;
    }

    /** <p>The stored record for a peer, or null when the banlist holds nothing. */
    private Banlist.Entry record(Hash peer) {
        return _banlist.getEntries().get(peer);
    }

    /**
     * <p>Ban a peer for an hour and then run that ban out by moving its expiry into
     * the past, which is how an entry ages on a running router.
     *
     * @param peer the peer to ban
     */
    private void serveABan(Hash peer) {
        long expireOn = _context.clock().now() + 60 * 60 * 1000L;
        _banlist.banlistRouter(peer, "LU Router", null, null, expireOn);
        Banlist.Entry e = record(peer);
        assertNotNull("the ban was recorded", e);
        e.expireOn = _context.clock().now() - 1;
    }

    /**
     * <p>The expired entry is still in the map after the ordinary ban checks have
     * run against it. Those checks used to delete it, which is what threw the
     * history away: a peer banned every 90 minutes was a first offender for ever.
     */
    @Test
    public void anExpiredEntryIsKeptForItsStrikes() {
        Hash peer = randomHash();
        serveABan(peer);
        assertFalse("the expired ban bans nobody", _banlist.isBanlisted(peer));
        Banlist.Entry e = record(peer);
        assertNotNull("and the record is still there", e);
        assertEquals("carrying the ban it just served", 1, e.strikes);
    }

    /** <p>A strike record is not a standing ban - no reader treats it as one. */
    @Test
    public void aStrikeRecordDoesNotReadAsABan() {
        Hash peer = randomHash();
        serveABan(peer);
        assertFalse(_banlist.isBanlisted(peer));
        assertFalse(_banlist.isBanlisted(peer, "NTCP2"));
        assertFalse(_banlist.isBanlistedForever(peer));
        assertFalse(_banlist.isBanlistedHostile(peer));
        assertEquals(-1, _banlist.getBanAge(peer));
        assertNull(_banlist.getBanCause(peer));
    }

    /**
     * <p>The next ban of that peer finds the record and counts itself as the second
     * one, and runs longer than the caller asked for - two hours for a class that
     * costs one, so the router stops paying for the same peer twice an evening.
     */
    @Test
    public void theSecondBanIsCountedAndLengthened() {
        Hash peer = randomHash();
        serveABan(peer);
        long now = _context.clock().now();
        _banlist.banlistRouter(peer, "LU Router", null, null, now + 60 * 60 * 1000L);
        Banlist.Entry e = record(peer);
        assertNotNull(e);
        assertEquals("the second ban of the same peer", 2, e.strikes);
        assertTrue("the term is escalated, not the hour the caller asked for",
                   e.expireOn >= now + 2 * 60 * 60 * 1000L - 1000L);
    }

    /** <p>Each further offence counts, and the term grows with it up to the cap. */
    @Test
    public void theThirdBanCountsAgainAndTheTermStaysCapped() {
        Hash peer = randomHash();
        serveABan(peer);
        serveABan(peer);
        long now = _context.clock().now();
        _banlist.banlistRouter(peer, "LU Router", null, null, now + 60 * 60 * 1000L);
        Banlist.Entry e = record(peer);
        assertNotNull(e);
        assertEquals("the third ban of the same peer", 3, e.strikes);
        assertTrue("three strikes on an hour is three hours",
                   e.expireOn >= now + 3 * 60 * 60 * 1000L - 1000L);
        assertTrue("and the term never passes the cap",
                   e.expireOn - now <= Banlist.BAN_REPEAT_MAX_MS);
    }

    /**
     * <p>A ban that is still running is not re-minted, so it is not counted again
     * either: ten findings against one standing ban are one offence, the same rule
     * that keeps the tally and the log row down to one per peer.
     */
    @Test
    public void findingsAgainstALiveBanDoNotAddStrikes() {
        Hash peer = randomHash();
        long expireOn = _context.clock().now() + 60 * 60 * 1000L;
        _banlist.banlistRouter(peer, "LU Router", null, null, expireOn);
        for (int i = 0; i < 5; i++) {
            _banlist.banlistRouter(peer, "LU Router", null, null, expireOn);
        }
        assertEquals(1, record(peer).strikes);
    }

    /**
     * <p>A lift by hand ends the peer's history as well as its ban: the peer came
     * back and proved itself, or the operator cleared it, and the next ban starts
     * at the class's own term.
     */
    @Test
    public void aLiftClearsTheStrikes() {
        Hash peer = randomHash();
        serveABan(peer);
        _banlist.unbanlistRouter(peer);
        assertFalse("the lift took the record away", _banlist.getEntries().containsKey(peer));
        long now = _context.clock().now();
        _banlist.banlistRouter(peer, "LU Router", null, null, now + 60 * 60 * 1000L);
        Banlist.Entry e = record(peer);
        assertNotNull(e);
        assertEquals(1, e.strikes);
        assertTrue("no escalation for a peer whose record was cleared",
                   e.expireOn < now + 2 * 60 * 60 * 1000L);
    }

    /**
     * <p>A permanent ban is not lengthened by a repeat finding - a signed feed's
     * term or the operator's is not this router's to extend - but the strike is
     * still counted, so the record says what it holds.
     */
    @Test
    public void aPermanentBanIsNotLengthened() {
        Hash peer = randomHash();
        serveABan(peer);
        _banlist.banlistRouterForever(peer, "hostile blocklist");
        Banlist.Entry e = record(peer);
        assertNotNull(e);
        assertEquals(2, e.strikes);
        assertTrue("the permanent term is the one the class ships with",
                   Banlist.isPermanentBan(e.expireOn - e.addedOn));
    }
}
