package net.i2p.router;

import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.data.Base64;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.RandomSource;
import net.i2p.util.SystemVersion;

/**
 * <p>Wrap up the settings for a pool of tunnels.
 */
public class TunnelPoolSettings {
    /** <p>The tunnel's destination hash. */
    private final Hash _destination;
    /** <p>Nickname for the destination, may be null. */
    private String _destinationNickname;
    /**
     * <p>Wire format of the LeaseSet this pool's destination publishes, so the pool
     * knows which date a floodfill compares when it decides the copy is new.
     * Legacy by default - a pool that never learns the format keeps the behaviour
     * of comparing lease dates.
     */
    private int _leaseSetType = DatabaseEntry.KEY_TYPE_LEASESET;
    /** <p>Active tunnels wanted. */
    private int _quantity;
    /** <p>Backup tunnels wanted. */
    private int _backupQuantity;
    /** <p>Hop count of the tunnels. */
    private int _length;
    /** <p>Allowed random variation of the hop count. */
    private int _lengthVariance;
    /** <p>Hop count override for the next tunnels, -1 if none. */
    private int _lengthOverride;
    /** <p>True for an inbound tunnel pool. */
    private final boolean _isInbound;
    /** <p>True for the exploratory pools. */
    private final boolean _isExploratory;
    /** <p>True to allow zero-hop tunnels. */
    private boolean _allowZeroHop;
    /** <p>True to test the tunnels. */
    private boolean _shouldTest = true;
    /** <p>IP restriction level of the pool. */
    private int _IPRestriction;
    /** <p>Session options this version does not know. */
    private final Properties _unknownOptions;
    /** <p>Random key used for strict peer ordering. */
    private SessionKey _randomKey;
    /** <p>Priority of the pool for bandwidth and builds. */
    private int _priority;
    /** <p>Destination hashes aliasing this pool. */
    private final Set<Hash> _aliases;
    /** <p>Destination this pool is an alias of, null if none. */
    private Hash _aliasOf;
    /**
     * <p>Peers excluded as the first hop of a new tunnel, for diversity. Null if
     * none are configured.
     *
     * @since 0.9.68+ first peer exclusions for diversity
     */
    private Set<Hash> _firstPeerExclusions;
    /**
     * <p>Peers excluded as the last hop of a new tunnel, for diversity. Null if
     * none are configured.
     *
     * @since 0.9.68+ last peer exclusions for diversity
     */
    private Set<Hash> _lastPeerExclusions;
    /** <p>Prefix used to configure the inbound exploratory pool. */
    public static final String      PREFIX_INBOUND_EXPLORATORY = "router.inboundPool.";
    /** <p>Prefix used to configure the outbound exploratory pool. */
    public static final String      PREFIX_OUTBOUND_EXPLORATORY = "router.outboundPool.";
    /**
     * <p>Pool property naming the client a client pool serves.
     */
    public static final String      PROP_NICKNAME = "nickname";
    /**
     * <p>Pool property for how many tunnels to keep available.
     */
    public static final String      PROP_QUANTITY = "quantity";
    /**
     * <p>Pool property for how many spare tunnels to keep on hand.
     */
    public static final String      PROP_BACKUP_QUANTITY = "backupQuantity";
    /**
     * <p>Pool property for how long a tunnel is kept before being expired, in minutes.
     */
    public static final String      PROP_DURATION = "duration";
    /**
     * <p>Pool property for the number of hops in each tunnel.
     */
    public static final String      PROP_LENGTH = "length";
    /**
     * <p>Pool property for how much the hop count may vary around PROP_LENGTH.
     */
    public static final String      PROP_LENGTH_VARIANCE = "lengthVariance";
    /** <p>Config property allowing zero-hop tunnels; unreliable, zero hops are always possible. */
    public static final String      PROP_ALLOW_ZERO_HOP = "allowZeroHop";
    /**
     * <p>Pool property for whether the pool's tunnels are tested.
     */
    public static final String      PROP_SHOULD_TEST = "shouldTest";
    /**
     * <p>Pool property for the IP address class the peers are drawn from, 0 to 4.
     */
    public static final String      PROP_IP_RESTRICTION = "IPRestriction";
    /**
     * <p>Pool property for the outbound selection priority, -25 to 25.
     */
    public static final String      PROP_PRIORITY = "priority";
    /**
     * <p>Pool property holding the base64 random key used to order peer selection.
     */
    public static final String      PROP_RANDOM_KEY = "randomKey";
    /**
     * <p>Default tunnels to keep available in a pool.
     */
    public static final int         DEFAULT_QUANTITY = 2;
    /**
     * <p>Default spare tunnels to keep on hand in a pool.
     */
    public static final int         DEFAULT_BACKUP_QUANTITY = 0;
    /**
     * <p>Default tunnel lifetime in milliseconds.
     */
    public static final int         DEFAULT_DURATION = 10*60*1000;
    /** <p>True on devices where defaults are reduced. */
    private static final boolean    IS_SLOW = SystemVersion.isSlow();
    /** <p>Default inbound tunnel length for client pools. */
    private static final int        DEFAULT_IB_LENGTH = 3;
    /** <p>Default hop count of outbound tunnels. */
    private static final int        DEFAULT_OB_LENGTH = 3;
    /** <p>Default hop count variance. */
    private static final int        DEFAULT_LENGTH_VARIANCE = 0;
    /** <p>Default inbound tunnel length for exploratory pools. */
    private static final int        DEFAULT_IB_EXPL_LENGTH = IS_SLOW ? 2 : 3;
    /** <p>Default outbound exploratory hop count. */
    private static final int        DEFAULT_OB_EXPL_LENGTH = IS_SLOW ? 2 : 3;
    /** <p>Default inbound exploratory hop variance. */
    private static final int        DEFAULT_IB_EXPL_LENGTH_VARIANCE = IS_SLOW ? 0 : 1;
    /** <p>Default outbound exploratory hop variance. */
    private static final int        DEFAULT_OB_EXPL_LENGTH_VARIANCE = IS_SLOW ? 0 : 1;
    /**
     * <p>Default for PROP_ALLOW_ZERO_HOP: zero-hop tunnels are off.
     */
    public static final boolean     DEFAULT_ALLOW_ZERO_HOP = false;
    /**
     * <p>Default for PROP_IP_RESTRICTION, restricting peers to a class B (/16) address range.
     */
    public static final int         DEFAULT_IP_RESTRICTION = 2;    // class B (/16)
    /** <p>Lowest tunnel priority allowed. */
    private static final int        MIN_PRIORITY = -25;
    /** <p>Highest tunnel priority allowed. */
    private static final int        MAX_PRIORITY = 25;
    /** <p>Priority of the exploratory pools. */
    private static final int        EXPLORATORY_PRIORITY = 30;
    /** <p>Fewest tunnels a pool may be told to keep up. */
    private static final int        MIN_QUANTITY = 1;
    /** <p>Fewest spare tunnels a pool may be told to keep; zero means none. */
    private static final int        MIN_BACKUP_QUANTITY = 0;
    /** <p>Most tunnels, spare included, a pool may be told to keep. */
    private static final int        MAX_QUANTITY = 16;
    /** <p>XOR value randomizing the message id bloom filter. */
    private final long _msgIDBloomXor;

