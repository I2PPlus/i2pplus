package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import freenet.support.CPUInformation.AMDCPUInfo;
import freenet.support.CPUInformation.CPUID;
import freenet.support.CPUInformation.CPUInfo;
import freenet.support.CPUInformation.IntelCPUInfo;
import freenet.support.CPUInformation.UnknownCPUException;
import freenet.support.CPUInformation.VIACPUInfo;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URL;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import javax.crypto.KeyAgreement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import net.i2p.I2PAppContext;
import net.i2p.crypto.CryptoConstants;
import net.i2p.crypto.eddsa.EdDSAEngine;
import net.i2p.crypto.eddsa.EdDSAPrivateKey;
import net.i2p.crypto.eddsa.EdDSAPublicKey;
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveSpec;
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable;
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec;
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec;
import net.i2p.data.DataHelper;

/**
 * <p>BigInteger that takes advantage of the jbigi library for the modPow operation,
 * which accounts for a massive segment of the processing cost of asymmetric crypto.
 * <p>
 * The jbigi library itself is basically just a JNI wrapper around the
 * GMP library - a collection of insanely efficient routines for dealing with
 * big numbers.</p>
 * <p>
 * There are three environmental properties for configuring this component: <ul>
 * <li><b>jbigi.enable</b>: whether to use the native library (defaults to "true")</li>
 * <li><b>jbigi.impl</b>: select which resource to use as the native implementation</li>
 * <li><b>jbigi.ref</b>: the file specified in this parameter may contain a resource
 * name to override jbigi.impl (defaults to "jbigi.cfg")</li>
 * </ul>
 * <p>If jbigi.enable is set to false, this class won't even attempt to use the
 * native library, but if it is set to true (or is not specified), it will first
 * check the platform specific library path for the "jbigi" library, as defined by
 * {@link Runtime#loadLibrary} - e.g. C:\windows\jbigi.dll or /lib/libjbigi.so, as
 * well as the CLASSPATH for a resource named 'jbigi'.  If that fails, it reviews
 * the jbigi.impl environment property - if that is set, it checks all of the
 * components in the CLASSPATH for the file specified and attempts to load it as
 * the native library.  If jbigi.impl is not set, it uses the jcpuid library
 * described below.  If there is still no matching resource, or if that resource
 * is not a valid OS/architecture specific library, the NativeBigInteger will
 * revert to using the pure java implementation.</p>
 * <p>When attempting to load the native implementation as a resource from the CLASSPATH,
 * the NativeBigInteger will make use of the jcpuid component which runs some assembly
 * code to determine the current CPU implementation, such as "pentium4" or "zen3".
 * We then use that, combined with the OS, to build an optimized resource name - e.g.
 * "net/i2p/util/libjbigi-freebsd-pentium4_64.so" or "net/i2p/util/jbigi-windows-zen3_64.dll".
 * If that resource exists, we use it.  If it doesn't (or the jcpuid component fails),
 * we try a generic native implementation using "none" for the CPU e.g.
 * "net/i2p/util/jbigi-windows-none_64.dll".</p>
 * <p>Running this class by itself does a basic unit test and benchmarks the
 * NativeBigInteger.modPow vs. the BigInteger.modPow by running a 2Kbit op 100
 * times.  At the end of each test, if the native implementation is loaded this will
 * output something like:</p>
 * <pre>
 * native run time:        6090ms (60ms each)
 * java run time:          68067ms (673ms each)
 * native = 8.947066860593239% of pure java time
 * </pre>
 * <p>If the native implementation is not loaded, it will start by saying:</p>
 * <pre>WARN: Native BigInteger library jbigi not loaded - using pure java</pre>
 * <p>Then go on to run the test, finally outputting:</p>
 * <pre>java run time:  64653ms (640ms each)
 * However, we couldn't load the native library, so this doesn't test much</pre>
 */
public class NativeBigInteger extends BigInteger {
    /** <p>Did we load the native lib correctly? */
    private static boolean _nativeOk;

    /** <p>Is native lib loaded and at least version 3? */
    private static boolean _nativeOk3;

    /** <p>Is native lib loaded and at least version 3, and GMP at least version 5? */
    private static boolean _nativeCTOk;

    /** <p>Version of the loaded jbigi library. */
    private static int _jbigiVersion;
    /** <p>Version of the GMP library in use. */
    private static String _libGMPVersion = "unknown";
    /** <p>How the native library load went. */
    private static String _loadStatus = "uninitialized";
    /** <p>CPU model the jbigi was chosen for. */
    private static String _cpuModel = "uninitialized";
    /** <p>Resource the jbigi library was extracted from. */
    private static String _extractedResource;

    /**
     * <p>Do we want to dump some basic success/failure info to stderr during
     * initialization?  this would otherwise use the Log component, but this makes
     * it easier for other systems to reuse this class
     * <p>
     * Well, we really want to use Log so if you are one of those "other systems"
     * then comment out the I2PAppContext usage below.
     * <p>
     * Set to false if not in router context, so scripts using TrustedUpdate.
     */
    private static boolean _doLog = System.getProperty("jbigi.dontLog") == null
            && I2PAppContext.getCurrentContext() != null
            && I2PAppContext.getCurrentContext().isRouterContext();

    /**
     * <p>The following libraries are be available in jbigi.jar in all I2P versions
     * originally installed as release 0.6.1.10 or later (released 2006-01-16),
     * for linux, freebsd, osx, and windows, EXCEPT:
     * - athlon64 not available for freebsd
     * - osx also does not have all of them.
     */
    private static final String JBIGI_OPTIMIZATION_ATHLON64 = "athlon64";

    /** <p>jbigi build optimized for the Pentium 4. */
    private static final String JBIGI_OPTIMIZATION_PENTIUM4 = "pentium4";

    /**
     * <p>The 7 optimizations below here are since 0.8.7.
     *
     * @since 0.8.7
     */
    private static final String JBIGI_OPTIMIZATION_ATOM = "atom";

    /** <p>jbigi build optimized for Core 2. */
    private static final String JBIGI_OPTIMIZATION_CORE2 = "core2";
    /** <p>jbigi build optimized for Core i. */
    private static final String JBIGI_OPTIMIZATION_COREI = "corei";
    /** <p>jbigi build optimized for Intel Atom Nano. */
    private static final String JBIGI_OPTIMIZATION_NANO = "nano";

    /**
     * <p>The optimization levels defined here are since 0.9.26.
     *
     * @since 0.9.26
     */
    private static final String JBIGI_OPTIMIZATION_COREI_SBR = "coreisbr";

