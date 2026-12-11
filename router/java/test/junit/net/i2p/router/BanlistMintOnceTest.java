package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>One ban per peer until that ban expires.
 *
 * <p>A standing ban used to be rewritten by every later finding against the same
 * peer: the entry was replaced, the mint was tallied again, and the netdb and the
 * tunnel manager were told to fail the peer again. Measured over 15 minutes on a
 * live router, one policy rule alone filled 148 collapsed log rows this way, and
 * the banlist reached 11,722 entries against 7,078 routers in the netdb - so the
 * trim, which drops the newest bans first, was evicting the abuse bans minted in
 * the same window as the flood.
 *
 * <p>A ban that is still running is now left exactly as it was written, and the
 * peer is ignored. Only a ban scoped to a transport the standing ban does not
 * cover is folded in, since that closes a path the first ban left open rather
 * than lengthening the ban.
 *
 * @since 0.9.72+
 */
public class BanlistMintOnceTest {

    private static RouterContext _context;
    private Banlist _banlist;

    /**
     * <p>Builds the context once. The banlist is the context's own, so the entry it
     * stores is the one every caller reads.
     */
    public BanlistMintOnceTest() {
    }

    @BeforeClass
    public static void checkContext() {
        _context = RouterTestHelper.getContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
    }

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

    /** <p>The stored record for a peer, or null when no ban was recorded. */
    private Banlist.Entry record(Hash peer) {
        return _banlist.getEntries().get(peer);
    }

    /** <p>An expiry an hour out, in the form every policy caller passes. */
    private long inAnHour() {
        return _context.clock().now() + 60 * 60 * 1000L;
    }

    /**
     * <p>The standing ban keeps its expiry: a later finding with a longer duration
     * does not extend a ban the peer is already serving.
     */
    @Test
    public void aLongerFindingDoesNotExtendALiveBan() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        long standing = record(peer).expireOn;
        _banlist.banlistRouter(peer, "Blocklist feed", null, null,
                               _context.clock().now() + 8L * 60 * 60 * 1000L);
        assertEquals("the standing expiry is kept", standing, record(peer).expireOn);
    }

    /** <p>The cause of a live ban is not overwritten by a later finding either. */
    @Test
    public void aLaterFindingDoesNotReplaceTheCause() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        _banlist.banlistRouter(peer, "XG Router", null, null, inAnHour());
        assertEquals("LU Router", _banlist.getBanCause(peer));
    }

    /** <p>The age of a live ban runs from its first mint, not from the last finding. */
    @Test
    public void theBanAgeRunsFromTheFirstMint() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        long first = record(peer).addedOn;
        _banlist.banlistRouter(peer, "XG Router", null, null, inAnHour());
        assertEquals("the ban still runs from when it was minted", first, record(peer).addedOn);
    }

    /** <p>A repeat finding reports that the peer was already banned. */
    @Test
    public void aRepeatFindingReportsAnExistingBan() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        assertTrue("the caller is told a ban already stands",
                   _banlist.banlistRouter(peer, "XG Router", null, null, inAnHour()));
    }

    /**
     * <p>A ban scoped to a second transport is folded into the live one: the first
     * ban left that path open, so folding blocks a route rather than lengthening
     * the ban.
     */
    @Test
    public void aSecondTransportIsFoldedIntoALiveBan() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "bad packet", null, "NTCP2", inAnHour());
        long standing = record(peer).expireOn;
        _banlist.banlistRouter(peer, "corrupt handshake", null, "SSU2", inAnHour());
        assertTrue("NTCP2 stays blocked", _banlist.isBanlisted(peer, "NTCP2"));
        assertTrue("SSU2 is blocked too", _banlist.isBanlisted(peer, "SSU2"));
        assertEquals("and the ban is no longer", standing, record(peer).expireOn);
    }

    /** <p>A full ban already covers every transport, so a scoped finding adds nothing. */
    @Test
    public void aScopedFindingAddsNothingToAFullBan() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "Strict country", null, null, inAnHour());
        assertNull("the standing ban is not transport-scoped", record(peer).transports);
        _banlist.banlistRouter(peer, "bad packet", null, "SSU2", inAnHour());
        assertNull("and a scoped finding does not narrow it", record(peer).transports);
        assertTrue("SSU2 was blocked by the full ban all along",
                   _banlist.isBanlisted(peer, "SSU2"));
    }

    /**
     * <p>A permanent ban stays permanent: a temporary finding against the same peer
     * cannot take it down to an hour, and the trim never drops it either.
     */
    @Test
    public void aTemporaryFindingCannotShortenAPermanentBan() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "hostile blocklist", null, true);
        long standing = record(peer).expireOn;
        assertTrue("the ban is a permanent one",
                   Banlist.isPermanentBan(standing - record(peer).addedOn));
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        assertEquals("the permanent expiry is kept", standing, record(peer).expireOn);
        assertTrue("and it is still permanent",
                   Banlist.isPermanentBan(record(peer).expireOn - record(peer).addedOn));
    }

    /**
     * <p>Once the ban has expired the peer can be minted again - the rule is one ban
     * per expiry, not one ban forever.
     */
    @Test
    public void anExpiredBanIsMintedAgain() {
        Hash peer = randomHash();
        long now = _context.clock().now();
        _banlist.banlistRouter(peer, "LU Router", null, null, now + 5L);
        try {
            Thread.sleep(20L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        long fresh = _context.clock().now() + 60 * 60 * 1000L;
        _banlist.banlistRouter(peer, "LU Router", null, null, fresh);
        Banlist.Entry e = record(peer);
        assertNotNull("the peer is banned again", e);
        assertTrue("with a fresh expiry", e.expireOn > now + 60 * 60 * 1000L - 1000L);
    }

    /**
     * <p>A ban lifted by hand can be minted again immediately - the lift ends the
     * ban, so nothing is standing to be left alone.
     */
    @Test
    public void aLiftedBanIsMintedAgain() {
        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        _banlist.unbanlistRouter(peer);
        assertFalse("the lift took the ban off", _banlist.getEntries().containsKey(peer));
        long fresh = _context.clock().now() + 60 * 60 * 1000L;
        _banlist.banlistRouter(peer, "XG Router", null, null, fresh);
        assertEquals("XG Router", _banlist.getBanCause(peer));
    }
}
