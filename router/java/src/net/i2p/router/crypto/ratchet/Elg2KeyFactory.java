package net.i2p.router.crypto.ratchet;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyFactory;
import net.i2p.crypto.KeyPair;
import net.i2p.router.RouterContext;
import net.i2p.stat.RateConstants;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>
 * Threaded factory for pre-calculating Elligator2-encoded X25519 key pairs to prevent Diffie-Hellman computation bottlenecks in critical paths
 * <p>
 * Try to keep DH pairs at the ready. It's important to do this in a separate thread, because
 * if we run out, the pairs are generated in the NTCP Pumper thread, and it can fall behind.
 *
 * @since 0.9.44 from X25519KeyFactory
 */
public class Elg2KeyFactory extends I2PThread implements KeyFactory {

    /** <p>The factory created last, for reuse. */
    private static volatile Elg2KeyFactory lastInstance;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the key precalculation. */
    private final Log _log;
    /** <p>Mapping that makes the Decloak keys. */
    private final Elligator2 _elg2;
    /** <p>Keys kept in the queue at least. */
    private volatile int _minSize;
    /** <p>Keys kept in the queue at most. */
    private volatile int _maxSize;
    /** <p>Delay between precalculation batches. */
    private volatile int _calcDelay;
    /** <p>Queue of the precalculated key pairs. */
    private final LinkedBlockingQueue<Elg2KeyPair> _keys;
    /** <p>True while the factory thread runs, true from construction so a
     * shutdown() arriving before the thread starts cannot be undone by run2(). */
    private volatile boolean _isRunning = true;
    /** <p>Delay before checking the queue again. */
    private long _checkDelay = 10 * 1000L;
    /** <p>Times the queue was found empty. */
    private final AtomicInteger _emptyCount = new AtomicInteger();
    /** <p>Keys taken from the queue. */
    private final AtomicInteger _usedCount = new AtomicInteger();

    /** <p>Config key for the minimum queue size. */
    private static final String PROP_DH_PRECALC_MIN = "crypto.edh.precalc.min";
    /** <p>Config key for the maximum queue size. */
    private static final String PROP_DH_PRECALC_MAX = "crypto.edh.precalc.max";
    /** <p>Config key for the precalculation delay. */
    private static final String PROP_DH_PRECALC_DELAY = "crypto.edh.precalc.delay";
    /** <p>Default minimum queue size. */
    private static final int DEFAULT_DH_PRECALC_MIN = SystemVersion.isSlow() ? 20 : 50;
    /** <p>Default maximum queue size. */
    private static final int DEFAULT_DH_PRECALC_MAX = SystemVersion.isSlow() ? 100 : 200;
    /** <p>Default precalculation delay, in ms. */
    private static final int DEFAULT_DH_PRECALC_DELAY = 25;
    /** <p>Largest queue size allowed. */
    private static final int HARD_MAX = 65536;
    /** <p>True to return unused keys to the X25519 factory. */
    private final boolean RETURN_UNUSED_TO_XDH;
    /**
     * <p>Creates factory and starts background key precomputation thread.
     *
     * @param ctx the router context supplying the log, statistics and precomputation thread
     */

