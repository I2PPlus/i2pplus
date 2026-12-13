package org.klomp.snark.web;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import javax.servlet.ServletConfig;
import javax.servlet.ServletContext;

import org.junit.BeforeClass;
import org.junit.Test;

import org.klomp.snark.I2PSnarkUtil;
import org.klomp.snark.MetaInfo;
import org.klomp.snark.Snark;
import org.klomp.snark.SnarkManager;
import org.klomp.snark.Storage;

/**
 * <p>A staged folder torrent still shows its detail page and its files.
 *
 * <p>With <code>i2psnark.tempDir</code> set, an incomplete download writes its
 * files into a per-torrent staging directory and leaves the data-directory tree
 * empty, so the console has to resolve the torrent's root and each of its files
 * into the staging tree. Two things stopped a folder torrent in that state from
 * displaying at all: the request never reached the torrent lookup, because the
 * path guard rejected any path holding two dots in a row, and a folder torrent's
 * name is the one part of that path the torrent's author chose — a real name such
 * as "Kofler M. Linux Command Reference Guide. Essential Commands and
 * Examples...2025" carries three. Every file inside it carries the same run of
 * dots, so the page and its Open links 404ed together.
 *
 * <p>This boots the real servlet with a staging directory configured, registers a
 * folder torrent in that state, and drives the same two calls the request
 * handler makes.
 *
 * @since 0.9.72+
 */
public class StagedFolderListingTest {

    /** <p>Context path the console serves snark under. */
    private static final String CTX = "/i2psnark";
    /** <p>CSP nonce handed to the renderer, fixed so renders are comparable. */
    private static final String TEST_CSP_NONCE = "testcspnonce";
    /** <p>A folder torrent named the way real ones are — three dots in a row. */
    private static final String TORRENT_NAME =
            "Kofler M. Linux Command Reference Guide. Essential Commands and Examples...2025";
    /** <p>One of the torrent's files, also carrying a run of dots. */
    private static final String FILE_WITH_DOTS =
            "Kofler M. Linux. The Comprehensive Guide to Mastering Linux...2024.pdf";
    /** <p>A second file, with no run of dots, to show the listing is complete. */
    private static final String PLAIN_FILE = "README.txt";
    /** <p>A third file, in a subdirectory of the torrent. */
    private static final String SUBDIR_FILE = "notes.txt";
    /** <p>Length of each file in bytes. */
    private static final int FILE_LENGTH = 4096;
    /** <p>Piece length used by the fixture torrent. */
    private static final int PIECE_LENGTH = 4096;

    /** <p>Init parameters handed to the servlet's production init(). */
    private static final Map<String, String> INIT_PARAMS = new HashMap<>();
    /** <p>The booted servlet. */
    private static I2PSnarkServlet servlet;
    /** <p>The torrent's data-directory tree, empty while staged. */
    private static File _dataBase;
    /** <p>The storage holding the staged files. */
    private static Storage _storage;

    /**
     * <p>A fixture group for the staged listing path; it holds no state.
     */
    public StagedFolderListingTest() {
    }

