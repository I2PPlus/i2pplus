package net.i2p.util;

/*
 * public domain
 */

import com.sun.management.OperatingSystemMXBean;

import net.i2p.I2PAppContext;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.TimeZone;
import java.util.regex.Pattern;
import java.util.TreeSet;

import java.nio.charset.StandardCharsets;
/**
 * <p>Methods to find out what system we are running on.
 *
 * @since 0.9.3 consolidated from various places
 */
public abstract class SystemVersion {

    /**
     * <p>The host environment the router runs on, as reported by the OS and JVM
     * properties probed below. No state is held per instance; the probes are
     * static and cache their own results.
     */
    protected SystemVersion() {}

    /**
     * <p>The account name a packaged Linux service runs the router under.
     *
     * @since 0.9.28
     */
    public static final String DAEMON_USER = "i2psvc";

    /**
     * <p>The account name the Gentoo package runs the router service under, which
     * differs from the one the other distributions use.
     *
     * @since 0.9.29
     */
    public static final String GENTOO_USER = "i2p";

    /** <p>True if running on Windows. */
    private static final boolean _isWin = System.getProperty("os.name").startsWith("Win");
    /** <p>True if running on macOS. */
    private static final boolean _isMac = System.getProperty("os.name").startsWith("Mac");
    /**
     * <p>System.getProperty("os.arch").startsWith("aarch");
     * True if the CPU is ARM.
     */
    private static final boolean _isArm = System.getProperty("os.arch").startsWith("arm") || System.getProperty("os.arch").startsWith("aarch");
    /**
     * <p>System.getProperty("os.arch").equals("amd64");
     * True if the CPU is x86.
     */
    private static final boolean _isX86 = System.getProperty("os.arch").contains("86") || System.getProperty("os.arch").equals("amd64");
    /**
     * <p>System.getProperty("os.version").contains("hardened"); // Funtoo
     * True if the kernel is a Gentoo build.
     */
    private static final boolean _isGentoo = System.getProperty("os.version").contains("gentoo") || System.getProperty("os.version").contains("hardened"); // Funtoo
    /** <p>True if the JVM uses the Zero interpreter. */
    private static final boolean _isZero = System.getProperty("java.vm.name").contains("Zero");
    /** <p>True if running on Android. */
    private static final boolean _isAndroid;
    /** <p>True if running on the Apache Harmony JVM. */
    private static final boolean _isApache;
    /** <p>True if running on the GNU Java runtime. */
    private static final boolean _isGNU;
    /** <p>True if running on OpenJDK. */
    private static final boolean _isOpenJDK;
    /** <p>True if the JVM is 64-bit. */
    private static final boolean _is64;
    /** <p>True if the Tanuki wrapper runs us. */
    private static final boolean _hasWrapper = System.getProperty("wrapper.version") != null;
    /** <p>True if running as a Linux service. */
    private static final boolean _isLinuxService;
    /** <p>True if running as a Windows service. */
    private static final boolean _isWindowsService = _isWin && _hasWrapper && Boolean.parseBoolean(System.getProperty("wrapper.service"));
    /** <p>True if running as a service of any kind. */
    private static final boolean _isService;
    /** <p>True on devices where features should be limited. */
    private static final boolean _isSlow;
    /** <p>Cached CPU core count, computed lazily on first {@link #getCores()} call. */
    private static volatile int _cores;

    /**
     * <p>Minimum interval between two OS queries for the process CPU load.
     * Each query is expensive (on JDK 19+ the MXBean reads /proc via
     * Files.lines), and the value is only used for coarse throttling/backoff,
     * so a 1-second cache is plenty.
     *
     * @since 0.9.71+
     */
    static final long CPU_LOAD_CACHE_MS = 1000;

    /** <p>Last wall-clock ms a {@link #getCPULoad()} OS query ran, or 0 if never. */
    private static volatile long _cpuLoadQueried;

    /** <p>Cached getCPULoad() result, 0..100. */
    private static volatile int _cpuLoad;

    /**
     * <p>Minimum interval between two OS queries for the system load average.
     * getSystemLoadAverage() is a native call (JDK reads /proc/loadavg), far
     * more expensive than a map lookup, and it sits on the per-build-request
     * path of both tunnel throttlers. The load average is itself a 1/5/15
     * minute metric, so 1s of staleness is far below its own resolution.
     *
     * @since 0.9.71+
     */
    static final long SYSTEM_LOAD_CACHE_MS = 1000;

    /** <p>Last wall-clock ms a {@link #getSystemLoad()} OS query ran, or 0 if never. */
    private static volatile long _sysLoadQueried;

    /** <p>Cached getSystemLoad() result, 0..100. */
    private static volatile int _sysLoad;

    /**
     * <p>Cached "{@code router.cpuLoad}" RateStat handle, or null if unresolved.
     * {@link #getCPULoadAvg()} previously did two string-keyed statManager() lookups per
     * call across a dozen call sites (JobQueue pumper, both throttlers, peer
     * tests). The stat is created once at startup and never replaced, so the
     * handle is resolved once and reused until the context changes.
     *
     * @since 0.9.71+
     */
    private static volatile RateStat _cpuLoadStat;