    public Elg2KeyFactory(RouterContext ctx) {
        super("EDHPrecalc");
        _context = ctx;
        _log = ctx.logManager().getLog(Elg2KeyFactory.class);
        _elg2 = new Elligator2(ctx);
        ctx.statManager().createRequiredRateStat("crypto.EDHUsed", "EDH keys consumed from precalc pool", "Encryption", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        ctx.statManager().createRequiredRateStat("crypto.EDHEmpty", "EDH queue empty", "Encryption", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });

        // Scale precomputation with available memory and cores.
        long maxMemory = SystemVersion.getMaxMemory();
        int cores = SystemVersion.getCores();
        int memFactor = Math.max(1, (int)(maxMemory / (128L * 1024 * 1024)));
        int coreFactor = cores;
        int factor = Math.max(memFactor, coreFactor);
        boolean slow = SystemVersion.isSlow();
        RETURN_UNUSED_TO_XDH = slow;
        if (slow) {factor *= 2;}
        int defaultMin = DEFAULT_DH_PRECALC_MIN * factor;
        int defaultMax = DEFAULT_DH_PRECALC_MAX * factor;
        _minSize = ctx.getProperty(PROP_DH_PRECALC_MIN, defaultMin);
        int cfgMax = ctx.getProperty(PROP_DH_PRECALC_MAX, defaultMax);
        _maxSize = Math.max(_minSize + 4, (_minSize + cfgMax) / 2);
        _calcDelay = ctx.getProperty(PROP_DH_PRECALC_DELAY, DEFAULT_DH_PRECALC_DELAY);

        if (_log.shouldDebug()) {
            _log.debug("EDH Precalc (minimum: " + _minSize + " max: " + _maxSize + ", delay: " + _calcDelay + ")");
        }
        _keys = new LinkedBlockingQueue<>(HARD_MAX);
        if (!SystemVersion.isWindows()) {setPriority(Thread.NORM_PRIORITY - 1);}
        lastInstance = this;
    }

    /**
     * <p>Last created instance.
     *
     * @return the most recently constructed factory, or null if none was built
     * @since 0.9.70+
     */
    public static Elg2KeyFactory getInstance() { return lastInstance; }

    /**
     * <p>Current minimum precalc queue size.
     *
     * @return the min size
     * @since 0.9.70+
     */
    public int getMinSize() { return _minSize; }

    /**
     * <p>Minimum precalc queue size.
     *
     * @param min the requested floor, raised to 1 if less than that is passed
     * @since 0.9.70+
     */
    public void setMinSize(int min) { _minSize = Math.max(1, min); }

    /**
     * <p>Current maximum precalc queue size.
     *
     * @return the max size
     * @since 0.9.70+
     */
    public int getMaxSize() { return _maxSize; }

    /**
     * <p>Maximum precalc queue size.
     *
     * @param max the requested ceiling, raised to the current minimum if it is lower
     * @since 0.9.70+
     */
    public void setMaxSize(int max) { _maxSize = Math.max(_minSize, max); }

    /**
     * <p>Current number of precalc keys queued.
     *
     * @return the number of precomputed keys waiting in the queue
     * @since 0.9.70+
     */
    public int getSize() { return _keys.size(); }

    /**
     * <p>Called by the Tuner every 15 seconds. Adjusts max pool size
     * based on demand.
     *
     * @since 0.9.70+
     */
    public void refreshPoolSize() {
        int recentEmpties = _emptyCount.getAndSet(0);
        int recentUsage = _usedCount.getAndSet(0);
        long freeMem = Runtime.getRuntime().freeMemory();
        long totalMem = Runtime.getRuntime().totalMemory();
        double memPressure = 1.0 - ((double) freeMem / Math.max(totalMem, 1));

        int demandMax = _minSize + Math.max(256, recentUsage * 4) + recentEmpties;
        _maxSize = Math.min(HARD_MAX, Math.max(_minSize + 4, demandMax));

        if (memPressure > 0.85) {
            _maxSize = Math.max(_minSize + 4, _maxSize / 2);
        } else if (memPressure > 0.7) {
            _maxSize = Math.max(_minSize + 8, _maxSize * 3 / 4);
        }
    }

