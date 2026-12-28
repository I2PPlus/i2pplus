package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>A banlist that has reached its ceiling makes room for the next ban instead
 * of refusing it.
 *
 * <p>The add path refused a new ban at a size of <em>at least</em> the ceiling
 * while the trim that frees a quarter of the list ran only <em>above</em> it, so
 * a list sitting at exactly the ceiling refused every ban it was offered and
 * never trimmed itself. The trim was also the Cleanup job's alone, and that job
 * runs every five minutes: between passes a full list stayed full. Measured over
 * 11h28m on a live router, the list was at 16,384 entries in 413 of 688 minutes,
 * 39,290 bans were refused, and the trim row appeared twice.
 *
 * <p>Both gates now ask one question, and the add path runs the trim before it
 * refuses, so the bans expiring soonest give way to a new one rather than the
 * new one being lost. Each case runs against its own banlist, since the trim
 * keeps a backoff and a ceiling count that a shared list would carry from one
 * case into the next.
 *
 * @since 0.9.72+
 */
public class BanlistCeilingRoomTest {

    private static RouterContext _context;
    private Banlist _banlist;

    /** <p>One banlist per case, with its own trim backoff. */
    public BanlistCeilingRoomTest() {
    }

    /**
     * <p>Builds the context once - every banlist this class makes reads from it.
     */
    @BeforeClass
    public static void checkContext() {
        _context = RouterTestHelper.getContext();
        Assume.assumeTrue("No RouterContext available", _context != null);
    }

    /**
     * <p>A banlist of this case's own, so the trim's backoff and the ceiling
     * count start clean for each case.
     */
    @Before
    public void setUp() {
        Assume.assumeTrue("No RouterContext available", _context != null);
        _banlist = new Banlist(_context);
    }

    /** <p>A peer hash with no RouterInfo behind it. */
    private Hash randomHash() {
        Hash h = new Hash();
        byte[] d = new byte[Hash.HASH_LENGTH];
        _context.random().nextBytes(d);
        h.setData(d);
        return h;
    }

    /** <p>An expiry an hour out - a droppable ban, not a permanent one. */
    private long inAnHour() {
        return _context.clock().now() + 60 * 60 * 1000L;
    }

    /** <p>An expiry far enough out to be a permanent ban. */
    private long forever() {
        return _context.clock().now() + Banlist.BANLIST_DURATION_FOREVER;
    }

    /**
     * <p>Bans <code>count</code> distinct peers an hour out, all of them
     * droppable by the trim.
     *
     * @param count how many peers to ban
     */
    private void ban(int count) {
        for (int i = 0; i < count; i++) {
            _banlist.banlistRouter(randomHash(), "LU Router", null, null, inAnHour());
        }
    }

    /**
     * <p>Bans <code>count</code> distinct peers forever, none of which the trim
     * may drop.
     *
     * @param count how many peers to ban
     */
    private void banForever(int count) {
        for (int i = 0; i < count; i++) {
            _banlist.banlistRouter(randomHash(), "Blocklist feed", null, null, forever());
        }
    }

    /**
     * <p>Fills the list to exactly its ceiling with droppable bans.
     *
     * @return the ceiling the list was filled to
     */
    private int fillToCeiling() {
        int ceiling = Banlist.maxBanEntries();
        ban(ceiling - _banlist.getEntries().size());
        assertEquals(ceiling, _banlist.getEntries().size());
        return ceiling;
    }

    /**
     * <p>The ban the list is asked for while it is full lands: the trim runs at
     * the ceiling, frees the bans expiring soonest, and the new entry is there
     * afterwards. Before the fix this is the case that refused the ban and left
     * the list at exactly the ceiling forever.
     */
    @Test
    public void fullListMakesRoomForTheNextBan() {
        int ceiling = fillToCeiling();

        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());

        assertNotNull("the ban was refused instead of making room",
                      _banlist.getEntries().get(peer));
        assertTrue("the trim did not free room",
                   _banlist.getEntries().size() <= Banlist.pruneTarget(ceiling) + 1);
    }

    /**
     * <p>The room the trim made is real and lasts: the ban after it is admitted
     * one at a time, with no further trim, until the list fills again.
     */
    @Test
    public void roomMadeByTheTrimIsUsable() {
        int ceiling = fillToCeiling();

        // The ban that trips the trim, and the size it leaves behind.
        _banlist.banlistRouter(randomHash(), "LU Router", null, null, inAnHour());
        int afterTrim = _banlist.getEntries().size();
        assertTrue(afterTrim <= Banlist.pruneTarget(ceiling) + 1);

        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        assertNotNull(_banlist.getEntries().get(peer));
        assertEquals(afterTrim + 1, _banlist.getEntries().size());
    }

    /**
     * <p>A permanent ban is never refused for the list being full - it is the
     * one ban the trim cannot replace, so it goes in past the ceiling and the
     * next trim takes the flood back under it.
     */
    @Test
    public void permanentBanIsNotRefusedAtTheCeiling() {
        fillToCeiling();

        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "Blocklist feed", null, null, forever());
        assertNotNull(_banlist.getEntries().get(peer));
    }

    /**
     * <p>The refusal still works where the trim cannot help: a list full of
     * permanent bans holds nothing it may drop, so the cheap ban is refused and
     * the permanent ones stay. Making room is not the same as never refusing.
     */
    @Test
    public void banIsRefusedWhenNothingIsDroppable() {
        int ceiling = Banlist.maxBanEntries();
        banForever(ceiling - _banlist.getEntries().size());
        assertEquals(ceiling, _banlist.getEntries().size());
        Assume.assumeTrue("the list holds a ban the trim could drop",
                          Banlist.droppableBans(_banlist.getEntries(),
                                                _context.clock().now()).isEmpty());

        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        assertNull("a cheap ban got in ahead of the permanent ones",
                   _banlist.getEntries().get(peer));
    }

    /**
     * <p>A ban is not refused while there is room: the ceiling is a ceiling, not
     * a target, and one entry short of it admits the ban with nothing dropped.
     */
    @Test
    public void banIsAdmittedJustBelowTheCeiling() {
        int ceiling = Banlist.maxBanEntries();
        ban(ceiling - 1 - _banlist.getEntries().size());
        assertEquals(ceiling - 1, _banlist.getEntries().size());

        Hash peer = randomHash();
        _banlist.banlistRouter(peer, "LU Router", null, null, inAnHour());
        assertNotNull(_banlist.getEntries().get(peer));
        assertEquals(ceiling, _banlist.getEntries().size());
    }
}