    /**
     * <p>An exploratory pool, with no destination and every default.
     *
     * @param isInbound true for the inbound pool, false for the outbound one
     */
    public TunnelPoolSettings(boolean isInbound) {
        this(null, isInbound);
    }

    /**
     * <p>A pool with the defaults, exploratory if dest is null and a client pool
     * otherwise.
     *
     * @param dest the client destination, or null for an exploratory pool
     * @param isInbound true for the inbound pool, false for the outbound one
     */
    public TunnelPoolSettings(Hash dest, boolean isInbound) {
        _destination = dest;
        _isExploratory = dest == null;
        _isInbound = isInbound;
        _quantity = DEFAULT_QUANTITY;
        _backupQuantity = DEFAULT_BACKUP_QUANTITY;

        if (isInbound) {
            _length = _isExploratory ? DEFAULT_IB_EXPL_LENGTH : DEFAULT_IB_LENGTH;
            _lengthVariance = _isExploratory ? DEFAULT_IB_EXPL_LENGTH_VARIANCE : DEFAULT_LENGTH_VARIANCE;
        } else {
            _length = _isExploratory ? DEFAULT_OB_EXPL_LENGTH : DEFAULT_OB_LENGTH;
            _lengthVariance = _isExploratory ? DEFAULT_OB_EXPL_LENGTH_VARIANCE : DEFAULT_LENGTH_VARIANCE;
        }

        _lengthOverride = -1;
        _allowZeroHop = DEFAULT_ALLOW_ZERO_HOP;
        _IPRestriction = DEFAULT_IP_RESTRICTION;
        _unknownOptions = new Properties();
        _randomKey = generateRandomKey();
        _msgIDBloomXor = RandomSource.getInstance().nextLong(I2NPMessage.MAX_ID_VALUE);

        if (_isExploratory && !_isInbound)
            _priority = EXPLORATORY_PRIORITY;
        if (!_isExploratory)
            _aliases = new ConcurrentHashSet<>(4);
        else
            _aliases = null;
    }