    /**
     * <p>Note that this stops the singleton precalc thread.
     * You don't want to do this if there are multiple routers in the JVM.
     * Fix this if you care. See {@link net.i2p.router.Router#shutdown}.
     */
    public void shutdown() {
        _isRunning = false;
        interrupt();
        // Let an in-flight precalc finish before Router stops Fortuna.
        // Not from our own thread, and only if one is actually running.
        if (Thread.currentThread() != this && isAlive()) {
            try {
                join(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        _keys.clear();
    }
    /** <p>Precalc queue fill loop. */
    public void run() {
        try {run2();}
        catch (IllegalStateException ise) {
            if (_isRunning) {throw ise;}
            // else ignore, thread can be slow to shutdown on Android,
            // PRNG gets stopped first and throws ISE
        }
    }

    /** <p>Runs the precalculation loop. */
    private void run2() {
        while (_isRunning) {
            int startSize = getSize();
            // Adjust delay
            if (startSize <= (_minSize * 2 / 3) && _checkDelay > 1000) {_checkDelay -= 1000;}
            else if (startSize > (_minSize * 3 / 2) && _checkDelay < 60*1000L) {_checkDelay += 1000;}
            if (startSize < _minSize) {
                // fill all the way up, do the check here so we don't throw away one when full in addValues()
                while (getSize() < _maxSize && _isRunning) {
                    long curStart = System.currentTimeMillis();
                    Elg2KeyPair pair = precalc();
                    // drop it if we were stopped while it was being made
                    if (!_isRunning || !addKeys(pair)) {break;}
                    long curCalc = System.currentTimeMillis() - curStart;
                    // for some relief... on multi-core systems sleep less between keygens
                    if (!interrupted()) {
                        int curSize = getSize();
                        int minSleep = Math.max(1, 10 / Math.max(1, SystemVersion.getCores() / 4));
                        long sleepMs;
                        if (curSize < _minSize) {
                            // Below min: fill fast — minimal yield, no calcDelay overhead
                            sleepMs = Math.min(100, Math.max(minSleep, curCalc));
                        } else {
                            // Above min but filling to max: moderate pace
                            sleepMs = Math.min(200, Math.max(minSleep, _calcDelay + curCalc));
                        }
                        try {Thread.sleep(sleepMs);}
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            if (!_isRunning) {break;}
            try {Thread.sleep(_checkDelay);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * <p>Pulls a prebuilt keypair from the queue,
     * or if not available, construct a new one.
     * @return a prebuilt keypair taken from the queue, or a freshly generated
     *         one if the queue was empty
     */
    public Elg2KeyPair getKeys() {
        _context.statManager().addRateData("crypto.EDHUsed", 1);
        _usedCount.incrementAndGet();
        Elg2KeyPair rv = _keys.poll();
        if (rv == null) {
            _emptyCount.incrementAndGet();
            _context.statManager().addRateData("crypto.EDHEmpty", 1);
            rv = precalc();
            this.interrupt(); // stop sleeping, wake up, make some more
        }
        return rv;
    }

    /**
     * <p>Generates one key pair.
     *
     * @return the new key pair
     */
    private Elg2KeyPair precalc() {
        long start = System.currentTimeMillis();
        KeyPair rv;
        byte[] enc;
        int i = 0;
        do {
            rv = _context.keyGenerator().generatePKIKeys(EncType.ECIES_X25519);
            enc = _elg2.encode(rv.getPublic());
            i++;
            if (enc == null && RETURN_UNUSED_TO_XDH) {
                _context.commSystem().getXDHFactory().returnUnused(rv);
            }
        } while (enc == null);
        long diff = System.currentTimeMillis() - start;
        if (_log.shouldDebug()) {
            _log.debug("Took " + i + " tries and " + diff + "ms to generate local DH value");
        }
        return new Elg2KeyPair(rv.getPublic(), rv.getPrivate(), enc);
    }

    /**
     * <p>Unused DH key builder; keys are discarded, not pooled.
     *
     * @param kp the key pair to discard; currently unused, as nothing is returned to the pool
     */
    public void returnUnused(Elg2KeyPair kp) {
        // intentionally empty - unused keys are discarded, not pooled
    }

    /**
     * <p>Adds a precomputed key pair to the pool.
     *
     * @param kp the key pair to add
     * @return true if successful, false if full
     */
    private final boolean addKeys(Elg2KeyPair kp) {return _keys.offer(kp);}

}
