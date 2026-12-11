package net.i2p.data.router;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SHA256Generator;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.RoutingKeyGenerator;
import net.i2p.util.ConvertToHash;
import net.i2p.util.HexDump;
import net.i2p.util.Log;

/**
 * <p>Generates routing keys from hashes using date-based modification to prevent Sybil attacks.
 * Transforms input hashes by appending current GMT date (yyyyMMdd format) and computing SHA256.
 * The modification data changes daily at midnight GMT to randomize routing keys consistently.
 * <p>
 * The transformation takes the original hash, appends the bytes of the current mod data,
 * then returns the SHA256 of that concatenation. This makes Sybil attacks much harder
 * as she needs to essentially take over the whole keyspace.
 * <p>
 * Note: {@link #generateDateBasedModData()} should be called after midnight GMT once per day
 * to generate the correct routing keys.
 *
 * @since 0.9.16 moved from net.i2p.data.RoutingKeyGenerator
 */
public class RouterKeyGenerator extends RoutingKeyGenerator {
    /** <p>The log for the key generator. */
    private final Log _log;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /**
     * <p>
     * Constructor that initializes GMT date formatter and generates current routing key modifier data.
     * @param context the application context supplying the log and clock
     */
    public RouterKeyGenerator(I2PAppContext context) {
        _log = context.logManager().getLog(RoutingKeyGenerator.class);
        _context = context;
        // ensure non-null mod data
        generateDateBasedModData();
    }

    /** <p>The modulus data of the current key. */
    private volatile byte[] _currentModData;
    /** <p>The modulus data of the next key. */
    private volatile byte[] _nextModData;
    /** <p>When the keys change next. */
    private volatile long _nextMidnight;
    /** <p>When the keys last changed. */
    private volatile long _lastChanged;

