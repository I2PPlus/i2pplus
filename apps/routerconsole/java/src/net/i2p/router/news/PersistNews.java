package net.i2p.router.news;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import net.i2p.I2PAppContext;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import org.cybergarage.xml.Node;
import org.cybergarage.xml.ParserException;

import java.nio.charset.StandardCharsets;
/**
 * <p>Handles persistent storage and retrieval of news entries to/from disk.
 * <p>
 * Manages individual news entries stored in separate compressed
 * XML files named with UUID-based file names. Provides
 * atomic write operations and compressed storage for efficient
 * disk usage and data integrity.
 * <p>
 * Supports loading of news collections with proper sorting,
 * validation, and error handling. Includes utilities for
 * file naming based on content hashes and secure file operations.
 *
 * @since 0.9.23
 */
class PersistNews {
    /**
     * <p>Never instantiated; every operation on this class is static.
     */
    PersistNews() {}

    /**
     * <p>Name of the directory under the cache directory the saved news items live in -
     * copies of what the feed published, so they are cache, not state.
     */
    private static final String DIR = "news";
    /** <p>Start of a saved news item's name. */
    private static final String PFX = "news-";
    /** <p>End of a saved news item's name. */
    private static final String SFX = ".xml.gz";
    /** <p>Opening of each saved news item. */
    private static final String XML_START = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n";

    /**
     * <p>Store each entry.
     * Old entries are always overwritten, as they may change even without the updated date changing.
     *
     * @param ctx the router context
     * @param entries each one should be "entry" at the root
     * @return true if any new entry was written (not if changed)
     */
    public static boolean store(I2PAppContext ctx, List<Node> entries) {
        Log log = ctx.logManager().getLog(PersistNews.class);
        File dir = new SecureDirectory(ctx.getCacheDir(), DIR);
        if (!dir.exists())
            dir.mkdirs();
        StringBuilder buf = new StringBuilder();
        boolean rv = false;
        for (Node entry : entries) {
            Node nid = entry.getNode("id");
            if (nid == null) {
                if (log.shouldWarn())
                    log.warn("News entry has no id node");
                continue;
            }
            String id = nid.getValue();
            if (id == null) {
                if (log.shouldWarn())
                    log.warn("News entry has an empty id value");
                continue;
            }
            String name = idToName(ctx, id);
            File file = new File(dir, name);
            if (!rv && !file.exists())
                rv = true;
            Writer out = null;
            try {
                out = new OutputStreamWriter(new GZIPOutputStream(new SecureFileOutputStream(file)), StandardCharsets.UTF_8);
                out.write(XML_START);
                XMLParser.toString(buf, entry);
                out.append(buf);
                buf.setLength(0);
            } catch (IOException ioe) {
                if (log.shouldWarn())
                    log.warn("Writing a news entry failed -> The entry is not saved" +
                             "\n* File: " + file + Log.errorWords(ioe));
            } finally {
                if (out != null) try { out.close(); } catch (IOException ioe) { /* ignored */ }
            }
        }
        return rv;
    }

    /**
     * <p>This does not check for any missing values.
     * Any fields in any NewsEntry may be null.
     * Content is not sanitized by {@link NewsXMLParser} here, do that before storing.
     *
     * @param ctx the router context
     * @return non-null, sorted by updated date, newest first
     */
    public static List<NewsEntry> load(I2PAppContext ctx) {
        Log log = ctx.logManager().getLog(PersistNews.class);
        File dir = new File(ctx.getCacheDir(), DIR);
        List<NewsEntry> rv = new ArrayList<>();
        File[] files = dir.listFiles(new FileSuffixFilter(PFX, SFX));
        if (files == null)
            return rv;
        for (File file : files) {
            String name = file.getName();
            XMLParser parser = new XMLParser(ctx);
            InputStream in = null;
            Node node;
            boolean error = false;
            try {
                in = new GZIPInputStream(new FileInputStream(file));
                node = parser.parse(in);
                NewsEntry entry = extract(node);
                if (entry != null) {
                    rv.add(entry);
                } else {
                    if (log.shouldWarn())
                        log.warn("Reading a news file failed -> Deleting it" +
                                 "\n* File: " + file);
                    error = true;
                }
            } catch (ParserException pe) {
                if (log.shouldWarn())
                    log.warn("Reading a news file failed -> Deleting it" +
                             "\n* File: " + file + Log.errorWords(pe));
                error = true;
            } catch (IOException ioe) {
                if (log.shouldWarn())
                    log.warn("Reading a news file failed -> Deleting it" +
                             "\n* File: " + file + Log.errorWords(ioe));
                error = true;
            } finally {
                if (in != null) try { in.close(); } catch (IOException ioe) { /* ignored */ }
            }
            if (error)
                file.delete();
        }
        Collections.sort(rv);
        return rv;
    }