    /** <p>Context that {@link #_cpuLoadStat} was resolved against. */
    private static volatile StatManager _cpuLoadStatCtx;

    /** <p>True if the JVM is Java 1.6. */
    private static final boolean _oneDotSix;
    /** <p>True if the JVM is Java 1.7. */
    private static final boolean _oneDotSeven;
    /** <p>True if the JVM is Java 1.8. */
    private static final boolean _oneDotEight;
    /** <p>True if the JVM is Java 9. */
    private static final boolean _oneDotNine;
    /** <p>True if the JVM is Java 10. */
    private static final boolean _oneDotTen;
    /** <p>True if the JVM is Java 11. */
    private static final boolean _oneDotEleven;
    /** <p>True if the JVM is Java 12. */
    private static final boolean _twelve;
    /** <p>True if the JVM is Java 13. */
    private static final boolean _thirteen;
    /** <p>True if the JVM is Java 14. */
    private static final boolean _fourteen;
    /** <p>True if the JVM is Java 15. */
    private static final boolean _fifteen;
    /** <p>True if the JVM is Java 16. */
    private static final boolean _sixteen;
    /** <p>True if the JVM is Java 17. */
    private static final boolean _seventeen;
    /** <p>True if the JVM is Java 18. */
    private static final boolean _eighteen;
    /** <p>True if the JVM is Java 19. */
    private static final boolean _nineteen;
    /** <p>True if the JVM is Java 20. */
    private static final boolean _twenty;
    /** <p>True if the JVM is Java 21. */
    private static final boolean _twentyOne;
    /** <p>True if the JVM is Java 22. */
    private static final boolean _twentyTwo;
    /** <p>True if the JVM is Java 23. */
    private static final boolean _twentyThree;
    /** <p>True if the JVM is Java 24. */
    private static final boolean _twentyFour; // NOSONAR S1068
    /** <p>Android SDK level we run on, zero if not Android. */
    private static final int _androidSDK;

    /**
     * <p>Set to true to drop the single-core, low-memory term from {@link #isSlow},
     * so a small router can still be treated as fast. It gates only that term: the
     * Android, ARM, GNU and Zero tests, the non-native BigInteger test, and the
     * under-4-cores 32-bit test still apply.
     *
     * @since 0.9.55+
     */
    public static final String PROP_OVERRIDE_IS_SLOW = "router.overrideIsSlow";

    /**
     * <p>With no override configured, slow platforms are still detected automatically.
     */
    public static final boolean DEFAULT_OVERRIDE_IS_SLOW = false;
    /** <p>Splits a comma-separated list. */
    private static final Pattern COMMA_SPLIT = Pattern.compile(",");
    /** <p>The global app context, for the config. */
    private static final I2PAppContext _ctx = I2PAppContext.getGlobalContext();