    /** <p>jbigi build for Core i with Haswell instructions. */
    private static final String JBIGI_OPTIMIZATION_COREI_HWL = "coreihwl";
    /** <p>jbigi build for Core i with Broadwell instructions. */
    private static final String JBIGI_OPTIMIZATION_COREI_BWL = "coreibwl";
    /** <p>jbigi build optimized for AMD K10. */
    private static final String JBIGI_OPTIMIZATION_K10 = "k10";
    /** <p>jbigi build optimized for AMD Bulldozer. */
    private static final String JBIGI_OPTIMIZATION_BULLDOZER = "bulldozer";
    /** <p>jbigi build optimized for AMD Piledriver. */
    private static final String JBIGI_OPTIMIZATION_PILEDRIVER = "piledriver";
    /** <p>jbigi build optimized for AMD Steamroller. */
    private static final String JBIGI_OPTIMIZATION_STEAMROLLER = "steamroller";
    /** <p>jbigi build optimized for AMD Excavator. */
    private static final String JBIGI_OPTIMIZATION_EXCAVATOR = "excavator";
    /** <p>jbigi build optimized for AMD Bobcat. */
    private static final String JBIGI_OPTIMIZATION_BOBCAT = "bobcat";
    /** <p>jbigi build optimized for AMD Jaguar. */
    private static final String JBIGI_OPTIMIZATION_JAGUAR = "jaguar";

    /**
     * <p>Jbigi optimization name for Skylake CPUs.
     *
     * @since 0.9.41
     */
    private static final String JBIGI_OPTIMIZATION_SKYLAKE = "skylake";

    /**
     * <p>Jbigi optimization name for Zen CPUs.
     *
     * @since 0.9.48
     */
    private static final String JBIGI_OPTIMIZATION_ZEN = "zen";

    /**
     * <p>Jbigi optimization name for Zen 2 CPUs.
     *
     * @since 0.9.48
     */
    private static final String JBIGI_OPTIMIZATION_ZEN2 = "zen2";

    /**
     * <p>Jbigi optimization name for Zen 3 CPUs.
     *
     * @since 0.9.69+
     */
    private static final String JBIGI_OPTIMIZATION_ZEN3 = "zen3";

    /**
     * <p>ARM, 64-bit only.
     *
     * @since 0.9.26
     */
    private static final String JBIGI_OPTIMIZATION_ARM_ARMV8 = "armv8";

    /**
     * <p>None, no optimizations. The default fallback for x86.
     *
     * @since 0.9.26
     */
    private static final String JBIGI_OPTIMIZATION_X86 = "none";

    /**
     * <p>CPU architecture compatibility lists, in order of preference.
     * <p>
     * The list is organized by the chronological evolution of architectures.
     * Totally unrelated architectures have separate lists. Sequences of
     * architectures that aren't backwards compatible (performance wise) for
     * some reasons have also been separated out.
     * <p>
     * Really this could be represented by a DAG, but the benefits don't
     * outweigh the implementation time.
     */

    // none -> {"none"), since 0.9.30
    private static final String[] JBIGI_COMPAT_LIST_NONE = {JBIGI_OPTIMIZATION_X86};

    /** <p>Compatible builds for ARM ARMv8. */
    private static final String[] JBIGI_COMPAT_LIST_ARM_ARMV8 = {JBIGI_OPTIMIZATION_ARM_ARMV8};
    /** <p>Compatible builds for VIA processors. */
    private static final String[] JBIGI_COMPAT_LIST_VIA = {
        JBIGI_OPTIMIZATION_NANO,
        JBIGI_OPTIMIZATION_X86
    };
    /** <p>Compatible builds for AMD Athlon and Opteron. */
    private static final String[] JBIGI_COMPAT_LIST_AMD_ATHLON = {
        JBIGI_OPTIMIZATION_K10,
        JBIGI_OPTIMIZATION_ATHLON64,
        JBIGI_OPTIMIZATION_X86
    };
    /** <p>Compatible builds for AMD APUs. */
    private static final String[] JBIGI_COMPAT_LIST_AMD_APU = {
        JBIGI_OPTIMIZATION_JAGUAR, JBIGI_OPTIMIZATION_BOBCAT, JBIGI_OPTIMIZATION_ATHLON64
    };

    /** <p>The main AMD product line. */
    private static final String[] JBIGI_COMPAT_LIST_AMD_MAIN = {
        JBIGI_OPTIMIZATION_ZEN3, JBIGI_OPTIMIZATION_ZEN2, JBIGI_OPTIMIZATION_ZEN,
        JBIGI_OPTIMIZATION_EXCAVATOR, JBIGI_OPTIMIZATION_STEAMROLLER, JBIGI_OPTIMIZATION_PILEDRIVER,
        JBIGI_OPTIMIZATION_BULLDOZER, JBIGI_OPTIMIZATION_ATHLON64, JBIGI_OPTIMIZATION_X86
    };

    /** <p>Compatible builds for Intel Atom. */
    private static final String[] JBIGI_COMPAT_LIST_INTEL_ATOM = {
        JBIGI_OPTIMIZATION_ATOM, JBIGI_OPTIMIZATION_X86, JBIGI_OPTIMIZATION_PENTIUM4
    };
    /** <p>Compatible builds for Intel Pentium. */
    private static final String[] JBIGI_COMPAT_LIST_INTEL_PENTIUM = {
        JBIGI_OPTIMIZATION_PENTIUM4, JBIGI_OPTIMIZATION_X86
    };
    /** <p>Compatible builds for Intel Core. */
    private static final String[] JBIGI_COMPAT_LIST_INTEL_CORE = {
        JBIGI_OPTIMIZATION_SKYLAKE,
        JBIGI_OPTIMIZATION_COREI_BWL,
        JBIGI_OPTIMIZATION_COREI_HWL,
        JBIGI_OPTIMIZATION_COREI_SBR,
        JBIGI_OPTIMIZATION_COREI,
        JBIGI_OPTIMIZATION_CORE2,
        JBIGI_OPTIMIZATION_X86
    };

    /**
     * <p>The mapping between CPU architecture and its compatibility list.
     */
    private static final HashMap<String, String[]> JBIGI_COMPAT_MAP;

