package net.i2p.client.streaming.impl;

import static net.i2p.client.streaming.impl.I2PSocketOptionsImpl.getDouble;

import java.util.Iterator;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.I2PAppContext;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Share important TCP Control Block parameters across Connections
 * to the same remote peer.
 * This is intended for "temporal" sharing at connection open/close time,
 * not "ensemble" sharing during a connection. Ref. RFC 2140.
 * <p>
 * There is a TCB share per ConnectionManager (i.e. per local Destination)
 * so that there is no information leakage to other Destinations on the
 * same router.
 */
class TCBShare {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the streaming congestion cache. */
    private final Log _log;
    /** <p>Congestion control entries, by destination. */
    private final Map<Destination, Entry> _cache;
    /** <p>Timer cleaning expired entries. */
    private final CleanEvent _cleaner;
    /** <p>Dampening factor applied to the round trip time. */
    private final double _rttDampening;
    /** <p>Dampening factor applied to the window. */
    private final double _wdwDampening;
    /** <p>Dampening factor applied to the RTT deviation. */
    private final double _rttDevDampening;

    /** <p>Time an unused entry stays in the cache. */
    private static final long EXPIRE_TIME = 10 * (long) 60 * 1000;
    /** <p>Interval between cache cleanups. */
    private static final long CLEAN_TIME = 5 * (long) 60 * 1000;
    ///// constants defined in rfc 2140
    ///// do not change unless you know what you're doing
    private static final double RTT_DAMPENING = 0.75;
    /** <p>Default dampening for the RTT deviation. */
    private static final double RTTDEV_DAMPENING = 0.75;
    /** <p>Default dampening for the window. */
    private static final double WDW_DAMPENING = 0.75;
    /** <p>Config key for the round trip time dampening. */
    private static final String RTT_DAMP_PROP="i2p.streaming.tcbcache.rttDampening";
    /** <p>Config key for the window dampening. */
    private static final String WDW_DAMP_PROP="i2p.streaming.tcbcache.wdwDampening";
    /** <p>Config key for the RTT deviation dampening. */
    private static final String RTTDEV_DAMP_PROP="i2p.streaming.tcbcache.rttdevDampening";
    /////
    /**
     * <p>Ceiling on a shared RTT estimate, in ms: half the live resend-delay ceiling
     * the streaming stack clamps a computed RTO to.
     * <p>Read live, not cached in a static final: the Tuner moves that ceiling
     * every few minutes, and a constant froze it to whatever the Tuner had
     * persisted when this class was loaded, so the cache clamped shared RTTs to a
     * number nothing else in streaming was using.
     *
     * @return the ceiling in ms
     * @since 0.9.72+
     */
    private int maxRttMs() {
        return ConnectionOptions.getMaxResendDelayStatic() / 2;
    }

    /**
     * <p>Ceiling on a shared RTT deviation estimate, in ms — 1.5x {@link #maxRttMs()},
     * the rfc 2140 ratio.
     *
     * @return the ceiling in ms
     * @since 0.9.72+
     */
    private int maxRttDevMs() {
        return (int) (maxRttMs() * 1.5);
    }

    /**
     * <p>Maximum window size for TCB sharing from config.
     * Tunable via {@code i2p.streaming.maxSlowStartWindow} (default: 64).
     *
     * @return the maximum window size
     */
    private int getMaxWindowSize() {
        return ConnectionPacketHandler.getMaxSlowStartWindow(_context);
    }

    /**
     * <p>Creates a new TCB share cache.
     *
     * @param ctx the application context
     * @param timer the timer the cache's expiration sweep is scheduled on
     */
    public TCBShare(I2PAppContext ctx, SimpleTimer2 timer) {
        _context = ctx;
        _log = ctx.logManager().getLog(TCBShare.class);

        final Properties props = ctx.getProperties();
        _rttDampening = getDouble(props, RTT_DAMP_PROP, RTT_DAMPENING);
        _wdwDampening = getDouble(props, WDW_DAMP_PROP, WDW_DAMPENING);
        _rttDevDampening = getDouble(props, RTTDEV_DAMP_PROP, RTTDEV_DAMPENING);

        _cache = new ConcurrentHashMap<>(4);
        _cleaner = new CleanEvent(timer);
        _cleaner.schedule(CLEAN_TIME);

        if (_log.shouldDebug()) {
            String log = "Creating TCBCache with rttDamp=%s, rttDevDamp=%s, wdwDamp=%s, "+
                    "expire=%d, clean=%d";
            log = String.format(log,_rttDampening,_rttDevDampening,_wdwDampening,
                    EXPIRE_TIME,CLEAN_TIME);
             _log.debug(log);
        }
    }

    /**
     * <p>Cannot be restarted.
     */
    public void stop() {
        _cleaner.cancel();
        _cache.clear();
    }

    /**
     * <p>Retrieve cached TCB parameters and apply them to the connection's options.
     *
     * @param con the connection to update from the cache
     */
    public void updateOptsFromShare(Connection con) {
        Destination dest = con.getRemotePeer();
        if (dest == null)
            return;
        ConnectionOptions opts = con.getOptions();
        if (opts == null)
            return;
        Entry e = _cache.get(dest);
        if (e == null || e.isExpired())
            return;
        final int rtt;
        final int rttDev;
        final int wdw;
        synchronized(e) {
            rtt = e.getRTT();
            rttDev = e.getRTTDev();
            wdw = e.getWindowSize();
        }
        if (_log.shouldDebug()) {
            Hash local = con.getSession().getMyDestination().calculateHash();
            Hash remote = dest.calculateHash();
            _log.debug("Congestion cache hit for [" +
                       remote.toShortBase64() + "] -> Local: [" +
                       local.toShortBase64() + "] * RTT: " + rtt + "ms"
                       + "\n* RTT deviation: " + rttDev + "ms * Window: " + wdw + " messages");
        }
        opts.loadFromCache(rtt,rttDev,wdw);
    }

