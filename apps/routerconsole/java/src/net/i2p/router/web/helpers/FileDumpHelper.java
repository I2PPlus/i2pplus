package net.i2p.router.web.helpers;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import net.i2p.crypto.SHA256Generator;
import net.i2p.data.DataHelper;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.PluginStarter;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.FileUtil;

/**
 * <p>Dump info on jars and wars.
 *
 * @since 0.8.13
 */
public class FileDumpHelper extends HelperBase {
    /**
     * <p>Constructor. The console builds this helper per page render and the jar
     * scanning below reads its arguments from the request, so a bare instance
     * is all that is needed.
     */
    public FileDumpHelper() {}

    /** <p>Matches the revision dash in a dump line. */
    private static final Pattern DUMP_DASH = Pattern.compile("-.*? ");

    /** <p>Base URL for linking a dumped file to our source tree. */
    private static final String LINK = "http://git.skank.i2p/i2pplus/I2P.Plus/src/commit/";
    /** <p>Base URL for linking a dumped file to the upstream source tree. */
    private static final String UPSTREAMLINK = "https://github.com/i2p/i2p.i2p/tree/";

    /**
     * <p>Build the HTML table summarising the jars in this distribution.
     *
     * @return the file summary
     */
    public String getFileSummary() {
        StringBuilder buf = new StringBuilder(16*1024);
        buf.append("<table id=jarfiles>\n<thead>\n<tr><th>File</th><th>Size</th><th>Date</th><th>SHA 256</th><th>Revision</th>")
           .append("<th>JDK</th><th>Built</th><th>By</th><th>Mods</th></tr>\n</thead>\n");

        // jars added in wrapper.config
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        if (loader instanceof URLClassLoader) {
            // through Java 8, not available in Java 9
            URLClassLoader urlClassLoader = (URLClassLoader) loader;
            URL[] urls = urlClassLoader.getURLs();
            List<File> flist = new ArrayList<>();
            for (int i = 0; i < urls.length; i++) {
                String p = urls[i].toString();
                if (p.startsWith("file:") && p.endsWith(".jar")) {
                    p = p.substring(5);
                    if (!(p.startsWith(_context.getBaseDir().getAbsolutePath()) ||
                          p.startsWith(_context.getConfigDir().getAbsolutePath()))) {
                        flist.add(new File(p));
                    }
                }
            }
            Collections.sort(flist);
            for (File f : flist) {dumpFile(buf, f, true);}
        }

        // our jars
        File dir = _context.getLibDir();
        buf.append("<tr><th class=\"subheading routerfiles\" colspan=9><b>Router Jar Files:</b> <code>");
        buf.append(dir.getAbsolutePath());
        buf.append("</code></th></tr>\n");
        dumpDir(buf, dir, ".jar", true);

        // our wars
        dir = new File(_context.getBaseDir(), "webapps");
        buf.append("<tr><th class=\"subheading routerfiles\" colspan=9><b>Router War Files:</b> <code>");
        buf.append(dir.getAbsolutePath());
        buf.append("</code></th></tr>\n");
        dumpDir(buf, dir, ".war", true);

        // plugins
        File pluginDir = new File(_context.getConfigDir(), PluginStarter.PLUGIN_DIR);
        buf.append("<tr><th class=\"subheading pluginfiles\" colspan=9><b>I2P Plugins:</b> <code>");
        buf.append(pluginDir.getAbsolutePath());
        buf.append("</code></th></tr>");
        File[] files = pluginDir.listFiles();
        if (files != null) {
            Arrays.sort(files);
            for (int i = 0; i < files.length; i++) {
                dir = new File(files[i], "lib");
                buf.append("<tr><th class=\"subheading pluginfiles\" colspan=9><b>Plugin File Location:</b> <code>");
                buf.append(dir.getAbsolutePath());
                buf.append("</code></th></tr>");
                dumpDir(buf, dir, ".jar", false);
                dir = new File(files[i], "console/webapps");
                dumpDir(buf, dir, ".war", false);
            }
        }

        buf.append("</table>");
        return buf.toString();
    }

    /**
     * <p>Lists the files of a directory into the dump.
     *
     * @param buf where the listing is written
     * @param dir the directory to list
     * @param suffix only files ending like this are listed
     * @param linkrev true to link each file to its source
     */
    private static void dumpDir(StringBuilder buf, File dir, String suffix, boolean linkrev) {
        File[] files = dir.listFiles(new FileSuffixFilter(suffix));
        if (files == null) {return;}
        Arrays.sort(files);
        for (int i = 0; i < files.length; i++) {dumpFile(buf, files[i], linkrev);}
    }