    /**
     * <p>How many tunnels should be available at all times.
     *
     * @return the desired quantity
     */
    public int getQuantity() { return _quantity; }
    /**
     * <p>How many tunnels should be available at all times.
     * <p>Clamped to 1-16 tunnels. The number arrives as free text, from the config file
     * and from the tunnel config page, and every tunnel is four hops of other people's
     * capacity: read straight through, one typo turns a pool into a request for hundreds
     * of tunnels the network will never fill. Out of range is read as the near end of
     * the range, not as the default, so 200 means 16 tunnels, not the two a pool would
     * have used.
     *
     * @param quantity the desired quantity, clamped to 1-16 tunnels
     */
    public void setQuantity(int quantity) { _quantity = clampQuantity(quantity); }

    /**
     * <p>How many backup tunnels should be kept waiting in the wings.
     *
     * @return the desired backup quantity
     */
    public int getBackupQuantity() { return _backupQuantity; }
    /**
     * <p>How many backup tunnels should be kept waiting in the wings.
     * <p>Clamped to 0-16 tunnels. Zero is a real answer here - keep no spares - which is
     * why this floor is one below {@link #setQuantity(int)}'s: a pool always keeps at
     * least one tunnel up, but it may keep none waiting.
     *
     * @param quantity the desired backup quantity, clamped to 0-16 tunnels
     */
    public void setBackupQuantity(int quantity) { _backupQuantity = clampBackupQuantity(quantity); }

    /**
     * <p>The number of tunnels a pool may be told to keep up. Both the config file and
     * the tunnel config page carry the count as free text, and an unbounded one is a
     * build request the network has to answer four hops at a time.
     *
     * @param quantity the count as configured
     * @return the count, inside 1 to 16 tunnels
     * @since 0.9.72+
     */
    static int clampQuantity(int quantity) {
        return Math.min(Math.max(MIN_QUANTITY, quantity), MAX_QUANTITY);
    }

    /**
     * <p>The number of spare tunnels a pool may be told to keep. Zero means keep none,
     * the shipped default, so the range starts one below {@link #clampQuantity(int)}'s.
     *
     * @param quantity the count as configured
     * @return the count, inside 0 to 16 tunnels
     * @since 0.9.72+
     */
    static int clampBackupQuantity(int quantity) {
        return Math.min(Math.max(MIN_BACKUP_QUANTITY, quantity), MAX_QUANTITY);
    }

    /**
     * <p>Adds the primary and backup quantities into one target total.
     *
     * @return {@link #getQuantity()} + getBackupQuantity()
     * @since 0.8.11
     */
    public int getTotalQuantity() {
        return _quantity + _backupQuantity;
    }

    /**
     * <p>How many remote hops should be in the tunnel NOT including us.
     *
     * @return 0 to 7
     */
    public int getLength() { return _length; }

    /**
     * <p>How many remote hops should be in the tunnel NOT including us.
     *
     * @param length 0 to 7 (not enforced here)
     */
    public void setLength(int length) { _length = length; }

    /**
     * <p>If there are no tunnels to build with, will this pool allow 0 hop tunnels?
     * <p>
     * As of 0.9.44, same goes for exploratory:
     * Prior to 0.9.35, generally true for client.
     * As of 0.9.35, generally false for client, but true if
     * {@link java.lang.Math#min(long, long) getLength() + min(getLengthVariance(), 0)} &lt;= 0,
     * OR if {@link #getLengthOverride()} == 0.
     * @return the allow zero hop
     */
    public boolean getAllowZeroHop() {
        return _allowZeroHop ||
               _length + Math.min(_lengthVariance, 0) <= 0 ||
               _lengthOverride == 0;
    }