    static {
        boolean is64 = "64".equals(System.getProperty("sun.arch.data.model")) || System.getProperty("os.arch").contains("64");
        if (_isWin && !is64) {
            // http://stackoverflow.com/questions/4748673/how-can-i-check-the-bitness-of-my-os-using-java-j2se-not-os-arch
            // http://blogs.msdn.com/b/david.wang/archive/2006/03/26/howto-detect-process-bitness.aspx
            String arch = System.getenv("PROCESSOR_ARCHITECTURE");
            String wow64Arch = System.getenv("PROCESSOR_ARCHITEW6432");
            is64 = (arch != null && arch.endsWith("64")) || (wow64Arch != null && wow64Arch.endsWith("64"));
        }
        _is64 = is64;

        String vendor = System.getProperty("java.vendor");
        _isAndroid = vendor.contains("Android");
        _isApache = vendor.startsWith("Apache");
        _isGNU = vendor.startsWith("GNU Classpath") || // JamVM
                        vendor.startsWith("Free Software Foundation"); // gij
        String runtime = System.getProperty("java.runtime.name");
        _isOpenJDK = runtime != null && runtime.contains("OpenJDK");
        _isLinuxService = !_isWin && !_isMac && !_isAndroid && (DAEMON_USER.equals(System.getProperty("user.name")) || (_isGentoo && GENTOO_USER.equals(System.getProperty("user.name"))));
        _isService = _isLinuxService || _isWindowsService;
        // we assume the Apple M1 is not slow, however isSlow() below will still return true until we have a jbigi
        _isSlow = _isAndroid || _isApache || (isARM() && !_isMac) || _isGNU || _isZero || getMaxMemory() < 256 * 1024 * 1024L;

        int sdk = 0;
        if (_isAndroid) {
            try {
                Class<?> ver = Class.forName("android.os.Build$VERSION", true, ClassLoader.getSystemClassLoader());
                Field field = ver.getField("SDK_INT");
                sdk = field.getInt(null);
            } catch (Exception e) { /* ignored */ }
        }
        _androidSDK = sdk;

        if (_isAndroid) {
            _oneDotSix = _androidSDK >= 9;
            // java.nio.File not until 26
            _oneDotSeven = _androidSDK >= 19;
            // https://developer.android.com/studio/write/java8-support.html
            // some stuff in 24
            _oneDotEight = false;
            _oneDotNine = false;
            _oneDotTen = false;
            _oneDotEleven = false;
            _twelve = false;
            _thirteen = false;
            _fourteen = false;
            _fifteen = false;
            _sixteen = false;
            _seventeen = false;
            _eighteen = false;
            _nineteen = false;
            _twenty = false;
            _twentyOne = false;
            _twentyTwo = false;
            _twentyThree = false;
            _twentyFour = false;
        } else {
            String version = System.getProperty("java.version");
            // handle versions like "8-ea" or "9-internal"
            if (!version.startsWith("1.")) {
                version = "1." + version;
            }
            _oneDotSix = VersionComparator.comp(version, "1.6") >= 0;
            _oneDotSeven = _oneDotSix && VersionComparator.comp(version, "1.7") >= 0;
            _oneDotEight = _oneDotSeven && VersionComparator.comp(version, "1.8") >= 0;
            _oneDotNine = _oneDotEight && VersionComparator.comp(version, "1.9") >= 0;
            // Starting 2018, versions are YY.M, this works for that also
            _oneDotTen = _oneDotNine && VersionComparator.comp(version, "1.10") >= 0;
            _oneDotEleven = _oneDotTen && VersionComparator.comp(version, "1.11") >= 0;
            _twelve = _oneDotEleven && VersionComparator.comp(version, "12.0") >= 0;
            _thirteen = _twelve && VersionComparator.comp(version, "13.0") >= 0;
            _fourteen = _thirteen && VersionComparator.comp(version, "14.0") >= 0;
            _fifteen = _fourteen && VersionComparator.comp(version, "15.0") >= 0;
            _sixteen = _fifteen && VersionComparator.comp(version, "16.0") >= 0;
            _seventeen = _sixteen && VersionComparator.comp(version, "17.0") >= 0;
            _eighteen = _seventeen && VersionComparator.comp(version, "18.0") >= 0;
            _nineteen = _eighteen && VersionComparator.comp(version, "19.0") >= 0;
            _twenty = _nineteen && VersionComparator.comp(version, "20.0") >= 0;
            _twentyOne = _twenty && VersionComparator.comp(version, "21.0") >= 0;
            _twentyTwo = _twentyOne && VersionComparator.comp(version, "22.0") >= 0;
            _twentyThree = _twentyTwo && VersionComparator.comp(version, "23.0") >= 0;
            _twentyFour = _twentyThree && VersionComparator.comp(version, "24.0") >= 0;
        }
    }

    /**
     * <p>Returns the OS of the system running I2P as a lower-case string
     * for reference in {@code clients.config} and plugin.config files.
     * <p>
     * matches the conventions of the Go cross compiler.
     *
     * @return the OS of the system running I2P as a lower-case string
     * @since 0.9.53
     */
    public static String getOS() {
        if (isWindows()) {
            return "Windows";
        }
        if (isMac()) {
            return "Apple";
        }
        if (isGNU()) {
            return "Linux";
        } /* actually... */
        if (isLinuxService()) {
            return "Linux (Service)";
        }
        if (isAndroid()) {
            return "Android";
        }
        /**
         * <p>Everybody else knows if they're on a Windows machine or a
         * Mac, so for now, assume linux here.
         */
        return "Linux";
    }

    /**
     * <p>Returns the architecture of the system running I2P as a string
     * for reference in {@code clients.config} and plugin.config files.
     * <p>
     * matches the conventions of the Go cross compiler.
     *
     * @return the architecture of the system running I2P as a string
     * @since 0.9.53
     */
    public static String getArch() {
        if (is64Bit()) {
            if (isARM()) {
                return "ARM64";
            }
            if (isX86()) {
                return "AMD64";
            }
        }
        if (isARM()) {
            return "ARM";
        }
        if (isX86()) {
            return "386";
        }
        return "unknown";
    }

    /**
     * <p>Whether the OS is Windows.
     *
     * @return true when os.name starts with "Win", resolved once at class load
     */
    public static boolean isWindows() {
        return _isWin;
    }

    /**
     * <p>Whether the OS is Mac.
     *
     * @return true when os.name starts with "Mac", resolved once at class load
     */
    public static boolean isMac() {
        return _isMac;
    }

    /**
     * <p>Whether the OS is Android.
     *
     * @return true when java.vendor contains "Android"
     */
    public static boolean isAndroid() {
        return _isAndroid;
    }

    /**
     * <p>Apache Harmony JVM, or Android.
     * @return true when java.vendor starts with "Apache", or on Android
     */
    public static boolean isApache() {
        return _isApache || _isAndroid;
    }

    /**
     * <p>Gij or JamVM with GNU Classpath.
     * @return true if running on the GNU Java runtime
     */
    public static boolean isGNU() {
        return _isGNU;
    }

