package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.time.BuildTime;
import net.i2p.util.Addresses;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;


/**
 * <p>Manages router banlist entries with configurable expiration times and transport-specific bans.
 * Provides methods to add, remove, and query ban status for routers based on various criteria
 * including permanent bans, temporary bans, and transport-specific restrictions.
 */
public class Banlist {
    /** <p>Logger for ban decisions. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Active bans by router hash. */
    private final Map<Hash, Entry> _entries;
    /**
     * <p>How many entries {@link #_entries} may hold. A banlist with no ceiling
     * grows to whatever a flood of RouterInfos can fill it with, and the
     * duration reduction in {@link #reduceDurations} is not a bound on that:
     * it only shortens the bans already here.
     */
    private final int _maxBanEntries;
    /**
     * <p>When the last trim that made room for a new ban ran, 0 before the
     * first one. It is the clock behind the wait {@link #pruneForRoom(long)}
     * imposes on a trim that found nothing to drop.
     */
    private final AtomicLong _lastRoomPruneMs = new AtomicLong();
    /**
     * <p>How many bans the last room-making trim dropped, -1 before the first
     * one ran. Zero means the list held nothing the trim may drop, which is the
     * only case {@link #pruneForRoom(long)} waits before trying again.
     */
    private volatile int _lastRoomPruneDropped = -1;

    /** <p>Bad packet offenses by IP address, with times. */
    private final ConcurrentHashMap<String, long[]> _badPacketIPs;
    /** <p>Port hopping offenses by IP address, with times. */
    private final ConcurrentHashMap<String, long[]> _portHoppingIPs;
    /** <p>Failed path verifications by peer hash, with times. */
    private final ConcurrentHashMap<Hash, long[]> _pathFailures;
    /**
     * <p>Most source addresses one offense tracker will hold at once. A
     * spoofed-source flood presents a new source per packet, so this ceiling,
     * not the age sweep in {@code Cleanup}, is what bounds the trackers; it is
     * the order of magnitude of the single-IP blocklist they feed.
     */
    static final int MAX_OFFENSE_TRACKING = 8192;
    /** <p>Config key for the offenses needed to ban. */
    private static final String PROP_MAX_OFFENSES = "router.banlist.maxOffenses";
    /** <p>Default offenses needed to ban. */
    static final int MAX_OFFENSES_DEFAULT = 3;
    /** <p>Offenses needed to ban, in effect right now. */
    private int _maxOffenses;
    /**
     * <p>Config key for the window offenses count in, 15 minutes by default.
     */
    private static final String PROP_OFFENSE_WINDOW = "router.banlist.offenseWindow";
    /** <p>The default offense window is 15 minutes. */
    static final long OFFENSE_WINDOW_DEFAULT = 15*60*1000L;
    /** <p>Offense window in effect right now. */
    private long _offenseWindow;
    /**
     * <p>Config key for the startup grace period, during which offenses
     * are not tracked, 3 minutes by default.
     */
    private static final String PROP_STARTUP_GRACE = "router.banlist.startupGrace";
    /** <p>The default startup grace before offenses count is 3 minutes. */
    private static final long STARTUP_GRACE_DEFAULT = 3*60*1000L;
    /** <p>Startup grace period in effect right now. */
    private long _startupGrace;
    /** <p>Config key for the bad packet ban length. */
    private static final String PROP_BAD_PACKET_DURATION = "router.banlist.badPacketDuration";
    /** <p>The default bad packet ban lasts 1 hour. */
    private static final long BANLIST_DURATION_BAD_PACKETS_DEFAULT = 60*60*1000L;
    /** <p>Bad packet ban length in effect right now. */
    private long _badPacketDuration;
    /** <p>Config key turning the bad packet ban on or off. */
    private static final String PROP_ENABLE_BAD_PACKET_BAN = "router.banlist.enableBadPacketBan";
    /** <p>Bad packet banning is off by default. */
    private static final boolean ENABLE_BAD_PACKET_BAN_DEFAULT = false;
    /** <p>Whether bad packet banning is enabled. */
    private boolean _enableBadPacketBan;
    /** <p>Config key turning the port hopping ban on or off. */
    private static final String PROP_ENABLE_PORT_HOPPING_BAN = "router.banlist.enablePortHoppingBan";
    /** <p>Port hopping banning is off by default. */
    private static final boolean ENABLE_PORT_HOPPING_BAN_DEFAULT = false;
    /** <p>Whether port hopping banning is enabled. */
    private boolean _enablePortHoppingBan;
    /** <p>Config key turning the blocklist on or off. */
    private static final String PROP_ENABLE_BLOCKLIST = "router.blocklist.enable";
    /** <p>The blocklist is on by default. */
    private static final boolean ENABLE_BLOCKLIST_DEFAULT = true;
    /** <p>Whether the blocklist is enabled. */
    private boolean _enableBlocklist;
    /** <p>Config key turning the Tor blocklist on or off. */
    private static final String PROP_ENABLE_TOR_BLOCKLIST = "router.blocklistTor.enable";
    /** <p>The Tor blocklist is on by default. */
    private static final boolean ENABLE_TOR_BLOCKLIST_DEFAULT = true;
    /** <p>Whether the Tor blocklist is enabled. */
    private boolean _enableTorBlocklist;
    /** <p>Config key turning the country blocklist on or off. */
    private static final String PROP_ENABLE_COUNTRY_BAN = "router.blocklistCountries.enable";
    /** <p>Country banning is off by default. */
    private static final boolean ENABLE_COUNTRY_BAN_DEFAULT = false;
    /** <p>Whether country banning is enabled. */
    private boolean _enableCountryBan;
    /** <p>Config key turning the XG router ban on or off. */
    private static final String PROP_ENABLE_XG_BAN = "router.banlistXG";
    /** <p>Banning XG capacity routers is off by default. */
    private static final boolean ENABLE_XG_BAN_DEFAULT = false;
    /** <p>Whether the XG router ban is enabled. */
    private boolean _enableXgBan;
    /** <p>Config key turning the LU router ban on or off. */
    private static final String PROP_ENABLE_LU_BAN = "router.banlistLU";
    /** <p>Banning LU capacity routers is off by default. */
    private static final boolean ENABLE_LU_BAN_DEFAULT = false;
    /** <p>Whether the LU router ban is enabled. */
    private boolean _enableLuBan;
    /**
     * <p>Config key turning the introducer-cap ban on or off, for an SSU2
     * address advertising more introducers than the spec allows.
     */
    private static final String PROP_ENABLE_INTRODUCER_BAN = "router.banlistIntroducers";
    /** <p>Banning introducer-capped routers is on by default. */
    private static final boolean ENABLE_INTRODUCER_BAN_DEFAULT = true;
    /** <p>Whether the introducer-cap ban is enabled. */
    private boolean _enableIntroducerBan;
    /** <p>Config key turning the invalid version ban on or off. */
    private static final String PROP_ENABLE_INVALID_VERSION_BAN = "router.banlistInvalidVersion";
    /** <p>Banning invalid router versions is on by default. */
    private static final boolean ENABLE_INVALID_VERSION_BAN_DEFAULT = true;
    /** <p>Whether the invalid version ban is enabled. */
    private boolean _enableInvalidVersionBan;
    /**
     * <p>Config key turning the bad publication date ban on or off, for a
     * router info published in the past epoch.
     */
    private static final String PROP_ENABLE_PUB_DATE_BAN = "router.banlistPubDate";
    /** <p>Banning bad publication dates is on by default. */
    private static final boolean ENABLE_PUB_DATE_BAN_DEFAULT = true;
    /** <p>Whether the bad publication date ban is enabled. */
    private boolean _enablePubDateBan;
    /** <p>Config key turning the contradictory caps ban on or off. */
    private static final String PROP_ENABLE_RU_CAPS_BAN = "router.banlistRUCaps";
    /** <p>Banning contradictory reachability caps is on by default. */
    private static final boolean ENABLE_RU_CAPS_BAN_DEFAULT = true;
    /** <p>Whether the contradictory caps ban is enabled. */
    private boolean _enableRUCapsBan;
    /** <p>Config key listing capability letters to ban. */
    private static final String PROP_CUSTOM_CAPABILITY_BANS = "router.banlistCapabilities";
    /** <p>Splits the capability ban list on commas and spaces. */
    private static final Pattern COMMA_SPLIT = Pattern.compile("[,\\s]+");
    /** <p>Capability letters to ban, from the config. */
    private String _customCapabilityBans;

    /**
     * <p>Hash of 387 zeros.
     *
     * @since 0.9.66
     */
    public static final Hash HASH_ZERORI = new Hash(Base64.decode("MRn86w6tHQgE25D7DIejOBCJ-dImSjdsQaOaBuUypkE="));

    /** <p>Entry representing a banned peer with expiration and reason information. */
    public static class Entry {
        /** <p>When it should expire, per the i2p clock. */
        public long expireOn;
        /**
         * <p>When this ban was first recorded, per the i2p clock; 0 when unknown.
         * <p>Separate from {@link #expireOn} because the ban duration varies by
         * class and by transport, so the start time cannot be derived from the
         * expiry. Needed to answer "was this peer already banned when the build
         * was dispatched, or did the ban land mid-flight" — the two need
         * different fixes, and only the duration was previously observable.
         * <p>On a re-ban that keeps the older, longer expiry this retains the
         * <em>original</em> start time: what matters is how long the banlist
         * has been holding this peer, not when the latest report arrived.
         *
         * @since 0.9.71+
         */
        public long addedOn;
        /** <p>Why they were banlisted. */
        public String cause;
        /** <p>Separate code so cause can contain {0} for translation. */
        public String causeCode;
        /** <p>Transports to ban, null means all transports. */
        public Set<String> transports;
        /**
         * <p>How many bans this peer has earned, counted on the one record the
         * banlist already holds for it - the previous ban's entry is still in the
         * map when the next one is minted, because an expired entry is kept for
         * {@link #BAN_STRIKE_RETENTION_MS} before the cleanup job takes it. A
         * count above one marks a repeat offender, which is the peer the pressure
         * relief in {@link #reduceDurations} must not shorten: a short ban on a
         * peer that keeps coming back is what mints the next ban.
         *
         * @since 0.9.72+
         */
        public int strikes;

        /** <p>Constructs an empty entry. */
        public Entry() {
            // intentionally empty - default constructor
        }
    }

    /**
     * <p>Default ban duration for transient bans.
     */
    public static final long BANLIST_DURATION_MS = 7*60*1000L; // Don't make this too long as the failure may be transient due to connection limits.
    /**
     * <p>Maximum ban duration for transient bans.
     */
    public static final long BANLIST_DURATION_MAX = 30*60*1000L;
    /**
     * <p>Default ban duration for transport-specific bans.
     */
    public static final long BANLIST_DURATION_PARTIAL = 10*60*1000L;
    /**
     * <p>Permanent ban duration (will be rounded down to 180 days on console).
     */
    public static final long BANLIST_DURATION_FOREVER = 181L*24*60*60*1000L; // will get rounded down to 180d on console

    /**
     * <p>Buggy i2pd fork.
     *
     * @since 0.9.52
     */
    public static final long BANLIST_DURATION_NO_NETWORK = 30*24*60*60*1000L;
    /**
     * <p>Ban duration for private IP addresses.
     */
    public static final long BANLIST_DURATION_PRIVATE = 2*60*60*1000L;
    /**
     * <p>Ban duration for repeat bad packet offenders.
     */
    public static final long BANLIST_DURATION_BAD_PACKETS = 60*60*1000L; // 1 hour
    /**
     * <p>Ban duration for a peer that keeps failing path verification. A day, not
     * an hour: the failure repeats at the peer's packet rate, so it is a
     * property of that router's implementation and not a transient.
     *
     * @since 0.9.72+
     */
    public static final long BANLIST_DURATION_PATH_FAILURE = 24*60*60*1000L; // 24 hours
    /**
     * <p>Ban duration for a low-tier unreachable peer (the LU rule).
     * <p>Eight hours, not one. The rule re-fires the moment the ban lapses, so a
     * one-hour ban is a one-hour pause in a loop, not a decision. Measured over
     * the ban event log of a live router: 24,733 distinct routers were LU-banned,
     * 22,709 of them more than once, and the gap between consecutive bans of the
     * same router had a median of 1.8h with 16,313 gaps in the 1h-1h15m bucket -
     * the ban expires and the peer is banned again within minutes, because the
     * LU flag that produced it has not changed. Those re-bans are 6,118 of the
     * 7,541 entries in the banlist at any moment, and each one costs a RouterInfo
     * store attempt, a banlist write and a tier eviction.
     * <p>The population is botnet nodes rather than clients we are locking out:
     * it is one version (0.9.68) at 14,368 of the distinct hashes, flagged low
     * tier <em>and</em> unreachable on every transport. A longer ban costs build
     * candidates we could not use anyway and buys eight times fewer repeats.
     *
     * @since 0.9.72+
     */
    public static final long BANLIST_DURATION_LU = 8L*60*60*1000L; // 8 hours
    /** <p>Wait before the cleanup job first runs. */
    private static final long BANLIST_CLEANER_START_DELAY = BANLIST_DURATION_PARTIAL;

