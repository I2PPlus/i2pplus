package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The pressure relief the banlist applies to itself when the count of bans
 * gets high, and the ceiling that bounds the list at all. Both are decisions
 * about which bans may be shortened or dropped, so the boundary values are
 * pinned here.
 * <p>
 * The pass that halves every long ban above a count threshold used to include
 * the permanent ones: seven passes turned a 181-day ban into a soft one and
 * eight took the hostility off it, so 8,001 RouterInfos with fresh keys and an
 * unspecified network — the cheapest ban there is, at 30 days each — undid the
 * signed feed's bans and the operator's own in under an hour. Shortening the
 * flood is the point of the pass; undoing what the flood is standing on is
 * not.
 *
 * @since 0.9.72+
 */
public class BanlistPressureDecisionTest {

    /** <p>The instant every case is judged at. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>Runs the decisions; it holds no state. */
    public BanlistPressureDecisionTest() {}

    // ---- isPermanentBan -----------------------------------------------------

    /** <p>The permanent class is exempt from the pressure relief. */
    @Test
    public void foreverBanIsPermanent() {
        assertTrue(Banlist.isPermanentBan(Banlist.BANLIST_DURATION_FOREVER));
    }

    /**
     * <p>The cheapest ban a peer can buy for itself — one RouterInfo with an
     * unspecified network — is not, which is what keeps the relief able to
     * shorten a flood.
     */
    @Test
    public void cheapFloodBanIsNotPermanent() {
        assertFalse(Banlist.isPermanentBan(Banlist.BANLIST_DURATION_NO_NETWORK));
        assertFalse(Banlist.isPermanentBan(Banlist.BANLIST_DURATION_PARTIAL));
    }

    /** <p>The threshold sits between the cheapest flood ban and a permanent one. */
    @Test
    public void permanentThresholdSeparatesTheTwoClasses() {
        long cheapest = Banlist.BANLIST_DURATION_NO_NETWORK;
        long permanent = Banlist.BANLIST_DURATION_FOREVER;
        assertFalse(Banlist.isPermanentBan(cheapest));
        assertTrue(Banlist.isPermanentBan(permanent));
        // anything the relief exempts has to be out of reach of a peer that
        // only wants to fill the list up
        assertTrue(Banlist.BANLIST_PERMANENT_MIN_DURATION > cheapest);
        assertTrue(Banlist.BANLIST_PERMANENT_MIN_DURATION <= permanent);
    }

    /**
     * <p>An entry whose start time is unknown is judged on the time left, so a
     * dateless entry is not exempted for an age nobody can show.
     */
    @Test
    public void unknownStartFallsBackToTheTimeLeft() {
        long forever = NOW + Banlist.BANLIST_DURATION_FOREVER;
        assertEquals(Banlist.BANLIST_DURATION_FOREVER, Banlist.banDuration(forever, 0, NOW));
        long month = 30L*24*60*60*1000L;
        assertEquals(month, Banlist.banDuration(NOW + month, 0, NOW));
        assertFalse(Banlist.isPermanentBan(Banlist.banDuration(NOW + month, 0, NOW)));
    }

    // ---- halvedExpiry -------------------------------------------------------

    /** <p>The aggressive pass leaves a permanent ban's expiry exactly where it was. */
    @Test
    public void aggressivePassSparesPermanentBans() {
        long expireOn = NOW + Banlist.BANLIST_DURATION_FOREVER;
        assertEquals(expireOn, Banlist.halvedExpiry(expireOn, NOW, NOW));
    }

    /** <p>A permanent ban survives as many passes as the flood keeps bringing. */
    @Test
    public void permanentBanSurvivesRepeatedPasses() {
        long expireOn = NOW + Banlist.BANLIST_DURATION_FOREVER;
        for (int i = 0; i < 12; i++) {
            expireOn = Banlist.halvedExpiry(expireOn, NOW, NOW);
        }
        long remaining = expireOn - NOW;
        assertEquals(Banlist.BANLIST_DURATION_FOREVER, remaining);
        assertTrue("still a hard ban", Banlist.isPermanentBan(remaining));
    }