    /**
     * <p>True if Gentoo.
     *
     * @return true when os.version names gentoo or a hardened kernel
     * @since 0.9.23
     */
    public static boolean isGentoo() {
        return _isGentoo;
    }

    /**
     * <p>True if OpenJDK.
     *
     * @return whether open j d k
     * @since 0.9.26
     */
    public static boolean isOpenJDK() {
        return _isOpenJDK;
    }

    /**
     * <p>Speed: do not cripple down for powerful ARM.
     *
     * @return whether a r m
     * @since 0.9.8
     */
    public static boolean isARM() {
        return _isArm && (getCores() < 4 || getCores() == 4 && System.getProperty("os.arch").startsWith("arm"));
    }

    /**
     * <p>True if x86.
     *
     * @return whether x86
     * @since 0.9.14
     */
    public static boolean isX86() {
        return _isX86;
    }

    /**
     * <p>Is this a very slow interpreted mode VM?
     *
     * @return whether zero v m
     * @since 0.9.38
     */
    public static boolean isZeroVM() {
        return _isZero;
    }

    /**
     * <p>Our best guess on whether this is a slow architecture / OS / JVM,
     * using some simple heuristics.
     *
     * @return the cached verdict, OR-ed with a live core count, native big
     *         integer, and heap size check that is suppressed by the override
     *         property
     * @since 0.9.30
     */
    public static boolean isSlow() {
        // we don't put the NBI call in the static field,
        // to prevent a circular initialization with NBI.
        return _isSlow || !NativeBigInteger.isNative() || (getCores() < 4 && !is64Bit()) || (getCores() == 1 && getMaxMemory() < 384 * 1024 * 1024L) && !_ctx.getBooleanProperty(PROP_OVERRIDE_IS_SLOW);
    }

    /**
     * <p>
     * Better than (new VersionComparator()).compare({@link java.lang.System#getProperty}"java.version"),
     * "1.6") &gt;= 0
     * as it handles Android also, where java.version = "0".
     *
     * @return true if Java 1.6 or higher, or Android API 9 or higher
     */
    public static boolean isJava6() {
        return _oneDotSix;
    }

    /**
     * <p>
     * Better than (new VersionComparator()).compare({@link java.lang.System#getProperty}"java.version"),
     * "1.7") &gt;= 0
     * as it handles Android also, where java.version = "0".
     *
     * @return true if Java 1.7 or higher, or Android API 19 or higher
     * @since 0.9.14
     */
    public static boolean isJava7() {
        return _oneDotSeven;
    }

    /**
     * <p>True if the JVM is Java 8 or higher, false for Android.
     *
     * @return true if Java 1.8 or higher, false for Android.
     * @since 0.9.15
     */
    public static boolean isJava8() {
        return _oneDotEight;
    }

    /**
     * <p>True if the JVM is Java 9 or higher, false for Android.
     *
     * @return true if Java 9 or higher, false for Android.
     * @since 0.9.23
     */
    public static boolean isJava9() {
        return _oneDotNine;
    }

    /**
     * <p>True if the JVM is Java 10 or higher, false for Android.
     *
     * @return true if Java 10 or higher, false for Android.
     * @since 0.9.33
     */
    public static boolean isJava10() {
        return _oneDotTen;
    }

    /**
     * <p>True if the JVM is Java 11 or higher, false for Android.
     *
     * @return true if Java 11 or higher, false for Android.
     * @since 0.9.35
     */
    public static boolean isJava11() {
        return _oneDotEleven;
    }

    /**
     * <p>True if the JVM is Java 12 or higher, false for Android.
     *
     * @return true if Java 12 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava12() {
        return _twelve;
    }

    /**
     * <p>True if the JVM is Java 13 or higher, false for Android.
     *
     * @return true if Java 13 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava13() {
        return _thirteen;
    }

    /**
     * <p>True if the JVM is Java 14 or higher, false for Android.
     *
     * @return true if Java 14 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava14() {
        return _fourteen;
    }

    /**
     * <p>True if the JVM is Java 15 or higher, false for Android.
     *
     * @return true if Java 15 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava15() {
        return _fifteen;
    }

    /**
     * <p>True if the JVM is Java 16 or higher, false for Android.
     *
     * @return true if Java 16 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava16() {
        return _sixteen;
    }

    /**
     * <p>True if the JVM is Java 17 or higher, false for Android.
     *
     * @return true if Java 17 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava17() {
        return _seventeen;
    }

    /**
     * <p>True if the JVM is Java 18 or higher, false for Android.
     *
     * @return true if Java 18 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava18() {
        return _eighteen;
    }

    /**
     * <p>True if the JVM is Java 19 or higher, false for Android.
     *
     * @return true if Java 19 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava19() {
        return _nineteen;
    }

    /**
     * <p>True if the JVM is Java 20 or higher, false for Android.
     *
     * @return true if Java 20 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava20() {
        return _twenty;
    }

    /**
     * <p>True if the JVM is Java 21 or higher, false for Android.
     *
     * @return true if Java 21 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava21() {
        return _twentyOne;
    }

    /**
     * <p>True if the JVM is Java 22 or higher, false for Android.
     *
     * @return true if Java 21 or higher, false for Android.
     * @since 0.9.59+
     */
    public static boolean isJava22() {
        return _twentyTwo;
    }

