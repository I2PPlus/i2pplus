package net.i2p.router.transport.crypto;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyFactory;
import net.i2p.crypto.KeyPair;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Try to keep DH pairs at the ready.
 * It's important to do this in a separate thread, because if we run out,
 * the pairs are generated in the NTCP Pumper thread,
 * and it can fall behind.
 * <p>Pool sizes scale dynamically based on memory headroom, CPU pressure,
 * and connection demand. The Tuner calls {@link #refreshPoolSize} every
 * 15 seconds to adapt to changing conditions.</p>
 *
 * @since 0.9.36 from DHSessionKeyFactory.PrecalcRunner
 */
public class X25519KeyFactory extends I2PThread implements KeyFactory {

    /** <p>The most recently created factory, reused on reconfigure. */
    private static volatile X25519KeyFactory lastInstance;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the key factory. */
    private final Log _log;
    /** <p>Smallest key queue allowed. */
    private volatile int _minSize;
    /** <p>Largest key queue allowed. */
    private volatile int _maxSize;
    /** <p>Delay between the key calculations, in ms. */
    private volatile int _calcDelay;
    /** <p>Keys we want in the queue at least. */
    private volatile int _targetMin;
    /** <p>Keys we stop calculating above. */
    private volatile int _targetMax;
    /** <p>The precalculated key pairs. */
    private final LinkedBlockingQueue<KeyPair> _keys;
    /** <p>True while the factory thread runs, true from construction so a
     * shutdown() arriving before the thread starts cannot be undone by run2(). */
    private volatile boolean _isRunning = true;
    /** <p>Interval of the settings recheck. */
    private long _checkDelay = 10 * 1000L;
    /** <p>Empties observed since last refresh — drives pool growth. */
    private final AtomicInteger _emptyCount = new AtomicInteger();
    /** <p>Key consumption count since last refresh — drives fill ceiling. */
    private final AtomicInteger _usedCount = new AtomicInteger();
    /** <p>Config key for the key calculation delay. */
    private static final String PROP_DH_PRECALC_DELAY = "crypto.xdh.precalc.delay";
    /** <p>Default key calculation delay, in ms. */
    private static final int DEFAULT_DH_PRECALC_DELAY = 25;
    /** <p>Absolute floor — never go below this even under memory pressure. */
    private static final int HARD_MIN = 128;
    /** <p>Absolute ceiling — never exceed this regardless of headroom. */
    private static final int HARD_MAX = 65536;
    /** <p>Each keypair is ~64 bytes; this is the memory budget per key in bytes. */
    private static final int KEY_SIZE_BYTES = 64;

    /**
     * <p>X25519KeyFactory.
     *
     * @param ctx the context supplying the log, stat manager and RNG for key generation
     */
    public X25519KeyFactory(I2PAppContext ctx) {
        super("XDHPrecalc");
        _context = ctx;
        _log = ctx.logManager().getLog(X25519KeyFactory.class);
        ctx.statManager().createRequiredRateStat("crypto.XDHUsed", "XDH keys consumed from precalc pool", "Encryption", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        ctx.statManager().createRequiredRateStat("crypto.XDHEmpty", "XDH queue empty", "Encryption", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });

        // Initial dynamic sizing — start at midpoint for headroom
        computeTargetSizes();
        _minSize = _targetMin;
        _maxSize = Math.max(_minSize + 64, (_targetMin + _targetMax) / 2);
        _calcDelay = ctx.getProperty(PROP_DH_PRECALC_DELAY, DEFAULT_DH_PRECALC_DELAY);

        if (_log.shouldDebug()) {
            _log.debug("XDH Precalc (minimum: " + _minSize + " max: " + _maxSize + ", delay: " + _calcDelay + ")");
        }
        _keys = new LinkedBlockingQueue<>(HARD_MAX);
        if (!SystemVersion.isWindows()) {setPriority(Thread.NORM_PRIORITY - 1);}
        lastInstance = this;
    }

    /**
     * <p>Dynamically compute target pool sizes based on real-time system signals.
     * <p>Signals used:
     * <ul>
     * <li>Free memory headroom — more free memory = larger pool budget</li>
     * <li>Memory pressure — high usage = shrink aggressively</li>
     * <li>CPU load (job lag) — busy CPU = limit generation rate</li>
     * <li>Empty queue events — zero empties = low demand shrinks pool</li>
     * <li>Active peers — more connections = more key demand</li>
     * </ul>
     * <p>Memory budget: up to 2% of free heap when active, 0.5% when idle.</p>
     *
     * @since 0.9.70+
     */
    void computeTargetSizes() {
        Runtime rt = Runtime.getRuntime();
        long maxMem = rt.maxMemory();
        long totalMem = rt.totalMemory();
        long freeMem = rt.freeMemory();
        double memPressure = (maxMem > 0) ? (double)(totalMem - freeMem) / maxMem : 0.5;
        int cores = SystemVersion.getCores();

        // CPU pressure from job queue lag (60s average)
        double jobLag = 0;
        RateStat lagStat = _context.statManager().getRate("jobQueue.jobLag");
        if (lagStat != null) {
            Rate rate = lagStat.getRate(60 * 1000L);
            if (rate != null && rate.getLastEventCount() > 0) {
                jobLag = rate.getAverageValue();
            }
        }
        boolean cpuBusy = jobLag > 50;

        // Demand signal: empties per minute (atomic read-and-reset)
        int recentEmpties = _emptyCount.getAndSet(0);
        boolean highDemand = recentEmpties > 10;
        boolean lowDemand = recentEmpties == 0;

        // === MINIMUM SIZE ===
        // Base: 256 × cores, scaled by demand
        int min = Math.max(HARD_MIN, 256 * cores);
        if (highDemand) { min *= 2; }
        if (lowDemand) { min = Math.max(HARD_MIN, min / 2); }
        if (cpuBusy) { min = Math.max(HARD_MIN, min / 2); }
        if (memPressure > 0.85) { min = Math.max(HARD_MIN, min / 2); }
        if (SystemVersion.isSlow()) { min = Math.max(HARD_MIN, min / 2); }

        // === MAXIMUM SIZE ===
        // Memory budget: up to 2% of free heap when active, scaled by demand
        long memBudgetBytes = (long)(freeMem * (lowDemand ? 0.005 : 0.02));
        int maxFromMemory = (int) Math.min(HARD_MAX, memBudgetBytes / KEY_SIZE_BYTES);

        // CPU scaling: more cores = can generate faster = sustain larger pool
        int cpuScale = Math.max(1, cores / 2);
        int max = maxFromMemory * cpuScale;

        // Demand scaling
        if (highDemand) { max = Math.min(HARD_MAX, max * 2); }
        if (cpuBusy) { max = Math.min(HARD_MAX, max * 3 / 4); }
        if (memPressure > 0.85) { max = Math.min(HARD_MAX, max / 2); }
        if (memPressure > 0.90) { max = Math.min(HARD_MAX, max / 2); }
        if (SystemVersion.isSlow()) { max = Math.min(HARD_MAX, max / 2); }

        // Fill ceiling: recent usage + 10% buffer
        int recentUsage = _usedCount.getAndSet(0);
        int fillCeiling = Math.max(HARD_MIN, Math.min(HARD_MAX,
            _minSize + Math.max(256, recentUsage + recentUsage / 10)));
        max = Math.min(max, fillCeiling);

        // Ensure min ≤ max
        min = Math.min(min, max);
        min = Math.max(HARD_MIN, min);
        max = Math.max(min + 256, Math.min(HARD_MAX, max));

        // Smooth transitions: don't swing more than 2× per refresh
        int prevMin = _targetMin > 0 ? _targetMin : min;
        int prevMax = _targetMax > 0 ? _targetMax : max;
        _targetMin = clampSmooth(prevMin, min, 2);
        _targetMax = clampSmooth(prevMax, max, 2);
        _targetMin = Math.max(HARD_MIN, Math.min(_targetMax - 256, _targetMin));
        _targetMax = Math.max(_targetMin + 256, Math.min(HARD_MAX, _targetMax));
    }

    /**
     * <p>Clamp a value to within a factor of the previous value.
     * Prevents wild swings between refresh cycles.
     *
     * @param prev the previous cycle's value, center of the allowed range
     * @param target the desired new value to clamp
     * @param factor maximum multiplicative change allowed in either direction
     * @return target clamped to prev/factor - prev*factor and to the hard limits
     */
    private static int clampSmooth(int prev, int target, int factor) {
        int lo = Math.max(HARD_MIN, prev / factor);
        int hi = Math.min(HARD_MAX, prev * factor);
        return Math.max(lo, Math.min(hi, target));
    }

    /**
     * <p>Called by the Tuner every 15 seconds. Manages fill ceiling (_maxSize)
     * based on demand and memory pressure. Does NOT override the Tuner-set
     * _minSize — the Tuner owns that value via {@link #setMinSize}.
     *
     * @since 0.9.70+
     */
    public void refreshPoolSize() {
        int recentEmpties = _emptyCount.getAndSet(0);
        int recentUsage = _usedCount.getAndSet(0);
        long freeMem = Runtime.getRuntime().freeMemory();
        long totalMem = Runtime.getRuntime().totalMemory();
        double memPressure = 1.0 - ((double) freeMem / Math.max(totalMem, 1));

        // Target 4× recent usage so we have minutes of buffer, not seconds
        int demandMax = _minSize + Math.max(512, recentUsage * 4) + recentEmpties;
        _maxSize = Math.min(HARD_MAX, Math.max(_minSize + 64, demandMax));

        if (memPressure > 0.85) {
            _maxSize = Math.max(_minSize + 64, _maxSize / 2);
        } else if (memPressure > 0.7) {
            _maxSize = Math.max(_minSize + 128, _maxSize * 3 / 4);
        }
    }

    /**
     * <p>Record an empty-queue event for demand tracking.
     * Called by {@link #getKeys} when the pool is depleted.
     *
     * @since 0.9.70+
     */
    public void recordEmpty() { _emptyCount.incrementAndGet(); }

    /**
     * <p>The most recently constructed factory.
     * @return the most recently constructed factory, or null if none has been created yet
     * @since 0.9.70+
     */
    public static X25519KeyFactory getInstance() { return lastInstance; }

    /**
     * <p>Lower bound on the precalculated key queue size.
     * @return the min size
     * @since 0.9.70+
     */
    public int getMinSize() { return _minSize; }

    /**
     * <p>The minimum precalc queue size.
     *
     * @param min the requested floor on queued keys, raised to HARD_MIN if lower
     * @since 0.9.70+
     */
    public void setMinSize(int min) { _minSize = Math.max(HARD_MIN, min); }

    /**
     * <p>Upper bound on the precalculated key queue size.
     * @return the max size
     * @since 0.9.70+
     */
    public int getMaxSize() { return _maxSize; }

    /**
     * <p>The maximum precalc queue size.
     *
     * @param max the requested ceiling on queued keys, raised to the current minimum
     * @since 0.9.70+
     */
    public void setMaxSize(int max) { _maxSize = Math.max(_minSize, max); }

    /**
     * <p>Returns the current number of precalc keys queued.
     * @return how many prebuilt keypairs are waiting to be handed out, which counts keypairs
     *         rather than bytes and may be zero
     * @since 0.9.70+
     */
    public int getSize() { return _keys.size(); }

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

    /**
     * <p>Precalculate keys until shutdown.
     */
    public void run() {
        try {run2();}
        catch (IllegalStateException ise) {
            if (_isRunning) {throw ise;}
            // else ignore, thread can be slow to shutdown on Android,
            // PRNG gets stopped first and throws ISE
        }
    }

    /** <p>Fills the key queue in the background. */
    private void run2() {
        while (_isRunning) {
            int startSize = getSize();
            // Adjust delay
            if (startSize <= (_minSize * 2 / 3) && _checkDelay > 1000) {_checkDelay -= 1000;}
            else if (startSize > (_minSize * 3 / 2) && _checkDelay < 60*1000L) {_checkDelay += 1000;}
            if (startSize < _minSize) {
                // fill all the way up, do the check here so we don't
                while (getSize() < _maxSize && _isRunning) {
                    long curStart = System.currentTimeMillis();
                    KeyPair pair = precalc();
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
     * @return an X25519 keypair for local ephemeral Diffie-Hellman use, either taken from
     *         the precalculation queue or newly generated
     */
    public KeyPair getKeys() {
        _context.statManager().addRateData("crypto.XDHUsed", 1);
        _usedCount.incrementAndGet();
        KeyPair rv = _keys.poll();
        if (rv == null) {
            _context.statManager().addRateData("crypto.XDHEmpty", 1);
            recordEmpty();
            rv = precalc();
            // stop sleeping, wake up, make some more
            this.interrupt();
        }
        return rv;
    }

    /**
     * <p>Calculates one key pair.
     *
     * @return the new key pair
     */
    private KeyPair precalc() {
        long start = System.currentTimeMillis();
        KeyPair rv = _context.keyGenerator().generatePKIKeys(EncType.ECIES_X25519);
        long diff = System.currentTimeMillis() - start;
        if (_log.shouldDebug()) {
            _log.debug("Took " + diff + "ms to generate local DH value");
        }
        return rv;
    }

    /**
     * <p>Return an unused DH key builder
     * to be put back onto the queue for reuse.
     *
     * @param kp the key pair taken from the pool but never consumed on the wire
     */
    public void returnUnused(KeyPair kp) {
        _keys.offer(kp);
    }

    /**
     * <p>Adds a precomputed key pair to the pool.
     *
     * @param kp the key pair to offer to the queue
     * @return true if successful, false if at or above max size
     */
    private final boolean addKeys(KeyPair kp) {
        if (_keys.size() >= _maxSize) { return false; }
        return _keys.offer(kp);
    }

}