    /**
     * <p>A permanent ban is exempt for the whole of its life, not for the first 91
     * days of it. The pass judged it by the time left, so on its 100th day a
     * 181-day ban had 81 days left, fell under the threshold, and the halving
     * took it to under an hour in about 40 minutes of passes - the exact
     * failure the exemption exists to prevent.
     */
    @Test
    public void permanentBanStaysPermanentAsItAges() {
        long addedOn = NOW - 100L*24*60*60*1000L;
        long expireOn = addedOn + Banlist.BANLIST_DURATION_FOREVER;
        long current = expireOn;
        for (int i = 0; i < 12; i++) {
            current = Banlist.halvedExpiry(current, addedOn, NOW);
        }
        assertEquals("halved an aged permanent ban", expireOn, current);
        assertTrue("no longer a hard ban",
                   Banlist.isPermanentBan(Banlist.banDuration(current, addedOn, NOW)));
    }

    /**
     * <p>The proportional pass spares an aged permanent ban for the same reason,
     * even once its remaining time has fallen inside the window that pass
     * shortens - which is what shows it is the age that saves it, not the
     * window.
     */
    @Test
    public void proportionalPassSparesAnAgedPermanentBan() {
        long addedOn = NOW - 178L*24*60*60*1000L;
        long expireOn = addedOn + Banlist.BANLIST_DURATION_FOREVER;
        long remaining = expireOn - NOW;
        long min = Banlist.BAN_REDUCTION_MIN;
        long max = Banlist.BAN_REDUCTION_MAX;
        assertTrue("the fixture is not inside the eligible window",
                   remaining >= min && remaining < max);
        assertEquals(expireOn, Banlist.scaledExpiry(expireOn, addedOn, NOW, 0.25));
    }

    /** <p>The flood's own 30-day bans are halved, which is what the pass is for. */
    @Test
    public void aggressivePassHalvesCheapBans() {
        long expireOn = NOW + Banlist.BANLIST_DURATION_NO_NETWORK;
        assertEquals(NOW + Banlist.BANLIST_DURATION_NO_NETWORK / 2,
                     Banlist.halvedExpiry(expireOn, NOW, NOW));
    }

    /** <p>A ban at the cutoff is not over it, so the pass leaves it alone. */
    @Test
    public void aggressivePassStartsAboveTheCutoff() {
        assertEquals(NOW + Banlist.BAN_HALVE_CUTOFF,
                     Banlist.halvedExpiry(NOW + Banlist.BAN_HALVE_CUTOFF, NOW, NOW));
        assertEquals(NOW + (Banlist.BAN_HALVE_CUTOFF + 1) / 2,
                     Banlist.halvedExpiry(NOW + Banlist.BAN_HALVE_CUTOFF + 1, NOW, NOW));
    }

    // ---- scaledExpiry -------------------------------------------------------

    /** <p>A ban inside the eligible window is scaled by the count. */
    @Test
    public void proportionalPassScalesEligibleBans() {
        long expireOn = NOW + 2 * Banlist.BAN_REDUCTION_MAX / 3;
        assertEquals(NOW + Banlist.BAN_REDUCTION_MAX / 6,
                     Banlist.scaledExpiry(expireOn, NOW, NOW, 0.25));
    }

    /** <p>Scaling never takes a ban below half the eligibility floor. */
    @Test
    public void proportionalPassFloorsAtHalfTheMinimum() {
        long expireOn = NOW + Banlist.BAN_REDUCTION_MIN;
        assertEquals(NOW + Banlist.BAN_REDUCTION_MIN / 2,
                     Banlist.scaledExpiry(expireOn, NOW, NOW, 0.25));
    }

    /**
     * <p>Outside the window nothing is scaled: a short ban is already cheap, and
     * a long one is either permanent or about to be halved by the aggressive
     * pass instead.
     */
    @Test
    public void proportionalPassSparesBansOutsideTheWindow() {
        long shortBan = NOW + Banlist.BAN_REDUCTION_MIN - 1;
        assertEquals(shortBan, Banlist.scaledExpiry(shortBan, NOW, NOW, 0.25));
        long week = NOW + Banlist.BAN_REDUCTION_MAX;
        assertEquals(week, Banlist.scaledExpiry(week, NOW, NOW, 0.25));
        long forever = NOW + Banlist.BANLIST_DURATION_FOREVER;
        assertEquals(forever, Banlist.scaledExpiry(forever, NOW, NOW, 0.25));
    }

    // ---- repeat offenders ---------------------------------------------------