    /**
     * <p>Handles Android also.
     *
     * @param minVersion e.g. 11
     * @return true if greater than or equal to minVersion
     * @since 0.9.41
     */
    public static boolean isJava(int minVersion) {
        return isJava("1." + minVersion);
    }

    /**
     * <p>Handles Android, and minVersions in both forms (e.g. 11 or 1.11).
     *
     * @param minVersion either 1.x or x form works
     * @return true if greater than or equal to minVersion
     * @since 0.9.41
     */
    public static boolean isJava(String minVersion) {
        String version = System.getProperty("java.version");
        if (!version.startsWith("1.")) {
            version = "1." + version;
        }
        if (!minVersion.startsWith("1.")) {
            minVersion = "1." + minVersion;
        }
        if (_isAndroid) {
            if (minVersion.startsWith("1.6")) {
                return _oneDotSix;
            }
            if (minVersion.startsWith("1.7")) {
                return _oneDotSeven;
            }
            if (minVersion.startsWith("1.8")) {
                return _oneDotEight;
            }
            if (minVersion.startsWith("1.9")) {
                return _oneDotNine;
            }
            if (minVersion.startsWith("1.10")) {
                return _oneDotTen;
            }
            if (minVersion.startsWith("1.11")) {
                return _oneDotEleven;
            }
            if (minVersion.startsWith("1.17")) {
                return _androidSDK >= 34;
            }
            return false;
        }
        return VersionComparator.comp(version, minVersion) >= 0;
    }

    /**
     * <p>This isn't always correct.
     * http://stackoverflow.com/questions/807263/how-do-i-detect-which-kind-of-jre-is-installed-32bit-vs-64bit
     * <a href="https://web.archive.org/web/2020/http://mark.koli.ch/2009/10/javas-osarch-system-property-is-the-bitness-of-the-jre-not-the-operating-system.html">os.arch is the bitness of the JRE</a>
     * <a href="https://web.archive.org/web/20121221174620/http://mark.koli.ch/2009/10/reliably-checking-os-bitness-32-or-64-bit-on-windows-with-a-tiny-c-app.html">checking OS bitness on Windows</a>
     * {@code sun.arch.data.model} not on all JVMs
     * {@code sun.arch.data.model} == 64 =&gt; 64 bit processor
     * {@code sun.arch.data.model} == 32 =&gt; A 32 bit JVM but could be either 32 or 64 bit processor or libs
     * os.arch contains "64" could be 32 or 64 bit libs.
     * @return whether 64 bit
     */
    public static boolean is64Bit() {
        return _is64;
    }

/**
 * <p>Whether running as a Linux service.
 *
 * @return whether linux service
 * @since 0.9.28
 */
    public static boolean isLinuxService() {
        return _isLinuxService;
    }

    /**
     * <p>Whether running as a Windows service.
     *
     * @return whether windows service
     * @since 0.9.46
     */
    public static boolean isWindowsService() {
        return _isWindowsService;
    }

    /**
     * <p>Whether running as a service under either platform.
     *
     * @return true for a Linux daemon user or a Tanuki wrapper on Windows
     * @since 0.9.46
     */
    public static boolean isService() {
        return _isService;
    }

    /**
     * <p>Identical to {@code android.os.Build.VERSION.SDK}_INT.
     * For use outside of Android code.
     *
     * @return The SDK (API) version, e.g. 8 for Froyo, 0 if unknown
     */
    public static int getAndroidVersion() {
        return _androidSDK;
    }

    /**
     * <p>Is the wrapper present?
     * Same as {@link net.i2p.I2PAppContext#hasWrapper}.
     * @return whether wrapper is present
     */
    public static boolean hasWrapper() {
        return _hasWrapper;
    }

    /**
     * <p>{@code Runtime.getRuntime().maxMemory()} but check for bogus values.
     *
     * @return the max memory
     * @since 0.9.8
     */
    public static long getMaxMemory() {
        long maxMemory = Runtime.getRuntime().maxMemory();
        if (maxMemory >= Long.MAX_VALUE / 2) {
            maxMemory = 8192 * 1024 * 1024L;
        }
        return maxMemory;
    }