    /**
     * <p>Store the connection's current TCB parameters into the cache.
     *
     * @param con the connection whose parameters to cache
     */
    public void updateShareOpts(Connection con) {
        ConnectionOptions opts = con.getOptions();
        Destination dest = con.getRemotePeer();
        if (dest == null || opts == null)
            return;
        if (con.getAckedPackets() <= 0)
            return;
        int old = -1;
        int oldw = -1;
        int oldDev = -1;
        Entry e = _cache.get(dest);
        if (e == null || e.isExpired()) {
            e = new Entry(opts.getRTT(), opts.getWindowSize(), opts.getRTTDev());
            _cache.put(dest, e);
        } else {
            synchronized(e) {
                old = e.getRTT();
                oldw = e.getWindowSize();
                oldDev = e.getRTTDev();
                e.setRTT(opts.getRTT());
                e.setWindowSize(opts.getWindowSize());
                e.setRTTDev(opts.getRTTDev());
            }
        }
        if (_log.shouldDebug()) {
            final int rtt, rttDev, wdw;
            synchronized(e) {
                rtt = e.getRTT();
                rttDev = e.getRTTDev();
                wdw = e.getWindowSize();
            }
            String from = con.getSession().getMyDestination().calculateHash()
                                        .toBase64().substring(0, 6);
            String to = dest.calculateHash().toShortBase64();
            _log.debug("Sharing the congestion parameters -> From: [" + from
                       + "] * To: [" + to + ']'
                       + "\n* Cached RTT: " + old + "ms * Connection RTT: " + opts.getRTT() + "ms"
                       + " * New RTT: " + rtt + "ms"
                       + "\n* Cached deviation: " + oldDev + "ms"
                       + " * Connection deviation: " + opts.getRTTDev() + "ms"
                       + " * New deviation: " + rttDev + "ms"
                       + "\n* Cached window: " + oldw + " messages"
                       + " * Connection window: " + opts.getWindowSize() + " messages"
                       + "\n* New window: " + wdw + " messages");
        }
    }

    /**
     * <p>A cached entry holding dampened TCB parameters for a remote peer.
     */
    private class Entry {
        /** <p>The round trip time estimate, in ms. */
        int _rtt;
        /** <p>The congestion window estimate. */
        int _wdw;
        /** <p>The RTT deviation estimate. */
        int _rttDev;
        /** <p>When the entry was last updated. */
        long _updated;

        /**
         * <p>Creates a new entry with the given initial values.
         *
         * @param ms the initial RTT in milliseconds
         * @param wdw the initial window size
         * @param rttDev the initial RTT deviation
         */
        public Entry(int ms, int wdw, int rttDev) {
            _rtt = ms;
            _wdw = wdw;
            _rttDev = rttDev;
            _updated = _context.clock().now();
        }
        /**
         * <p>Returns the round trip time estimate.
         *
         * @return the estimate, in ms
         */
        public synchronized int getRTT() { return _rtt; }
        /**
         * <p>Sets the round trip time estimate.
         *
         * @param ms the estimate, in ms
         */
        public synchronized void setRTT(int ms) {
            _rtt = (int)(_rttDampening*_rtt + (1-_rttDampening)*ms);
            if (_rtt > maxRttMs())
                _rtt = maxRttMs();
            _updated = _context.clock().now();
        }
        /**
         * <p>Returns the RTT deviation estimate.
         *
         * @return the estimate, in ms
         */
        public synchronized int getRTTDev() { return _rttDev; }
        /**
         * <p>Sets the RTT deviation estimate.
         *
         * @param count the new RTT deviation sample, in ms
         */
        public synchronized void setRTTDev(int count) {
            _rttDev = (int)(_rttDevDampening*_rttDev + (1-_rttDevDampening)*count);
            if (_rttDev > maxRttDevMs())
                _rttDev = maxRttDevMs();
            _updated = _context.clock().now();
        }
        /**
         * <p>Returns the congestion window estimate.
         *
         * @return the estimate, in bytes
         */
        public synchronized int getWindowSize() { return _wdw; }
        /**
         * <p>Sets the congestion window estimate.
         *
         * @param wdw the new window sample, in bytes
         */
        public synchronized void setWindowSize(int wdw) {
            _wdw = (int)(0.5 + _wdwDampening*_wdw + (1-_wdwDampening)*wdw);
            if (_wdw > getMaxWindowSize())
                _wdw = getMaxWindowSize();
            _updated = _context.clock().now();
        }
        /**
         * <p>Checks whether the entry has gone unused past the expire time.
         *
         * @return true if expired
         */
        public synchronized boolean isExpired() {
            return _updated < _context.clock().now() - EXPIRE_TIME;
        }
    }

    /**
     * <p>Periodic timer event that removes expired entries from the cache.
     */
    private class CleanEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Builds the timer that cleans expired entries.
         *
         * @param timer the timer to schedule on
         */
        public CleanEvent(SimpleTimer2 timer) {
            // Use router's SimpleTimer2
            super(timer);
        }
        public void timeReached() {
            for (Iterator<Entry> iter = _cache.values().iterator(); iter.hasNext(); ) {
                if (iter.next().isExpired())
                    iter.remove();
            }
            schedule(CLEAN_TIME);
        }
    }
}