    /**
     * <p>A peer on its second ban is the one the pressure relief must not shorten.
     * Cutting its term is what puts it back on the list: over one router's session
     * the LU class alone re-minted 33,660 bans in 8 hours, one peer 7 times, while
     * the relief kept cutting the same peers' 8-hour terms to about 1.5 hours.
     */
    @Test
    public void aSecondBanMakesThePeerARepeatOffender() {
        assertFalse(Banlist.isRepeatOffender(0));
        assertFalse(Banlist.isRepeatOffender(1));
        assertTrue(Banlist.isRepeatOffender(2));
        assertTrue(Banlist.isRepeatOffender(Banlist.MAX_STRIKES));
    }

    /**
     * <p>A repeat offender's term grows with its strike count, capped, so the
     * router stops paying the lookup, the handshake and the ban record for the same
     * peer over and over. A first ban is untouched - the peer has earned nothing.
     */
    @Test
    public void aRepeatBanRunsLonger() {
        long lu = Banlist.BANLIST_DURATION_LU;
        assertEquals(lu, Banlist.repeatBanDuration(lu, 1));
        assertEquals(2 * lu, Banlist.repeatBanDuration(lu, 2));
        assertEquals(3 * lu, Banlist.repeatBanDuration(lu, 3));
        // four strikes on an 8h term would be 32h, and the cap is 24h
        assertEquals(Banlist.BAN_REPEAT_MAX_MS, Banlist.repeatBanDuration(lu, 4));
        assertEquals(Banlist.BAN_REPEAT_MAX_MS,
                     Banlist.repeatBanDuration(lu, Banlist.MAX_STRIKES));
    }

    /**
     * <p>Escalation never reaches into the permanent class: a signed feed's ban or
     * the operator's is not this router's to lengthen, and an escalated term stays
     * far below the threshold that would move a ban into it.
     */
    @Test
    public void escalationLeavesPermanentBansAlone() {
        assertEquals(Banlist.BANLIST_DURATION_FOREVER,
                     Banlist.repeatBanDuration(Banlist.BANLIST_DURATION_FOREVER, 4));
        assertTrue(Banlist.BAN_REPEAT_MAX_MS < Banlist.BANLIST_PERMANENT_MIN_DURATION);
        assertFalse(Banlist.isPermanentBan(Banlist.repeatBanDuration(Banlist.BANLIST_DURATION_LU,
                                                                    Banlist.MAX_STRIKES)));
    }

    /** <p>Nothing to escalate for a term that is not a term. */
    @Test
    public void escalationIgnoresAnEmptyTerm() {
        assertEquals(0, Banlist.repeatBanDuration(0, 4));
        assertEquals(-1, Banlist.repeatBanDuration(-1, 4));
    }

    /**
     * <p>An entry whose ban has run is kept for its strike record only for the
     * retention window. Past it the record is stale - the peer has been back on the
     * network for hours without offending - and the cleanup pass takes it.
     */
    @Test
    public void strikeRecordsAgeOut() {
        long expired = NOW - 1000L;
        assertTrue(Banlist.strikeRecordRetained(expired, NOW));
        assertTrue(Banlist.strikeRecordRetained(expired,
                                                expired + Banlist.BAN_STRIKE_RETENTION_MS));
        assertFalse(Banlist.strikeRecordRetained(expired,
                                                 expired + Banlist.BAN_STRIKE_RETENTION_MS + 1));
        // a ban still running is not a strike record
        assertFalse(Banlist.strikeRecordRetained(NOW + 60 * 1000L, NOW));
    }

    /**
     * <p>The retention window covers the interval the repeats actually arrive on,
     * or no peer is ever recognised as a repeat offender: the busiest LU peer
     * re-offended every 1.5 hours.
     */
    @Test
    public void retentionCoversTheObservedRepeatInterval() {
        long observedRepeatIntervalMs = 90 * 60 * 1000L;
        assertTrue(Banlist.BAN_STRIKE_RETENTION_MS >= observedRepeatIntervalMs);
        // and it stays well inside the LU term it is meant to shorten the churn of
        assertTrue(Banlist.BAN_STRIKE_RETENTION_MS < Banlist.BANLIST_DURATION_LU);
    }