    /**
     * <p>Boots the servlet with a staging directory configured and registers the
     * folder torrent in its staged state: an empty data-directory tree and three
     * files under the per-torrent staging directory.
     *
     * @throws Throwable if the servlet's init() or the torrent setup fails
     */
    @BeforeClass
    public static void boot() throws Throwable {
        File tmp = Files.createTempDirectory("snarkstaged").toFile();
        for (String p : new String[] {"i2p.dir.base", "i2p.dir.config", "i2p.dir.app",
                                      "i2p.dir.router", "i2p.dir.log", "i2p.dir.pid",
                                      "i2p.dir.temp"}) {
            System.setProperty(p, tmp.getAbsolutePath());
        }
        File dataRoot = new File(tmp, "data");
        dataRoot.mkdirs();
        File stagingRoot = new File(tmp, "staging");
        stagingRoot.mkdirs();

        INIT_PARAMS.put("resourceBase", dataRoot.getAbsolutePath());
        INIT_PARAMS.put("warBase", "/.res/");
        INIT_PARAMS.put("contextPath", CTX);
        servlet = new I2PSnarkServlet();
        Map<String, Object> ctxResults = new HashMap<>();
        ctxResults.put("getContextPath", CTX);
        ServletContext ctx = proxy(ServletContext.class, ctxResults);
        ServletConfig cfg = (ServletConfig) java.lang.reflect.Proxy.newProxyInstance(
                StagedFolderListingTest.class.getClassLoader(),
                new Class[] {ServletConfig.class},
                (Object proxy, Method m, Object[] args) -> {
                    switch (m.getName()) {
                        case "getServletContext": return ctx;
                        case "getServletName": return "i2psnark";
                        case "getInitParameter": return INIT_PARAMS.get(args[0]);
                        default: break;
                    }
                    Class<?> r = m.getReturnType();
                    if (r == boolean.class) {return Boolean.FALSE;}
                    return null;
                });
        servlet.init(cfg);

        // staging on, exactly as the manager leaves it when i2psnark.tempDir is set
        Method validate = SnarkManager.class.getDeclaredMethod("validateTempDir", String.class);
        validate.setAccessible(true);
        servlet.manager().util().setTempDirProp(
                (String) validate.invoke(servlet.manager(), stagingRoot.getAbsolutePath()));
        assertNotNull(servlet.manager().util().getTempDirProp());

        makeStagedFolderTorrent(dataRoot);
    }

    /**
     * <p>A dynamic proxy answering the mapped methods and type-defaulting the
     * rest, so the servlet's init() sees a container without a container.
     *
     * @param iface the interface to implement
     * @param results method name to return value, for the calls that must not
     *                fall back to the type default
     * @return the proxy instance
     */
    private static <T> T proxy(Class<T> iface, Map<String, Object> results) {
        return iface.cast(java.lang.reflect.Proxy.newProxyInstance(
                StagedFolderListingTest.class.getClassLoader(),
                new Class[] {iface},
                (Object p, Method m, Object[] args) -> {
                    if (results.containsKey(m.getName())) {return results.get(m.getName());}
                    Class<?> r = m.getReturnType();
                    if (r == boolean.class) {return Boolean.FALSE;}
                    return null;
                }));
    }

    /**
     * <p>The root of a staged folder torrent resolves to a file object, so the
     * request handler does not send a 404 before rendering.
     */
    @Test
    public void stagedFolderRootResolves() {
        assertNotNull(servlet.getResource("/" + TORRENT_NAME + "/"));
    }

    /**
     * <p>The detail page lists the staged files. The data-directory tree is empty,
     * so a listing that comes only from the data dir shows no rows at all.
     *
     * @throws Exception if the render fails
     */
    @Test
    public void stagedFolderPageListsTheStagedFiles() throws Exception {
        File resource = servlet.getResource("/" + TORRENT_NAME + "/");
        String page = servlet.getListHTML(resource, CTX + "/" + TORRENT_NAME + "/", true,
                                          null, null, null, TEST_CSP_NONCE);
        assertNotNull(page);
        assertTrue("staged file missing from the page", page.contains(FILE_WITH_DOTS));
        assertTrue("plain file missing from the page", page.contains(PLAIN_FILE));
        assertTrue("subdirectory missing from the page", page.contains("sub"));
    }

    /**
     * <p>A file inside the staged folder resolves into the staging tree, which is
     * what its Open link on the page needs. The file name carries the same run of
     * dots as the torrent's name.
     */
    @Test
    public void stagedFolderFileLinkResolves() {
        File r = servlet.getResource("/" + TORRENT_NAME + "/" + FILE_WITH_DOTS);
        assertNotNull(r);
        assertEquals(new File(_storage.getStagingDir(), FILE_WITH_DOTS), r);
    }

    /**
     * <p>A file in a staged subdirectory resolves too — the staging tree mirrors
     * the data-directory layout.
     */
    @Test
    public void stagedSubdirFileLinkResolves() {
        File r = servlet.getResource("/" + TORRENT_NAME + "/sub/" + SUBDIR_FILE);
        assertNotNull(r);
        assertEquals(new File(new File(_storage.getStagingDir(), "sub"), SUBDIR_FILE), r);
    }

