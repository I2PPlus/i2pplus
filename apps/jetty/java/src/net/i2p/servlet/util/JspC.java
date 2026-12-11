package net.i2p.servlet.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import net.i2p.util.VersionComparator;

/**
 * <p>Build-time wrapper that calls org.apache.jasper.JspC reflectively and
 * then exits, so the build does not depend on the Jasper API at compile time.
 *
 * The build forks a JVM to run this. Running JspC in-process does not
 * terminate on Tomcat 8.5.33 or 9.0.11 and later, where the JSP compilation
 * is threaded and the thread pool workers are not daemon threads.
 * See https://tomcat.apache.org/tomcat-8.5-doc/changelog.html
 *
 * If the system property build.reproducible is "true", the arguments are
 * rewritten to compile the jsps in a fixed order, and to force a single
 * compiler thread where the jasper in use supports -threadCount, so that
 * the generated web.xml is reproducible.
 *
 * Warning - used in build process only, not included in runtime jars, not for external use.
 * Only for use in build scripts, obviously not a public API.
 * See apps/routerconsole/java/build.xml for more information.
 *
 * @since 0.9.37
 */
public class JspC {
    /**
     * <p>Constructor. The build script drives compilation through {@link #main}, reading
     * every option from the system properties and arguments, so an instance
     * carries no state.
     */
    public JspC() {}

    /** <p>First Tomcat 8.x version to support multiple threads and the -threadCount arg. */
    private static final String THREADS_VERSION_8 = "8.5.33";
    /** <p>First Tomcat 9.x version to support multiple threads and the -threadCount arg. */
    private static final String THREADS_VERSION_9 = "9.0.11";
    /** <p>True to try to make the generated web.xml byte-for-byte reproducible. */
    private static final boolean REPRODUCIBLE = Boolean.parseBoolean(System.getProperty("build.reproducible"));
    /** <p>True to get the Tomcat version out of the jasper jar's manifest instead of ours. */
    private static final boolean SYSTEM_TOMCAT = Boolean.parseBoolean(System.getProperty("with-libtomcat8-java")) ||
                                                 Boolean.parseBoolean(System.getProperty("with-libtomcat9-java"));
    /** <p>Path to the Jasper jar, used when the system's own Tomcat is in play. */
    private static final String JASPER_JAR = System.getProperty("jasper.jar");

    /**
     * <p>Runs Tomcat JspC with the given arguments, rewriting them
     * when build.reproducible is set.
     *
     * @param args arguments forwarded to org.apache.jasper.JspC, after {@link #fixupArgs}
     * @throws IllegalArgumentException if -webapp is repeated, has no value, or does
     *                                  not name an existing directory; fixupArgs() runs outside the try below
     */
    public static void main(String[] args) {
       if (REPRODUCIBLE)
           args = fixupArgs(args);
       try {
           String cls = "org.apache.jasper.JspC";
           Class<?> c = Class.forName(cls, true, ClassLoader.getSystemClassLoader());
           Method main = c.getMethod("main", String[].class);
           main.invoke(null, (Object) args);
           System.exit(0);
       } catch (Exception e) {
           e.printStackTrace();
           System.exit(1);
       }
    }

    /**
     * <p>Only call this if we want reproducible builds.
     *
     * Convert "-webapp dir/" arguments in the args to
     * a sorted list of files, for reproducible builds.
     *
     * @param args the command line arguments to rewrite
     * @return args unchanged if there is no -webapp argument, otherwise the
     *         rewritten list using -uriroot, one thread, and the sorted JSP
     *         file paths
     */
    private static String[] fixupArgs(String[] args) {
        List<String> largs = new ArrayList<>(32);

        // change the webapp arg to uriroot, save the location
        String sdir = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("-webapp")) {
                i++;
                if (i >= args.length)
                    throw new IllegalArgumentException("no value for -webapp");
                if (sdir != null)
                    throw new IllegalArgumentException("multiple -webapp args");
                sdir = args[i];
                largs.add("-uriroot");
                largs.add(sdir);
            } else {
                largs.add(a);
            }
        }
        if (sdir == null)
            return args;
        File dir = new File(sdir);
        if (!dir.exists())
            throw new IllegalArgumentException("webapp dir does not exist: " + sdir);
        if (!dir.isDirectory())
            throw new IllegalArgumentException("not a directory: " + sdir);

        // If JspC supports the -threadCount argument, add it to force one thread.
        boolean supportsThreads = false;
        if (SYSTEM_TOMCAT) {
            if (JASPER_JAR != null) {
                // The JASPER_JAR property is a symlink to /usr/share/java/tomcat8-jasper.jar,
                // pull the version out of its manifest.
                Attributes atts = attributes(JASPER_JAR);
                if (atts != null) {
                    String ver = atts.getValue("Implementation-Version");
                    if (ver != null) {
                        if (ver.startsWith("8.")) {
                            supportsThreads = VersionComparator.comp(ver, THREADS_VERSION_8) >= 0;
                        } else {
                            supportsThreads = VersionComparator.comp(ver, THREADS_VERSION_9) >= 0;
                        }
                        System.out.println("Found JspC version: " + ver + ", supports threads? " + supportsThreads);
                    }
                }
            }
        } else {
            // We bundle 8.5.34+
            supportsThreads = true;
        }
        if (supportsThreads) {
            largs.add("-threadCount");
            largs.add("1");
        }

        // add all the files as individual args, recursing so subdirectory
        // JSPs (e.g. help/*.jsp) keep their package and url-pattern
        List<File> files = new ArrayList<File>();
        collectJspFiles(dir, files);
        if (files.isEmpty())
            throw new IllegalArgumentException("no jsp files in webapp dir: " + sdir);
        for (File f : files) {
            // relative path from the webapp root, so jasper derives the
            // subpackage (net.i2p.router.web.jsp.help.*) as with -webapp
            largs.add(dir.toURI().relativize(f.toURI()).getPath());
        }
        System.out.println("JspC arguments for reproducible build: " + largs);
        String[] rv = new String[largs.size()];
        rv = largs.toArray(rv);
        return rv;
    }

    /**
     * <p>Recursively collect the *.jsp files under dir, sorted.
     *
     * @param dir the directory to scan
     * @param files the list the sorted .jsp files are added to
     */
    private static void collectJspFiles(File dir, List<File> files) {
        File[] listed = dir.listFiles();
        if (listed == null)
            return;
        Arrays.sort(listed);
        for (File f : listed) {
            if (f.isDirectory()) {
                collectJspFiles(f, files);
            } else if (f.getName().endsWith(".jsp")) {
                files.add(f);
            }
        }
    }

    /**
     * <p>Jar manifest attributes
     * @param f the jar file path whose META-INF/MANIFEST.MF is read
     * @return null if not found
     */
    private static Attributes attributes(String f) {
        InputStream in = null;
        try {
            in = (new URL("jar:file:" + f + "!/META-INF/MANIFEST.MF")).openStream();
            Manifest man = new Manifest(in);
            return man.getMainAttributes();
        } catch (IOException ioe) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException e) { /* ignored */ }
        }
    }
}
