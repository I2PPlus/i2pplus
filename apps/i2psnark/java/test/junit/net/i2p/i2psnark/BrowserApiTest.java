package net.i2p.i2psnark;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.util.Set;

import org.junit.Test;
import static org.junit.Assert.*;

import org.klomp.snark.SnarkManager;
import org.klomp.snark.web.BrowserApiInstaller;
import org.klomp.snark.web.I2PSnarkServlet;

/**
 * <p>Tests for the browser API (nonce-free magnet/torrent add): the allowed-hosts
 * allowlist parsing, the /_add authorization decision, the info-hash
 * validators, and the Linux .desktop / mimeapps.list handler registration.
 *
 * @since 0.9.71+
 */
public class BrowserApiTest {

    // ----- /_add authorization decision -----

    @Test
    public void testAuthorizationRequiresEnabled() {
        assertFalse(I2PSnarkServlet.browserApiAuthorized(false, true, null, null));
        assertFalse(I2PSnarkServlet.browserApiAuthorized(false, true, "k", "k"));
    }

    @Test
    public void testAuthorizationAllowsAllowedHostWhenEnabled() {
        assertTrue(I2PSnarkServlet.browserApiAuthorized(true, true, null, null));
        assertTrue(I2PSnarkServlet.browserApiAuthorized(true, true, "wrong", "k"));
    }

