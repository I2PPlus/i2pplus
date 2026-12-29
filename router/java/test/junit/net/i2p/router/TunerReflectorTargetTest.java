package net.i2p.router;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Pins the Tuner's reflector target table against the classes as they are
 * actually compiled.
 * <p>The tuner reaches streaming and i2ptunnel statics by name, because neither
 * module is on the router's compile classpath. A name bound to the wrong class
 * fails the lookup, the failure is swallowed into a sentinel, and the param
 * tunes nothing while its getter hands back a fallback that reads like a live
 * value — which is how setDecayFactor, setRTOMultiplier and
 * getIOMaxPoolUtilization shipped broken. Every bound name is checked here for
 * existing, statically, on the class it is bound to.
 * <p>Those classes are not on the router test classpath, so they are resolved
 * from the module build output under {@code i2p.build.root} when the current
 * classloader cannot see them. A module that was never built in this
 * environment is reported as skipped rather than failed; a class that is visible
 * and does not declare the name is a hard failure.
 */
public class TunerReflectorTargetTest {

    /**
     * <p>Runs the reflector target table checks; nothing here touches the router.
     */
    public TunerReflectorTargetTest() {
    }

    /** <p>Module build output to fall back to, keyed by package prefix. */
    private static final String[][] MODULE_DIRS = {
        {"net.i2p.client.streaming", "apps/streaming/java/build/obj"},
        {"net.i2p.i2ptunnel", "apps/i2ptunnel/java/build/obj"},
    };

    /** <p>Where the tuner lives in the source tree, below the repository root. */
    private static final String TUNER_SOURCE = "router/java/src/net/i2p/router/Tuner.java";

    /**
     * <p>A reflector call and its first argument - a method name as a literal, or as the
     * named constant one call site passes.
     */
    private static final Pattern REFLECTOR_CALL =
        Pattern.compile("invoke(?:Get|Set)(?:Int|Long|Double|Boolean|String)\\(\\s*([^,)]+)");

    /**
     * <p>Fewer call sites than this means the scan is broken, not the tuner - the
     * difference between a passing check and a vacuous one.
     */
    private static final int MIN_REFLECTOR_SITES = 40;

    /**
     * <p>Every bound name must be a static method on the class it is bound to, with
     * the shape its reflector calls it with: a setter takes one argument and
     * returns nothing, a getter takes nothing and returns something.
     */
    @Test
    public void everyBoundNameIsAStaticOnItsClass() {
        Map<String, String> targets = Tuner.reflectorTargets();
        assertFalse("the target table must not be empty", targets.isEmpty());
        List<String> skipped = new ArrayList<String>();
        Map<String, Class<?>> classes = loadTargets(targets, skipped);
        List<String> problems = new ArrayList<String>();
        for (Map.Entry<String, String> e : targets.entrySet()) {
            Class<?> c = classes.get(e.getValue());
            if (c == null)
                continue;
            Method m = findStatic(c, e.getKey());
            if (m == null) {
                problems.add(e.getKey() + " is not a static of " + e.getValue());
                continue;
            }
            if (e.getKey().startsWith("set") &&
                (m.getParameterCount() != 1 || m.getReturnType() != void.class))
                problems.add(e.getKey() + " on " + e.getValue() +
                             " is not a void one-argument setter");
            if (e.getKey().startsWith("get") &&
                (m.getParameterCount() != 0 || m.getReturnType() == void.class))
                problems.add(e.getKey() + " on " + e.getValue() +
                             " is not a zero-argument getter");
        }
        if (!skipped.isEmpty())
            System.out.println("TunerReflectorTargetTest skipped, module not built: " + skipped);
        if (!problems.isEmpty())
            fail("Tuner reflector targets do not match the compiled classes:" + join(problems) +
                 "\n* Checked: " + (targets.size() - skipped.size()) +
                 " of " + targets.size() + " bound names");
    }