    /**
     * <p>Whether the pool is expressly configured for zero-hop tunnels,
     * by length 0 or lengthOverride 0.  Excludes the allowZeroHop fallback
     * flag, which permits zero hops only as a last resort.
     *
     * @return true if zero hops are the configured tunnel length
     */
    public boolean isZeroHop() {
        return _length + Math.min(_lengthVariance, 0) <= 0 || _lengthOverride == 0;
    }

    /**
     * <p>Should tunnels in this pool be tested?
     *
     * @return true for normal pools, false for hostchecker/ping tunnels
     * @since 0.9.68+
     */
    public boolean shouldTest() {
        return _shouldTest;
    }

    /**
     * <p>How the length should be varied. If negative, this randomly skews from
     * (length - variance) to (length + variance), or if positive, from length
     * to (length + variance), inclusive.
     *
     * @return the length variance
     */
    public int getLengthVariance() { return _lengthVariance; }
    /**
     * <p>How the length should be varied.
     *
     * @param variance the length variance
     */
    public void setLengthVariance(int variance) { _lengthVariance = variance; }

    /**
     * <p>A temporary length to be used due to network conditions.
     * If less than zero, the standard length should be used.
     * Unused until 0.8.11.
     * @return the length override
     */
    public int getLengthOverride() { return _lengthOverride; }

    /**
     * <p>A temporary length to be used due to network conditions.
     * If less than zero, the standard length will be used.
     * Unused until 0.8.11.
     *
     * @param length the override in hops, or negative for the standard length
     */
    public void setLengthOverride(int length) { _lengthOverride = length; }

    /**
     * <p>Is this an inbound tunnel?
     *
     * @return true if the pool builds inbound tunnels
     */
    public boolean isInbound() { return _isInbound; }

    /**
     * <p>Is this an exploratory tunnel (or a client tunnel)?
     *
     * @return true if the pool has no destination
     */
    public boolean isExploratory() { return _isExploratory; }

    /**
     * <p>What destination is this a client tunnel for (or null if exploratory)?
     *
     * @return the client destination, or null for an exploratory pool
     */
    public Hash getDestination() { return _destination; }

    /**
     * <p>Which LeaseSet format this destination is published in. A floodfill accepts a
     * new copy by comparing the publish stamp when both copies are LS2 and the
     * earliest lease end otherwise, so a pool has to know which of the two it is
     * paying for before it drops a working tunnel to move a date.
     *
     * @return one of {@link DatabaseEntry#KEY_TYPE_LEASESET},
     *         {@link DatabaseEntry#KEY_TYPE_LS2},
     *         {@link DatabaseEntry#KEY_TYPE_ENCRYPTED_LS2} or
     *         {@link DatabaseEntry#KEY_TYPE_META_LS2}
     * @since 0.9.72+
     */
    public int getLeaseSetType() { return _leaseSetType; }

    /**
     * <p>Record the LeaseSet format this destination is published in. Not written to
     * router.config - the client re-states it through its session options every
     * time it establishes, which is before the pool publishes anything.
     *
     * @param type the format, as a {@link DatabaseEntry} key type
     * @since 0.9.72+
     */
    public void setLeaseSetType(int type) { _leaseSetType = type; }

    /**
     * <p>Other destinations that use the same tunnel (or null if exploratory).
     * Modifiable, concurrent, not a copy.
     *
     * @return the live alias set, modifiable and concurrent, or null for an
     * exploratory pool
     * @since 0.9.21
     */
    public Set<Hash> getAliases() {
        return _aliases;
    }

    /**
     * <p>Other destination that this is an alias of (or null).
     * If non-null, don't build tunnels.
     *
     * @return the alias of
     * @since 0.9.21
     */
    public Hash getAliasOf() {
        return _aliasOf;
    }


    /**
     * <p>Other destination that this is an alias of (or null).
     * If non-null, don't build tunnels.
     *
     * @param h the destination this pool is an alias of, or null
     * @since 0.9.21
     */
    public void setAliasOf(Hash h) {
        _aliasOf = h;
    }

    /**
     * <p>First peer exclusions for diversity.
     * These are peers that should not be used as the first hop in new tunnels.
     *
     * @return Set of peer hashes to exclude, or null if none set
     * @since 0.9.68+
     */
    public Set<Hash> getFirstPeerExclusions() {
        return _firstPeerExclusions;
    }

    /**
     * <p>First peer exclusions for diversity.
     *
     * @param exclusions Set of peer hashes to exclude, or null to clear
     * @since 0.9.68+
     */
    public void setFirstPeerExclusions(Set<Hash> exclusions) {
        _firstPeerExclusions = exclusions;
    }