    /**
     * <p>Ban count baseline for proportional duration reduction.
     * At this count or below, no reduction is applied.
     * Above this, remaining durations are scaled by baseline / count,
     * minimum scale floor MIN_BAN_SCALE.
     */
    static final int BAN_COUNT_BASELINE = 3000;
    /** <p>Smallest factor a ban duration may be scaled by. */
    private static final double MIN_BAN_SCALE = 0.25;
    /** <p>Eligible ban durations for reduction: &gt; 4 hours. */
    static final long BAN_REDUCTION_MIN = 4 * 60 * 60 * 1000L;
    /** <p>Eligible ban durations for reduction: &lt; 1 week. */
    static final long BAN_REDUCTION_MAX = 7 * 24 * 60 * 60 * 1000L;
    /** <p>Above this count, ALL bans over 1h are halved regardless of existing scaling. */
    static final int BAN_COUNT_HIGH = 8000;
    /** <p>A ban with more than this much left is halved once the count is over {@link #BAN_COUNT_HIGH}. */
    static final long BAN_HALVE_CUTOFF = 60 * 60 * 1000L;

    /**
     * <p>How long an expired entry stays in the map after its ban has run, long
     * enough for the next ban of the same peer to find it and count itself as a
     * repeat. The entry is not a standing ban - every reader checks the expiry -
     * it is the strike record the banlist would otherwise throw away.
     * <p>Two hours because that is the interval the repeats actually arrive on:
     * over one router's session, 33,660 LU records came from 16,058 peers, and the
     * busiest of them re-offended every 1.5 hours - 7 times in 8 hours. Shorter
     * than that and the count never reaches two, so no peer is ever recognised as
     * a repeat offender; longer and the map holds stale records for no gain.
     *
     * @since 0.9.72+
     */
    static final long BAN_STRIKE_RETENTION_MS = 2L*60*60*1000L;

    /**
     * <p>Whether an entry is still held for its strike count rather than for a ban
     * still running: its expiry has passed, but not by more than
     * {@link #BAN_STRIKE_RETENTION_MS}. Such an entry bans nobody - it only says
     * this peer has been here before.
     *
     * @param expireOn when the peer's last ban ran out
     * @param now the current time in ms
     * @return true if the entry is kept for its strikes and not for a standing ban
     * @since 0.9.72+
     */
    static boolean strikeRecordRetained(long expireOn, long now) {
        return expireOn <= now && now - expireOn <= BAN_STRIKE_RETENTION_MS;
    }

    /**
     * <p>Whether the pressure relief may shorten this ban. A peer on its first ban
     * is one data point and its ban is the cheap thing to trim; a peer already
     * banned once by this router is a repeat offender, and shortening its ban is
     * what brings it back to be banned again. Measured over one router's session:
     * the LU class alone re-minted 33,660 bans in 8 hours, one peer 7 times,
     * because the relief kept cutting its 8-hour ban to about 1.5 hours.
     *
     * @param strikes how many bans this peer has earned, from {@link Entry#strikes}
     * @return true if the peer has been banned before and its ban is exempt from
     *         the pressure relief
     * @since 0.9.72+
     */
    static boolean isRepeatOffender(int strikes) {
        return strikes > 1;
    }

    /** <p>Strike counts stop counting here - past this the peer is a fixture, not a statistic. */
    static final int MAX_STRIKES = 32;

    /**
     * <p>How far a repeat offender's ban may be lengthened. It stays far below
     * {@link #BANLIST_PERMANENT_MIN_DURATION}, so escalating a peer's term never
     * turns a policy ban into one of the permanent class the pressure relief and
     * the ceiling both leave alone.
     */
    static final long BAN_REPEAT_MAX_MS = 24L*60*60*1000L;

    /**
     * <p>The term for a ban minted by a peer this router has already banned: the
     * class's own duration multiplied by the number of bans the peer has earned,
     * capped at {@link #BAN_REPEAT_MAX_MS}. Each repeat costs the peer proportionally
     * more time off the network while the router stops paying the build, the
     * handshake and the ban record for it again.
     * <p>A first ban, and any permanent ban, is returned unchanged - the peer has
     * not earned anything yet, and a feed's or the operator's term is not this
     * router's to lengthen.
     *
     * @param durationMs the term the caller asked for, in ms
     * @param strikes how many bans this peer has earned, from {@link Entry#strikes}
     * @return the term to run, never shorter than the one asked for
     * @since 0.9.72+
     */
    static long repeatBanDuration(long durationMs, int strikes) {
        if (strikes <= 1 || durationMs <= 0 || isPermanentBan(durationMs)) {return durationMs;}
        long escalated = Math.min(durationMs * Math.min(strikes, 4), BAN_REPEAT_MAX_MS);
        return Math.max(escalated, durationMs);
    }

    /**
     * <p>A ban is one of the permanent ones when it has run, or was minted to run,
     * for at least this long. Measured from the moment the banlist first
     * recorded the peer to the furthest expiry it holds, so it does not slip
     * below the threshold as the ban ages — the same measure the ceiling check
     * uses when admitting a new ban. These are the bans the pressure relief in
     * {@link #reduceDurations} and the ceiling enforced by {@link #pruneExcess}
     * leave alone: a signed feed's list, a country ban, the operator's bans on
     * /configpeer, our own previous identity, a peer on another network. The
     * threshold is above the longest ban a peer can buy for itself - 30 days,
     * the unspecified-network class any peer earns with one RouterInfo - and
     * below {@link #BANLIST_DURATION_FOREVER}, so a flood of cheap bans is
     * still shortened and dropped while the bans that matter are not.
     * <p>
     * Measuring the time left instead, as this did, makes a 181-day ban stop
     * being permanent on its 91st day: the halving pass then took it from 81
     * days to under an hour in about 40 minutes of passes, which is the exact
     * failure the exemption exists to prevent.
     * <p>
     * This is not the question {@link #isBanlistedForever(Hash)} asks: that one
     * is whether a ban is hard enough to refuse an inbound handshake.
     *
     * @since 0.9.72+
     */
    static final long BANLIST_PERMANENT_MIN_DURATION = 90L*24*60*60*1000L;

    /**
     * <p>Banlist ceiling for a slow router, the size upstream gives it. It is
     * below {@link #BAN_COUNT_HIGH}, so a low-memory router bounds the list by
     * dropping the bans expiring soonest rather than by shortening them.
     */
    static final int MAX_BAN_ENTRIES_SLOW = 2048;
    /** <p>Banlist ceiling for a desktop router, the size upstream gives it. */
    static final int MAX_BAN_ENTRIES = 16384;

    /**
     * <p>How long {@link #pruneForRoom(long)} waits after a trim that found
     * nothing to drop. That pass sorts every droppable entry to answer "no",
     * and its answer cannot change until a ban expires, so a burst of adds at
     * the ceiling would otherwise pay for the sort once per ban.
     *
     * @since 0.9.72+
     */
    private static final long PRUNE_ROOM_SPACING_MS = 60L*1000;

    /**
     * <p>A ban that expires after this will return true in {@link #isBanlistedForever(Hash)}.
     * In the transports, "forever" is treated as a hard ban, and both
     * inbound and outbound connections will be rejected.
     * Not-forever is treated as a soft ban, with outbound rejected
     * but inbound will be allowed and will automatically unban.
     */
    private static final long BANLIST_FOREVER_THRESHOLD = 24*60*60*1000L;

    /**
     * <p>Seeds the entry maps, bans the known invalid hashes, and reads the config.
     *
     * @param context the router context
     */
    public Banlist(RouterContext context) {
        _context = context;
        _log = context.logManager().getLog(Banlist.class);
        _entries = new ConcurrentHashMap<>(16);
        _maxBanEntries = maxBanEntries();
        _badPacketIPs = new ConcurrentHashMap<>(64);
        _portHoppingIPs = new ConcurrentHashMap<>(64);
        _pathFailures = new ConcurrentHashMap<>(64);
        _context.jobQueue().addJob(new Cleanup(_context));
        banlistRouterForever(Hash.FAKE_HASH, "" + "Invalid Hash"); // i2pd bug?
        banlistRouterForever(HASH_ZERORI, "" + "Invalid Hash (All zeros)");
        initConfig();
    }

    /**
     * <p>Initialize configurable properties.
     * Reads from router config, falls back to defaults.
     */
    private void initConfig() {
        _maxOffenses = _context.getProperty(PROP_MAX_OFFENSES, MAX_OFFENSES_DEFAULT);
        _offenseWindow = _context.getProperty(PROP_OFFENSE_WINDOW, OFFENSE_WINDOW_DEFAULT);
        _startupGrace = _context.getProperty(PROP_STARTUP_GRACE, STARTUP_GRACE_DEFAULT);
        _badPacketDuration = _context.getProperty(PROP_BAD_PACKET_DURATION, BANLIST_DURATION_BAD_PACKETS_DEFAULT);
        _enableBadPacketBan = "true".equals(_context.getProperty(PROP_ENABLE_BAD_PACKET_BAN, String.valueOf(ENABLE_BAD_PACKET_BAN_DEFAULT)));
        _enablePortHoppingBan = "true".equals(_context.getProperty(PROP_ENABLE_PORT_HOPPING_BAN, String.valueOf(ENABLE_PORT_HOPPING_BAN_DEFAULT)));
        _enableBlocklist = "true".equals(_context.getProperty(PROP_ENABLE_BLOCKLIST, String.valueOf(ENABLE_BLOCKLIST_DEFAULT)));
        _enableTorBlocklist = "true".equals(_context.getProperty(PROP_ENABLE_TOR_BLOCKLIST, String.valueOf(ENABLE_TOR_BLOCKLIST_DEFAULT)));
        _enableCountryBan = "true".equals(_context.getProperty(PROP_ENABLE_COUNTRY_BAN, String.valueOf(ENABLE_COUNTRY_BAN_DEFAULT)));
        _enableXgBan = "true".equals(_context.getProperty(PROP_ENABLE_XG_BAN, String.valueOf(ENABLE_XG_BAN_DEFAULT)));
        _enableLuBan = "true".equals(_context.getProperty(PROP_ENABLE_LU_BAN, String.valueOf(ENABLE_LU_BAN_DEFAULT)));
        _enableIntroducerBan = "true".equals(_context.getProperty(PROP_ENABLE_INTRODUCER_BAN, String.valueOf(ENABLE_INTRODUCER_BAN_DEFAULT)));
        _enableInvalidVersionBan = "true".equals(_context.getProperty(PROP_ENABLE_INVALID_VERSION_BAN, String.valueOf(ENABLE_INVALID_VERSION_BAN_DEFAULT)));
        _enablePubDateBan = "true".equals(_context.getProperty(PROP_ENABLE_PUB_DATE_BAN, String.valueOf(ENABLE_PUB_DATE_BAN_DEFAULT)));
        _enableRUCapsBan = "true".equals(_context.getProperty(PROP_ENABLE_RU_CAPS_BAN, String.valueOf(ENABLE_RU_CAPS_BAN_DEFAULT)));
        _customCapabilityBans = _context.getProperty(PROP_CUSTOM_CAPABILITY_BANS, "");
    }

    /**
     * <p>Reload configuration from properties.
     * Called when settings are changed in the console.
     *
     * @since 0.9.70+
     */
    public void reloadConfig() {
        initConfig();
    }

    /**
     * <p>Clear all session-based bans.
     *
     * @since 0.9.70+
     */
    public void clearSessionBans() {
        _entries.clear();
        _badPacketIPs.clear();
        _portHoppingIPs.clear();
        _pathFailures.clear();
    }

    /**
     * <p>Get the current max offenses setting.
     *
     * @return the maximum offenses before auto-ban
     * @since 0.9.70+
     */
    public int getMaxOffenses() { return _maxOffenses; }

    /**
     * <p>Get the current offense window setting in ms.
     *
     * @return the offense window in milliseconds
     * @since 0.9.70+
     */
    public long getOffenseWindow() { return _offenseWindow; }

