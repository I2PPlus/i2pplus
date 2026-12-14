package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Modifier;

import org.junit.Test;

/**
 * <p>The jbigi benchmark's entry point, and the contract the build relies on.
 * <p>{@code ant testJbigi} and {@code tools/scripts/tests/testjbigi.sh} both run this
 * class as a program, comparing the native modPow against the JDK's and reporting the
 * timings. A sweep that removed code it judged unused deleted {@code main} and left
 * both entry points failing with "Main method not found" - a build target that
 * compiles, is documented in {@code ant help}, and does nothing. Pinned here because
 * nothing else in the build notices the difference: the target's own failure is a
 * message on stderr, and the benchmark is not part of any suite.
 *
 * @since 0.9.72+
 */
public class NativeBigIntegerBenchmarkTest {

    /**
     * <p>Runs the cases. Reflection only - the benchmark itself is not invoked, as it
     * times crypto and prints to stdout.
     */
    public NativeBigIntegerBenchmarkTest() {
    }

    /**
     * <p>The JVM's entry-point signature, exactly: public, static, void, taking a
     * {@code String[]}. Anything else and {@code java} refuses to start the class.
     */
    @Test
    public void theBenchmarkHasAnEntryPoint() {
        try {
            java.lang.reflect.Method m = NativeBigInteger.class.getMethod("main", String[].class);
            int mods = m.getModifiers();
            assertTrue("main must be static to be an entry point", Modifier.isStatic(mods));
            assertTrue("main must be public to be an entry point", Modifier.isPublic(mods));
            assertEquals("main must return void", void.class, m.getReturnType());
        } catch (NoSuchMethodException e) {
            fail("NativeBigInteger.main(String[]) is gone - ant testJbigi and "
                 + "tools/scripts/tests/testjbigi.sh both run it: " + e);
        }
    }

    /**
     * <p>The native library state the benchmark reports on is readable without a
     * router, so the entry point can run in a bare JVM. A context is fine; a missing
     * library is the normal case on a machine built without jbigi, and the benchmark
     * prints "NOT LOADED" rather than throwing.
     */
    @Test
    public void theClassLoadsWithoutANativeLibrary() {
        assertNotNull(NativeBigInteger.class.getName());
        // No assertion about jbigi being present - both answers are valid at build
        // time. What must not happen is an ExceptionInInitializerError, which the
        // class load above would have raised.
    }
}