    /**
     * <p>A strike record bans nobody, so the trim may still drop it: under the
     * ceiling the expired entries go first, which is what keeps the retention
     * window from costing memory the router does not have.
     */
    @Test
    public void strikeRecordsAreStillDroppable() {
        Map<Hash, Banlist.Entry> entries = new LinkedHashMap<Hash, Banlist.Entry>();
        long servedOn = NOW - Banlist.BANLIST_DURATION_LU - 60 * 1000L;
        Banlist.Entry strike = entry(NOW - 60 * 1000L, servedOn);
        strike.strikes = 3;
        Banlist.Entry standing = entry(NOW + Banlist.BANLIST_DURATION_LU, NOW);
        entries.put(hash((byte) 7), standing);
        entries.put(hash((byte) 8), strike);
        assertTrue(Banlist.strikeRecordRetained(strike.expireOn, NOW));

        List<Map.Entry<Hash, Banlist.Entry>> droppable = Banlist.droppableBans(entries, NOW);
        assertEquals(2, droppable.size());
        assertSame("the expired strike record goes first", strike, droppable.get(0).getValue());
        assertSame(standing, droppable.get(1).getValue());
    }

    // ---- the ceiling --------------------------------------------------------


    /**
     * <p>On a desktop router the ceiling is above the count at which the duration
     * relief starts, so the relief gets to shorten a flood before bans start
     * being dropped outright. A slow router holds fewer bans than that — it
     * bounds the list by dropping the bans expiring soonest instead of
     * shortening them, which is what upstream does with its smaller map.
     */
    @Test
    public void ceilingMatchesTheRouterItRunsOn() {
        assertTrue(Banlist.MAX_BAN_ENTRIES > Banlist.BAN_COUNT_HIGH);
        assertTrue(Banlist.MAX_BAN_ENTRIES_SLOW > 0);
        assertTrue(Banlist.MAX_BAN_ENTRIES_SLOW < Banlist.MAX_BAN_ENTRIES);
        int ceiling = Banlist.maxBanEntries();
        assertTrue(ceiling == Banlist.MAX_BAN_ENTRIES || ceiling == Banlist.MAX_BAN_ENTRIES_SLOW);
    }

    /** <p>Trimming stops short of the ceiling, so new bans can still get in. */
    @Test
    public void trimTargetLeavesRoomForNewBans() {
        int target = Banlist.pruneTarget(Banlist.MAX_BAN_ENTRIES);
        assertTrue(target < Banlist.MAX_BAN_ENTRIES);
        assertTrue(target > Banlist.MAX_BAN_ENTRIES / 2);
        assertEquals(Banlist.MAX_BAN_ENTRIES - Banlist.MAX_BAN_ENTRIES / 4, target);
    }

    /**
     * <p>The trim runs at the ceiling, not above it, so it runs whenever an add
     * is refused for the list being full. The two gates used to disagree by one:
     * an add was refused at a size of at least the ceiling while the trim ran
     * only above it, so a list sitting at exactly the ceiling refused every ban
     * it was offered and never trimmed itself - 39,290 refusals in 11h28m on a
     * live router, with the trim row appearing twice.
     */
    @Test
    public void trimRunsAtTheCeilingAnAddIsRefusedAt() {
        int max = Banlist.MAX_BAN_ENTRIES;
        assertFalse(Banlist.needsPrune(max - 1, max));
        assertTrue(Banlist.needsPrune(max, max));
        assertTrue(Banlist.needsPrune(max + 1, max));
        assertTrue(Banlist.needsPrune(max * 2, max));
    }

    /**
     * <p>The same boundary on the smaller ceiling a slow router gets - the
     * deadlock was a one-entry gap in the gate, not a size, so it applies to
     * both.
     */
    @Test
    public void trimRunsAtTheSlowRouterCeilingToo() {
        int max = Banlist.MAX_BAN_ENTRIES_SLOW;
        assertFalse(Banlist.needsPrune(max - 1, max));
        assertTrue(Banlist.needsPrune(max, max));
    }

    /**
     * <p>A trim is asked for at the ceiling and not below it, so a list with
     * room left never pays for the sort over every droppable entry.
     */
    @Test
    public void trimIsNotNeededWhileTheListHasRoom() {
        int max = Banlist.MAX_BAN_ENTRIES;
        assertFalse(Banlist.needsPrune(0, max));
        assertFalse(Banlist.needsPrune(Banlist.pruneTarget(max), max));
        assertFalse(Banlist.needsPrune(max - 1, max));
    }