    /**
     * <p>Writes one file's size, date and hash into the dump.
     *
     * @param buf where the entry is written
     * @param f the file to describe
     * @param linkrev true to link the file to its source
     */
    private static void dumpFile(StringBuilder buf, File f, boolean linkrev) {
        buf.append("<tr><td><b title=\"").append(f.getAbsolutePath()).append("\">").append(f.getName()).append("</b></td>")
           .append("<td>").append(f.length()).append("</td><td title=\"UTC\">");
        long mod = f.lastModified();
        if (mod > 0) {buf.append((new Date(mod)).toString().replace(" GMT", ""));}
        else {buf.append("<span class=warn style=color:red>Not found</span>");}
        buf.append("</td><td>");
        if (mod > 0 && !FileUtil.verifyZip(f)) {buf.append("<span class=warn style=color:red>CORRUPT</span><br>");}
        byte[] hash = sha256(f);
        if (hash != null) {
            byte[] hh = new byte[16];
            System.arraycopy(hash, 0, hh, 0, 16);
            buf.append("<span class=sha256><code>");
            String p1 = DataHelper.toHexString(hh);
            for (int i = p1.length(); i < 32; i++) {buf.append('0');}
            buf.append(p1).append("</code><br>");
            System.arraycopy(hash, 16, hh, 0, 16);
            buf.append("<code>").append(DataHelper.toHexString(hh)).append("</code></span>");
        }
        Attributes att = attributes(f);
        if (att == null) {att = new Attributes();}
        buf.append("<td>");
        String iv = getAtt(att, "Implementation-Version");
        if (iv != null) {buf.append("<b>").append(iv).append("</b>");}
        String s = getAtt(att, "Base-Revision");
        String builder = getAtt(att, "Built-By");
        if (s != null && s.length() >= 8) {
            if (iv != null) {buf.append("<br>");}
            if (linkrev) {
                buf.append("<a target=_blank rel=\"noreferrer\" href=\"");
                if ("zzz".equals(builder)) {buf.append(UPSTREAMLINK);}
                else {buf.append(LINK);}
            buf.append(s).append("\">");
            }
            buf.append("<span class=revision><code>").append(s.substring(0, 8)).append("</code></span>");
            if (linkrev) {buf.append("</a>");}
        }
        buf.append("</td><td>");
        s = getAtt(att, "Created-By");
        if (s != null) {
            buf.append(DUMP_DASH.matcher(s).replaceAll("")
                        .replace("Amazon.com Inc.", "Amazon")
                        .replace("Apache Maven", "Maven")
                        .replace("(Oracle Corporation)", "(Oracle)")
                        .replace("(Private Build)", "(OpenJDK)")
                        .replace("(Sun Microsystems Inc.)", "(Sun)")
                        .replace("(", " ("));
        }
        buf.append("</td><td title=\"UTC\">");
        s = getAtt(att, "Build-Date");
        if (s != null) {buf.append(s.replace(" UTC", ""));}
        buf.append("</td><td>");
        s = getAtt(att, "Built-By");
        if (s != null) {buf.append(s);}
        buf.append("</td><td>");
        s = getAtt(att, "Workspace-Changes");
        if (s != null && !s.isEmpty()) {
            // Encase each mod in a span so we can single click select individual mods
            buf.append("<span class=warn style=color:red><span class=\"unsignedmod\">")
               .append(s.replace(",", "</span></span><hr><span class=warn style=color:red><span class=unsignedmod>"))
               .append("</span></span>");
        }
        buf.append("</td></tr>\n");
    }

    /**
     * <p>Hashes a file for the dump.
     *
     * @param f the file to hash
     * @return the hash, null if the file cannot be read
     */
    private static byte[] sha256(File f) {
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            MessageDigest md = SHA256Generator.getDigestInstance();
            byte[] b = new byte[4096];
            int cnt = 0;
            while ((cnt = in.read(b)) >= 0) {md.update(b, 0, cnt);}
            return md.digest();
        } catch (IOException ioe) {return null;}
        finally {
            if (in != null) {
                try {in.close();}
                catch (IOException e) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Read the manifest attributes from the given jar file.
     *
     * @param f the jar whose META-INF/MANIFEST.MF main attributes to read
     * @return null if not found
     * @since pkg private since 0.9.35 for LogsHelper
     */
    static Attributes attributes(File f) {
        InputStream in = null;
        try {
            in = (new URL("jar:file:" + f.getAbsolutePath() + "!/META-INF/MANIFEST.MF")).openStream();
            Manifest man = new Manifest(in);
            return man.getMainAttributes();
        } catch (IOException ioe) {return null;}
        finally {
            if (in != null) {
                try {in.close();}
                catch (IOException e) { /* ignored */ }
            }
        }
    }

    /**
     * <p>Get a manifest attribute value with HTML stripped.
     *
     * @param atts non-null
     * @param s the attribute name
     * @return HTML stripped, or null if not found
     * @since pkg private since 0.9.35 for LogsHelper
     */
    static String getAtt(Attributes atts, String s) {
        String rv = atts.getValue(s);
        if (rv != null) {rv = DataHelper.stripHTML(rv);}
        return rv;
    }

}