    /** <p>The time zone of the key dates. */
    private static final ZoneId GMT = ZoneId.of("GMT");
    /** <p>Date format of the key modulus. */
    private static final String FORMAT = "yyyyMMdd";
    /** <p>Length of the formatted key date. */
    private static final int LENGTH = FORMAT.length();
    /** <p>The per-thread date format. */
    private final ThreadLocal<DateFormat> _fmt = new ThreadLocal<DateFormat>() {
        @Override
        protected DateFormat initialValue() {
            SimpleDateFormat fmt = new SimpleDateFormat(FORMAT, Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
            return fmt;
        }
    };

    /**
     * <p>The current (today's) mod data.
     * Warning - not a copy, do not corrupt.
     *
     * @return non-null, 8 bytes
     */
    public byte[] getModData() {
        return _currentModData;
    }

    /**
     * <p>Tomorrow's mod data.
     * Warning - not a copy, do not corrupt.
     * For debugging use only.
     *
     * @return non-null, 8 bytes
     * @since 0.9.10
     */
    public byte[] getNextModData() {
        return _nextModData;
    }

    /**
     * <p>Time the routing key modifier data was last regenerated.
     * @return the last changed
     */
    @Override
    public long getLastChanged() {
        return _lastChanged;
    }

    /**
     * <p>How long until midnight (ms).
     *
     * @return could be slightly negative
     * @since 0.9.10 moved from UpdateRoutingKeyModifierJob
     */
    public long getTimeTillMidnight() {
        return _nextMidnight - _context.clock().now();
    }

    /**
     * <p>Previous midnight (GMT) for the time given.
     * Caller must synch.
     *
     * @param now the time in milliseconds since the epoch
     * @return the previous midnight
     * @since 0.9.10
     */
    private LocalDate getPreviousMidnight(long now) {
            return Instant.ofEpochMilli(now).atZone(GMT).toLocalDate();
    }

    /**
     * <p>Generate mod data from the given GMT day.
     * Caller must synch.
     *
     * @param day the GMT day to derive the modifier from
     * @return the modifier bytes, the date as ASCII yyyyMMdd
     * @since 0.9.10
     */
    private byte[] generateModDataFromCal(LocalDate day) {
        Date today = Date.from(day.atStartOfDay(GMT).toInstant());

        String modVal = _fmt.get().format(today);
        if (modVal.length() != LENGTH)
            throw new IllegalStateException();
        byte[] mod = DataHelper.getASCII(modVal);
        return mod;
    }

    /**
     * <p>Update the current modifier data with some bytes derived from the current
     * date (yyyyMMdd in GMT).
     *
     * @return true if changed
     */
    public synchronized boolean generateDateBasedModData() {
        long now = _context.clock().now();
        LocalDate day = getPreviousMidnight(now);
        byte[] mod = generateModDataFromCal(day);
        boolean changed = !Arrays.equals(_currentModData, mod);
        if (changed) {
            // add a day and store next midnight and mod data for convenience
            LocalDate nextDay = day.plusDays(1);
            _nextMidnight = nextDay.atStartOfDay(GMT).toInstant().toEpochMilli();
            byte[] next = generateModDataFromCal(nextDay);
            _currentModData = mod;
            _nextModData = next;
            // ensure version is bumped
            if (_lastChanged == now)
                now++;
            _lastChanged = now;
            if (_log.shouldInfo())
                _log.info("Routing modifier generated: " + HexDump.dump(mod));
        }
        return changed;
    }

    /**
     * <p>Generate a modified (yet consistent) hash from the origKey by generating the
     * SHA256 of the targetKey with the current modData appended to it
     * <p>
     * This makes Sybil's job a lot harder, as she needs to essentially take over the
     * whole keyspace.
     *
     * @return the routing key
     * @throws IllegalArgumentException if origKey is null
     */
    @Override
    public Hash getRoutingKey(Hash origKey) {
        return getKey(origKey, _currentModData);
    }

    /**
     * <p>Routing key using tomorrow's modData, not today's.
     *
     * @param origKey the key to be modified into a routing key
     * @return the next routing key
     * @since 0.9.10
     */
    public Hash getNextRoutingKey(Hash origKey) {
        return getKey(origKey, _nextModData);
    }

    /**
     * <p>Routing key for the specified date, not today's.
     *
     * @param origKey the key to be modified into a routing key
     * @param time epoch milliseconds naming the day to derive the key for
     * @return the routing key
     * @since 0.9.28
     */
    public Hash getRoutingKey(Hash origKey, long time) {
        String modVal;
        synchronized(this) {
            modVal = _fmt.get().format(time);
        }
        if (modVal.length() != LENGTH)
            throw new IllegalStateException();
        byte[] mod = DataHelper.getASCII(modVal);
        return getKey(origKey, mod);
    }

    /**
     * <p>Generate a modified (yet consistent) hash from the origKey by generating the
     * SHA256 of the targetKey with the specified modData appended to it.
     *
     * @param origKey the original routing key to modify
     * @param modData the modifier bytes appended before hashing, LENGTH bytes
     * @return the modified hash, computed over {@code origKey} followed by the modifier
     * @throws IllegalArgumentException if origKey is null
     */
    private static Hash getKey(Hash origKey, byte[] modData) {
        if (origKey == null) throw new IllegalArgumentException("Original key is null");
        byte[] modVal = new byte[Hash.HASH_LENGTH + LENGTH];
        System.arraycopy(origKey.getData(), 0, modVal, 0, Hash.HASH_LENGTH);
        System.arraycopy(modData, 0, modVal, Hash.HASH_LENGTH, LENGTH);
        return SHA256Generator.getInstance().calculateHash(modVal);
    }

    /**
     * <p>Command-line entry point: converts routing keys to their -offset and
     * +offset day forms, reading a hash, hostname or destination per argument.
     *
     * @param args the routing keys to convert, optionally preceded by an offset in days
     * @since 0.9.29
     */
    public static void main(String[] args) {
        if (args.length <= 0) {
            System.err.println("Usage: RouterKeyGenerator [-days] [+days] hash|hostname|destination...");
            System.exit(1);
        }
        long now = System.currentTimeMillis();
        int st = 0;
        if (args.length > 1 && (args[0].startsWith("+") || args[0].startsWith("-"))) {
            try {
                now += Integer.parseInt(args[0]) * (24*60*60*1000L);
            } catch (NumberFormatException nfe) {
                System.err.println("Invalid number: " + args[0]);
                System.exit(1);
            }
            st++;
        }
        RouterKeyGenerator rkg = new RouterKeyGenerator(I2PAppContext.getGlobalContext());
        System.out.println("Date: " + rkg._fmt.get().format(now) + '\n' +
                           "Hash                                         Routing Key\n" +
                           "----                                         -----------");
        for (int i = st; i < args.length; i++) {
            String s = args[i];
            String sp = " ";
            if (s.length() < 44)
                sp = "                                            ".substring(0, 45 - s.length());
            Hash h = ConvertToHash.getHash(s);
            if (h == null) {
                System.out.println(s + sp + "Bad hash");
                continue;
            }
            Hash rkey = rkg.getRoutingKey(h, now);
            System.out.println(s + sp + rkey.toBase64());
        }
    }
}