    /**
     * <p>The trim drops the bans with the least time left on them first, and never
     * a permanent one. Age is the wrong key: the policy ban here was recorded
     * before the abuse ban, and the abuse ban is the one about to expire, so
     * dropping by age - in either direction - throws away the ban still doing
     * work and keeps the one the next cleanup pass would have expired anyway.
     */
    @Test
    public void trimDropsTheBansExpiringSoonestFirst() {
        Map<Hash, Banlist.Entry> entries = new LinkedHashMap<Hash, Banlist.Entry>();
        Banlist.Entry abuse = entry(NOW + 5 * 60 * 1000L, NOW - 20 * 60 * 1000L);
        Banlist.Entry policy = entry(NOW + Banlist.BANLIST_DURATION_LU, NOW - 10 * 60 * 1000L);
        Banlist.Entry almostDone = entry(NOW + 60 * 60 * 1000L, NOW - 23 * 60 * 60 * 1000L);
        Banlist.Entry permanent = entry(NOW + Banlist.BANLIST_DURATION_FOREVER,
                                        NOW - 24 * 60 * 60 * 1000L);
        entries.put(hash((byte) 1), policy);
        entries.put(hash((byte) 2), abuse);
        entries.put(hash((byte) 3), permanent);
        entries.put(hash((byte) 4), almostDone);

        List<Map.Entry<Hash, Banlist.Entry>> droppable = Banlist.droppableBans(entries, NOW);
        assertEquals("the permanent ban is not a candidate", 3, droppable.size());
        assertSame("the ban expiring in minutes goes first", abuse, droppable.get(0).getValue());
        assertSame("then the one with an hour left", almostDone, droppable.get(1).getValue());
        assertSame("and the 8h policy ban last - it has the most work still to do",
                   policy, droppable.get(2).getValue());
    }

    /**
     * <p>Bans that expire at the same instant keep the order they were handed to
     * the trim in: the sort is stable, so it does not invent an ordering the
     * data does not have, and a trim that stops partway drops a predictable set.
     */
    @Test
    public void trimKeepsTheOrderOfBansThatExpireTogether() {
        Map<Hash, Banlist.Entry> entries = new LinkedHashMap<Hash, Banlist.Entry>();
        long cheap = Banlist.BANLIST_DURATION_NO_NETWORK;
        Banlist.Entry first = entry(NOW + cheap, NOW - 10 * 60 * 1000L);
        Banlist.Entry second = entry(NOW + cheap, NOW - 60 * 1000L);
        entries.put(hash((byte) 5), first);
        entries.put(hash((byte) 6), second);

        List<Map.Entry<Hash, Banlist.Entry>> droppable = Banlist.droppableBans(entries, NOW);
        assertEquals(2, droppable.size());
        assertSame(first, droppable.get(0).getValue());
        assertSame(second, droppable.get(1).getValue());
    }

    /** <p>A list with nothing droppable is trimmed by nothing. */
    @Test
    public void trimHasNoCandidatesWhenEveryBanIsPermanent() {
        Map<Hash, Banlist.Entry> entries = new LinkedHashMap<Hash, Banlist.Entry>();
        entries.put(hash((byte) 4), entry(NOW + Banlist.BANLIST_DURATION_FOREVER, NOW - 1000L));
        assertTrue(Banlist.droppableBans(entries, NOW).isEmpty());
    }

    /**
     * <p>A permanent ban the list has been holding for over 90 days is still not a
     * trim candidate once the time left on it falls under the threshold.
     */
    @Test
    public void trimSparesAnAgedPermanentBan() {
        long addedOn = NOW - 100L*24*60*60*1000L;
        Map<Hash, Banlist.Entry> entries = new LinkedHashMap<Hash, Banlist.Entry>();
        entries.put(hash((byte) 5), entry(addedOn + Banlist.BANLIST_DURATION_FOREVER, addedOn));
        assertTrue(Banlist.droppableBans(entries, NOW).isEmpty());
    }

    /**
     * <p>Builds an entry with the two fields the trim reads.
     *
     * @param expireOn when the ban expires
     * @param addedOn when the ban was first recorded
     * @return an entry carrying only the expiry and the start time, which is
     *         all the trim looks at
     */
    private static Banlist.Entry entry(long expireOn, long addedOn) {
        Banlist.Entry e = new Banlist.Entry();
        e.expireOn = expireOn;
        e.addedOn = addedOn;
        return e;
    }

    /**
     * <p>A distinct hash for one entry of the map.
     *
     * @param b the byte every position of the hash is filled with
     * @return a hash filled with that byte, so each call with a different byte
     *         is a different peer
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, b);
        return new Hash(data);
    }
}