    /**
     * <p>Last peer exclusions for diversity.
     * These are peers that should not be used as the last hop in new tunnels.
     *
     * @return Set of peer hashes to exclude, or null if none set
     * @since 0.9.68+
     */
    public Set<Hash> getLastPeerExclusions() {
        return _lastPeerExclusions;
    }

    /**
     * <p>Last peer exclusions for diversity.
     *
     * @param exclusions Set of peer hashes to exclude, or null to clear
     * @since 0.9.68+
     */
    public void setLastPeerExclusions(Set<Hash> exclusions) {
        _lastPeerExclusions = exclusions;
    }

    /**
     * <p>Random key used for peer ordering.
     *
     * @return non-null
     */
    public SessionKey getRandomKey() { return _randomKey; }

    /**
     * <p>What user supplied name was given to the client connected (can be null).
     *
     * @return the nickname, or null if none was supplied
     */
    public String getDestinationNickname() { return _destinationNickname; }
    /**
     * <p>User supplied name given to the connected client.
     *
     * @param name the nickname, or null
     */
    public void setDestinationNickname(String name) { _destinationNickname = name; }

    /**
     * <p>How many bytes to match to determine if a router's IP is too close to another's
     * to be in the same tunnel
     * (1-4, 0 to disable)
     * <p>
     * Support removed in the ClientPeerSelector in 0.8.6; restored in 0.9.53.
     *
     * @return 0-4 Number of bytes to match to determine if peers in the same IP range should
     * not be in the same tunnel. 0 = disable check; 1 = /8; 2 = /16; 3 = /24; 4 = exact IP match
     */
    public int getIPRestriction() { return _IPRestriction; }

    /**
     * <p>Outbound message priority - for outbound tunnels only.
     *
     * @return -25 to +30, default 30 for outbound exploratory and 0 for others
     * @since 0.9.4
     */
    public int getPriority() { return _priority; }

    /**
     * <p>Options not recognized when reading from properties.
     *
     * @return non-null
     */
    public Properties getUnknownOptions() { return _unknownOptions; }

    /**
     * <p>The msg ID bloom xor value used to randomize message IDs.
     *
     * @return the msg id bloom xor
     */
    public long getMsgIdBloomXor() { return _msgIDBloomXor; }

    /**
     * <p>Defaults in props are NOT honored.
     * In-JVM client side must promote defaults to the primary map.
     *
     * @param prefix the pool prefix to match, non-null
     * @param props the properties to read, every entry starting with prefix is considered
     */
    public void readFromProperties(String prefix, Properties props) {
        for (Map.Entry<Object, Object> e : props.entrySet()) {
            String name = (String) e.getKey();
            String value = (String) e.getValue();
            if (name.startsWith(prefix)) {
                if (name.equalsIgnoreCase(prefix + PROP_ALLOW_ZERO_HOP)) {
                    if (!_isExploratory)
                        _allowZeroHop = getBoolean(value, DEFAULT_ALLOW_ZERO_HOP);
                } else if (name.equalsIgnoreCase(prefix + PROP_BACKUP_QUANTITY))
                    _backupQuantity = clampBackupQuantity(getInt(value, DEFAULT_BACKUP_QUANTITY));
                else if (name.equalsIgnoreCase(prefix + PROP_LENGTH))
                    _length = getInt(value, _isInbound ?
                                            (_isExploratory ? DEFAULT_IB_EXPL_LENGTH : DEFAULT_IB_LENGTH) :
                                            (_isExploratory ? DEFAULT_OB_EXPL_LENGTH : DEFAULT_OB_LENGTH));
                else if (name.equalsIgnoreCase(prefix + PROP_LENGTH_VARIANCE))
                    _lengthVariance = getInt(value, _isExploratory ?
                                                        (_isInbound ?
                                                             DEFAULT_IB_EXPL_LENGTH_VARIANCE :
                                                             DEFAULT_OB_EXPL_LENGTH_VARIANCE) :
                                                        DEFAULT_LENGTH_VARIANCE);
                else if (name.equalsIgnoreCase(prefix + PROP_QUANTITY))
                    _quantity = clampQuantity(getInt(value, DEFAULT_QUANTITY));
                else if (name.equalsIgnoreCase(prefix + PROP_NICKNAME))
                    _destinationNickname = value;
                else if (name.equalsIgnoreCase(prefix + PROP_IP_RESTRICTION)) {
                    int r = getInt(value, DEFAULT_IP_RESTRICTION);
                    if (r > 4)
                        r = 4;
                    else if (r < 0)
                        r = 0;
                    _IPRestriction = r;
                } else if ((!_isInbound) && name.equalsIgnoreCase(prefix + PROP_PRIORITY)) {
                     int def = _isExploratory ? EXPLORATORY_PRIORITY : 0;
                     int max = _isExploratory ? EXPLORATORY_PRIORITY : MAX_PRIORITY;
                    _priority = Math.min(max, Math.max(MIN_PRIORITY, getInt(value, def)));
                } else if (name.equalsIgnoreCase(prefix + PROP_RANDOM_KEY)) {
                    byte[] rk = Base64.decode(value);
                    if (rk != null && rk.length == SessionKey.KEYSIZE_BYTES)
                        _randomKey = new SessionKey(rk);
                } else
                    _unknownOptions.setProperty(name.substring(prefix.length()), value);
            }
        }
    }