    /**
     * <p>Get the current startup grace period in ms.
     *
     * @return the startup grace period in milliseconds
     * @since 0.9.70+
     */
    public long getStartupGrace() { return _startupGrace; }

    /**
     * <p>Get the current bad packet ban duration in ms.
     *
     * @return the bad packet ban duration in milliseconds
     * @since 0.9.70+
     */
    public long getBadPacketDuration() { return _badPacketDuration; }

    /**
     * <p>Check if bad packet auto-ban is enabled.
     *
     * @return true if bad packet auto-ban is enabled
     * @since 0.9.70+
     */
    public boolean isBadPacketBanEnabled() { return _enableBadPacketBan; }

    /**
     * <p>Check if port hopping auto-ban is enabled.
     *
     * @return true if port hopping auto-ban is enabled
     * @since 0.9.70+
     */
    public boolean isPortHoppingBanEnabled() { return _enablePortHoppingBan; }

    /**
     * <p>Check if IP blocklist is enabled.
     *
     * @return true if IP blocklist is enabled
     * @since 0.9.70+
     */
    public boolean isBlocklistEnabled() { return _enableBlocklist; }

    /**
     * <p>Check if Tor exit node blocklist is enabled.
     *
     * @return true if Tor exit node blocklist is enabled
     * @since 0.9.70+
     */
    public boolean isTorBlocklistEnabled() { return _enableTorBlocklist; }

    /**
     * <p>Check if country-based bans are enabled.
     *
     * @return true if country-based bans are enabled
     * @since 0.9.70+
     */
    public boolean isCountryBanEnabled() { return _enableCountryBan; }

    /**
     * <p>Check if XG router bans are enabled.
     * XG = unlimited bandwidth (X), no transit tunnels (G) - often botnet indicators.
     *
     * @return true if XG router bans are enabled
     * @since 0.9.70+
     */
    public boolean isXgBanEnabled() { return _enableXgBan; }

    /**
     * <p>Whether the LU ban is enabled - banning peers that publish a low
     * bandwidth tier and no reachability, see
     * {@link #isLowTierUnreachable(String)}.
     * <p>
     * This covers the ban and the NetDb rule that skips storing such a peer. It
     * does not cover the wider rule that keeps unreachable and low-bandwidth
     * RouterInfos off disk, and it does not cover the disconnect: a peer this
     * switch leaves unbanned is still not persisted while it is unreachable, and
     * its session is still dropped once its RouterInfo is rejected. The switch
     * decides whether we record what the peer published, not whether we stay
     * connected to it.
     *
     * @return true if LU router bans are enabled
     * @since 0.9.70+
     */
    public boolean isLuBanEnabled() { return _enableLuBan; }

    /**
     * <p>Check if introducer-cap router bans are enabled. An SSU2 address
     * advertising more than the spec's five introducers is out of spec -
     * usually a scanner or a modified client - so it can be banned when we
     * learn of it, not only when we handshake.
     *
     * @return true if over-cap introducer bans are enabled
     * @since 0.9.72+
     */
    public boolean isIntroducerBanEnabled() { return _enableIntroducerBan; }

    /**
     * <p>Check the invalid-RouterInfo-version ban is enabled. A RouterInfo
     * publishing a version above every released version is fabricated, so it
     * can be banned where it is seen rather than only at the handshake. The
     * RouterInfo is rejected and the session dropped either way; the switch
     * decides only whether the identity is banlisted as well.
     *
     * @return true if fabricated-version bans are enabled
     * @since 0.9.72+
     */
    public boolean isInvalidVersionBanEnabled() { return _enableInvalidVersionBan; }

    /**
     * <p>Check the invalid-publication-date ban is enabled.
     *
     * @return true if bad-publication-date bans are enabled
     * @since 0.9.72+
     */
    public boolean isPubDateBanEnabled() { return _enablePubDateBan; }

    /**
     * <p>Check the contradictory-reachability-caps ban is enabled.
     *
     * @return true if routers publishing both R and U are banned
     * @since 0.9.72+
     */
    public boolean isRUCapsBanEnabled() { return _enableRUCapsBan; }

    /**
     * <p>Highest I2P version recognised as real. No released version reaches it,
     * so a RouterInfo publishing a version at or above this ceiling has built
     * the RouterInfo by hand - usually a scanner probing for netdb storage.
     * Kept here so the NTCP2 handshake, the floodfill store path and the data
     * store all agree on one ceiling.
     *
     * @since 0.9.72+
     */
    static final String MAX_VALID_VERSION = "2.5.0";

    /**
     * <p>Whether a RouterInfo version is above every version that has been
     * released, which makes the RouterInfo fabricated rather than merely old.
     *
     * @param version the version string from the RouterInfo, may be null
     * @return true if the version is not a plausible released version
     * @since 0.9.72+
     */
    public static boolean isInvalidVersion(String version) {
        return version != null && VersionComparator.comp(version, MAX_VALID_VERSION) >= 0;
    }

    /**
     * <p>Whether a capability string claims to be reachable and unreachable at
     * once. The two flags are mutually exclusive by definition, so a router
     * publishing both has assembled its own RouterInfo rather than run a
     * router that measured its reachability.
     *
     * @param caps the capability string, may be null
     * @return true if both the R and U flags are present
     * @since 0.9.72+
     */
    public static boolean publishesContradictoryCaps(String caps) {
        return caps != null &&
               caps.indexOf(Router.CAPABILITY_REACHABLE) >= 0 &&
               caps.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
    }

    /**
     * <p>Whether a capability string is the LU condition: a peer that advertises
     * little bandwidth and cannot be reached as a client. Low tier is BW12 or
     * BW32; unreachable is the U flag, or the absence of R, which is how the
     * transports read a peer that never answered a handshake.
     * <p>
     * This is the one definition of the condition. The two bans in
     * KademliaNetworkDatabaseFacade, the store rules in PersistentDataStore and
     * TransientDataStore, and the request throttle all ask the same question of
     * the same RouterInfo, and they used to answer it from five hand-written
     * capability tests that disagreed about which tiers counted - one read
     * BW12 only, another BW32 only. A peer could be banned on one path and kept
     * on another.
     * <p>
     * ParticipatingThrottler's low-share test is deliberately wider than this -
     * it also counts BW64 and the no-transit G flag - and is not this question.
     *
     * @param caps the capability string, may be null
     * @return true if the peer is both low tier and unreachable
     * @since 0.9.72+
     */
    public static boolean isLowTierUnreachable(String caps) {
        if (caps == null) return false;
        boolean isLowTier = caps.indexOf(Router.CAPABILITY_BW12) >= 0 ||
                            caps.indexOf(Router.CAPABILITY_BW32) >= 0;
        boolean isUnreachable = caps.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0 ||
                                caps.indexOf(Router.CAPABILITY_REACHABLE) < 0;
        return isLowTier && isUnreachable;
    }

    /**
     * <p>Check if a retroactive NetDb purge sweep is needed.
     * True if LU/XG/introducer bans, the RouterInfo validation bans (version,
     * publication date, reachability flags), or custom capability bans are
     * enabled.
     *
     * @return true if existing routers should be purged
     * @since 0.9.70+
     */
    public boolean shouldPurgeExistingRouters() {
        return _enableLuBan || _enableXgBan || _enableIntroducerBan ||
               _enableInvalidVersionBan || _enablePubDateBan || _enableRUCapsBan ||
               (_customCapabilityBans != null && !_customCapabilityBans.isEmpty());
    }

    /**
     * <p>Get custom capability ban pattern.
     * Format: string of capability letters (e.g., "DG", "UX").
     *
     * @return the custom capability ban pattern, or empty string if none
     * @since 0.9.70+
     */
    public String getCustomCapabilityBans() { return _customCapabilityBans != null ? _customCapabilityBans : ""; }

    /**
     * <p>Check if router capabilities match any of the custom ban patterns.
     * <p>
     * A pattern may carry an exclusion group after '!': "G!f" matches
     * routers with G in their caps unless they are also floodfills.
     * Exclusions require at least one required character.
     * <p>
     * Comparison is case-sensitive throughout: capability letters are
     * case-significant (lowercase 'f' is floodfill, uppercase letters are
     * separate meanings), so neither the stored patterns nor the router's
     * caps may be case-folded before matching.
     *
     * @param capabilities router capabilities string (e.g., "XfP")
     * @return the matched pattern exactly as configured (e.g., "G!f") or null if no match
     * @since 0.9.70+
     */
    public String shouldBanlistByCapability(String capabilities) {
        return matchCapabilityPattern(capabilities, _customCapabilityBans);
    }

    /**
     * <p>Pure decision helper: match a capabilities string against a
     * comma/space-separated list of capability ban patterns.
     * <p>
     * Each pattern is a set of required characters, optionally followed by
     * '!'. A router matches when it carries every required character and
     * none of the excluded ones. A pattern with an empty required part can
     * never match, so a bare exclusion cannot ban the entire network.
     * Case-sensitive: see {@link #shouldBanlistByCapability}.
     *
     * @param capabilities router capabilities string, may be null
     * @param patternsStr configured patterns, may be null or empty
     * @return the first matching pattern as configured, or null if none match
     * @since 0.9.70+
     */
    static String matchCapabilityPattern(String capabilities, String patternsStr) {
        if (patternsStr == null || patternsStr.isEmpty() || capabilities == null || capabilities.isEmpty()) {
            return null;
        }
        String[] patterns = COMMA_SPLIT.split(patternsStr);
        for (String pattern : patterns) {
            pattern = pattern.trim();
            if (pattern.isEmpty()) continue;
            int bang = pattern.indexOf('!');
            String required = bang >= 0 ? pattern.substring(0, bang) : pattern;
            String excluded = bang >= 0 ? pattern.substring(bang + 1) : "";
            if (required.isEmpty()) continue;
            boolean ok = true;
            for (int i = 0; i < required.length() && ok; i++) {
                if (capabilities.indexOf(required.charAt(i)) < 0) {ok = false;}
            }
            for (int i = 0; i < excluded.length() && ok; i++) {
                if (capabilities.indexOf(excluded.charAt(i)) >= 0) {ok = false;}
            }
            if (ok) return pattern;
        }
        return null;
    }

    /** <p>Periodically removes expired bans and offenses. */
    private class Cleanup extends JobImpl {
        /**
         * <p>Creates the periodic banlist cleanup job.
         *
         * @param ctx the router context
         */
        public Cleanup(RouterContext ctx) {
            super(ctx);
            getTiming().setStartAfter(ctx.clock().now() + BANLIST_CLEANER_START_DELAY);
        }

        public String getName() {return "Expire Banned Peers";}

        /**
         * <p>Removes ban entries whose bans have run and whose strike record has
         * aged out, and updates message history. An entry whose ban expired inside
         * {@link #BAN_STRIKE_RETENTION_MS} is kept - it is the record the next ban
         * of that peer reads to know it is a repeat.
         */
        public void runJob() {
            List<Map.Entry<Hash, Entry>> expired = new ArrayList<>(4);
            long now = getContext().clock().now();
            try {
                for (Iterator<Map.Entry<Hash, Entry>> iter = _entries.entrySet().iterator(); iter.hasNext(); ) {
                    Map.Entry<Hash, Entry> e = iter.next();
                    if (e.getValue().expireOn <= now && !strikeRecordRetained(e.getValue().expireOn, now)) {
                        iter.remove();
                        expired.add(new AbstractMap.SimpleEntry<>(e.getKey(), e.getValue()));
                    }
                }
            } catch (IllegalStateException ise) { /* ignored */ } // next time...
            for (Map.Entry<Hash, Entry> e : expired) {
                _context.messageHistory().unbanlist(e.getKey());
                if (_log.shouldDebug()) {
                    Entry ban = e.getValue();
                    _log.debug(banExpiredLine(PeerLogFormatter.routerHashTag(e.getKey(), _context.routerHash()),
                                              banReason(ban), banDuration(ban.expireOn, ban.addedOn, now)));
                }
            }
            // One record for the pass, not one per peer: a single sweep took 754
            // of the 761 ban-lift records in an eleven-minute log ring.
            if (!expired.isEmpty() && _log.shouldInfo()) {
                _log.info(banSweepLine(expired.size(), _entries.size()));
            }

            // Proportionally reduce durations of longer bans when count is high
            reduceDurations(now);

            // Shortening bans is no bound on the size of the list: a flood of
            // cheap RouterInfos leaves it as full as it filled. Give back the
            // bans with the least time left, so the room is there for the ones
            // still doing work.
            pruneExcess(now);

            // Offense counts older than the window can no longer reach the
            // threshold, and a spoofed-source flood leaves one entry per source
            // behind it, so drop them here.
            pruneOffenses(now);

            requeue(5L*60*1000);
        }
    }