    static {
        JBIGI_COMPAT_MAP = new HashMap<>();
        // none -> {"none"), since 0.9.30
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_X86, JBIGI_COMPAT_LIST_NONE);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ARM_ARMV8, JBIGI_COMPAT_LIST_ARM_ARMV8);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_NANO, JBIGI_COMPAT_LIST_VIA);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ATHLON64, JBIGI_COMPAT_LIST_AMD_ATHLON);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_K10, JBIGI_COMPAT_LIST_AMD_ATHLON);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_BOBCAT, JBIGI_COMPAT_LIST_AMD_APU);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_JAGUAR, JBIGI_COMPAT_LIST_AMD_APU);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_BULLDOZER, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_PILEDRIVER, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_STEAMROLLER, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_EXCAVATOR, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ZEN, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ZEN2, JBIGI_COMPAT_LIST_AMD_MAIN);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ZEN3, JBIGI_COMPAT_LIST_AMD_MAIN);

        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_ATOM, JBIGI_COMPAT_LIST_INTEL_ATOM);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_PENTIUM4, JBIGI_COMPAT_LIST_INTEL_PENTIUM);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_CORE2, JBIGI_COMPAT_LIST_INTEL_CORE);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_COREI, JBIGI_COMPAT_LIST_INTEL_CORE);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_COREI_SBR, JBIGI_COMPAT_LIST_INTEL_CORE);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_COREI_HWL, JBIGI_COMPAT_LIST_INTEL_CORE);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_COREI_BWL, JBIGI_COMPAT_LIST_INTEL_CORE);
        JBIGI_COMPAT_MAP.put(JBIGI_OPTIMIZATION_SKYLAKE, JBIGI_COMPAT_LIST_INTEL_CORE);
    }

    /**
     * <p>Operating systems.
     * True when running on Windows.
     */
    private static final boolean _isWin = SystemVersion.isWindows();

    /** <p>Whether we are running on OS/2. */
    private static final boolean _isOS2 = System.getProperty("os.name").startsWith("OS/2");
    /** <p>Whether we are running on macOS. */
    private static final boolean _isMac = SystemVersion.isMac();
    /** <p>True on the KFreeBSD kernel. */
    private static final boolean _isKFreebsd =
            System.getProperty("os.name").toLowerCase(Locale.US).contains("kfreebsd");
    /** <p>True on the FreeBSD kernel. */
    private static final boolean _isFreebsd = (!_isKFreebsd)
            && System.getProperty("os.name").toLowerCase(Locale.US).contains("freebsd");
    /** <p>True on the NetBSD kernel. */
    private static final boolean _isNetbsd =
            System.getProperty("os.name").toLowerCase(Locale.US).contains("netbsd");
    /** <p>True on the OpenBSD kernel. */
    private static final boolean _isOpenbsd =
            System.getProperty("os.name").toLowerCase(Locale.US).contains("openbsd");
    /** <p>True on the SunOS kernel. */
    private static final boolean _isSunos =
            System.getProperty("os.name").toLowerCase(Locale.US).contains("sunos");
    /** <p>Whether we are running on Android. */
    private static final boolean _isAndroid = SystemVersion.isAndroid();

    /**
     * <p>Whether the JVM is 64-bit.
     * See also: <a href="http://stackoverflow.com/questions/807263/how-do-i-detect-which-kind-of-jre-is-installed-32bit-vs-64bit">detecting the JRE bitness</a>
     */
    private static final boolean _is64 = SystemVersion.is64Bit();

    /** <p>Whether the CPU is x86. */
    private static final boolean _isX86 = SystemVersion.isX86();

    /** <p>Whether the CPU is ARM. */
    private static final boolean _isArm = SystemVersion.isARM();

    /**
     * <p>_isOS2 ? "" : "lib");
     * File name prefix for the native library.
     */
    private static final String _libPrefix = (_isWin || _isOS2 ? "" : "lib");
    /**
     * <p>_isOS2 ? ".dll" : _isMac ? ".jnilib" : ".so");
     * File name suffix for the native library.
     */
    private static final String _libSuffix = (_isWin || _isOS2 ? ".dll" : _isMac ? ".jnilib" : ".so");

    /** <p>The CPU type the jbigi was chosen for. */
    private static final String sCPUType; // The CPU Type to optimize for (one of the above strings)

    /**
     * <p>Microarchitecture name for display, or null if unknown. Kept separate from
     * {@link #sCPUType} because that names the jbigi build to load, which stops
     * at zen3 and so cannot name a Zen 4 or Zen 5 part.
     */
    private static String _cpuFamily;

    static {
        sCPUType = resolveCPUType();
        loadNative();
    }

    /**
     * <p>Tries to resolve the best type of CPU that we have an optimized jbigi-dll/so for.
     *
     * @return A string containing the CPU-type or null if CPU type is unknown
     */
    private static String resolveCPUType() {
        if (_isX86) {
            try {
                CPUInfo c = CPUID.getInfo();
                try {
                    _cpuModel = c.getCPUModelString();
                } catch (UnknownCPUException e) { /* ignored */ }
                if (c instanceof VIACPUInfo) {
                    VIACPUInfo viacpu = (VIACPUInfo) c;
                    if (viacpu.IsNanoCompatible()) return JBIGI_OPTIMIZATION_NANO;
                    return JBIGI_OPTIMIZATION_X86;
                } else if (c instanceof AMDCPUInfo) {
                    AMDCPUInfo amdcpu = (AMDCPUInfo) c;
                    _cpuFamily = amdFamily(amdcpu);
                    if (amdcpu.IsZen3Compatible()) return JBIGI_OPTIMIZATION_ZEN3;
                    if (amdcpu.IsZen2Compatible()) return JBIGI_OPTIMIZATION_ZEN2;
                    if (amdcpu.IsZenCompatible()) return JBIGI_OPTIMIZATION_ZEN;
                    if (amdcpu.IsExcavatorCompatible()) return JBIGI_OPTIMIZATION_EXCAVATOR;
                    if (amdcpu.IsSteamrollerCompatible()) return JBIGI_OPTIMIZATION_STEAMROLLER;
                    if (amdcpu.IsPiledriverCompatible()) return JBIGI_OPTIMIZATION_PILEDRIVER;
                    if (amdcpu.IsBulldozerCompatible()) return JBIGI_OPTIMIZATION_BULLDOZER;
                    if (amdcpu.IsJaguarCompatible()) return JBIGI_OPTIMIZATION_JAGUAR;
                    if (amdcpu.IsBobcatCompatible()) return JBIGI_OPTIMIZATION_BOBCAT;
                    if (amdcpu.IsK10Compatible()) return JBIGI_OPTIMIZATION_K10;
                    if (amdcpu.IsAthlon64Compatible()) return JBIGI_OPTIMIZATION_ATHLON64;
                } else if (c instanceof IntelCPUInfo) {
                    IntelCPUInfo intelcpu = (IntelCPUInfo) c;
                    if (intelcpu.IsSkylakeCompatible()) return JBIGI_OPTIMIZATION_SKYLAKE;
                    if (intelcpu.IsBroadwellCompatible()) return JBIGI_OPTIMIZATION_COREI_BWL;
                    if (intelcpu.IsHaswellCompatible()) return JBIGI_OPTIMIZATION_COREI_HWL;
                    if (intelcpu.IsSandyCompatible()) return JBIGI_OPTIMIZATION_COREI_SBR;
                    if (intelcpu.IsCoreiCompatible()) return JBIGI_OPTIMIZATION_COREI;
                    if (intelcpu.IsCore2Compatible()) return JBIGI_OPTIMIZATION_CORE2;
                    // The isAtomCompatible check should be done before the Pentium4
                    // check since they are compatible, but Atom performs better with
                    // the JBIGI_OPTIMIZATION_ATOM compability list.
                    if (intelcpu.IsAtomCompatible()) return JBIGI_OPTIMIZATION_ATOM;
                    if (intelcpu.IsPentium4Compatible()) return JBIGI_OPTIMIZATION_PENTIUM4;
                }
            } catch (UnknownCPUException e) { /* ignored */ }
            // always try "none" if we don't know the x86 type,
            // in case of CPUID fail or not finding compatibility above
            return JBIGI_OPTIMIZATION_X86;
        } else if (_isArm) {
            // 64-bit ARM only
            if (_is64) return JBIGI_OPTIMIZATION_ARM_ARMV8;
            return null;
        }

        return null;
    }

    /**
     * <p>Calculate (base ^ exponent) % modulus.
     *
     * @param base
     *             big endian twos complement representation of the base (but it must be positive)
     *
     * @param exponent
     *                 big endian twos complement representation of the exponent
     *
     * @param modulus
     *                big endian twos complement representation of the modulus
     *
     * @return big endian twos complement representation of (base ^ exponent) % modulus
     * @throws ArithmeticException if modulus &lt;= 0 (since libjbigi version 3)
     */
    private static native byte[] nativeModPow(byte[] base, byte[] exponent, byte[] modulus);

    /**
     * <p>Calculate (base ^ exponent) % modulus.
     * Constant Time.
     *
     * @param base
     *             big endian twos complement representation of the base (but it must be positive)
     *
     * @param exponent
     *                 big endian twos complement representation of the exponent
     *
     * @param modulus
     *                big endian twos complement representation of the modulus
     *
     * @return big endian twos complement representation of (base ^ exponent) % modulus
     * @throws ArithmeticException if modulus &lt;= 0
     * @since 0.9.26 and libjbigi version 3
     */
    private static native byte[] nativeModPowCT(byte[] base, byte[] exponent, byte[] modulus);

    /**
     * <p>Compute the modular inverse of base modulo d.
     *
     * @param base big endian twos complement representation of the number to invert
     * @param d big endian twos complement representation of the modulus
     * @return big endian twos complement representation of the inverse
     * @throws ArithmeticException if the modulus is not positive or the inverse does not exist
     * @since 0.9.26 and libjbigi version 3
     */
    private static native byte[] nativeModInverse(byte[] base, byte[] d);

    /**
     * <p>The jbigi version, only available since jbigi version 3.
     *
     * @return the version number reported by the loaded native library
     * @since 0.9.26
     */
    private static native int nativeJbigiVersion();

    /**
     * <p>The libmp major version, only available since jbigi version 3.
     *
     * @return the major version number of the libmp the native library links against
     * @since 0.9.26
     */
    private static native int nativeGMPMajorVersion();

    /**
     * <p>The libmp minor version, only available since jbigi version 3.
     *
     * @return the minor version number of the libmp the native library links against
     * @since 0.9.26
     */
    private static native int nativeGMPMinorVersion();

    /**
     * <p>The libmp patch version, only available since jbigi version 3.
     *
     * @return the patch version number of the libmp the native library links against
     * @since 0.9.26
     */
    private static native int nativeGMPPatchVersion();

    /**
     * <p>The jbigi version, fetched from the native library.
     *
     * @return 0 if no jbigi available, 2 if version not supported
     * @since 0.9.26
     */
    private static int fetchJbigiVersion() {
        if (!_nativeOk) return 0;
        try {
            return nativeJbigiVersion();
        } catch (Throwable t) {
            return 2;
        }
    }

    /**
     * <p>Store the jbigi and libgmp versions. Call after loading.
     * Sets _jbigiVersion, _nativeOk3, and _libGMPVersion.
     *
     * @since 0.9.26
     */
    private static void setVersions() {
        _jbigiVersion = fetchJbigiVersion();
        _nativeOk3 = _jbigiVersion > 2;
        if (_nativeOk3) {
            try {
                int maj = nativeGMPMajorVersion();
                int min = nativeGMPMinorVersion();
                int pat = nativeGMPPatchVersion();
                _libGMPVersion = maj + "." + min + "." + pat;
                _nativeCTOk = maj >= 5;
            } catch (Throwable t) {
                warn("jbigi version " + _jbigiVersion + " but GMP version not available???", t);
            }
        }
        // Make the silent fallback visible - callers of modPowCT() cannot
        // detect it, so surface it once at load time instead.
        if (!_nativeCTOk)
            warn("jbigi constant-time modPowCT unavailable (jbigi version " + _jbigiVersion +
                 ", GMP " + _libGMPVersion + "), modPowCT() falls back to variable-time modPow()");
        // Don't overwrite _loadStatus
        // warn("jbigi version: " + _jbigiVersion + "; GMP version: " + _libGMPVersion);
    }

    /**
     * <p>The jbigi version, fetched from the native library.
     *
     * @return 0 if no jbigi available, 2 if version info not supported
     * @since 0.9.26
     */
    public static int getJbigiVersion() {
        return _jbigiVersion;
    }

    /**
     * <p>The libgmp version string.
     *
     * @return "unknown" if no jbigi available or if version not supported
     * @since 0.9.26
     */
    public static String getLibGMPVersion() {
        return _libGMPVersion;
    }

    /** <p>Cached ba. */
    private volatile byte[] cachedBa;

    /**
     * <p>BigInteger from the given big-endian representation.
     *
     * @param val big-endian two's-complement representation
     */
    public NativeBigInteger(byte[] val) {
        super(val);
    }

    /**
     * <p>BigInteger from the given signum and magnitude.
     *
     * @param signum signum of the representation
     * @param magnitude big-endian binary representation
     */
    public NativeBigInteger(int signum, byte[] magnitude) {
        super(signum, magnitude);
    }

    /**
     * <p>Probable prime of given bit length.
     *
     * @param bitlen the bit length of the candidate prime to generate
     * @param certainty the Miller-Rabin rounds to run, so the probability of
     *                  compositeness is at most 2^-certainty
     * @param rnd the source of the candidate bits and the Miller-Rabin witnesses
     */
    public NativeBigInteger(int bitlen, int certainty, Random rnd) {
        super(bitlen, certainty, rnd);
    }

    /**
     * <p>Random non-negative BigInteger.
     *
     * @param numbits the minimum bit length of the value to generate
     * @param rnd the source of the random bits
     */
    public NativeBigInteger(int numbits, Random rnd) {
        super(numbits, rnd);
    }

    /**
     * <p>Decimal string representation.
     *
     * @param val the decimal digits, optionally signed, to parse
     */
    public NativeBigInteger(String val) {
        super(val);
    }

    /**
     * <p>String representation in the specified radix.
     *
     * @param val the digits to parse, optionally signed
     * @param radix the base the digits are written in, from 2 to 36
     */
    public NativeBigInteger(String val, int radix) {
        super(val, radix);
    }

    /**
     * <p>Copy constructor from a BigInteger. Warning, not very efficient.
     *
     * @param val the value to copy, whose magnitude is read as a big-endian
     *            two's complement byte array
     */
    public NativeBigInteger(BigInteger val) {
        // Now, why doesn't sun provide a constructor
        // like this one in BigInteger?
        this(val.toByteArray());
    }

    /**
     * <p>Compute base^exponent mod m using the native library.
     *
     * @param exponent must be positive
     * @param m must be positive
     * @throws ArithmeticException if m &lt;= 0 or exponent &lt;=0
     */
    @Override
    public BigInteger modPow(BigInteger exponent, BigInteger m) {
        // Where negative or zero values aren't legal in modPow() anyway, avoid native,
        // as the Java code will throw an exception rather than silently fail or crash the JVM
        // Negative values supported as of version 3
        if (_nativeOk3 || (_nativeOk && signum() >= 0 && exponent.signum() >= 0 && m.signum() > 0))
            return new NativeBigInteger(nativeModPow(toByteArray(), exponent.toByteArray(), m.toByteArray()));
        else return super.modPow(exponent, m);
    }

    /**
     * <p>Compute base^exponent mod m in constant time using the native library.
     *
     * @param exponent must be positive
     * @param m must be positive and odd
     * @return this value raised to the exponent modulo m, falling back to the
     *         variable-time computation when constant-time native code is unavailable
     * @throws ArithmeticException if m &lt;= 0 or m is even or exponent &lt;=0
     * @since 0.9.26 and libjbigi version 3 and GMP version 5
     */
    public BigInteger modPowCT(BigInteger exponent, BigInteger m) {
        if (_nativeCTOk)
            return new NativeBigInteger(nativeModPowCT(toByteArray(), exponent.toByteArray(), m.toByteArray()));
        else return modPow(exponent, m);
    }

    /**
     * <p>Compute the modular inverse of this value modulo m using the native library.
     *
     * @throws ArithmeticException if not coprime with m, or m &lt;= 0
     * @since 0.9.26 and libjbigi version 3
     */
    @Override
    public BigInteger modInverse(BigInteger m) {
        // Safeguard: ensure m > 0 to match Java behavior and avoid native crashes
        if (m.signum() <= 0) {
            return super.modInverse(m);
        }
        // WARNING: If this and m are not coprime, GMP may cause a JVM crash (SIGFPE).
        // Java BigInteger throws ArithmeticException. We cannot efficiently check coprimality here.
        if (_nativeOk3) {
            try {
                return new NativeBigInteger(nativeModInverse(toByteArray(), m.toByteArray()));
            } catch (Throwable t) {
                // Fallback to Java if native fails
                warn("Native modInverse failed, falling back to Java", t);
                return super.modInverse(m);
            }
        } else {
            return super.modInverse(m);
        }
    }

    /** <p>Cached byte array representation, filled in on first call. */
    @Override
    public byte[] toByteArray() {
        // Since we are immutable, safe to never update cached ba after initial generation
        if (cachedBa == null) {
            cachedBa = super.toByteArray();
        }
        return cachedBa;
    }

    /**
     * <p>Whether native methods will be used by this class.
     *
     * @return True iff native methods will be used by this class
     */
    public static boolean isNative() {
        return _nativeOk;
    }

    /**
     * <p>Human-readable status of the native library load.
     *
     * @return A string suitable for display to the user
     */
    public static String loadStatus() {
        return _loadStatus;
    }

    /**
     * <p>The name of the library loaded, if known.
     * Null if unknown or not loaded.
     * Currently non-null only if extracted from jbigi.jar.
     *
     * @return the loaded resource name
     * @since 0.9.17
     */
    public static String getLoadedResourceName() {
        return _extractedResource;
    }

    /**
     * <p>Detected CPU type for jbigi optimization.
     *
     * @return the detected architecture, or "unrecognized" if it could not be probed
     */
    public static String cpuType() {
        if (sCPUType != null) return sCPUType;
        return "unrecognized";
    }

    /**
     * <p>Processor family for the console info page, named the way a reader would
     * expect rather than the way the jbigi library is named. The optimization
     * name is imprecise at the top of the AMD range on purpose - zen3 is the
     * newest tuned build, so a Zen 4 or Zen 5 part resolves to it - and "none"
     * only says that no tuned build matched, which is not a processor to print.
     *
     * @return the family name, or null if the processor could not be classified
     * @since 0.9.72+
     */
    public static String cpuFamily() {
        if (_cpuFamily != null) return _cpuFamily;
        return familyFor(sCPUType);
    }

    /**
     * <p>Microarchitecture name for an AMD CPU, reported at the newest generation
     * its compatibility flags support. The jbigi build stops at zen3, so the
     * library name cannot tell a Zen 3 part from a Zen 4 or Zen 5 one - naming
     * the library here would hide which chip the machine actually has.
     *
     * @param cpu the probed CPU, may be null
     * @return the generation name, or null if it is not a Zen CPU
     * @since 0.9.72+
     */
    public static String amdFamily(AMDCPUInfo cpu) {
        if (cpu == null) return null;
        if (cpu.IsZen5Compatible()) return "Zen5";
        if (cpu.IsZen4Compatible()) return "Zen4";
        if (cpu.IsZen3Compatible()) return "Zen3";
        if (cpu.IsZen2Compatible()) return "Zen2";
        if (cpu.IsZenCompatible()) return "Zen";
        return null;
    }

    /**
     * <p>Display name for a jbigi optimization name, or null when the name carries
     * no information about the processor - "none" only says that no tuned build
     * matched. AMD is named from the CPU flags instead, by {@link #amdFamily}.
     * Package visible for testing.
     *
     * @param type the optimization name, or null
     * @return the family name, or null if there is nothing useful to show
     * @since 0.9.72+
     */
    static String familyFor(String type) {
        if (type == null || JBIGI_OPTIMIZATION_X86.equals(type)) {
            return null;
        }
        return type;
    }

    /**
     * <p>CPU model string from {@link CPUID}.
     *
     * @return the model name reported by the CPU, or null if it could not be read
     */
    public static String cpuModel() {
        return _cpuModel;
    }

    /**
     * <p>Benchmark the jbigi native modPow, modPowCT and modInverse against the
     * JDK's {@link BigInteger} equivalents, 5000 runs of each on 2Kbit numbers, and
     * check that both paths agree before timing anything. EdDSA and X25519 are timed
     * alongside as the operations jbigi does not touch, so the output shows what the
     * library is and is not worth. This is what {@code ant testJbigi} runs.
     *
     * @param args {@code -n} to run only the native path, and to fail if the native
     *             library is not loaded
     */
    public static void main(String[] args) {
        _doLog = true;
        boolean nativeOnly = args.length > 0 && args[0].equals("-n");
        int errors = 0;

        if (nativeOnly && !_nativeOk) {
            System.err.println("ERROR: Native library requested but not loaded.");
            System.exit(1);
        }

        System.out.println();
        if (_nativeOk) {
            System.out.println(" • Native: " + (_extractedResource != null ? _extractedResource : "libjbigi")
                    + " (JBIGI v" + _jbigiVersion + ", GMP " + _libGMPVersion + ")");
        } else {
            System.out.println(" • Native: NOT LOADED (using pure Java)");
        }
        System.out.println("------------------------------------------------------------");
        System.out.println();

        // ElGamal — the only BigInteger operations I2P+ that use native GMP
        System.out.println(" • ElGamal (ElG) — 2048-bit exp, 1060-bit inverse");
        System.out.println();

        if (!runModPowTest(5000, 1, nativeOnly, "modPow", "base^exp mod m (2048-bit)")) errors++;
        if (_nativeOk3) {
            System.out.println();
            if (!runModPowTest(5000, 2, nativeOnly, "modPowCT", "constant-time base^exp mod m (2048-bit)")) errors++;
            System.out.println();
            if (!runModPowTest(5000, 3, nativeOnly, "modInverse", "a^-1 mod m (1060-bit)")) errors++;
        }

        System.out.println();
        System.out.println("------------------------------------------------------------");
        System.out.println();
        System.out.println(" • EdDSA (Ed25519) — curve arithmetic, no BigInteger.modPow");
        System.out.println("   - jbigi has no effect here (uses radix-2^25.5 limbs)");
        System.out.println();
        runEdDSATest(5000);

        System.out.println();
        System.out.println("------------------------------------------------------------");
        System.out.println();
        System.out.println(" • ECIES (X25519) — JDK native KeyAgreement (JEP 324)");
        System.out.println("   - Montgomery ladder, jbigi has no effect");
        System.out.println();
        runX25519Test(10000);

        System.out.println();
        System.out.println("------------------------------------------------------------");
        if (errors > 0) {
            System.err.println("FAIL: " + errors + " correctness error(s)");
            System.exit(1);
        }
    }

    /**
     * @param mode 1: modPow; 2: modPowCT; 3: modInverse
     * @return true if native and java results match (or native not loaded)
     */
    @SuppressWarnings("PMD.UselessPureMethodCall")
    private static boolean runModPowTest(int numRuns, int mode, boolean nativeOnly, String opName, String opDesc) {
        SecureRandom rand = RandomSource.getInstance();

        final NativeBigInteger g = CryptoConstants.elgg;
        final NativeBigInteger p = CryptoConstants.elgp;
        final int numBits = (mode == 3) ? 1060 : 2048;

        // JIT warmup — both native and Java paths
        for (int i = 0; i < 1000; i++) {
            BigInteger bi;
            do {
                bi = new BigInteger(numBits, rand);
            } while (bi.signum() == 0);
            NativeBigInteger k = new NativeBigInteger(1, bi.toByteArray());
            if (_nativeOk) {
                if (mode == 1) g.modPow(k, p);
                else if (mode == 2) g.modPowCT(bi, p);
                else k.modInverse(p);
            }
            if (mode == 1) g.modPow(bi, p);
            else if (mode == 2) g.modPow(bi, p);
            else bi.modInverse(p);
        }

        long totalTime = 0;
        long javaTime = 0;
        int runsProcessed = 0;
        BigInteger myValue = null;
        BigInteger jval;
        boolean success = true;

        for (runsProcessed = 0; runsProcessed < numRuns; runsProcessed++) {
            BigInteger bi;
            do {
                bi = new BigInteger(numBits, rand);
            } while (bi.signum() == 0);
            NativeBigInteger k = new NativeBigInteger(1, bi.toByteArray());

            long beforeModPow = System.nanoTime();
            if (_nativeOk) {
                if (mode == 1) myValue = g.modPow(k, p);
                else if (mode == 2) myValue = g.modPowCT(bi, p);
                else myValue = k.modInverse(p);
            }
            long afterModPow = System.nanoTime();
            totalTime += (afterModPow - beforeModPow);

            if (!nativeOnly) {
                if (mode != 3) jval = g.modPow(bi, p);
                else jval = bi.modInverse(p);
                long afterJavaModPow = System.nanoTime();
                javaTime += (afterJavaModPow - afterModPow);
                if (_nativeOk && !myValue.equals(jval)) {
                    System.err.println("ERROR: native != java result at run " + runsProcessed);
                    success = false;
                    break;
                }
            }
        }

        double dtotal = totalTime / 1000000d;
        double djava = javaTime / 1000000d;
        double eachNative = dtotal / numRuns;
        double eachJava = djava / numRuns;

        System.out.println("    " + opName + " (" + opDesc + "), " + numRuns + " iterations:");
        if (_nativeOk) {
            System.out.println(String.format("      Native: %8.1f ms  (%.3f ms/op)", dtotal, eachNative));
            if (!nativeOnly) {
                System.out.println(String.format("      Java:   %8.1f ms  (%.3f ms/op)", djava, eachJava));
                if (dtotal < djava) {
                    double ratio = djava / dtotal;
                    if (ratio > 1.1) System.out.println(String.format("      Result: Native is %.1fx faster", ratio));
                    else if (ratio > 1.02) System.out.println("      Result: Native is marginally faster");
                    else System.out.println("      Result: Equivalent performance");
                } else {
                    double ratio = dtotal / djava;
                    if (ratio > 1.1) System.out.println(String.format("      Result: Native is %.1fx slower", ratio));
                    else if (ratio > 1.02) System.out.println("      Result: Native is marginally slower");
                    else System.out.println("      Result: Equivalent performance");
                }
            }
        } else {
            System.out.println(String.format("      Java:   %8.1f ms  (%.3f ms/op)", djava, eachJava));
        }
        return success;
    }

    /**
     * <p>Time Ed25519 sign plus verify {@code numRuns} times.
     * <p>Timed as a control: the curve arithmetic is EdDSA's own radix-2^25.5 limb
     * code, not {@code BigInteger.modPow}, so jbigi cannot speed it up and the figure
     * shows what the library is not worth.
     *
     * @param numRuns sign-and-verify iterations to time
     */
    private static void runEdDSATest(int numRuns) {
        try {
            EdDSANamedCurveSpec spec = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519);
            byte[] seed = new byte[32];
            new SecureRandom().nextBytes(seed);
            EdDSAPrivateKey privKey =
                    new EdDSAPrivateKey(new EdDSAPrivateKeySpec(seed, spec));
            EdDSAPublicKey pubKey =
                    new EdDSAPublicKey(new EdDSAPublicKeySpec(privKey.getA(), spec));

            byte[] message = new byte[256];
            new SecureRandom().nextBytes(message);

            // Warmup
            for (int i = 0; i < 500; i++) {
                EdDSAEngine s = new EdDSAEngine();
                s.initSign(privKey);
                s.update(message);
                byte[] sig = s.sign();
                EdDSAEngine v = new EdDSAEngine();
                v.initVerify(pubKey);
                v.update(message);
                v.verify(sig);
            }

            // Benchmark sign
            long signTime = 0;
            byte[] lastSig = null;
            for (int i = 0; i < numRuns; i++) {
                EdDSAEngine eng = new EdDSAEngine();
                eng.initSign(privKey);
                eng.update(message);
                long before = System.nanoTime();
                lastSig = eng.sign();
                signTime += System.nanoTime() - before;
            }

            // Benchmark verify
            long verifyTime = 0;
            for (int i = 0; i < numRuns; i++) {
                EdDSAEngine eng = new EdDSAEngine();
                eng.initVerify(pubKey);
                eng.update(message);
                long before = System.nanoTime();
                eng.verify(lastSig);
                verifyTime += System.nanoTime() - before;
            }

            double dSign = signTime / 1000000d;
            double dVerify = verifyTime / 1000000d;
            double dTotal = dSign + dVerify;

            System.out.println(String.format("    sign (%d iterations):", numRuns));
            System.out.println(String.format("      Result: %8.1f ms  (%.3f ms/op)", dSign, dSign / numRuns));
            System.out.println(String.format("    verify (%d iterations):", numRuns));
            System.out.println(String.format("      Result: %8.1f ms  (%.3f ms/op)", dVerify, dVerify / numRuns));
            System.out.println(String.format("    sign + verify: %.1f ms  (%.3f ms/sv)", dTotal, dTotal / numRuns));
        } catch (Exception e) {
            System.out.println("    EdDSA benchmark failed: " + e.getMessage());
        }
    }

    /**
     * <p>Time an X25519 key agreement {@code numRuns} times.
     * <p>A second control, run through the JDK's own provider (JEP 324, Java 11+):
     * the Montgomery ladder never calls {@code BigInteger.modPow}, so jbigi has no
     * effect on it either.
     *
     * @param numRuns key-agreement iterations to time
     */
    private static void runX25519Test(int numRuns) {
        try {
            // X25519 requires Java 11+ (JEP 324)
            KeyPairGenerator kg = KeyPairGenerator.getInstance("X25519");
            KeyPair alice = kg.generateKeyPair();
            KeyPair bob = kg.generateKeyPair();

            // Warmup
            for (int i = 0; i < 500; i++) {
                KeyAgreement ka = KeyAgreement.getInstance("X25519");
                ka.init(alice.getPrivate());
                ka.doPhase(bob.getPublic(), true);
                ka.generateSecret();
            }

            // Benchmark
            long totalTime = 0;
            byte[] lastSecret = null;
            for (int i = 0; i < numRuns; i++) {
                KeyAgreement ka = KeyAgreement.getInstance("X25519");
                ka.init(alice.getPrivate());
                ka.doPhase(bob.getPublic(), true);
                long before = System.nanoTime();
                lastSecret = ka.generateSecret();
                totalTime += System.nanoTime() - before;
            }

            double dtotal = totalTime / 1000000d;
            System.out.println(String.format("key agreement (%d iterations):", numRuns));
            System.out.println(String.format("  Result: %8.1f ms  (%.4f ms/op)", dtotal, dtotal / numRuns));
            System.out.println(String.format("  Shared secret: %d bytes", lastSecret.length));
        } catch (NoSuchAlgorithmException e) {
            System.out.println("X25519 not available (requires Java 11+): " + e.getMessage());
        } catch (Exception e) {
            System.out.println("X25519 benchmark failed: " + e.getMessage());
        }
    }


    /**
     * <p>Do whatever we can to load up the native library backing this BigInteger's native methods.
     * If it can find a custom built jbigi.dll / libjbigi.so, it'll use that.  Otherwise
     * it'll try to look in the classpath for the correct library (see loadFromResource).
     * If the user specifies -Djbigi.enable=false it'll skip all of this.</p>
     * <pre>
     * Load order (using linux naming with cpu type "xxx")
     * - filesystem libjbigi.so
     * - jbigi.jar libjbigi-linux-xxx_64.so
     * - jbigi.jar libjbigi-linux-yyy_64.so 0 or more other alternates
     * - jbigi.jar libjbigi-linux-none_64.so
     * </pre>
     * Only 64-bit native libraries are shipped.
     */
    private static final void loadNative() {
        try {
            String wantedProp = System.getProperty("jbigi.enable", "true");
            boolean wantNative = Boolean.parseBoolean(wantedProp);
            if (wantNative) {
                debug("trying loadGeneric");
                boolean loaded = loadGeneric("jbigi");
                if (loaded) {
                    _nativeOk = true;
                    String s = I2PAppContext.getGlobalContext().getProperty("jbigi.loadedResource");
                    if (s != null) info("Locally optimized library " + s + " loaded from file");
                    else info("Locally optimized native BigInteger library loaded from file");
                } else {
                    List<String> toTry = getResourceList();
                    debug("loadResource list to try is: " + toTry);
                    for (String s : toTry) {
                        debug("Trying to load resource " + s);
                        if (loadFromResource(s)) {
                            _nativeOk = true;
                            _extractedResource = s;
                            info("Native BigInteger library " + s + " loaded from resource");
                            break;
                        }
                    }
                }
            }
            if (!_nativeOk) {
                warn("Native BigInteger library jbigi not loaded - using pure Java - "
                        + "poor performance may result - see http://i2p-projekt.i2p/jbigi for help");
            } else {
                setVersions();
            }
        } catch (Exception e) {
            warn("Native BigInteger library jbigi not loaded, using pure java", e);
        }
    }

    /**
     * <p>Log a native math debug message.
     *
     * @param s the message to log
     * @since 0.8.7
     */
    private static void debug(String s) {
        I2PAppContext.getGlobalContext()
                .logManager()
                .getLog(NativeBigInteger.class)
                .debug(s);
    }

    /**
     * <p>Logs an informational message about the library load.
     *
     * @param s the message to log
     */
    private static void info(String s) {
        if (_doLog) System.err.println(s);
        I2PAppContext.getGlobalContext()
                .logManager()
                .getLog(NativeBigInteger.class)
                .info(s);
        _loadStatus = s;
    }

    /**
     * <p>Logs a warning about the library load.
     *
     * @param s the message to log
     */
    private static void warn(String s) {
        warn(s, null);
    }

    /**
     * <p>Log a native math warning.
     *
     * @param s the message to log
     * @param t the cause to print and record, or null
     * @since 0.8.7
     */
    private static void warn(String s, Throwable t) {
        if (_doLog) {
            System.err.println(s);
            if (t != null) t.printStackTrace();
        }
        I2PAppContext.getGlobalContext()
                .logManager()
                .getLog(NativeBigInteger.class)
                .warn(s, t);
        if (t != null) _loadStatus = s + ' ' + t;
        else _loadStatus = s;
    }

    /**
     * <p>Log a native math error.
     *
     * @param s the message to log
     * @since 0.9.26
     */
    private static void error(String s) {
        error(s, null);
    }

    /**
     * <p>Log a native math error with its cause.
     *
     * @param s the message to log
     * @param t the cause to print and record, or null
     * @since 0.9.26
     */
    private static void error(String s, Throwable t) {
        if (_doLog) {
            System.err.println(s);
            if (t != null) t.printStackTrace();
        }
        I2PAppContext.getGlobalContext()
                .logManager()
                .getLog(NativeBigInteger.class)
                .error(s, t);
        if (t != null) _loadStatus = s + ' ' + t;
        else _loadStatus = s;
    }

    /**
     * <p>Try loading it from an explicitly build jbigi.dll / libjbigi.so first, before
     * looking into a jbigi.jar for any other libraries.</p>
     *
     * @param name the library name to load, null means do nothing
     * @return true if it was loaded successfully, else false
     */
    private static final boolean loadGeneric(String name) {
        try {
            if (name == null) return false;
            System.loadLibrary(name);
            return true;
        } catch (UnsatisfiedLinkError ule) {
            if (_isAndroid) {
                // Unfortunately,
                // this is not interesting on Android, it says "file not found"
                // on link errors too.
                warn("jbigi loadLibrary() fail", ule);
            }
            return false;
        }
    }

    /**
     * <p>Check all of the jars in the classpath for the file specified by the
     * environmental property "jbigi.impl" and load it as the native library
     * implementation.  For instance, a windows user on a p4 would define
     * -Djbigi.impl=win-686 if there is a jbigi.jar in the classpath containing the
     * files "win-686", "win-athlon", "freebsd-p4", "linux-p3", where each
     * of those files contain the correct binary file for a native library, a
     * windows DLL or a *nix .so.  </p>
     * <p>This is a pretty ugly hack, using the general technique illustrated by the
     * onion FEC libraries.  It works by pulling the resource, writing out the
     * byte stream to a temporary file, loading the native library from that file.
     * We then attempt to copy the file from the temporary dir to the base install dir,
     * so we don't have to do this next time - but we don't complain if it fails,
     * so we transparently support read-only base dirs.
     * </p>
     *
     * @param resourceName the resource to load, named by the "jbigi.impl"
     *                     property, null means do nothing
     * @return true if it was loaded successfully, else false
     */
    private static final boolean loadFromResource(String resourceName) {
        if (resourceName == null) return false;
        URL resource = ClassLoader.getSystemResource(resourceName);
        if (resource == null) {
            info("Resource name [" + resourceName + "] was not found");
            return false;
        }

        File outFile = null;
        String filename = _libPrefix + "jbigi" + _libSuffix;
        try (InputStream libStream = resource.openStream()) {
            outFile = File.createTempFile(
                    "jbigi", _libSuffix, I2PAppContext.getGlobalContext().getTempDir());
            outFile.deleteOnExit();
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                DataHelper.copy(libStream, fos);
            }
            NativeLoader.load(outFile);
            info("Loaded library: " + resource);
        } catch (UnsatisfiedLinkError ule) {
            warn("Failed to load the resource " + resourceName + " - not a valid library for this platform");
            if (outFile != null) outFile.delete();
            return false;
        } catch (IOException ioe) {
            warn("Problem writing out the temporary native library data: " + ioe);
            if (outFile != null) outFile.delete();
            return false;
        }
        // copy to install dir, ignore failure
        File newFile = new File(I2PAppContext.getGlobalContext().getBaseDir(), filename);
        FileUtil.copy(outFile, newFile, false, true);
        return true;
    }

    /**
     * <p>Generate a list of resources to search for, in-order.
     * See {@link #loadNative()} comments for more info.
     *
     * @return non-null
     * @since 0.8.7
     */
    private static List<String> getResourceList() {
        if (_isAndroid) return Collections.emptyList();
        List<String> rv = new ArrayList<>(20);
        String primary = getMiddleName2(true);
        // primary may be null
        String[] compatList = JBIGI_COMPAT_MAP.get(primary);

        if (primary != null && compatList == null) {
            error("A bug relating to how jbigi is loaded for \"" + primary + "\" has been spotted");
        }

        if (primary != null && compatList != null) {
            // Add all architectural parents of this arch to the resource list
            // Skip architectures that are newer than our target
            int i = 0;
            for (; i < compatList.length; ++i) {
                if (compatList[i].equals(primary)) {
                    break;
                }
            }
            for (; i < compatList.length; ++i) {
                String middle = getMiddleName1();
                rv.add(_libPrefix + middle + compatList[i] + "_64" + _libSuffix);
            }

            if (rv.isEmpty()) {
                error("Couldn't find the arch \"" + primary + "\" in its compatibility map \"" + primary + ": "
                        + Arrays.toString(compatList) + "\"");
            }
        }

        return rv;
    }

    /**
     * <p>The middle part of the native library name, based on the CPU type.
     *
     * @param optimized true to use the detected CPU type, false for the generic "none" library
     * @return may be null if optimized is true
     */
    private static final String getMiddleName2(boolean optimized) {
        String sAppend;
        if (optimized) {
            if (sCPUType == null) return null;
            sAppend = sCPUType;
        } else {
            sAppend = "none";
        }
        return sAppend;
    }

    /**
     * <p>The middle part of the native library name, for a non-optimized library.
     *
     * @return may be null if optimized is true; returns jbigi-xxx-none if optimize is false
     */
    private static final String getMiddleName1() {
        if (_isWin) return "jbigi-windows-";
        if (_isKFreebsd) return "jbigi-kfreebsd-";
        if (_isFreebsd) return "jbigi-freebsd-";
        if (_isNetbsd) return "jbigi-netbsd-";
        if (_isOpenbsd) return "jbigi-openbsd-";
        if (_isMac) return "jbigi-osx-";
        if (_isOS2) return "jbigi-os2-";
        if (_isSunos) return "jbigi-solaris-";
        return "jbigi-linux-";
    }
}