    /**
     * <p>Write the settings into the given properties map. Does nothing if props
     * is null.
     *
     * @param prefix the pool prefix to write each property under, non-null
     * @param props the map to write into, or null to skip
     */
    public void writeToProperties(String prefix, Properties props) {
        if (props == null) return;
        props.setProperty(prefix + PROP_ALLOW_ZERO_HOP, Boolean.toString(_allowZeroHop));
        props.setProperty(prefix + PROP_BACKUP_QUANTITY, Integer.toString(_backupQuantity));
        props.setProperty(prefix + PROP_LENGTH, Integer.toString(_length));
        props.setProperty(prefix + PROP_LENGTH_VARIANCE, Integer.toString(_lengthVariance));
        if (_destinationNickname != null)
            props.setProperty(prefix + PROP_NICKNAME, _destinationNickname);
        props.setProperty(prefix + PROP_QUANTITY, Integer.toString(_quantity));
        props.setProperty(prefix + PROP_IP_RESTRICTION, Integer.toString(_IPRestriction));
        if (!_isInbound)
            props.setProperty(prefix + PROP_PRIORITY, Integer.toString(_priority));
        for (Map.Entry<Object, Object> e : _unknownOptions.entrySet()) {
            String name = (String) e.getKey();
            String val = (String) e.getValue();
            props.setProperty(prefix + name, val);
        }
    }

    /**
     * <p>String representation of these settings for debugging.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder();
        Properties p = new Properties();
        writeToProperties("", p);
        for (Map.Entry<Object, Object> e : p.entrySet()) {
            String name = (String) e.getKey();
            String val = (String) e.getValue();
            buf.append("\t").append(name).append(" = [").append(val).append("]\n");
        }
        buf.append("\tInbound? ").append(_isInbound).append("\n");
        buf.append("\tExploratory? ").append(_isExploratory);
        return buf.toString();
    }

    /**
     * <p>Generates the random key for peer ordering.
     *
     * @return the new key
     */
    private static SessionKey generateRandomKey() {
        byte data[] = new byte[SessionKey.KEYSIZE_BYTES];
        RandomSource.getInstance().nextBytes(data);
        return new SessionKey(data);
    }

    /**
     * <p>Parses a boolean option with a fallback.
     *
     * @param str the option text, may be null
     * @param defaultValue the value to return if unparseable
     * @return the parsed value
     */
    private static final boolean getBoolean(String str, boolean defaultValue) {
        if (str == null) return defaultValue;
        return Boolean.parseBoolean(str) ||
                    "YES".equals(str.toUpperCase(Locale.US));
    }

    /**
     * <p>Parses an integer option with a fallback.
     *
     * @param str the option text, may be null
     * @param defaultValue the value to return if unparseable
     * @return the parsed value
     */
    private static final int getInt(String str, int defaultValue) { return (int)getLong(str, defaultValue); }

    /**
     * <p>Parses a long option with a fallback.
     *
     * @param str the option text, may be null
     * @param defaultValue the value to return if unparseable
     * @return the parsed value
     */
    private static final long getLong(String str, long defaultValue) {
        if (str == null) return defaultValue;
        try {
            return Long.parseLong(str);
        } catch (NumberFormatException nfe) {
            return defaultValue;
        }
    }
}