    /**
     * <p>When the ban count exceeds BAN_COUNT_BASELINE, proportionally reduce
     * remaining durations of eligible entries (between BAN_REDUCTION_MIN
     * and BAN_REDUCTION_MAX) to keep the list manageable under memory pressure.
     * Scaling: remaining *= max(MIN_BAN_SCALE, (double) BAN_COUNT_BASELINE / count).
     * <p>A peer this router has already banned is skipped - see
     * {@link #isRepeatOffender(int)}. The relief is aimed at a flood of peers seen
     * once, and a repeat offender is not that: shortening its ban is what puts it
     * back on the list, which is how one router re-minted 33,660 LU bans in 8
     * hours while the relief was running.
     *
     * @param now the current time in ms, the reference for each entry's
     *            remaining duration
     */
    private void reduceDurations(long now) {
        int count = _entries.size();
        if (count <= BAN_COUNT_BASELINE)
            return;
        double scale = (double) BAN_COUNT_BASELINE / count;
        if (scale < MIN_BAN_SCALE)
            scale = MIN_BAN_SCALE;
        boolean halving = count > BAN_COUNT_HIGH;
        int scaledCount = 0;
        int halvedCount = 0;
        int exemptCount = 0;
        for (Entry e : _entries.values()) {
            long expireOn = e.expireOn;
            long addedOn = e.addedOn;
            if (isRepeatOffender(e.strikes)) {
                exemptCount++;
                continue;
            }
            long newExpireOn = scaledExpiry(expireOn, addedOn, now, scale);
            if (newExpireOn != expireOn) {scaledCount++;}
            if (halving) {
                long halvedOn = halvedExpiry(newExpireOn, addedOn, now);
                if (halvedOn != newExpireOn) {halvedCount++;}
                newExpireOn = halvedOn;
            }
            if (newExpireOn != expireOn) {
                e.expireOn = newExpireOn;
            }
        }
        if (exemptCount > 0 && _log.shouldDebug()) {
            _log.debug("Ban pressure relief -> Repeat offenders kept their full term" +
                       " * Exempt: " + exemptCount + " * Bans: " + count);
        }
        if (scaledCount > 0 && _log.shouldDebug()) {
            _log.debug("Reduced ban durations -> Bans: " + count + " * Scaled: " + scaledCount +
                       " * Scale: " + scale);
        }
        if (halvedCount > 0 && _log.shouldInfo()) {
            _log.info("Banlist over " + BAN_COUNT_HIGH + " -> Halved bans over " +
                      DataHelper.formatDuration(BAN_HALVE_CUTOFF) + " * Bans: " + count +
                      " * Halved: " + halvedCount);
        }
    }

    /**
     * <p>A cause written for translation carries {@code {0}} and keeps the value in
     * the entry's code - the console's banlist page fills it with
     * {@code _t(cause, code)}. Everywhere else the placeholder has to be filled
     * by hand, or the reader is shown {@code Excessive clock skew ({0})} where a
     * duration belongs.
     *
     * @param entry the ban being described, its cause and code already stored
     * @return the cause with its placeholder filled, "" when there is no cause
     * @since 0.9.72+
     */
    static String banCauseWithCode(Entry entry) {
        String cause = entry.cause;
        if (cause == null || cause.isEmpty()) {return "";}
        String code = entry.causeCode;
        return code != null && !code.isEmpty() ? cause.replace("{0}", code) : cause;
    }

    /**
     * <p>The reason a ban was recorded, in the words stored with the entry, with
     * its whitespace collapsed for one line - a reason is stored in the words
     * the console shows and read back here as a value inside a log line. A
     * {@code {0}} written for translation is filled from the entry's code, the
     * same way the banlist page fills it. An entry with no reason stored - one
     * made by a caller with nothing to say - says so rather than printing null.
     *
     * @param entry the ban being reported, or null for a ban that was never stored
     * @return the reason to log, never null
     * @since 0.9.72+
     */
    static String banReason(Entry entry) {
        if (entry == null || entry.cause == null || entry.cause.isEmpty()) {return "no reason recorded";}
        return banCauseWords(banCauseWithCode(entry));
    }

    /**
     * <p>The record for one ban whose expiry passed: how long the banlist held the
     * peer, and why they were put there.
     * <p>
     * The line written before this one read "Removing expired ban from [x]" - a
     * gerund that named neither the ban nor its length nor its reason - and the
     * cleanup pass wrote one of them per entry, 754 of them in a single sweep.
     * Those per-peer records now sit at debug behind the sweep's own aggregate.
     *
     * @param peerTag the peer's log tag, from
     *                {@link net.i2p.router.util.PeerLogFormatter#routerHashTag}
     * @param reason the stored reason, from {@link #banReason(Entry)}
     * @param ranMs how long the ban held the peer, in ms
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String banExpiredLine(String peerTag, String reason, long ranMs) {
        return "Ban expired for " + peerTag + " -> Cleared it from the banlist" +
               "\n* Reason: " + reason + " * Banned for: " + DataHelper.formatDuration(ranMs);
    }

    /**
     * <p>The record for a ban lifted before its expiry, by an operator, by a peer
     * that came back and proved it, or by the transport that finally reached it.
     * <p>
     * The line written before this one claimed the ban had expired - it had not,
     * it still had time to run - and named no scope, so a lift of one transport's
     * ban read as a full release. It was also written twice per call: once before
     * the entry was removed and once after, with the first of the two reporting a
     * removal that had not happened yet.
     *
     * @param peerTag the peer's log tag, from
     *                {@link net.i2p.router.util.PeerLogFormatter#routerHashTag}
     * @param scope what the lift covered, in prose - the transports cleared and
     *              any still banned
     * @param reason the stored reason, from {@link #banReason(Entry)}
     * @param timeLeftMs how long the ban had left to run, in ms, zero or less for
     *                   one that had already run out
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String banLiftedLine(String peerTag, String scope, String reason, long timeLeftMs) {
        return "Ban lifted for " + peerTag + " -> " + scope +
               "\n* Reason: " + reason + " * Time left: " +
               (timeLeftMs > 0 ? DataHelper.formatDuration(timeLeftMs) : "None");
    }

    /**
     * <p>The record for one cleanup pass over the banlist: how many bans it cleared
     * and how many it left standing.
     * <p>
     * The pass used to write one record per expired entry - 754 in a single sweep,
     * the largest single source of info records in an eleven-minute log ring - and
     * never said what it had done to the list as a whole.
     *
     * @param expired bans the pass cleared
     * @param remaining bans the pass left standing
     * @return the line to log, on one line, never null
     * @since 0.9.72+
     */
    static String banSweepLine(int expired, int remaining) {
        return "Banlist sweep -> Cleared the expired bans" +
               " * Expired: " + expired + " * Still banned: " + remaining;
    }

    /**
     * <p>Columns the refused-ban row may spend. The cause is cut to what is left
     * of the budget once the finding and the limit segment are laid out, so a
     * long cause never pushes the row onto a second line.
     */
    private static final int REFUSED_ROW_BUDGET = 100;

    /**
     * <p>Builds the row for a ban the list could not take because it is full.
     * This fires for every ban offered while the list is over its limit - some
     * 39,290 refusals in 11h28m were measured in one run - so the row is one
     * line, and the cause is truncated to the columns the budget leaves.
     *
     * @param maxBans the configured limit the list is at, in bans
     * @param reason the cause stored with the ban that was refused, may be null
     * @return the log row, on one line, never null
     * @since 0.9.72+
     */
    static String refusedBanRow(int maxBans, String reason) {
        String head = "Banlist at its limit -> Refused a new ban" +
                      " * Limit: " + maxBans + " bans * Cause: ";
        String cause = banCauseWords(reason);
        int room = REFUSED_ROW_BUDGET - head.length();
        if (cause.length() > room) {
            cause = cause.substring(0, room);
        }
        return head + cause;
    }

    /**
     * <p>What a lift covered, in prose: the transport the caller named, the
     * transports still banned afterwards, and the fact that a ban stored with no
     * transport list covers every transport. A lift of one transport's ban is not
     * a release, and the record has to say which one it was.
     *
     * @param transport the transport the caller named, null for every transport
     * @param bannedOn the transports the ban stood on before the lift, null when
     *                 it stood on every transport
     * @param stillBannedOn the transports still banned after the lift, empty when
     *                      nothing is
     * @return the scope to log, never null
     * @since 0.9.72+
     */
    static String liftScope(String transport, Set<String> bannedOn, Set<String> stillBannedOn) {
        if (bannedOn == null) {return "Cleared the bans on every transport";}
        if (transport == null) {return "Cleared the bans on " + String.join(", ", bannedOn);}
        if (stillBannedOn == null || stillBannedOn.isEmpty()) {
            return "Cleared the ban on " + transport + ", the last one recorded";
        }
        return "Cleared the ban on " + transport + ", still banned on " + String.join(", ", stillBannedOn);
    }

    /**
     * <p>The record for putting a peer on the banlist: why the ban was minted, how
     * long it runs, and which transports it stands on when that is not all of them.
     * <p>
     * The line written before this one read "Banning [x] for 60 minutes LU Router
     * (0.9.68)" - no arrow, the cause glued to the duration with no label, and
     * when the ban named a transport the two ran together as
     * "on transport SSU2Blocklist: …". It counted the ban in minutes by dividing
     * the ms difference twice, so a blocklist ban of 181 days read as
     * "260640 minutes", and it was written before the merge below, so a re-ban
     * that kept an older, longer expiry reported the expiry it had thrown away.
     * <p>
     * The scope clause went the same way as the unlabelled cause. A ban with no
     * transport list covers every transport, and that is every ban this row is
     * written for except the rare transport-specific one - so "Covers every
     * transport" said nothing, cost twenty characters, and pushed the cause the
     * reader came for onto a second line. The cause now sits after the arrow and
     * the whole record fits one line.
     * <p>
     * A re-ban of a peer already on the list gets the same record. Minting is
     * idempotent - the standing ban's expiry and cause are what the peer is
     * serving either way - so the row would differ only by a clause saying the
     * ban was already there, and that is a line spent saying nothing.
     *
     * @param peerTag the peer's log tag, from
     *                {@link net.i2p.router.util.PeerLogFormatter#routerHashTag}
     * @param transports the transports the ban stands on, null for every transport
     * @param durationMs how long the ban runs, in ms
     * @param reason the cause stored with the ban
     * @return the line to log: one line for the ordinary ban, never null
     * @since 0.9.72+
     */
    static String banMintedLine(String peerTag, Set<String> transports, long durationMs, String reason) {
        boolean everyTransport = transports == null || transports.isEmpty();
        StringBuilder head = new StringBuilder(96);
        head.append("Ban recorded for ").append(peerTag).append(" -> ");
        if (everyTransport)
            {head.append(reason);}
        else
            {head.append("Covers ").append(String.join(", ", transports));}
        StringBuilder tail = new StringBuilder(64);
        tail.append("Duration: ").append(DataHelper.formatDuration(durationMs));
        // The cause is the arrow's target only when nothing else is competing for
        // that slot; a transport-specific ban names its own scope first, and the
        // cause rides beside the duration instead.
        if (!everyTransport)
            tail.append(" * Reason: ").append(reason);
        // One line whenever the record fits the log budget; the duration and cause
        // move to a continuation line only when a long cause will not fit.
        return head.length() + tail.length() + 3 <= BAN_MINTED_LINE_MAX ? head.append(" * ").append(tail).toString()
                                                                       : head.append("\n* ").append(tail).toString();
    }

    /**
     * <p>How long the ban record's first line may run before the tail wraps onto its
     * own. Room is left for the collapsed-repeats tally the throttled call appends
     * to whatever it writes - at the measured flood rate that is
     * {@code  (1/15321 shown)}, sixteen characters riding the end of the row.
     */
    private static final int BAN_MINTED_LINE_MAX = 84;

    /**
     * <p>A parenthetical that carries a version, a date or a count instead of a
     * different cause. {@code Old and slow (0.9.56 / LU)} and the same cause at
     * {@code Old and slow (0.9.61 / LU)} are one rule firing on peers of two
     * ages, and a {@code RouterInfo from the future} ban names the timestamp it
     * tripped on, which differs every time. A qualifier with no digit in it,
     * like the {@code (Floodfill)} on one of the lookup limits, says something
     * the head does not: it stays.
     */
    private static final Pattern BAN_CAUSE_QUALIFIER = Pattern.compile("\\s*\\([^()]*\\d[^()]*\\)$");