    /**
     * <p>The fixture: a three-file folder torrent whose data-directory tree is
     * empty and whose files live in the staging directory, the state of a download
     * in progress on a router with a temp directory configured.
     *
     * @param dataRoot the snark data directory
     * @throws Throwable if the torrent cannot be written or staged
     */
    private static void makeStagedFolderTorrent(File dataRoot) throws Throwable {
        _dataBase = new File(dataRoot, TORRENT_NAME);
        MetaInfo mi = new MetaInfo(new ByteArrayInputStream(folderBencode()));
        File tfile = new File(dataRoot, TORRENT_NAME + ".torrent");
        Files.write(tfile.toPath(), mi.getTorrentData());

        I2PSnarkUtil util = servlet.manager().util();
        // stage the files the way a download in progress leaves them: the
        // metainfo constructor leaves the file list empty, so check() creates
        // them in the staging tree and nothing in the data dir
        Storage staging = new Storage(util, _dataBase, mi, null, false);
        staging.check(0, null);

        // the Snark's storage then re-runs the same pass over the staged tree,
        // which is the state the detail page renders from
        Snark snark = new Snark(util, tfile.getPath(), null, 0, null, null, servlet.manager(),
                                null, null, dataRoot.getAbsolutePath(), _dataBase);
        Map<String, Snark> snarks = mapField(SnarkManager.class, "_snarks");
        snarks.put(TORRENT_NAME, snark);
        _storage = snark.getStorage();
        assertNotNull(_storage);
        Map<String, Snark> byBaseName = mapField(SnarkManager.class, "_filteredBaseNameToSnark");
        byBaseName.put(_storage.getBaseName(), snark);

        assertTrue(_storage.getStagingDir() != null);
        assertTrue(new File(_storage.getStagingDir(), FILE_WITH_DOTS).isFile());
        assertEquals(0, _dataBase.listFiles().length);
    }

    /**
     * <p>The bencode of the three-file torrent, with the name and paths written in
     * ISO-8859-1 as the metainfo format requires.
     *
     * @return the torrent bytes
     */
    private static byte[] folderBencode() {
        StringBuilder sb = new StringBuilder(512);
        sb.append('d');
        sb.append("8:announce").append("19:http://tracker.test");
        sb.append("4:info").append('d');
        sb.append("5:filesl");
        file(sb, FILE_WITH_DOTS);
        file(sb, PLAIN_FILE);
        file(sb, "sub", SUBDIR_FILE);
        sb.append("e");
        // no 6:length in a multi-file torrent - the parser reads that key as the
        // single-file marker and ignores the files list
        sb.append("4:name").append(TORRENT_NAME.getBytes(StandardCharsets.ISO_8859_1).length)
          .append(':').append(TORRENT_NAME);
        sb.append("12:piece length").append('i').append(PIECE_LENGTH).append('e');
        sb.append("6:pieces").append(20 * 3).append(':');
        for (int i = 0; i < 20 * 3; i++) {
            // ASCII only - the byte count in the header must match the encoded
            // length, and the string is written out in ISO-8859-1 below
            sb.append((char) ('A' + (i % 26)));
        }
        sb.append("ee");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * <p>One entry of the torrent's files list.
     *
     * @param sb the bencode being built
     * @param path the file's path elements inside the torrent
     */
    private static void file(StringBuilder sb, String... path) {
        sb.append("d6:lengthi").append(FILE_LENGTH).append("e4:pathl");
        for (String part : path) {
            sb.append(part.getBytes(StandardCharsets.ISO_8859_1).length).append(':').append(part);
        }
        sb.append("ee");
    }

    /**
     * <p>Reads one of the manager's private registries, the same way the other
     * servlet tests register a torrent without going through the directory monitor.
     *
     * @param owner the class declaring the field
     * @param name the field name
     * @return the map the field holds
     * @throws Exception if the field is not present
     */
    @SuppressWarnings("unchecked")
    private static <T> Map<String, Snark> mapField(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return (Map<String, Snark>) f.get(servlet.manager());
    }
}