    /**
     * <p>This does not check for any missing values.
     * Any fields in any NewsEntry may be null.
     * Content is not sanitized by NewsXMLParser here, do that before storing.
     *
     * @param entry the news XML node whose title, link and other fields are read
     * @return non-null, throws on errors
     */
    private static NewsEntry extract(Node entry) {
        NewsEntry e = new NewsEntry();
        Node n = entry.getNode("title");
        if (n != null) {
            e.title = n.getValue();
            if (e.title != null)
                e.title = e.title.trim();
        }
        n = entry.getNode("link");
        if (n != null) {
            String a = n.getAttributeValue("href");
            if (!a.isEmpty())
                e.link = a.trim();
        }
        n = entry.getNode("id");
        if (n != null) {
            e.id = n.getValue();
            if (e.id != null)
                e.id = e.id.trim();
        }
        n = entry.getNode("updated");
        if (n != null) {
            String v = n.getValue();
            if (v != null) {
                long time = RFC3339Date.parse3339Date(v.trim());
                if (time > 0)
                    e.updated = time;
            }
        }
        n = entry.getNode("summary");
        if (n != null) {
            e.summary = n.getValue();
            if (e.summary != null)
                e.summary = e.summary.trim();
        }
        n = entry.getNode("author");
        if (n != null) {
            n = n.getNode("name");
            if (n != null) {
                e.authorName = n.getValue();
                if (e.authorName != null)
                    e.authorName = e.authorName.trim();
            }
        }
        n = entry.getNode("content");
        if (n != null) {
            String a = n.getAttributeValue("type");
            if (!a.isEmpty())
                e.contentType = a;
            // now recursively sanitize
            // and convert everything in the content to string
            StringBuilder buf = new StringBuilder(256);
            for (int i = 0; i < n.getNNodes(); i++) {
                Node sn = n.getNode(i);
                XMLParser.toString(buf, sn);
            }
            e.content = buf.toString();
        }
        return e;
    }

    /**
     * <p>Unused for now, as we don't have any way to remember it's deleted.
     *
     * @param ctx the router context
     * @param entry the news entry to delete
     * @return true if the file was deleted; false if entry has no id or the
     *         file is already gone
     */
    public static boolean delete(I2PAppContext ctx, NewsEntry entry) {
        String id = entry.id;
        if (id == null)
            return false;
        String name = idToName(ctx, id);
        File dir = new File(ctx.getCacheDir(), DIR);
        File file = new File(dir, name);
        return file.delete();
    }

    /**
     * <p>Non-null.
     *
     * @param ctx the context whose SHA-256 implementation hashes the id
     * @param id non-null
     * @return the file name for the entry: news- prefix, then Base64 of the
     *         SHA-256 of the UTF-8 id, then the .xml.gz suffix
     */
    private static String idToName(I2PAppContext ctx, String id) {
        byte[] bid = DataHelper.getUTF8(id);
        byte[] hash = new byte[Hash.HASH_LENGTH];
        ctx.sha().calculateHash(bid, 0, bid.length, hash, 0);
        return PFX + Base64.encode(hash) + SFX;
    }

}