    /**
     * <p>Total CPUs including parked/offline cores.
     * On Linux, reads /sys/devices/system/cpu/present to get the full
     * CPU topology regardless of cpufreq governor parking.
     * Falls back to {@code Runtime.getRuntime().availableProcessors()}.
     *
     * @return never smaller than 1
     * @since 0.9.34
     */
    public static int getCores() {
        int rv = _cores;
        if (rv > 0) { return rv; }
        int fallback = Runtime.getRuntime().availableProcessors();
        if (_isWin || _isMac) {
            _cores = fallback;
            return fallback;
        }
        try {
            File f = new File("/sys/devices/system/cpu/present");
            if (!f.exists()) {
                _cores = fallback;
                return fallback;
            }
            String content = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            int count = 0;
            for (String part : COMMA_SPLIT.split(content)) {
                part = part.trim();
                int dash = part.indexOf('-');
                if (dash > 0) {
                    int lo = Integer.parseInt(part.substring(0, dash));
                    int hi = Integer.parseInt(part.substring(dash + 1));
                    count += hi - lo + 1;
                } else if (!part.isEmpty()) {
                    count++;
                }
            }
            rv = Math.max(count, 1);
            _cores = rv;
            return rv;
        } catch (Exception e) {
            _cores = fallback;
            return fallback;
        }
    }

    /**
     * <p>Calculate how many (virtual) cores should be actually used by a thread pool.
     *
     * @return 1 on Windows and macOS, or 3/4 of the logical cores on x86
     */
    public static int usableCores() {
        /**
         * <p>On these OSes we want our threads to occupy the CPU as long as possible
         * instead of being put to sleep by the power saving features.
         */
        if (_isWin || _isMac) {
            return 1;
        }

        int dividend = 1;
        int divisor = 1;

        /**
         * <p>Reflect CPU unavailable through hyperthreading.
         * 4 virtual cores = 3 threads
         * 8 virtual cores = 6 threads
         * 12 virtual cores = 9 threads.
         */
        if (_isX86) {
            dividend *= 3;
            divisor *= 4;
        }

        return (getCores() * dividend + divisor / 2) / divisor;
    }

    /**
     * <p>The system's time zone, which is probably different from the
     * JVM time zone, because Router changes the JVM default to GMT.
     * It saves the old default in the context properties where we can get it.
     * Use this to format a time in local time zone with {@code DateFormat.setTimeZone()}.
     *
     * @return non-null
     * @since 0.9.24
     */
    public static TimeZone getSystemTimeZone() {
        return getSystemTimeZone(_ctx);
    }

    /**
     * <p>The system's time zone, which is probably different from the
     * JVM time zone, because Router changes the JVM default to GMT.
     * It saves the old default in the context properties where we can get it.
     * Use this to format a time in local time zone with {@code DateFormat.setTimeZone()}.
     *
     * @param ctx the application context whose properties hold the saved system
     * time zone ID
     * @return the saved system time zone, or the JVM default if none was saved
     * @since 0.9.24
     */
    public static TimeZone getSystemTimeZone(I2PAppContext ctx) {
        String systemTimeZone = ctx.getProperty("i2p.systemTimeZone");
        if (systemTimeZone != null) {
            return TimeZone.getTimeZone(systemTimeZone);
        }
        return TimeZone.getDefault();
    }

    /**
     * <p>Print the Java version and VM this router is running under, for diagnosing a
     * user-reported problem from the console output.
     *
     * @param args ignored, no arguments are parsed
     * @since 0.9.24
     */
    public static void main(String[] args) {
        String jvm = isOpenJDK() ? "(OpenJDK)" : isZeroVM() ? "(Zero JVM)" : isApache() ? "(Apache)" : "";
        if (isJava8()) {
            System.out.println("Java 8 " + jvm);
        } else if (isJava9()) {
            System.out.println("Java 9 " + jvm);
        } else if (isJava10()) {
            System.out.println("Java 10 " + jvm);
        } else if (isJava11()) {
            System.out.println("Java 11 " + jvm);
        }
        for (int i = 12; i <= 25; i++) {
            System.out.println("Java " + i + ' ' + jvm);
        }
        System.out.println("Platform: " + getOS() + (is64Bit() ? " (64Bit)" : " (32Bit)"));
        System.out.println("Cores / Max memory: " + getCores() + " / " + (getMaxMemory() / 1024 / 1024) + "KB");
        System.out.println("");
        System.out.println("System Properties:");
        TreeSet<String> keys = new TreeSet<>(System.getProperties().stringPropertyNames());
        for (String k : keys) {
            String v = System.getProperty(k);
            if (k.equals("line.separator")) {
                if ("\n".equals(v)) {
                    v = "\\n";
                } else if ("\r\n".equals(v)) {
                    v = "\\r\\n";
                }
            } else if (k.contains("user") || k.contains("vendor.url") || k.contains("printer")) {
                continue;
            }
            System.out.println("  " + k + " = " + v);
        }
    }