    /**
     * <p>The cause of a ban in words fit to log: runs of whitespace collapsed, so a
     * cause written across several lines cannot break the line it is printed on.
     * <p>
     * A cause used to carry a leading arrow wrapped in {@code <b>}, the marker
     * the console's banlist page put between the subject and the reason in a
     * table cell. Nothing writes one any more, and a log line already carries
     * its own arrow, so the marker is not stripped here: a cause that starts
     * with one is a producer leaving markup in a stored string, not a form this
     * method accepts.
     *
     * @param reason the cause as the caller stored it, may be null
     * @return the cause in words, "No cause recorded" when there are none
     * @since 0.9.72+
     */
    static String banCauseWords(String reason) {
        if (reason == null || reason.isEmpty()) {return "No cause recorded";}
        String s = WHITESPACE_RUN.matcher(reason).replaceAll(" ").trim();
        return s.isEmpty() ? "No cause recorded" : s;
    }

    /**
     * <p>One run of whitespace, for normalizing a stored cause onto a single line.
     * Static because {@link String#replaceAll} compiles its pattern on every call,
     * and this path runs for every ban record written and every tally row - about
     * four calls a second on a busy router.
     */
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

    /**
     * <p>The two version-floor bans under one name. {@code LU Router (0.9.68)} is
     * the RouterInfo check and {@code Old and slow (0.9.56 / LU)} is the
     * handshake check, and both are the same finding - a peer below the version
     * floor - reached from two directions, with the version and bandwidth
     * qualifier varying on every row. The banlist page keeps each cause in full;
     * the tally row names the finding once.
     */
    private static final Pattern BAN_CAUSE_ALIAS =
        Pattern.compile("^(?:LU Router|Old and slow)(?!\\w)");

    /**
     * <p>The cause as the tally counts it: {@link #banCauseWords} with a trailing
     * version, date or count folded away, so one rule firing on peers of many
     * ages is one row about that rule rather than one row per version.
     *
     * @param reason the cause as the caller stored it, may be null
     * @return the cause's tally key, never empty
     * @since 0.9.72+
     */
    static String banCauseKey(String reason) {
        String s = BAN_CAUSE_ALIAS.matcher(banCauseWords(reason)).replaceFirst("LU Router");
        String folded = BAN_CAUSE_QUALIFIER.matcher(s).replaceAll("");
        return folded.isEmpty() ? s : folded;
    }

    /**
     * <p>Bans minted since the last tally line, by cause.
     */
    private final ConcurrentHashMap<String, MintedBans> _mintedByCause =
        new ConcurrentHashMap<String, MintedBans>(16);

    /** <p>Wall clock of the last ban tally line, 0 before the first one. */
    private final AtomicLong _lastMintTally = new AtomicLong();

    /**
     * <p>At most one ban tally line a minute, whatever the rate. It is also how
     * long a cause must stay at zero before the prune may drop it - see
     * {@link #isMintTallyIdle(long, long, long)}.
     */
    static final long MINT_TALLY_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>Causes named on a tally line, busiest first. Three is what fits on the line
     * the breakdown gets, and a ban flood is almost always driven by two or three
     * rules. The line is a summary of the worst offenders, not an accounting: the
     * total counts every ban whether or not its cause is named, and the banlist page
     * lists every cause in full.
     */
    private static final int MINT_TALLY_TOP_N = 3;

    /**
     * <p>How long the cause breakdown may run before causes stop being named. The
     * house limit for an emitted line is what caps how many causes get named; the
     * total is charged to the line the causes start on, not to this budget, so a
     * short total buys causes rather than costing them.
     */
    private static final int MINT_TALLY_LINE_MAX = 90;

    /** <p>Cause keys kept before the zero-count ones are pruned. */
    private static final int MINT_TALLY_PRUNE_AT = 64;

    /**
     * <p>One cause's share of the bans minted since the last tally line.
     */
    private static class MintedBans {

        /** <p>The cause in words, markup and arrow stripped, from the first ban under this key. */
        private final String _words;

        /** <p>Bans this cause accounts for since the last tally. */
        private final AtomicLong _count = new AtomicLong();

        /** <p>When this cause first appeared, so a prune can tell idle from brand new.</p> */
        private final long _createdOn;

        /**
         * <p>Start one cause's tally at zero bans.
         *
         * @param words the cause as the first ban recorded under this key described
         *              it, already stripped of the console's markup and any leading
         *              arrow - see {@link #banCauseWords(String)}
         * @param createdOn when the first ban under this key was minted, in ms, so
         *                  the prune can leave an entry whose increment has not
         *                  landed yet
         */
        MintedBans(String words, long createdOn) {
            _words = words;
            _createdOn = createdOn;
        }
    }