    @Test
    public void testAuthorizationRejectsUnknownHostWithoutKey() {
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, null, null));
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, "", "k"));
    }

    @Test
    public void testAuthorizationAcceptsMatchingKey() {
        assertTrue(I2PSnarkServlet.browserApiAuthorized(true, false, "SecretKey", "SecretKey"));
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, "SecretKey", "secretkey"));
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, "SecretKey", "otherkey"));
    }

    @Test
    public void testAuthorizationRejectsWhenNoKeyConfigured() {
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, "anything", null));
        assertFalse(I2PSnarkServlet.browserApiAuthorized(true, false, "anything", ""));
    }

    // ----- POST Origin check -----

    @Test
    public void testAllowOriginRequiresSameOrigin() {
        assertTrue(I2PSnarkServlet.allowOrigin("http://127.0.0.1:7657", "127.0.0.1:7657", false));
        assertTrue(I2PSnarkServlet.allowOrigin("https://console.i2p", "console.i2p", true));
        assertFalse(I2PSnarkServlet.allowOrigin("http://evil.example", "127.0.0.1:7657", false));
        // another port on the same host is another origin
        assertFalse(I2PSnarkServlet.allowOrigin("http://127.0.0.1:9999", "127.0.0.1:7657", false));
    }

    @Test
    public void testAllowOriginAllowsTheSandboxedOrigin() {
        // what a sandboxed iframe, a data: URL or a blob: page sends, and what a
        // privacy-hardened browser sends for its own same-origin form POSTs, so it
        // proves nothing - the form's own nonce is what guards the POST
        assertTrue(I2PSnarkServlet.allowOrigin("null", "127.0.0.1:7657", false));
        assertTrue(I2PSnarkServlet.allowOrigin("NULL", "127.0.0.1:7657", false));
    }

    @Test
    public void testAllowOriginLetsNonBrowserPostsWithoutAnOrigin() {
        // every browser sends Origin on a POST, so an absent one is a script or a
        // tool, and those are the nonce and API-key checks' business
        assertTrue(I2PSnarkServlet.allowOrigin(null, "127.0.0.1:7657", false));
        assertTrue(I2PSnarkServlet.allowOrigin("", "127.0.0.1:7657", false));
    }

    // ----- data directory against the router's config directory -----

    @Test
    public void testConfigDirRejectsItselfAndAnythingBelow() throws Exception {
        File base = Files.createTempDirectory("snarkcfg").toFile();
        try {
            File config = new File(base, ".i2p");
            assertTrue(config.mkdir());
            assertTrue(I2PSnarkServlet.isInsideConfigDir(config, config));
            assertTrue(I2PSnarkServlet.isInsideConfigDir(new File(config, "clients.config.d"), config));
            assertFalse(I2PSnarkServlet.isInsideConfigDir(new File(base, "downloads"), config));
            assertFalse(I2PSnarkServlet.isInsideConfigDir(config, null));
        } finally {
            deleteRecursive(base);
        }
    }

    @Test
    public void testConfigDirComparesResolvedPaths() throws Exception {
        // a name that walks back out of the config tree is not inside it
        File base = Files.createTempDirectory("snarkcfg").toFile();
        try {
            File config = new File(base, ".i2p");
            assertTrue(config.mkdir());
            assertFalse(I2PSnarkServlet.isInsideConfigDir(new File(config, ".."), config));
            assertFalse(I2PSnarkServlet.isInsideConfigDir(new File(config, "../downloads"), config));
        } finally {
            deleteRecursive(base);
        }
    }

    @Test
    public void testConfiguredDataDirIsNeverRefused() throws Exception {
        // the default data dir is relative to the app dir, so it lands inside the
        // config tree on an install whose app dir is its config dir - the form
        // pre-fills it, and refusing it rejects the user's own setting
        File base = Files.createTempDirectory("snarkcfg").toFile();
        try {
            File config = new File(base, ".i2p");
            assertTrue(config.mkdir());
            File configured = new File(config, "i2psnark");
            assertFalse(I2PSnarkServlet.denyDataDir(configured, config, configured));
            // not there yet, and still allowed: a fresh install uses the same default
            assertFalse(configured.isDirectory());
            assertFalse(I2PSnarkServlet.denyDataDir(new File(config, "i2psnark"), config, configured));
        } finally {
            deleteRecursive(base);
        }
    }

    @Test
    public void testOnlyADirectoryCreatedByTheRequestIsRefused() throws Exception {
        File base = Files.createTempDirectory("snarkcfg").toFile();
        try {
            File config = new File(base, ".i2p");
            assertTrue(config.mkdir());
            File configured = new File(base, "Downloads/i2psnark");
            // a directory already on disk creates nothing and leaves nothing behind
            File existing = new File(config, "torrents");
            assertTrue(existing.mkdirs());
            assertFalse(I2PSnarkServlet.denyDataDir(existing, config, configured));
            // a directory the request would create inside the config tree
            assertTrue(I2PSnarkServlet.denyDataDir(new File(config, "clients.config.d"), config, configured));
            // the config directory itself is already there, so it is not created here
            assertFalse(I2PSnarkServlet.denyDataDir(config, config, configured));
            assertTrue(I2PSnarkServlet.denyDataDir(new File(config, "newdir"), config, configured));
            // and anywhere else is the user's business
            assertFalse(I2PSnarkServlet.denyDataDir(new File(base, "Downloads/x"), config, configured));
            assertFalse(I2PSnarkServlet.denyDataDir(new File(config, "x"), null, configured));
        } finally {
            deleteRecursive(base);
        }
    }

    @Test
    public void testNoDirectoryIsNotRefused() throws Exception {
        File base = Files.createTempDirectory("snarkcfg").toFile();
        try {
            File config = new File(base, ".i2p");
            assertTrue(config.mkdir());
            assertFalse(I2PSnarkServlet.denyDataDir(null, config, new File(config, "i2psnark")));
        } finally {
            deleteRecursive(base);
        }
    }

    // ----- info hash validation -----

    @Test
    public void testValidHexInfoHash() {
        assertTrue(I2PSnarkServlet.isValidHexInfoHash("0123456789abcdef0123456789abcdef01234567"));
        assertFalse(I2PSnarkServlet.isValidHexInfoHash("0123456789abcdef0123456789abcdef0123456"));
        assertFalse(I2PSnarkServlet.isValidHexInfoHash("0123456789abcdef0123456789abcdef0123456g"));
        assertFalse(I2PSnarkServlet.isValidHexInfoHash(""));
        assertFalse(I2PSnarkServlet.isValidHexInfoHash(null));
    }

    @Test
    public void testValidBase32InfoHash() {
        assertTrue(I2PSnarkServlet.isValidBase32InfoHash("abcdefghijklmnopqrstuvwxyz234567"));
        assertFalse(I2PSnarkServlet.isValidBase32InfoHash("abcdefghijklmnopqrstuvwxyz23456"));
        assertFalse(I2PSnarkServlet.isValidBase32InfoHash("abcdefghijklmnopqrstuvwxyz234568"));
        assertFalse(I2PSnarkServlet.isValidBase32InfoHash("abcdefghijklmnopqrstuvwxyz234560"));
        assertFalse(I2PSnarkServlet.isValidBase32InfoHash(""));
    }

    @Test
    public void testValidV2InfoHash() {
        assertTrue(I2PSnarkServlet.isValidV2InfoHash("1220" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        assertFalse(I2PSnarkServlet.isValidV2InfoHash("1221" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        assertFalse(I2PSnarkServlet.isValidV2InfoHash("1220" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde"));
        assertFalse(I2PSnarkServlet.isValidV2InfoHash("0123456789abcdef0123456789abcdef01234567"));
    }

    // ----- allowed hosts parsing -----

    @Test
    public void testIsLoopbackHost() {
        assertTrue(SnarkManager.isLoopbackHost("127.0.0.1"));
        assertTrue(SnarkManager.isLoopbackHost("127.99.1.1"));
        assertTrue(SnarkManager.isLoopbackHost("::1"));
        assertTrue(SnarkManager.isLoopbackHost("0:0:0:0:0:0:0:1"));
        assertTrue(SnarkManager.isLoopbackHost("localhost"));
        assertFalse(SnarkManager.isLoopbackHost("10.0.0.1"));
        assertFalse(SnarkManager.isLoopbackHost("192.168.1.5"));
        assertFalse(SnarkManager.isLoopbackHost("example.com"));
        assertFalse(SnarkManager.isLoopbackHost(null));
        assertFalse(SnarkManager.isLoopbackHost(""));
    }

    @Test
    public void testResolveBrowserApiHostsSkipsLoopbackAndGarbage() throws Exception {
        Set<InetAddress> hosts =
                SnarkManager.resolveBrowserApiHosts("10.0.0.1, 192.168.1.5 ,localhost, 127.0.0.1, not.a.host.invalid");
        assertEquals(2, hosts.size());
        assertTrue(hosts.contains(InetAddress.getByName("10.0.0.1")));
        assertTrue(hosts.contains(InetAddress.getByName("192.168.1.5")));
    }

    @Test
    public void testResolveBrowserApiHostsEmpty() {
        assertTrue(SnarkManager.resolveBrowserApiHosts(null).isEmpty());
        assertTrue(SnarkManager.resolveBrowserApiHosts("").isEmpty());
        assertTrue(SnarkManager.resolveBrowserApiHosts("  , , ").isEmpty());
    }

    // ----- Linux handler registration -----

    @Test
    public void testInstallLinuxWritesDesktopFile() throws Exception {
        File home = Files.createTempDirectory("snarkbrowser").toFile();
        try {
            BrowserApiInstaller.installLinux("http://127.0.0.1:7657/i2psnark", home);
            File desktop = new File(home, ".local/share/applications/i2psnark-browserapi.desktop");
            assertTrue(desktop.isFile());
            String content = new String(Files.readAllBytes(desktop.toPath()), "UTF-8");
            assertTrue(content.contains("[Desktop Entry]"));
            assertTrue(content.contains("Type=Application"));
            assertTrue(content.contains("Exec="));
            assertTrue(content.contains("--url \"http://127.0.0.1:7657/i2psnark\""));
            assertTrue(content.contains("org.klomp.snark.MagnetHandler"));
            assertTrue(content.contains("%u"));
            assertTrue(content.contains("MimeType=x-scheme-handler/magnet;application/x-bittorrent;"));
            assertFalse(content.contains("NoDisplay"));
        } finally {
            deleteRecursive(home);
        }
    }

    @Test
    public void testInstallLinuxRegistersMimeapps() throws Exception {
        File home = Files.createTempDirectory("snarkbrowser").toFile();
        try {
            File mimeapps = new File(home, ".config/mimeapps.list");
            Files.createDirectories(mimeapps.getParentFile().toPath());
            Files.write(mimeapps.toPath(),
                "[Default Applications]\n".getBytes("UTF-8"));
            BrowserApiInstaller.installLinux("http://127.0.0.1:7657/i2psnark", home);
            String content = new String(Files.readAllBytes(mimeapps.toPath()), "UTF-8");
            assertTrue(content.contains("x-scheme-handler/magnet=i2psnark-browserapi.desktop"));
            assertTrue(content.contains("application/x-bittorrent=i2psnark-browserapi.desktop"));
        } finally {
            deleteRecursive(home);
        }
    }

    @Test
    public void testInstallLinuxPreservesOtherMimeappsSections() throws Exception {
        File home = Files.createTempDirectory("snarkbrowser").toFile();
        try {
            File mimeapps = new File(home, ".config/mimeapps.list");
            Files.createDirectories(mimeapps.getParentFile().toPath());
            Files.write(mimeapps.toPath(),
                ("[Default Applications]\n" +
                 "text/plain=gedit.desktop\n" +
                 "x-scheme-handler/magnet=other-app.desktop\n" +
                 "\n" +
                 "[Added Associations]\n" +
                 "text/plain=gedit.desktop\n").getBytes("UTF-8"));
            BrowserApiInstaller.installLinux("http://127.0.0.1:7657/i2psnark", home);
            String content = new String(Files.readAllBytes(mimeapps.toPath()), "UTF-8");
            assertTrue(content.contains("text/plain=gedit.desktop"));
            assertTrue(content.contains("[Added Associations]"));
            assertTrue(content.contains("x-scheme-handler/magnet=i2psnark-browserapi.desktop"));
            assertFalse(content.contains("x-scheme-handler/magnet=other-app.desktop"));
        } finally {
            deleteRecursive(home);
        }
    }

    // ----- magnet handler page -----

    @Test
    public void testIsFirefoxFamilyUserAgent() {
        assertTrue(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0"));
        assertTrue(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0"));
        assertTrue(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (X11; Linux x86_64; rv:109.0) Gecko/20100101 Firefox/115.0 LibreWolf/115.0.0"));
        assertTrue(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (Android; rv:128.0) Gecko/128.0 Firefox/128.0"));
        assertFalse(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"));
        assertFalse(I2PSnarkServlet.isFirefoxFamilyUserAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Safari/605.1.15"));
        assertFalse(I2PSnarkServlet.isFirefoxFamilyUserAgent(null));
        assertFalse(I2PSnarkServlet.isFirefoxFamilyUserAgent(""));
    }

    @Test
    public void testIsWindowsUserAgent() {
        assertTrue(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"));
        assertTrue(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Edg/124.0.0.0"));
        assertTrue(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"));
        assertFalse(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"));
        assertFalse(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Safari/605.1.15"));
        assertFalse(I2PSnarkServlet.isWindowsUserAgent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 LibreWolf/115.0.0"));
        assertFalse(I2PSnarkServlet.isWindowsUserAgent(null));
        assertFalse(I2PSnarkServlet.isWindowsUserAgent(""));
    }

    // ----- bridge base-url meta -----

    @Test
    public void testBuildBridgeMetaTag() {
        String meta = I2PSnarkServlet.buildBridgeMetaTag("http://127.0.0.1:8002/i2psnark");
        assertTrue(meta.startsWith("<meta name=\"i2psnark-base-url\""));
        assertTrue(meta.contains("http://127.0.0.1:8002/i2psnark"));
        assertTrue(meta.endsWith(">\n"));
    }

    @Test
    public void testBuildBridgeMetaTagEscapesAttribute() {
        String meta = I2PSnarkServlet.buildBridgeMetaTag("http://x/\"><script>alert(1)</script>");
        assertFalse(meta.contains("<script>"));
        assertTrue(meta.contains("&quot;"));
        assertTrue(meta.contains("&lt;"));
    }

    @Test
    public void testBuildBridgeMetaTagEmpty() {
        assertEquals("", I2PSnarkServlet.buildBridgeMetaTag(null));
        assertEquals("", I2PSnarkServlet.buildBridgeMetaTag(""));
    }

    private static void deleteRecursive(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        f.delete();
    }
}