    /**
     * <p>Retrieve CPU Load of the JVM.
     * <p>
     * The MXBean query is expensive — on JDK 19+ each call reads /proc via
     * Files.lines. So results are cached for {@link #CPU_LOAD_CACHE_MS}.
     * Callers such as the JobQueue pumper and the throttlers only need a
     * coarse periodic sample, so up to 1s of staleness is acceptable.
     *
     * @return the CPU load
     * @since 0.9.57+
     */
    public static int getCPULoad() {
        long now = System.currentTimeMillis();
        if (!cpuLoadCacheStale(_cpuLoadQueried, now)) {
            return _cpuLoad;
        }
        // Allow concurrent refreshers; worst case one extra query per second.
        OperatingSystemMXBean osmxb = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        double raw = osmxb.getProcessCpuLoad();
        int cpuLoad;
        if (raw < 0) {
            cpuLoad = 0;
        } else {
            cpuLoad = (int) (raw * 100);
        }
        _cpuLoad = Math.min(cpuLoad, 100);
        _cpuLoadQueried = now;
        return _cpuLoad;
    }

    /**
     * <p>Whether the cached CPU load sample is old enough to refresh.
     * Never-queried (lastQueried == 0) counts as stale so the first call
     * always queries the MXBean instead of returning the 0 initializer.
     *
     * @param lastQueried the wall-clock ms of the previous query, or 0
     * @param now the current wall-clock ms
     * @return true if the cache should be refreshed
     * @since 0.9.71+
     */
    static boolean cpuLoadCacheStale(long lastQueried, long now) {
        return lastQueried == 0 || now - lastQueried >= CPU_LOAD_CACHE_MS;
    }

    /**
     * <p>Whether the cached system load sample is old enough to refresh.
     * Never-queried (lastQueried == 0) counts as stale so the first call
     * always queries the MXBean instead of returning the 0 initializer.
     * A wall-clock step backwards (NTP correction, manual change) also counts
     * as stale: a plain age comparison would report the sample as fresh until
     * the clock caught up again, pinning a stale value for the length of the
     * step.
     *
     * @param lastQueried the wall-clock ms of the previous query, or 0
     * @param now the current wall-clock ms
     * @return true if the cache should be refreshed
     * @since 0.9.71+
     */
    static boolean sysLoadCacheStale(long lastQueried, long now) {
        return lastQueried == 0 || now < lastQueried || now - lastQueried >= SYSTEM_LOAD_CACHE_MS;
    }

    /**
     * <p>Resolve and cache the "{@code router.cpuLoad}" RateStat handle.
     * The stat is registered once during startup and never replaced, so the
     * handle stays valid for the life of the context. Re-resolves if the
     * context or its StatManager is swapped (as in unit tests).
     *
     * @return the cached stat, or null if it is not registered yet
     * @since 0.9.71+
     */
    private static RateStat getCpuLoadStat() {
        if (_ctx == null) {
            return null;
        }
        StatManager sm = _ctx.statManager();
        if (sm == null) {
            return null;
        }
        if (_cpuLoadStatCtx != sm) {
            _cpuLoadStat = null;
            _cpuLoadStatCtx = sm;
        }
        if (_cpuLoadStat == null) {
            _cpuLoadStat = sm.getRate("router.cpuLoad");
        }
        return _cpuLoadStat;
    }

    /**
     * <p>Retrieve CPU Load Average of the JVM.
     *
     * @return the CPU load avg
     * @since 0.9.57+
     */
    public static int getCPULoadAvg() {
        RateStat rs = getCpuLoadStat();
        if (rs == null) {
            return 0;
        } else {
            int max = 100;
            Rate stat = rs.getRate(RateConstants.ONE_MINUTE);
            long loadAvg;
            long count = (1 + (3 * stat.getCurrentEventCount() + stat.getLastEventCount()));
            if (count > 1) {
                loadAvg = (long) ((getCPULoad() + (3 * stat.getCurrentTotalValue()) + stat.getLastTotalValue()) / count);
            } else {
                loadAvg = getCPULoad();
            }
            int load = Math.toIntExact(loadAvg);
            if (load > max) {
                load = max;
            }
            return load;
        }
    }

    /**
     * <p>60s-smoothed process CPU load expressed in cores, e.g. 2.3 on a 4-core
     * machine means the JVM recently consumed 2.3 cores on average.
     *
     * @return the cores used, from 0.0 to getCores()
     * @since 0.9.70+
     */
    public static double getCPULoadCores() {
        return getCPULoadAvg() * getCores() / 100.0;
    }