    /**
     * <p>The bans minted since the last tally line: how many peers were banned, then
     * the busiest causes as {@code *}-separated segments.
     * <p>
     * A ban is a per-peer event and a router mints hundreds a minute, so the
     * per-peer records - which name the peer - are not a view of what is happening.
     * This line is: it says which rule is firing and how often, which is the part
     * an operator can act on. The causes are folded together first - see
     * {@link #banCauseKey(String)} - because {@code Old and slow (0.9.56 / LU)}
     * and {@code Old and slow (0.9.61 / LU)} are one rule firing on peers of two
     * ages, and three rows for it spend the one line the other causes get. The
     * breakdown names the worst offenders only: the total counts every ban, named
     * or not, and a row that also accounted for the causes it left out spent a
     * second line on a count of nothing the reader could act on. The banlist page
     * still shows every cause in full.
     *
     * @param counts cause in words to bans minted, non-empty
     * @return the row to log: the total, then the causes on the same line while they
     *         fit, the overflow on continuation lines - never null
     * @since 0.9.72+
     */
    static String banMintedTally(Map<String, Long> counts) {
        Map<String, Long> merged = new LinkedHashMap<String, Long>(counts.size() + 2);
        long total = 0;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            long bans = e.getValue().longValue();
            total += bans;
            String cause = banCauseKey(e.getKey());
            Long seen = merged.get(cause);
            merged.put(cause, Long.valueOf(bans + (seen != null ? seen.longValue() : 0)));
        }
        List<Map.Entry<String, Long>> sorted = new ArrayList<Map.Entry<String, Long>>(merged.entrySet());
        Collections.sort(sorted, (a, b) -> Long.compare(b.getValue().longValue(), a.getValue().longValue()));
        String head = "Bans recorded -> " + total + (total == 1 ? " peer" : " peers");
        List<String> segs = new ArrayList<String>(MINT_TALLY_TOP_N);
        int causesLen = 0;
        for (Map.Entry<String, Long> e : sorted) {
            String seg = e.getKey() + ": " + e.getValue().longValue();
            // The busiest cause is always named, however long it is - a row that
            // names nothing is not a tally. The rest stop at the line limit. The
            // limit is spent on causes, not on the total: the total may move to a
            // line of its own, and charging it here would cost a named cause.
            if (!segs.isEmpty() && causesLen + seg.length() + 3 > MINT_TALLY_LINE_MAX) {
                break;
            }
            segs.add(seg);
            causesLen += (segs.size() > 1 ? 3 : 0) + seg.length();
            if (segs.size() == MINT_TALLY_TOP_N) {
                break;
            }
        }
        // Causes go on the total's line while they fit inside the limit, and only the
        // overflow starts a continuation - breaking between causes, never inside one.
        // The row used to break after the total whatever the breakdown held, so a
        // one-cause tally spent a whole second line under a 25-character head, and a
        // four-segment one left the total alone on the first line with nothing beside it.
        StringBuilder rv = new StringBuilder(head.length() + causesLen + 8);
        rv.append(head);
        int line = head.length();
        for (String seg : segs) {
            if (line + seg.length() + 3 > MINT_TALLY_LINE_MAX) {
                rv.append("\n* ").append(seg);
                line = 2 + seg.length();
            } else {
                rv.append(" * ").append(seg);
                line += 3 + seg.length();
            }
        }
        return rv.toString();
    }

    /**
     * <p>Count a minted ban under its cause and publish the running tally at most
     * once a minute.
     * <p>
     * The cause code is the key when the caller supplied one, so the same rule
     * firing under two wordings, or in two languages, is counted once; without a
     * code the key is the cause with its version folded away. Each cause's
     * count is drained as it is read, so a ban recorded while the line was being
     * built is carried into the next window instead of being reported twice.
     *
     * @param reason the cause as the caller described it, may be null
     * @param reasonCode the caller's separate cause code, may be null
     */
    private void tallyMintedBan(String reason, String reasonCode) {
        String key = (reasonCode != null && !reasonCode.isEmpty()) ? reasonCode : banCauseKey(reason);
        if (key == null)
            {key = "No cause recorded";}
        long now = _context.clock().now();
        // One atomic get-or-create. The get/put/get it replaces left a window in
        // which the entry was in the map with a zero count and no thread holding a
        // reference to it, and the prune below removes zero-count entries - the
        // thread that had just created it then read back null and threw.
        MintedBans m = _mintedByCause.computeIfAbsent(key, k -> new MintedBans(banCauseWords(reason), now));
        m._count.incrementAndGet();

        long last = _lastMintTally.get();
        if (last != 0 && now - last < MINT_TALLY_INTERVAL_MS)
            return;
        if (!_lastMintTally.compareAndSet(last, now))
            return;

        Map<String, Long> window = new HashMap<String, Long>(32);
        for (Map.Entry<String, MintedBans> e : _mintedByCause.entrySet()) {
            long c = e.getValue()._count.getAndSet(0);
            if (c > 0)
                {window.put(e.getValue()._words, c);}
        }
        if (window.isEmpty())
            return;
        if (_log.shouldWarn())
            _log.warn(banMintedTally(window));
        if (_mintedByCause.size() > MINT_TALLY_PRUNE_AT) {
            for (Iterator<Map.Entry<String, MintedBans>> i = _mintedByCause.entrySet().iterator(); i.hasNext();) {
                MintedBans mb = i.next().getValue();
                if (isMintTallyIdle(mb._count.get(), mb._createdOn, now))
                    {i.remove();}
            }
        }
    }

    /**
     * <p>Whether a cause's tally entry is old enough to drop. A zero count is not
     * the same as an idle cause: an entry created a moment ago reads zero while the
     * thread that created it is on its way to the increment, and dropping it then
     * loses that ban from the window. An entry is idle once a full tally interval
     * has passed over it without a count - the drain at the tally line has seen it
     * and found nothing.
     * <p>
     * Package-visible for testing.
     *
     * @param count bans recorded since the last tally line
     * @param createdOn when the first ban under this cause was minted, in ms
     * @param now the current time, in ms
     * @return whether the entry may be removed from the tally
     * @since 0.9.72+
     */
    static boolean isMintTallyIdle(long count, long createdOn, long now) {
        return count == 0 && now - createdOn > MINT_TALLY_INTERVAL_MS;
    }

    /**
     * <p>How long a ban has run, or was minted to run: from the moment the banlist
     * first recorded the peer to the furthest expiry it is holding. An entry
     * whose start time is unknown, from before the field existed, is measured
     * from now, so it is judged on the time left rather than exempted for an
     * age nobody can show.
     *
     * @param expireOn when the ban currently expires
     * @param addedOn when the ban was first recorded, 0 when unknown
     * @param now the current time in ms
     * @return the ban's duration in ms
     * @since 0.9.72+
     */
    static long banDuration(long expireOn, long addedOn, long now) {
        return expireOn - (addedOn > 0 ? addedOn : now);
    }

    /**
     * <p>Is this a permanent ban, one the pressure relief must not undo?
     *
     * @param duration the ban's duration, from {@link #banDuration}, not the
     *                 time left on it — the time left falls below the
     *                 threshold in the middle of every permanent ban's life
     * @return true if the ban is long enough to be one of the permanent ones
     * @since 0.9.72+
     */
    static boolean isPermanentBan(long duration) {
        return duration >= BANLIST_PERMANENT_MIN_DURATION;
    }

    /**
     * <p>New expiry for one ban under the proportional pass: a ban between
     * {@link #BAN_REDUCTION_MIN} and {@link #BAN_REDUCTION_MAX} of remaining
     * time is scaled by the current count, never below half the minimum.
     * Anything else, and any permanent ban, keeps its expiry.
     *
     * @param expireOn when the ban currently expires
     * @param addedOn when the ban was first recorded, 0 when unknown
     * @param now the current time in ms
     * @param scale the factor for the current count, between
     *              {@link #MIN_BAN_SCALE} and 1
     * @return the expiry to use, expireOn if the ban is not eligible
     * @since 0.9.72+
     */
    static long scaledExpiry(long expireOn, long addedOn, long now, double scale) {
        long remaining = expireOn - now;
        if (isPermanentBan(banDuration(expireOn, addedOn, now))
                || remaining < BAN_REDUCTION_MIN || remaining >= BAN_REDUCTION_MAX) {
            return expireOn;
        }
        long minRemaining = BAN_REDUCTION_MIN / 2;
        long newRemaining = Math.max((long) (remaining * scale), minRemaining);
        return now + newRemaining;
    }

    /**
     * <p>New expiry for one ban under the aggressive pass taken above
     * {@link #BAN_COUNT_HIGH}: every ban with more than
     * {@link #BAN_HALVE_CUTOFF} left has it halved, except a permanent one,
     * which is the case this pass used to clear - seven passes turned a
     * 181-day ban into a soft one and eight took the hostility off it, so a
     * flood of cheap RouterInfos undid the feed's bans and the operator's in
     * under an hour.
     *
     * @param expireOn when the ban currently expires
     * @param addedOn when the ban was first recorded, 0 when unknown
     * @param now the current time in ms
     * @return the expiry to use, expireOn if the ban is not eligible
     * @since 0.9.72+
     */
    static long halvedExpiry(long expireOn, long addedOn, long now) {
        long remaining = expireOn - now;
        if (isPermanentBan(banDuration(expireOn, addedOn, now)) || remaining <= BAN_HALVE_CUTOFF) {
            return expireOn;
        }
        return now + remaining / 2;
    }

    /**
     * <p>How many bans this router holds room for. A low-memory router cannot
     * afford the desktop's ceiling, and each entry is a hash, an entry object
     * and the strings naming its cause.
     *
     * @return the ceiling on the number of entries in the banlist
     * @since 0.9.72+
     */
    static int maxBanEntries() {
        return SystemVersion.isSlow() ? MAX_BAN_ENTRIES_SLOW : MAX_BAN_ENTRIES;
    }

    /**
     * <p>How far the Cleanup job trims the list back once it is over the ceiling.
     * Trimming only as far as the ceiling would leave no room for a new ban
     * until the next pass, so a quarter of the list is freed for them.
     *
     * @param maxEntries the ceiling being enforced
     * @return the size to trim down to
     * @since 0.9.72+
     */
    static int pruneTarget(int maxEntries) {
        return maxEntries - maxEntries / 4;
    }

    /**
     * <p>Whether the list is full enough to need a trim - the one test both the
     * trim and the add path ask. The two gates used to disagree by one: an add
     * was refused at a size of <em>at least</em> the ceiling while the trim ran
     * only <em>above</em> it, so a list sitting at exactly the ceiling refused
     * every new ban and never trimmed itself. Measured over 11h28m on a live
     * router, that pinned the list at 16,384 for 413 of 688 minutes and refused
     * 39,290 bans while the trim row appeared twice.
     *
     * @param size the number of entries the list holds
     * @param maxEntries the ceiling being enforced
     * @return true when the list is at or over the ceiling
     * @since 0.9.72+
     */
    static boolean needsPrune(int size, int maxEntries) {
        return size >= maxEntries;
    }

    /**
     * <p>Trim the banlist back to {@link #pruneTarget(int)} when it is at or over
     * the ceiling, dropping the bans with the least time left first - the
     * cheapest ones to lose, and the ones the next cleanup pass would have
     * expired anyway. Permanent bans are not candidates at all, and the ceiling
     * is enforced where bans are recorded as well, so the list cannot grow past
     * it between passes.
     *
     * @param now the current time in ms
     * @return how many bans the pass dropped - 0 when the list was not over the
     *         ceiling, or when every entry in it was one the pass may not drop
     * @since 0.9.72+
     */
    int pruneExcess(long now) {
        if (!needsPrune(_entries.size(), _maxBanEntries)) {return 0;}
        int target = pruneTarget(_maxBanEntries);
        int dropped = 0;
        for (Map.Entry<Hash, Entry> e : droppableBans(_entries, now)) {
            if (_entries.size() <= target) {break;}
            if (_entries.remove(e.getKey(), e.getValue())) {
                _context.messageHistory().unbanlist(e.getKey());
                dropped++;
            }
        }
        if (dropped > 0 && _log.shouldWarn()) {
            _log.warn("Banlist at its limit -> Dropped the bans expiring soonest" +
                      " * Dropped: " + dropped + " * Limit: " + _maxBanEntries + " bans");
        }
        return dropped;
    }

    /**
     * <p>Trim the list to make room for one more ban. The Cleanup job's pass
     * cannot do this on its own: it runs every five minutes, so between passes a
     * full list refused every ban it was offered - about 3,400 an hour on a live
     * router, mostly lookup attackers whose bans were refused while the list
     * held bans that were about to expire anyway.
     * <p>A pass that drops something needs no throttle of its own: it frees a
     * quarter of the list, so the next several thousand adds get in without
     * asking again. Only a pass that found nothing to drop is held off, and that
     * is the one whose answer cannot change until bans expire - the sort over
     * every droppable entry is what the spacing keeps from running once per add.
     *
     * @param now the current time in ms
     * @since 0.9.72+
     */
    private void pruneForRoom(long now) {
        long last = _lastRoomPruneMs.get();
        if (_lastRoomPruneDropped == 0 && now - last < PRUNE_ROOM_SPACING_MS) {return;}
        if (!_lastRoomPruneMs.compareAndSet(last, now)) {return;}
        _lastRoomPruneDropped = pruneExcess(now);
    }

    /**
     * <p>The bans a trim may drop, the ones with the least time left first. Losing a
     * ban that expires in a minute costs almost nothing; losing one with hours to
     * run throws away work it is still doing. Sorting by age instead - oldest or
     * newest first - is only equivalent when every ban carries the same duration,
     * and they do not: an 8h policy ban and a 15-minute abuse ban minted in the
     * same window are the same age and worth different amounts. A permanent ban
     * is never a candidate.
     *
     * @param entries the bans being trimmed
     * @param now the current time in ms, the reference for each entry's duration
     * @return the droppable entries, soonest to expire first; empty if none may go
     * @since 0.9.72+
     */
    static List<Map.Entry<Hash, Entry>> droppableBans(Map<Hash, Entry> entries, long now) {
        List<Map.Entry<Hash, Entry>> droppable = new ArrayList<>(entries.size());
        try {
            for (Map.Entry<Hash, Entry> e : entries.entrySet()) {
                Entry entry = e.getValue();
                if (!isPermanentBan(banDuration(entry.expireOn, entry.addedOn, now))) {
                    droppable.add(e);
                }
            }
        } catch (IllegalStateException ise) {return Collections.emptyList();} // next time...
        droppable.sort((a, b) -> Long.compare(a.getValue().expireOn, b.getValue().expireOn));
        return droppable;
    }

    /**
     * <p>Record a bad packet from an IP.
     * If threshold exceeded, ban the IP.
     *
     * @param ip IP address (format: "1.2.3.4" or "1.2.3.4:port")
     * @param version router version info (may be null)
     */
    public void badPacket(String ip, String version) {
        if (ip == null) return;
        if (!_enableBadPacketBan) return;
        if (_context.router().getUptime() < _startupGrace) return;
        ip = offenseIP(ip);
        countOffense(ip, version, null, _context.clock().now(), BAD_PACKET_REASON);
    }

    /**
     * <p>The reason words for a bad-packet strike, before the offender's version is
     * appended. A bad packet is ambiguous - a version mismatch and a middlebox
     * artifact look the same - which is why this strike sits behind a switch that
     * is off by default.
     *
     * @since 0.9.72+
     */
    private static final String BAD_PACKET_REASON = "Sending bad packets";

    /**
     * <p>The reason words for a protocol-fault strike, before the offender's version
     * is appended. No peer has a reason to write a payload block whose address is
     * all zeros, or whose options are shorter than the block is defined to carry,
     * so this strike is charged whether the optional bad-packet ban is on or off.
     *
     * @since 0.9.72+
     */
    private static final String UNUSABLE_BLOCK_REASON = "Sending an unusable payload block";

    /**
     * <p>The ban reason for a strike, with the offender's version when one is known.
     *
     * @param base the words for what the source did, never null
     * @param version router version info, or null when it is not known
     * @return the reason for the ban log and the blocklist entry, never null
     * @since 0.9.72+
     */
    static String banReason(String base, String version) {
        return version != null ? base + " (" + version + ')' : base;
    }

    /**
     * <p>Count one offense against a source address and ban the address once the
     * count reaches the threshold.
     * <p>
     * Shared by the bad-packet strikes and the protocol-fault strikes below, which
     * differ only in whether the strike is optional and in what the ban says about
     * the offender. Both feed one tracker, so a peer that is rude in both ways
     * accumulates a single count, and the age sweep in {@code Cleanup} has one map
     * to prune rather than two.
     *
     * @param ip the bare source address being counted, already through {@link #offenseIP(String)}
     * @param version the offender's version info, or null to look it up when the ban is written
     * @param hash the peer's router hash for the ban log, or null when the source is not an authenticated peer
     * @param now current time in ms
     * @param base the reason words for the strike, before the version is appended
     */
    private void countOffense(String ip, String version, Hash hash, long now, String base) {
        if (!chargeOffense(_badPacketIPs, ip, now)) {return;}
        // The netdb lookup waits for the ban: it is for the version and caps on the
        // ban record, and this strike runs on the packet path, where it was a
        // lookup for every offending packet of a source that would never be banned.
        RouterInfo ri = hash != null ? _context.netDb().lookupRouterInfoLocally(hash) : null;
        if (version == null && ri != null) {version = ri.getVersion();}
        String reason = banReason(base, version);
        if (_log.shouldWarn()) {
            _log.warn("Banning " + ip + " -> " + reason);
        }
        if (hash != null) {
            banLogger().logBan(hash, ip, reason, _badPacketDuration, ri);
        } else {
            banLogger().logBan(ip, reason, _badPacketDuration);
        }
        _context.blocklist().add(ip, reason);
    }

    /**
     * <p>Record a bad packet from an established peer, charged to the address the
     * packet was received from. The peer's RouterInfo is looked up in the local
     * netdb for the caps and version of the full-context BanLogger output only -
     * never to choose the address to track or blocklist. Every host in a
     * RouterInfo is a host the peer itself published, so a peer that publishes
     * someone else's address first would otherwise get that stranger blocked
     * while its own address stayed clean.
     * <p>
     * Use {@link #badPacket(String, String)} when no authenticated peer hash is
     * available and only the observed address is known.
     *
     * @param hash Router hash of the peer the session is authenticated to (non-null)
     * @param version router version info (may be null, falls back to RouterInfo version)
     * @param observedIP address the packet arrived from, "1.2.3.4" or "1.2.3.4:5678" (non-null)
     */
    public void badPacket(Hash hash, String version, String observedIP) {
        if (hash == null || observedIP == null) return;
        if (!_enableBadPacketBan) return;
        if (_context.router().getUptime() < _startupGrace) return;
        String ip = offenseIP(observedIP);
        countOffense(ip, version, hash, _context.clock().now(), BAD_PACKET_REASON);
    }

    /**
     * <p>Record a protocol fault from an established peer: a payload block that is
     * wrong on its face, an all-zeros address, a port of zero, an OPTIONS block
     * shorter than the options it is defined to carry.
     * <p>
     * Not optional, unlike {@link #badPacket(Hash, String, String)}. A bad packet
     * can be a version mismatch or a middlebox artifact, which is why that strike
     * sits behind {@code router.banlist.enableBadPacketBan} and is off by default.
     * These are values no peer has any reason to write, in a message we have
     * already decrypted with that peer's own session keys, so they are charged the
     * way a malformed NTCP introducer hash is charged in the netdb - unconditionally.
     * The offense window, the threshold and the ban length are the bad-packet ones,
     * so the tuning of every source-address strike stays in one place.
     *
     * @param hash Router hash of the peer the session is authenticated to (non-null)
     * @param version router version info (may be null, falls back to RouterInfo version)
     * @param observedIP address the packet arrived from, "1.2.3.4" or "1.2.3.4:5678" (non-null)
     * @since 0.9.72+
     */
    public void protocolFault(Hash hash, String version, String observedIP) {
        if (hash == null || observedIP == null) return;
        if (_context.router().getUptime() < _startupGrace) return;
        String ip = offenseIP(observedIP);
        countOffense(ip, version, hash, _context.clock().now(), UNUSABLE_BLOCK_REASON);
    }

    /**
     * <p>Record a port hopping attempt from an IP.
     * If threshold exceeded, ban the IP.
     *
     * @param ip IP address (format: "1.2.3.4")
     */
    public void portHopping(String ip) {
        if (ip == null) return;
        if (!_enablePortHoppingBan) return;
        if (_context.router().getUptime() < _startupGrace) return;
        ip = offenseIP(ip);
        if (!chargeOffense(_portHoppingIPs, ip, _context.clock().now())) {return;}
        String reason = PORT_HOP_REASON;
        if (_log.shouldWarn()) {
            _log.warn("Banning " + ip + " -> " + reason);
        }
        banLogger().logBan(ip, reason, _badPacketDuration);
        _context.blocklist().add(ip, reason);
    }

    /**
     * <p>The reason recorded for a port-hop strike. A hop now and then is a NAT
     * re-binding and is expected; hops on the order of once a minute, ongoing, are
     * a peer behind a rotating proxy, and that is what the threshold in the
     * offense window separates.
     *
     * @since 0.9.72+
     */
    private static final String PORT_HOP_REASON = "Port hopping";

    /**
     * <p>Record a port hopping attempt from an established peer, charged to the
     * address the path response was received from. The peer's RouterInfo is
     * looked up in the local netdb for the full-context BanLogger output only,
     * never to choose the address to track or blocklist - see
     * {@link #badPacket(Hash, String, String)} for why a published address is
     * the wrong one to ban.
     * <p>
     * Use {@link #portHopping(String)} when no authenticated peer hash is
     * available.
     *
     * @param hash Router hash of the peer the session is authenticated to (non-null)
     * @param observedIP address the path response arrived from, "1.2.3.4" or "1.2.3.4:5678" (non-null)
     */
    public void portHopping(Hash hash, String observedIP) {
        if (hash == null || observedIP == null) return;
        if (!_enablePortHoppingBan) return;
        if (_context.router().getUptime() < _startupGrace) return;
        String ip = offenseIP(observedIP);
        if (!chargeOffense(_portHoppingIPs, ip, _context.clock().now())) {return;}
        // The lookup is for the caps on the ban record, so it waits for the ban:
        // this strike is charged on the packet path, where it was a netdb lookup
        // for every hop of a peer that was never going to be banned.
        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(hash);
        String reason = PORT_HOP_REASON;
        if (_log.shouldWarn()) {
            _log.warn("Banning " + ip + " -> " + reason);
        }
        banLogger().logBan(hash, ip, reason, _badPacketDuration, ri);
        _context.blocklist().add(ip, reason);
    }

    /**
     * <p>Record one failed SSU2 path verification by an established peer, and ban
     * the peer for a day once it has failed often enough.
     * <p>
     * The wrong reply can only come from a peer that already holds the session
     * key, so this is not something a stranger can aim at an address of its
     * choosing: the count is kept against the peer and the ban is the peer's. A
     * router publishes one address, so a peer that answers our challenge with
     * data that is not its challenge, and keeps sending from that address, is
     * broken or hostile rather than multihomed. It is also self-amplifying -
     * every packet it sends from that address re-arms the migration, so the
     * challenge, the reply and the failure all run at the peer's packet rate.
     * One peer ran it at 1,960 a second for 12 minutes with nothing charged.
     * <p>
     * Not gated on a switch the way the bad-packet and port-hop strikes are:
     * the reply is never correct on an authenticated session, so there is
     * nothing for an operator to opt into.
     *
     * @param hash Router hash of the peer the session is authenticated to (non-null)
     * @param observedIP address the path response arrived from, for the ban log (non-null)
     * @return true if this failure reached the threshold and the peer was banned
     * @since 0.9.72+
     */
    public boolean pathFailure(Hash hash, String observedIP) {
        if (hash == null || observedIP == null) return false;
        if (_context.router().getUptime() < _startupGrace) return false;
        long now = _context.clock().now();
        if (!chargeOffense(_pathFailures, hash, now)) {return false;}
        String reason = "SSU2 path failure";
        if (_log.shouldWarn()) {
            _log.warn("Banning [" + hash.toShortBase64() + "] -> " + reason);
        }
        banLogger().logBan(hash, offenseIP(observedIP), reason, BANLIST_DURATION_PATH_FAILURE,
                           _context.netDb().lookupRouterInfoLocally(hash));
        banlistRouter(hash, reason, null, null, now + BANLIST_DURATION_PATH_FAILURE);
        return true;
    }

    /**
     * <p>Reduce a source address to the bare IP the offense counters and the
     * blocklist key on. Callers hold socket addresses and hand them over with
     * the port attached, and the blocklist takes only a bare address, so a
     * port-keyed source costs one tracker entry per port and is never banned.
     * An address that does not parse as a literal is returned unchanged -
     * there is nothing safe to strip from it, and the blocklist simply refuses
     * it when the ban is issued.
     *
     * @param ip an address with or without a port (non-null)
     * @return the bare address string, or the input if it has no port to strip
     */
    static String offenseIP(String ip) {
        byte[] bytes = Addresses.getIPOnly(ip);
        if (bytes == null) {
            int i = ip.lastIndexOf(':');
            if (i > 0) {bytes = Addresses.getIPOnly(ip.substring(0, i));}
        }
        return bytes != null ? Addresses.toString(bytes) : ip;
    }

    /**
     * <p>Start an offense count for a source, if there is room to track it.
     * A spoofed-source flood presents a new source per packet, so the trackers
     * need a ceiling as well as the age sweep in {@code Cleanup}; over the
     * ceiling the packet is not tracked rather than evicting a source that is
     * already being counted.
     *
     * @param offenses the tracker to add to
     * @param key the tracker's key - the bare source address, or the peer hash
     * @param now current time in ms, stored as the start of the offense window
     */
    private static <K> void addFirstOffense(ConcurrentHashMap<K, long[]> offenses, K key, long now) {
        if (offenses.size() >= MAX_OFFENSE_TRACKING) {return;}
        offenses.put(key, new long[] {now, 1});
    }

    /**
     * <p>The count value that marks a source as already banned.
     * <p>The entry is marked rather than removed, so the source cannot open a
     * fresh window and ban itself again on the next strike; the age sweep drops
     * the marker when the offense window is over, which is the point at which a
     * source that has behaved starts being counted from scratch again.
     *
     * @since 0.9.72+
     */
    static final long OFFENSE_BANNED = -1;

    /**
     * <p>Add one offense to a source's window in one of the three trackers.
     * <p>The entry used to be removed the moment it reached the threshold, so a
     * source that kept offending opened a new window and crossed the threshold
     * again every {@code maxOffenses} packets - one WARN, one ban record and one
     * blocklist write for an address already on it, each time. One peer
     * port-hopped 4,954 times in 12.5 minutes. Marking the source instead costs
     * the same two longs the window already used, keeps the count from running
     * past the threshold where it says nothing, and leaves one ban per window per
     * source.
     * <p>Synchronised on the entry: the count is a read-modify-write and the
     * transport's receive threads charge the same source concurrently.
     *
     * @param offenses the tracker to charge
     * @param key the tracker's key - the bare source address, or the peer hash for
     *            the peer-keyed tracker, which is keyed on the Hash so a failing
     *            peer does not cost a Base64 encoding per failure
     * @param now current wall clock in ms
     * @return true if this offense reached the threshold and the caller should ban
     *         the source now; false if it was counted, already banned, or not tracked
     * @since 0.9.72+
     */
    private <K> boolean chargeOffense(ConcurrentHashMap<K, long[]> offenses, K key, long now) {
        long[] data = offenses.get(key);
        if (data == null) {
            // First offense from this source
            addFirstOffense(offenses, key, now);
            return false;
        }
        synchronized (data) {
            if (data[1] == OFFENSE_BANNED) {return false;}
            if (now - data[0] > _offenseWindow) {
                // Window expired, start a new count
                data[0] = now;
                data[1] = 1;
            } else {
                data[1]++;
            }
            if (data[1] < _maxOffenses) {return false;}
            data[1] = OFFENSE_BANNED;
            return true;
        }
    }

    /**
     * <p>The ban log writer to record this ban with.
     * <p>{@link BanLogger#get(RouterContext)} - the one logger for the router, not
     * one per ban. BanLogger's initialization flag, its file writer and its
     * singleton are static, so a second instance returns from {@code initialize()}
     * without a context or a log file of its own, and every record it then writes
     * loses the country, the reverse name and the RouterInfo caps that make the
     * record worth reading - and the guard that drops a repeat of a ban already
     * recorded, which needs that context. Building one per strike also took a lock
     * and a directory check on the way to the ban.
     *
     * @return the writer, initialized against this context, never null
     * @since 0.9.72+
     */
    private BanLogger banLogger() {
        return BanLogger.get(_context);
    }

    /**
     * <p>Drop offense entries that can no longer lead to a ban, in all three
     * trackers. A count runs from its first offense, and a strike after the
     * offense window starts a new count instead of adding to it, so an entry
     * older than the window is dead weight - and without this sweep it is also
     * kept forever.
     *
     * @param now current time in ms
     */
    void pruneOffenses(long now) {
        pruneOffenses(now, _badPacketIPs);
        pruneOffenses(now, _portHoppingIPs);
        pruneOffenses(now, _pathFailures);
    }

    /**
     * <p>Drop the offense entries of one tracker that are older than the offense
     * window.
     *
     * @param now current time in ms
     * @param offenses the tracker to prune
     */
    private <K> void pruneOffenses(long now, ConcurrentHashMap<K, long[]> offenses) {
        try {
            offenses.entrySet().removeIf(e -> now - e.getValue()[0] > _offenseWindow);
        } catch (IllegalStateException ise) { /* next time... */ }
    }

    /**
     * <p>Number of routers under a ban that is still running. An entry kept for its
     * strike record after its ban ran out is not counted - it bans nobody, and both
     * callers of this answer "how many peers are banned right now": the sidebar's
     * ban count and the coalesced stats line.
     *
     * @return the number of standing bans
     */
    public int getRouterCount() {
        long now = _context.clock().now();
        int count = 0;
        for (Entry e : _entries.values()) {
            if (e.expireOn > now) {count++;}
        }
        return count;
    }

    /**
     * <p>Get the banlist entries.
     * For BanlistRenderer in router console.
     * Note - may contain expired entries.
     *
     * @return an unmodifiable map of router hashes to banlist entries
     */
    public Map<Hash, Entry> getEntries() {return Collections.unmodifiableMap(_entries);}

    /**
     * <p>Ban a router with default duration.
     *
     * @param peer the router hash to ban
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouter(Hash peer) {return banlistRouter(peer, null);}

    /**
     * <p>Ban a router with default duration.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouter(Hash peer, String reason) {return banlistRouter(peer, reason, null);}

    /**
     * <p>Ban a router with default duration.
     *
     * @param reasonCode separate code so cause can contain {0} for translation
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouter(String reasonCode, Hash peer, String reason) {
        return banlistRouter(peer, reason, reasonCode, null, false);
    }

    /**
     * <p>Ban a router on a specific transport.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @param transport the transport name to restrict the ban to; null bans on every transport
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouter(Hash peer, String reason, String transport) {
        return banlistRouter(peer, reason, transport, false);
    }

    /**
     * <p>Permanently ban a router.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouterForever(Hash peer, String reason) {
        return banlistRouter(peer, reason, null, true);
    }

    /**
     * <p>Permanently ban a router.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @param reasonCode separate code so cause can contain {0} for translation
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouterForever(Hash peer, String reason, String reasonCode) {
        return banlistRouter(peer, reason, reasonCode, null, true);
    }

    /**
     * <p>Ban a router with configurable duration and transport.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @param transport the transport name to restrict the ban to; null bans on every transport
     * @param forever if true, ban permanently
     * @return true if it WAS previously on the list
     */
    public boolean banlistRouter(Hash peer, String reason, String transport, boolean forever) {
        return banlistRouter(peer, reason, null, transport, forever);
    }

    /**
     * <p>Ban a router with automatic duration calculation.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @param reasonCode separate code so cause can contain {0} for translation (may be null)
     * @param transport the transport name to restrict the ban to; null bans on every transport
     * @param forever if true, ban permanently
     * @return true if it WAS previously on the list
     */
    private boolean banlistRouter(Hash peer, String reason, String reasonCode, String transport, boolean forever) {
        long expireOn;
        if (forever) {expireOn = _context.clock().now() + BANLIST_DURATION_FOREVER;}
        else if (transport != null) {expireOn = _context.clock().now() + BANLIST_DURATION_PARTIAL;}
        else {
            long period = BANLIST_DURATION_MS + _context.random().nextLong(BANLIST_DURATION_MS / 4);
            if (period > BANLIST_DURATION_MAX) {period = BANLIST_DURATION_MAX;}
            expireOn = _context.clock().now() + period;
        }
        return banlistRouter(peer, reason, reasonCode, transport, expireOn);
    }

    /**
     * <p>Ban a router with a specified expiration time.
     * <p>One ban per peer until it expires: while a ban is still running this
     * leaves the standing entry alone - expiry, cause and start time unchanged,
     * no second netdb fail, no second tally, no second log row - and folds in
     * only a transport the standing ban does not already cover. A permanent ban
     * is therefore never shortened by a temporary one, and a repeat offender is
     * escalated at its next mint, not in the middle of the ban it is serving.
     *
     * @param peer the router hash to ban
     * @param reason the human-readable cause of the ban, stored in the entry and shown in the console
     * @param reasonCode separate code so cause can contain {0} for translation (may be null)
     * @param transport the transport name to restrict the ban to; null bans on every transport
     * @param expireOn absolute time when the ban expires, not a duration
     * @return true if the peer was already banlisted - including when this call
     *         changed nothing because that ban is still running
     * @throws IllegalArgumentException if expireOn is before the earliest valid time
     * @since 0.9.18
     */
    public boolean banlistRouter(Hash peer, String reason, String reasonCode, String transport, long expireOn) {
        long now = _context.clock().now();
        if (expireOn < now) {
            if (expireOn < BuildTime.getEarliestTime()) {
                throw new IllegalArgumentException("Bad expiration: " + DataHelper.formatTime(expireOn)); // catch errors where we were passed a duration
            }
            return false;
        }
        if (peer == null) {
            if (_log.shouldWarn()) {_log.warn("Cannot apply Router ban, peer is null");}
            return false;
        }
        if (peer.equals(_context.routerHash())) {
            if (_log.shouldWarn()) {_log.warn("Not banning our own router -> Already exempt");}
            return false;
        }
        boolean wasAlready = false;

        Entry e = new Entry();
        e.expireOn = expireOn;
        e.addedOn = now;
        e.cause = reason;
        e.causeCode = reasonCode;
        e.transports = null;
        e.strikes = 1;
        if (transport != null) {
            e.transports = new ConcurrentHashSet<>(2);
            e.transports.add(transport);
        }

        Entry old = _entries.get(peer);
        if (old != null) {
            wasAlready = true;
            if (old.expireOn > now) {
                // One ban per peer until it expires. A ban still running is not
                // re-minted: its expiry, cause and start time stay as written, and
                // the peer is ignored - no second netdb fail, no second tally, no
                // second row. Only a ban scoped to a transport the standing ban
                // does not cover is folded in, since that closes a path the first
                // ban left open rather than lengthening the ban.
                if (transport != null && old.transports != null) {old.transports.add(transport);}
                return true;
            }
            // Past its expiry and still in the map - either kept for its strike
            // record (see {@link #BAN_STRIKE_RETENTION_MS}) or simply not taken by
            // the Cleanup job yet. Keep the older record's expiry and cause where
            // they are longer, and combine transports.
            e.strikes = old.strikes >= MAX_STRIKES ? old.strikes : old.strikes + 1;
            long escalatedMs = repeatBanDuration(e.expireOn - now, e.strikes);
            if (escalatedMs > e.expireOn - now) {e.expireOn = now + escalatedMs;}
            if (old.expireOn > e.expireOn) {
                e.expireOn = old.expireOn;
                e.addedOn = old.addedOn;
                e.cause = old.cause;
                e.causeCode = old.causeCode;
            }
            if (e.transports != null) {
                if (old.transports != null) {
                    e.transports.addAll(old.transports);
                } else {
                    e.transports = null;
                    e.cause = reason;
                    e.causeCode = reasonCode;
                }
            }
        }
        if (old == null && !isPermanentBan(e.expireOn - e.addedOn) &&
            needsPrune(_entries.size(), _maxBanEntries)) {
            // The list is full. Make room before refusing: the bans expiring
            // soonest are cheaper to lose than this one, and the Cleanup job's
            // pass runs only every five minutes, so between passes a full list
            // refused every ban it was offered - 39,290 of them in 11h28m.
            pruneForRoom(now);
            if (needsPrune(_entries.size(), _maxBanEntries)) {
                // Still full after the trim, so there is nothing droppable left:
                // a ban a peer can buy for itself with one RouterInfo does not
                // get in ahead of the bans already here.
                _log.warnThrottled("banlist-full", refusedBanRow(_maxBanEntries, reason));
                return false;
            }
        }
        _entries.put(peer, e);

        // Counted here, at the one place a ban is minted, so a flood of bans is
        // one row about causes rather than one row per peer.
        tallyMintedBan(reason, reasonCode);

        // After the merge, so the record states the ban the peer is actually
        // serving - the expiry, transports and cause this call may have just
        // replaced with the older, longer ones already standing.
        //
        // Throttled per cause. One row per ban put 15,320 rows in a single ring
        // file, with the flood causes alone running to 500 a minute, and the
        // tally line above already reports every cause's count once a minute.
        // What only this row carries is an example peer and that ban's length,
        // so it stays: the first ban of a cause is written at once and later
        // ones collapse to one a minute with the repeat count on them. A one-off
        // cause - a peer we banned for a reason seen once - is never collapsed.
        if (_log.shouldInfo()) {
            String cause = banReason(e);
            String key = banCauseKey(cause);
            _log.infoThrottled("ban-minted-" + (key != null ? key : "no cause"),
                               banMintedLine(PeerLogFormatter.routerHashTag(peer, _context.routerHash()),
                                             e.transports, e.expireOn - now, cause));
        }

        if (transport == null) {
            // we hate the peer on *any* transport
            _context.netDb().fail(peer);
            _context.tunnelManager().fail(peer);
        }
        if (!wasAlready) {_context.messageHistory().banlist(peer, reason);}
        return wasAlready;
    }

    /**
     * <p>Remove a router from the banlist, lifting the ban on every transport.
     *
     * @param peer the router hash to remove from banlist
     */
    public void unbanlistRouter(Hash peer) {liftBan(peer, null);}

    /**
     * <p>Remove a router from the banlist for a specific transport.
     *
     * @param peer the router hash to remove from banlist
     * @param transport the transport name whose ban to lift; null lifts the ban on every transport
     */
    public void unbanlistRouter(Hash peer, String transport) {liftBan(peer, transport);}

    /**
     * <p>Remove a router's ban, or the ban on one of its transports, and tell the
     * message history when nothing is left banning the peer.
     *
     * @param peer the router hash to remove from banlist
     * @param transport the transport name whose ban to lift; null lifts the ban on every transport
     */
    private void liftBan(Hash peer, String transport) {
        if (peer == null) return;
        long now = _context.clock().now();
        Entry e = _entries.remove(peer);
        // The transport list the ban was standing on, before the lift below edits
        // it in place, so the record can say what the lift covered.
        Set<String> bannedOn = (e == null || e.transports == null) ? null : new HashSet<>(e.transports);
        boolean fully = false;

        if ( (e == null) || (e.transports == null) || (transport == null) || (e.transports.size() <= 1) ) {
            // fully unbanlisted
            fully = true;
        } else {
            e.transports.remove(transport);
            if (e.transports.isEmpty())
                fully = true;
            else
                _entries.put(peer, e);
        }

        if (fully) {
            _context.messageHistory().unbanlist(peer);
        }
        // One record for the lift, after the entry is gone: the pass that wrote
        // this pair reported a removal that had not happened yet, then wrote it
        // again, and called every early lift an expiry.
        if (e != null && _log.shouldInfo()) {
            _log.info(banLiftedLine(PeerLogFormatter.routerHashTag(peer, _context.routerHash()),
                                    liftScope(transport, bannedOn,
                                              fully ? Collections.<String>emptySet() : e.transports),
                                    banReason(e), e.expireOn - now));
        }
    }

    /**
     * <p>Check if a router is banlisted.
     *
     * @param peer the router hash to check
     * @return true if the router is banlisted on any transport
     */
    public boolean isBanlisted(Hash peer) {return isBanlisted(peer, null);}

    /**
     * <p>Check if a router is banlisted on a specific transport.
     *
     * @param peer the router hash to check
     * @param transport the transport name to check; null matches a ban on any transport
     * @return true if the router is banlisted on the specified transport
     */
    public boolean isBanlisted(Hash peer, String transport) {
        if (peer == null) {return false;}

        boolean rv = false;
        boolean unbanlist = false;
        long now = _context.clock().now();

        Entry entry = _entries.get(peer);
        if (entry == null) {rv = false;}
        else if (entry.expireOn <= now) {
            rv = false;
            // An expired entry inside the strike window is kept - it is how the
            // next ban of this peer knows it is a repeat. It bans nobody, because
            // every reader checks the expiry, and the cleanup pass writes the
            // expiry record and the message-history lift when it takes the entry,
            // so deferring them here loses neither.
            if (!strikeRecordRetained(entry.expireOn, now)) {
                _entries.remove(peer);
                unbanlist = true;
            }
        } else if (entry.transports == null) {rv = true;}
        else if (transport == null) {rv = true;}
        else {rv = entry.transports.contains(transport);}

        if (unbanlist) {
            _context.messageHistory().unbanlist(peer);
            if (_log.shouldInfo()) {
                _log.info(banExpiredLine(PeerLogFormatter.routerHashTag(peer, _context.routerHash()),
                                         banReason(entry), banDuration(entry.expireOn, entry.addedOn, now)));
            }
        }

        return rv;
    }

    /**
     * <p>Check if a router is permanently banlisted.
     *
     * @param peer the router hash to check
     * @return true if the router is permanently banlisted
     */
    public boolean isBanlistedForever(Hash peer) {
        Entry entry = _entries.get(peer);
        return entry != null && entry.expireOn > _context.clock().now() + BANLIST_FOREVER_THRESHOLD;
    }

    /**
     * <p>Check if a router is banlisted with a hostile duration (at least 1 hour).
     *
     * @param peer the router hash to check
     * @return true if the router is banlisted with hostile duration
     * @since 0.9.58+
     */
    public boolean isBanlistedHostile(Hash peer) {
        if (peer != null) {
            Entry entry = _entries.get(peer);
            return entry != null && entry.expireOn >= _context.clock().now() + 60*60*1000L;
        } else {return false;}
    }

    /**
     * <p>How long the banlist has been holding a peer, in milliseconds.
     * <p>This is the discriminator between the two reasons a build request
     * arrives naming a banlisted peer, which need different fixes:
     * <ul>
     * <li>old age — the ban predates the build, so peer selection handed out
     * a peer the banlist already held, which is a selection bug;</li>
     * <li>young age — the ban landed while the build was in flight, so the
     * selection was correct and only a selection-time cooldown would stop
     * the next request repeating it.</li>
     * </ul>
     * The ban <em>duration</em> class cannot substitute: a peer permanently
     * banned mid-flight and one banned last week both report as permanent.
     *
     * @param peer the router hash to check
     * @return age of the standing ban in ms, or -1 if the peer is not
     *         currently banlisted or the entry predates this field
     * @since 0.9.71+
     */
    public long getBanAge(Hash peer) {
        if (peer == null) {return -1;}
        Entry entry = _entries.get(peer);
        if (entry == null || entry.expireOn <= _context.clock().now()) {return -1;}
        if (entry.addedOn <= 0) {return -1;}
        return Math.max(0, _context.clock().now() - entry.addedOn);
    }

    /**
     * <p>Reason recorded when the peer was banlisted.
     * <p>Diagnostic only. A rejected tunnel build says a peer was banned but not
     * why, so a burst of rejections cannot be attributed to a cause. Without it
     * the only way to find out which subsystem is banning peers is to add
     * temporary logging to each caller.
     *
     * @param peer the router hash to check
     * @return the recorded cause code or reason, with a {@code {0}} written for
     * translation filled from the code, or null when the peer is not
     * currently banlisted or no cause was recorded
     * @since 0.9.71+
     */
    public String getBanCause(Hash peer) {
        if (peer == null) {return null;}
        Entry entry = _entries.get(peer);
        if (entry == null || entry.expireOn <= _context.clock().now()) {return null;}
        // A cause written with {0} keeps its value in the code, so the code alone
        // is a fragment - "1m" for a clock-skew ban. Fill the placeholder first.
        if (entry.cause != null && entry.cause.contains("{0}")) {
            String filled = banCauseWords(banCauseWithCode(entry));
            if (!"No cause recorded".equals(filled)) {return filled;}
        }
        if (entry.causeCode != null && !entry.causeCode.isEmpty()) {return entry.causeCode;}
        return entry.cause;
    }

}