    /**
     * <p>The names that shipped bound to the wrong class, pinned to the classes that
     * really declare them. The socket manager is the class a call site reaches
     * for by instinct, and it is not the one that declares these.
     */
    @Test
    public void theReboundNamesStayOnTheClassesThatDeclareThem() {
        Map<String, String> targets = Tuner.reflectorTargets();
        String impl = "net.i2p.client.streaming.impl.";
        assertEquals(impl + "SimpleBandwidthEstimator", targets.get("setDecayFactor"));
        assertEquals(impl + "ConnectionOptions", targets.get("setRTOMultiplier"));
        assertEquals(impl + "ConnectionOptions", targets.get("getRTOMultiplier"));
        String tcg = "net.i2p.i2ptunnel.TunnelControllerGroup";
        assertEquals(tcg, targets.get("getIOMaxPoolUtilization"));
    }

    /**
     * <p>A name the tuner calls but the table does not bind has no target, so the
     * failure is reported once instead of turning into a silent no-op. This is
     * the one case that logs a WARN from the suite, and it is the point.
     */
    @Test
    public void unboundNameHasNoTarget() {
        assertFalse(Tuner.reflectorTargets().containsKey("setNotBoundAnywhere"));
        assertNull(Tuner.reflectorTargetClass("setNotBoundAnywhere"));
    }

    /**
     * <p>The pool count the per-tunnel handler-thread ceiling divides the budget by
     * must be bound.
     * <p>{@code Tuner.perTunnelThreadCap()} divides the summed handler-thread
     * budget by the number of live server handler pools, and it reads that count
     * through the reflector. Unbound, the lookup returns the sentinel for "no
     * data", the divisor is zero, and the cap becomes the whole budget for every
     * tunnel rather than each one's share - the param tunes, and nothing limits
     * the total.
     * <p>Pinned by name because the general check below can only see a method on
     * the module class this environment can load, and a jar older than the source
     * tree does not declare a method the tree just added.
     */
    @Test
    public void theServerHandlerPoolCountIsBound() {
        Map<String, String> targets = Tuner.reflectorTargets();
        assertEquals("net.i2p.i2ptunnel.TunnelControllerGroup",
                     targets.get("getServerHandlerPoolCount"));
    }