    /**
     * <p>Retrieve the system load as a percentage, where 100% equals full system load.
     *
     * <p>
     * The MXBean query is a native /proc read and is cached for
     * {@link #SYSTEM_LOAD_CACHE_MS}, because this sits on the per-request path
     * of both tunnel throttlers while the underlying load average moves on a
     * multi-minute timescale.
     *
     * @return the system load
     * @since 0.9.57+
     */
    public static int getSystemLoad() {
        if (_ctx == null || _ctx.statManager() == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        if (!sysLoadCacheStale(_sysLoadQueried, now)) {
            return _sysLoad;
        }
        int cores = SystemVersion.getCores();
        OperatingSystemMXBean osmxb = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        double systemLoadAvg = (osmxb.getSystemLoadAverage() / cores) * 100;
        int sysLoad = (int) systemLoadAvg;
        if (sysLoad < 0) {
            _sysLoad = 0;
        } else {
            _sysLoad = sysLoad;
        }
        _sysLoadQueried = now;
        return _sysLoad;
    }

    /**
     * <p>Returns the current number of active (live) threads in the JVM.
     * This includes both daemon and non-daemon threads.
     *
     * @return the estimated number of active threads, or 0 if context or stat manager is unavailable
     * @since 0.9.68+
     */
    public static int getActiveThreads() {
        if (_ctx == null || _ctx.statManager() == null) {
            return 0;
        }
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        return threadMXBean.getThreadCount();
    }

    /**
     * <p>Returns one stat's rate for a period.
     *
     * @param sm the stat manager
     * @param name the stat name
     * @param duration the rate period, in ms
     * @return the rate, or null if the stat is unknown
     */
    private static Rate getStatRate(StatManager sm, String name, int duration) {
        RateStat rateStat = sm.getRate(name);
        return rateStat != null ? rateStat.getRate(duration) : null;
    }

    /**
     * <p>Retrieve Tunnel build success as a percentage.
     *
     * @return the tunnel build success
     * @since 0.9.58+
     */
    public static int getTunnelBuildSuccess() {
        double ratio = getTunnelBuildSuccessRatio(I2PAppContext.getGlobalContext().statManager(),
                                                 BUILD_SUCCESS_WINDOW_MS);
        return Double.isNaN(ratio) ? 0 : (int) Math.round(ratio * 100);
    }

    /**
     * <p>The canonical tunnel build success ratio: successes over all settled builds,
     * 0.0 to 1.0, for a stated window.
     * <p>This is the single source of truth. Three implementations existed and none of them
     * agreed: {@code ProfileOrganizer} read {@code getCurrentEventCount()} - the
     * <em>current partial</em> period - while asking for the ten minute rate, so it sampled a
     * fraction of one bucket and threw the history away; the copy here read
     * {@code getLastEventCount()}, the last <em>completed</em> period; and the Tuner used a
     * different set of stats entirely on an hourly window. That value is not cosmetic - it
     * gates profile eviction, selects the ghost cooldown, and feeds
     * {@code ClientPeerSelector} first-hop selection - so a partial-period reading could
     * intermittently drop it under the attack threshold and switch all three to their
     * defensive behaviour on noise.
     * <p>Counts events over the last <em>completed</em> window rather than the current
     * partial one, so the reading does not depend on where in the period it was sampled.
     * Partial-period sampling was what made the old value swing, and swing under the attack
     * threshold, which switches off profile eviction and lengthens ghost cooldowns.
     *
     * @param sm the stat manager, or null
     * @param windowMs the averaging window in milliseconds
     * @return the ratio, or NaN if the stats are absent or the window is empty
     * @since 0.9.71+
     */
    public static double getTunnelBuildSuccessRatio(StatManager sm, int windowMs) {
        if (sm == null) {
            return Double.NaN;
        }
        Rate es = getStatRate(sm, "tunnel.buildExploratorySuccess", windowMs);
        Rate erExp = getStatRate(sm, "tunnel.buildExploratoryReject", windowMs);
        Rate ee = getStatRate(sm, "tunnel.buildExploratoryExpire", windowMs);
        Rate cs = getStatRate(sm, "tunnel.buildClientSuccess", windowMs);
        Rate cr = getStatRate(sm, "tunnel.buildClientReject", windowMs);
        Rate ce = getStatRate(sm, "tunnel.buildClientExpire", windowMs);
        if (es == null || erExp == null || ee == null || cs == null || cr == null || ce == null) {
            return Double.NaN;
        }
        // getLastEventCount(), not getAverageValue(): the average is of the recorded
        // magnitude, and the three stats do not agree on one - success and reject record a
        // round-trip time in ms while expire records a literal 1 - so an average would read
        // 1.0 for expire no matter how many expiries happened. The event count over the last
        // completed window is the quantity the ratio is actually about.
        return buildSuccessRatio(es.getLastEventCount() + cs.getLastEventCount(),
                                 erExp.getLastEventCount() + cr.getLastEventCount(),
                                 ee.getLastEventCount() + ce.getLastEventCount());
    }

    /**
     * <p>Successes over all settled builds. Pure arithmetic, so it is testable without stats.
     *
     * @param success mean successes per period
     * @param reject mean rejections per period
     * @param expire mean expiries per period
     * @return the ratio, or NaN when nothing settled in the window
     * @since 0.9.71+
     */
    public static double buildSuccessRatio(double success, double reject, double expire) {
        double total = success + reject + expire;
        if (total <= 0) {
            return Double.NaN;
        }
        return success / total;
    }

    /**
     * <p>Default window for {@link #getTunnelBuildSuccessRatio}. Ten minutes: long enough that a
     * single bad minute is not mistaken for sustained failure, short enough to react within
     * one LeaseSet refresh cycle.
     *
     * @since 0.9.71+
     */
    public static final int BUILD_SUCCESS_WINDOW_MS = 10 * 60 * 1000;

}
