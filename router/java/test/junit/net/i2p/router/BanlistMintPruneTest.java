package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>When a cause's entry in the minted-ban tally may be dropped. The tally keeps
 * one entry per ban cause and prunes the ones sitting at zero once it passes 64
 * causes; a zero count is also what a cause that was minted a moment ago looks
 * like, before the thread that created the entry has counted into it. Pruning on
 * the count alone dropped entries out from under the mint that had just created
 * them, so the rule needs the entry's age as well.
 *
 * @since 0.9.72+
 */
public class BanlistMintPruneTest {

    /** <p>The tally interval the prune rule reads, taken from the class under test.</p> */
    private static final long INTERVAL = Banlist.MINT_TALLY_INTERVAL_MS;

    /** <p>No state - each test supplies its own clock and count.</p> */
    public BanlistMintPruneTest() {
    }

    /** <p>A cause that has been at zero for longer than a full tally interval is idle.</p> */
    @Test
    public void testIdleAfterOneInterval() {
        long now = 1_700_000_000_000L;
        assertTrue(Banlist.isMintTallyIdle(0, now - INTERVAL - 1, now));
        assertTrue(Banlist.isMintTallyIdle(0, 0, now));
    }

    /**
     * <p>An entry younger than the interval has not been carried through a tally
     * line yet, so its zero says nothing: this is the entry the prune used to
     * remove while its own mint was on the way to the increment.
     */
    @Test
    public void testFreshEntryIsNotIdle() {
        long now = 1_700_000_000_000L;
        assertFalse(Banlist.isMintTallyIdle(0, now, now));
        assertFalse(Banlist.isMintTallyIdle(0, now - INTERVAL / 2, now));
        // exactly one interval old is still kept - the drain has not passed it yet
        assertFalse(Banlist.isMintTallyIdle(0, now - INTERVAL, now));
    }

    /** <p>A cause with bans in the current window is never idle, however old it is.</p> */
    @Test
    public void testCountedCauseIsNeverIdle() {
        long now = 1_700_000_000_000L;
        assertFalse(Banlist.isMintTallyIdle(1, now - 10 * INTERVAL, now));
        assertFalse(Banlist.isMintTallyIdle(Long.MAX_VALUE, 0, now));
    }

    /**
     * <p>A clock that steps backwards leaves the age negative, and a negative age
     * is not "older than the interval" - the entry is kept and pruned on a later
     * pass rather than dropped on a clock nobody can trust.
     */
    @Test
    public void testClockSkewKeepsTheEntry() {
        long now = 1_700_000_000_000L;
        assertFalse(Banlist.isMintTallyIdle(0, now + 60_000L, now));
    }
}
