package org.klomp.snark.standalone;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;
import net.i2p.apps.systray.UrlLauncher;
import net.i2p.data.DataHelper;
import net.i2p.jetty.I2PLogger;
import net.i2p.jetty.JettyStart;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * <p>Standalone runner for I2PSnark.
 *
 * <p>Launches an embedded Jetty server hosting the I2PSnark web interface independently
 * of the main I2P router. Reads configuration from {@code jetty-i2psnark.xml} and
 * {@code i2psnark-appctx.config}, parses host/port from the Jetty XML config, and
 * optionally opens the system browser.
 *
 * @since moved from ../web and fixed in 0.9.27
 */
public class RunStandalone {

    /** <p>The web server hosting the torrent page. */
    private final JettyStart _jettyStart;
    /** <p>The context the standalone app runs in. */
    private final I2PAppContext _context;
    /** <p>Address the server listens on. */
    private String _host;
    /** <p>Port the server listens on. */
    private int _port;
    /** <p>The one running instance. */
    private static RunStandalone _instance;

    /** <p>The app context config file name. */
    static final File APP_CONFIG_FILE = new File("i2psnark-appctx.config");

    /**
     * <p>Parses the command line and starts the server.
     *
     * @param args the command line arguments
     * @throws Exception if the server cannot start
     */
    private RunStandalone(String[] args) throws Exception {
        Properties p = new Properties();

        if (APP_CONFIG_FILE.exists()) {
            try {
                DataHelper.loadProps(p, APP_CONFIG_FILE);
            } catch (IOException ioe) { /* ignored */ }
        }

        _context = new I2PAppContext(p);
        // Do this after we have a context
        // To take effect, must be set before any Jetty classes are loaded
        try {
            org.eclipse.jetty.util.log.Log.setLog(new I2PLogger(_context));
        } catch (Throwable t) {
            System.err.println("INFO: I2P Jetty logging class not found, logging to stdout");
        }
        File base = _context.getBaseDir();
        File xml = new File(base, "jetty-i2psnark.xml");
        _jettyStart = new JettyStart(_context, null, new String[] {xml.getAbsolutePath()});
        _host = getHostFromJettyConfig();
        _port = getPortFromJettyConfig();

        if (args.length > 1) {
            _port = Integer.parseInt(args[1]);
        }
        if (args.length > 0) {
            _host = args[0];
        }
    }

    /**
     * <p>Entry point for standalone I2PSnark.
     *
     * @param args args[0] host, args[1] port
     */
    public static synchronized void main(String[] args) {
        try {
            RunStandalone runner = new RunStandalone(args);
            runner.start();
            _instance = runner;
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * <p>Starts the standalone I2PSnark server and optionally opens the system browser.
     */
    public void start() {
        try {
            String url = "http://" + _host + ':' + _port + "/i2psnark/";
            System.out.println(" • Starting I2P+ I2PSnark Standalone " + CoreVersion.VERSION
                               + " at " + url);
            System.out.println(" • Revision: " + getSnarkRevision());
            _jettyStart.startup();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) { /* ignored */ }
            String p = _context.getProperty("routerconsole.browser");
            if (!("/bin/false".equals(p) || "NUL".equals(p))) {
                UrlLauncher launch = new UrlLauncher(_context, null, new String[] {url});
                launch.startup();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * <p>Stops the embedded Jetty server.
     */
    public void stop() {
        _jettyStart.shutdown(null);
    }

    /**
     * <p>Shut the embedded Jetty server down and exit, if this class has an instance.
     *
     * @since 0.9.27
     */
    public static synchronized void shutdown() {
        if (_instance != null) {
            _instance.stop();
        }
        try {
            Thread.sleep(3000);
        } // JettyStart.shutdown() is threaded
        catch (InterruptedException ie) { /* ignored */ }
        System.exit(1);
    }

    /**
     * <p>The snark revision.
     *
     * @return the version string of this build
     * @since 0.9.67+
     */
    public String getSnarkRevision() {
        File base = _context.getBaseDir();
        File jar = new File(base, "i2psnark.jar");
        String rev = "";
        String date = "";
        try {
            Manifest manifest =
                    new Manifest(
                            new URL(
                                            "jar:"
                                                    + jar.toURI().toURL().toString()
                                                    + "!/META-INF/MANIFEST.MF")
                                    .openStream());
            Attributes att = manifest.getMainAttributes();
            rev = att.getValue("Base-Revision");
            date = att.getValue("Build-Date");
        } catch (IOException e) { /* ignored */ }
        return rev.isEmpty() ? "unknown" : rev + " (Built: " + date + ")";
    }

    /**
     * <p>The host from the Jetty config.
     *
     * @return the host from jetty config
     * @since 0.9.67+
     */
    public String getHostFromJettyConfig() {
        try {
            File base = _context.getBaseDir();
            File xml = new File(base, "jetty-i2psnark.xml");
            DocumentBuilderFactory dbFactory = DocumentBuilderFactory.newInstance();
            DocumentBuilder dBuilder = dbFactory.newDocumentBuilder();
            Document doc = dBuilder.parse(xml);
            doc.getDocumentElement().normalize();

            NodeList nList = doc.getElementsByTagName("Set");
            for (int temp = 0; temp < nList.getLength(); temp++) {
                Node nNode = nList.item(temp);
                if (nNode.getNodeType() == Node.ELEMENT_NODE && "host".equals(nNode.getAttributes().getNamedItem("name").getNodeValue())) {
                        return nNode.getTextContent();
                    }
                }
        } catch (Exception e) { /* ignored */ }
        return "127.0.0.1";
    }

    /**
     * <p>The port from the Jetty config.
     *
     * @return the port from jetty config
     * @since 0.9.67+
     */
    public int getPortFromJettyConfig() {
        try {
            File base = _context.getBaseDir();
            File xml = new File(base, "jetty-i2psnark.xml");
            DocumentBuilderFactory dbFactory = DocumentBuilderFactory.newInstance();
            DocumentBuilder dBuilder = dbFactory.newDocumentBuilder();
            Document doc = dBuilder.parse(xml);
            doc.getDocumentElement().normalize();

            NodeList nList = doc.getElementsByTagName("Set");
            for (int temp = 0; temp < nList.getLength(); temp++) {
                Node nNode = nList.item(temp);
                if (nNode.getNodeType() == Node.ELEMENT_NODE && "port".equals(nNode.getAttributes().getNamedItem("name").getNodeValue())) {
                        return Integer.parseInt(nNode.getTextContent());
                    }
                }
        } catch (Exception e) { /* ignored */ }
        return 8002;
    }
}