    /**
     * <p>Every target-shaped static of a bound class that the tuner's own constant
     * pool names must be bound.
     * <p>A call site that names a method the table never bound tunes nothing: the
     * lookup reports the miss the same way it reports a module that is not
     * installed, and the getter hands back a sentinel the caller cannot tell off.
     * {@code getServerHandlerPoolCount} shipped that way, so the per-tunnel
     * handler-thread ceiling was computed from a pool count of zero - the whole
     * summed budget for every tunnel instead of its share.
     * <p>The names are read out of the compiled {@code Tuner.class}, not out of
     * the source, so the check needs no source tree and cannot be fooled by a
     * comment. Only statics that look like reflector calls - a getter taking
     * nothing and returning a primitive or a String, a setter taking one argument
     * and returning nothing - are considered, and only on a class the table
     * already binds to. A module class this environment loads from an older jar
     * does not declare a method the source tree just added, so that name is
     * invisible here; {@link #theServerHandlerPoolCountIsBound()} pins such a
     * name directly.
     *
     * @throws IOException if the running build does not carry its own class file
     */
    @Test
    public void everyNamedStaticIsBound() throws IOException {
        Map<String, String> targets = Tuner.reflectorTargets();
        List<String> skipped = new ArrayList<String>();
        Map<String, Class<?>> classes = loadTargets(targets, skipped);
        byte[] tuner = readTunerClass();
        List<String> problems = new ArrayList<String>();
        for (Class<?> c : classes.values()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || !isTargetShape(m))
                    continue;
                String name = m.getName();
                if (targets.containsKey(name) || !namesConstant(tuner, name))
                    continue;
                problems.add(name + " is called by the tuner on " + c.getName() +
                             " but is not bound in the target table");
            }
        }
        if (!skipped.isEmpty())
            System.out.println("TunerReflectorTargetTest partial, module not built: " + skipped);
        if (!problems.isEmpty())
            fail("Tuner calls a static the reflector table does not bind:" + join(problems));
    }

    /**
     * <p>Every name the tuner hands to a reflector must be bound in the target table.
     * <p>The check above can only see a method on a module class this environment can
     * load, so a module that was never built skips its whole class, and a method the
     * source tree just added is missing from an older jar. Both hide the same mistake: a
     * call site with no binding, which tunes nothing while its getter hands back a
     * fallback that reads like a live value. {@code setAckDelayRttDivisor} shipped that
     * way - the parameter was registered, its ladder ran every cycle and reported a
     * value, and neither of its two module calls was ever looked up successfully.
     * <p>The call sites are read out of the source instead, so this check needs no built
     * module and sees a name the moment it is written, including the one site that
     * passes a named constant rather than a literal.
     *
     * @throws IOException if the tuner source cannot be read
     */
    @Test
    public void everyReflectorCallIsBound() throws IOException {
        File src = findTunerSource();
        if (src == null) {
            System.out.println("TunerReflectorTargetTest partial, no Tuner source under " +
                               System.getProperty("user.dir"));
            return;
        }
        String text = new String(Files.readAllBytes(src.toPath()), StandardCharsets.UTF_8);
        Map<String, String> constants = stringConstants(text);
        List<String> problems = new ArrayList<String>();
        int sites = 0;
        Matcher m = REFLECTOR_CALL.matcher(text);
        while (m.find()) {
            String arg = m.group(1).trim();
            String name = literal(arg);
            if (name == null)
                name = constants.get(arg);
            if (name == null) {
                // The reflectors' own declarations take a parameter, not a name
                if (!arg.startsWith("String "))
                    problems.add("reflector argument " + arg + " names no constant here");
                continue;
            }
            sites++;
            if (!Tuner.reflectorTargets().containsKey(name))
                problems.add(name + " is passed to a reflector but is not bound");
        }
        assertTrue("the scan found only " + sites + " reflector call sites in " + src,
                   sites >= MIN_REFLECTOR_SITES);
        if (!problems.isEmpty())
            fail("Tuner calls a reflector name the target table does not bind:" + join(problems));
    }

    /**
     * <p>Whether a method has the shape the tuner reflects: a getter taking nothing
     * and returning a value a reflector can read back (a primitive, or a String),
     * or a setter taking one argument and returning nothing.
     * <p>The return type is what keeps the check honest. A class the table names
     * declares other zero-argument getters - {@code TunnelControllerGroup
     * .getInstance()} is one - and their names sit in the tuner's constant pool
     * for entirely unrelated calls, so matching on the name alone reports a call
     * that is not a reflector call at all.
     *
     * @param m a static method of a class the target table names
     * @return true if a reflector could be calling it
     */
    private static boolean isTargetShape(Method m) {
        Class<?> ret = m.getReturnType();
        return (m.getName().startsWith("get") && m.getParameterCount() == 0 &&
                (ret.isPrimitive() || ret == String.class)) ||
               (m.getName().startsWith("set") && m.getParameterCount() == 1 &&
                ret == void.class);
    }

    /**
     * <p>The bytes of the compiled {@code Tuner}, so its string constants can be read
     * without a source tree.
     *
     * @return the class file bytes
     * @throws IOException if the running build does not carry its own class file
     */
    private static byte[] readTunerClass() throws IOException {
        InputStream in = Tuner.class.getResourceAsStream("Tuner.class");
        if (in == null)
            throw new IOException("Tuner.class not found on the test classpath");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(262144);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0)
                out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    /**
     * <p>Whether the class file holds that exact string as a constant. A constant
     * pool entry is a whole string, so the match has to be bounded on both sides -
     * otherwise a longer name that merely contains it reads as a call.
     *
     * @param bytes the compiled Tuner's class file
     * @param name the method name to look for, ASCII only
     * @return true if the name appears as its own token
     */
    private static boolean namesConstant(byte[] bytes, String name) {
        byte[] needle = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        search:
        for (int i = 0; i + needle.length <= bytes.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (bytes[i + j] != needle[j])
                    continue search;
            }
            int before = i - 1, after = i + needle.length;
            if (before >= 0 && isWordByte(bytes[before]))
                continue;
            if (after < bytes.length && isWordByte(bytes[after]))
                continue;
            return true;
        }
        return false;
    }

    /**
     * <p>Whether a byte continues an identifier - used to bound a constant-pool match.
     *
     * @param b one byte of the class file
     * @return true if the byte is a letter, digit or underscore
     */
    private static boolean isWordByte(byte b) {
        return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') ||
               (b >= '0' && b <= '9') || b == '_' || b == '$';
    }

    /**
     * <p>Loads each bound class once, from the classpath or the module build output.
     *
     * @param targets bound method name to fully-qualified class name, as the
     *                Tuner binds them
     * @param skipped filled in with the bound class names this environment cannot
     *                see, e.g. a module that was never built
     * @return the classes that were found, keyed by their fully-qualified name
     */
    private static Map<String, Class<?>> loadTargets(Map<String, String> targets,
                                                     List<String> skipped) {
        Map<String, Class<?>> loaded = new LinkedHashMap<String, Class<?>>();
        for (String className : new LinkedHashSet<String>(targets.values())) {
            Class<?> c = load(className);
            if (c == null)
                skipped.add(className);
            else
                loaded.put(className, c);
        }
        return loaded;
    }

    /**
     * <p>Finds the class by name, falling back to the module's compiled output so the
     * check is not limited to what the router test classpath happens to carry. The
     * test classloader is the parent, so the module class can link against core.
     *
     * @param className fully-qualified name of the class to resolve
     * @return the class, or null if neither the classpath nor the module build
     *         output under {@code i2p.build.root} carries it
     */
    private static Class<?> load(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            // fall through to the build tree
        }
        String root = System.getProperty("i2p.build.root");
        if (root == null)
            return null;
        for (String[] m : MODULE_DIRS) {
            if (!className.startsWith(m[0]))
                continue;
            File dir = new File(root, m[1]);
            if (!dir.isDirectory())
                return null;
            try {
                ClassLoader parent = TunerReflectorTargetTest.class.getClassLoader();
                URLClassLoader loader = new URLClassLoader(new URL[]{dir.toURI().toURL()}, parent);
                // uninitialized: reading the declarations must not run module statics
                return Class.forName(className, false, loader);
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * <p>The static method of that name declared by the class or any superclass.
     *
     * @param c the class whose declaration chain is searched, up to Object
     * @param name exact method name to match
     * @return the first static method with that name declared by c or a
     *         superclass, or null if none declares one
     */
    private static Method findStatic(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && Modifier.isStatic(m.getModifiers()))
                    return m;
            }
        }
        return null;
    }

    /**
     * <p>Finds the tuner's source file, so the call-site scan can run against a build tree
     * with no module compiled.
     * <p>Walked from the working directory upward because ant starts in a module directory
     * and the suite runs from the repository root; {@code i2p.source.root} overrides both.
     *
     * @return the file, or null if no parent of the working directory holds it
     */
    private static File findTunerSource() {
        String override = System.getProperty("i2p.source.root");
        if (override != null) {
            File pinned = new File(override, TUNER_SOURCE);
            if (pinned.isFile())
                return pinned;
        }
        File dir = new File(System.getProperty("user.dir"));
        for (int up = 0; up <= 4 && dir != null; up++, dir = dir.getParentFile()) {
            File candidate = new File(dir, TUNER_SOURCE);
            if (candidate.isFile())
                return candidate;
        }
        return null;
    }

    /**
     * <p>The name inside a string literal argument.
     *
     * @param arg the first argument of a reflector call, as written
     * @return the name it spells out, or null if the argument is not a literal
     */
    private static String literal(String arg) {
        if (!arg.startsWith("\""))
            return null;
        int end = arg.indexOf('"', 1);
        return end > 0 ? arg.substring(1, end) : null;
    }

    /**
     * <p>The string constants of the source, so a call site that passes a named constant
     * is checked against the name that constant holds.
     *
     * @param text the tuner's source
     * @return constant name to its literal value
     */
    private static Map<String, String> stringConstants(String text) {
        Map<String, String> byName = new LinkedHashMap<String, String>();
        Matcher m = Pattern.compile("String\\s+([A-Z][A-Z0-9_]*)\\s*=\\s*\"([^\"]+)\"")
                             .matcher(text);
        while (m.find())
            byName.put(m.group(1), m.group(2));
        return byName;
    }

    /**
     * <p>One problem per line, in the log's continuation-line form.
     *
     * @param items the findings to render
     * @return the items joined with a leading newline and a star
     */
    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items)
            sb.append("\n* ").append(s);
        return sb.toString();
    }
}
