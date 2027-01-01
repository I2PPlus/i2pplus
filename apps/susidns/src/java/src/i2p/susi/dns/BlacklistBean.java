/*
 * This file is part of SusiDNS project for I2P+
 * Created on Dec 16, 2025
 * License: GPL2 or later
 */

package i2p.susi.dns;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;

import java.nio.charset.StandardCharsets;
/**
 * <p>Bean for managing address book blacklist entries.
 * Supports hostnames, b32, and b64 addresses.
 */
public class BlacklistBean extends BaseBean {
    /** <p>Blacklist bean for address blacklisting. */
    public BlacklistBean() {}
    /** <p>Path of the blacklist file. */
    private String fileName;
    /** <p>The blacklist contents read from the file. */
    private String content;
    /** <p>Contents shared between requests until the file changes. */
    private static String cachedContent = null;
    /** <p>Modification time of the file the cache was read at. */
    private static long lastModified = 0;

    /**
     * <p>The blacklist lines of {@link #cachedLinesContent} as a set, for O(1)
     * exact-match lookups. Shared across bean instances, so a new bean does
     * not re-split the content per request; rebuilt when the content changes.
     */
    private static Set<String> cachedLines = null;
    /** <p>The content {@link #cachedLines} was built from. */
    private static String cachedLinesContent = null;
    /** <p>Name of the blacklist file in the router directory. */
    private static final String BLACKLIST_FILE = "blacklist.txt";
    /** <p>Logger for this class. */
    private static final Log _log = new Log(BlacklistBean.class);

    /**
     * <p>Pattern to validate I2P addresses (hostnames, b32, b64). b64
     * destinations vary with key type: EdDSA ~128 chars, DSA 516 chars.
     */
    private static final Pattern I2P_ADDRESS_PATTERN = Pattern.compile(
        "^[a-zA-Z0-9.-]+\\.i2p$|" +                    // hostname.i2p
        "^[a-zA-Z2-7]{52,53}\\.b32\\.i2p$|" +          // b32 addresses (52-53 chars)
        "^[a-zA-Z0-9+/]{100,}={0,2}\\.b64\\.i2p$"      // b64 addresses
    );

    /**
     * <p>Blacklist file path.
     * @return the absolute path to the blacklist file
     */
    public String getFileName() {
        loadConfig();
        fileName = blacklistFile().toString();
        debug("Blacklist file path: " + fileName);
        return fileName;
    }

    /**
     * <p>The file holding the host blacklist.
     * @return blacklist.txt in the addressbook directory
     */
    private File blacklistFile() {
        return new File(addressbookDir(), BLACKLIST_FILE);
    }

    /**
     * <p>Reload blacklist from file.
     */
    private void reloadBlacklist() {
        synchronized(BlacklistBean.class) {locked_reloadBlacklist();}
    }

    /**
     * <p>Reload blacklist from file (synchronized wrapper).
     */
    private void locked_reloadBlacklist() {
        File file = blacklistFile();
        if (file.isFile()) {
            long currentModified = file.lastModified();
            // Use cached content if file hasn't changed
            if (cachedContent != null && currentModified == lastModified) {
                if (content != cachedContent) {
                    content = cachedContent;
                }
                return;
            }

            StringBuilder buf = new StringBuilder();
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
                String line;
                while((line = br.readLine()) != null) {
                    buf.append(line);
                    buf.append("\n");
                }
                content = buf.toString();
                cachedContent = content;
                lastModified = currentModified;

                // Count valid entries (non-empty, non-comment lines)
                int validEntries = 0;
                String[] entryLines = content.split("\\n");
                for (String entryLine : entryLines) {
                    String trimmed = entryLine.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                        validEntries++;
                    }
                }

                debug("Loaded blacklist from file: " + file.getAbsolutePath() + " (" + validEntries + " entries)");
            } catch (IOException e) {
                warn(e);
                content = "";
                cachedContent = content;
            }
            finally {
                if (br != null) {
                    try {br.close();}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
        } else {
            content = "";
            cachedContent = content;
            debug("Blacklist file does not exist: " + file.getAbsolutePath());
        }
    }

    /**
     * <p>Save blacklist to file.
     */
    private void save() {
        synchronized(BlacklistBean.class) {locked_save();}
    }

    /**
     * <p>Save blacklist to file (synchronized wrapper).
     */
    private void locked_save() {
        File file = blacklistFile();
        try {
            // trim, validate, and sort
            List<String> entries = new ArrayList<>();
            InputStream in = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
            String line;
            while ((line = DataHelper.readLine(in)) != null) {
                line = line.trim();
                if (!line.isEmpty() && isValidI2PAddress(line)) {
                    entries.add(line);
                }
            }
            Collections.sort(entries, String.CASE_INSENSITIVE_ORDER);
            try (PrintWriter out = new PrintWriter(new OutputStreamWriter(new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
                for (String entry : entries) {out.println(entry);}
                if (out.checkError()) {throw new IOException("Failed write to " + file);}
            }
            // Update static cache after saving
            cachedContent = null; // Force reload on next read
            lastModified = 0; // Reset modification time to trigger reload
            debug("Saved blacklist to file: " + file.getAbsolutePath() + " (" + entries.size() + " entries)");
        } catch (IOException e) {warn(e);}
    }

    /**
     * <p>Check if an address is a valid I2P address.
     * @param address the string to test for I2P address format
     * @return true if the address is a valid I2P address format, false otherwise
     */
    private boolean isValidI2PAddress(String address) {
        if (address == null || address.trim().isEmpty()) {
            return false;
        }
        return I2P_ADDRESS_PATTERN.matcher(address.trim()).matches();
    }

    /**
     * <p>The blacklist lines of {@code content} as a lowercased set, for exact-match
     * lookups. Rebuilt only when the content string changes, and shared across
     * bean instances so a fresh bean does not re-split the whole blacklist.
     * The set holds every trimmed line, including blanks and comments, so its
     * membership matches the old linear scan exactly.
     *
     * @param content the newline-separated blacklist text to index
     * @return the immutable lowercased set of trimmed lines
     * @since 0.9.72+
     */
    static Set<String> linesFor(String content) {
        synchronized (BlacklistBean.class) {
            if (cachedLines == null || content != cachedLinesContent) {
                Set<String> lines = new HashSet<>();
                if (content != null) {
                    String[] parts = content.split("\\n");
                    for (String part : parts) {
                        lines.add(part.trim().toLowerCase(Locale.ROOT));
                    }
                }
                cachedLines = Collections.unmodifiableSet(lines);
                cachedLinesContent = content;
            }
            return cachedLines;
        }
    }

    /**
     * <p>Check if an address is blacklisted.
     * @param address the b32 address to look up, compared case-insensitively
     * @return true if the address is in the blacklist, false otherwise
     */
    public boolean isBlacklisted(String address) {
        if (address == null) {
            return false;
        }
        // Ensure blacklist content is loaded
        if (content == null) {
            getContent();
        }
        if (content == null) {
            return false;
        }
        return linesFor(content).contains(address.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * <p>Check if an address is blacklisted, also considering the address-book
     * destination already known for it. This is the bulk-list check: the
     * alternate forms (b64 and b32) come from the caller's destination, so no
     * naming-service lookups are needed. A null destination falls back to
     * {@link #isBlacklistedByAnyForm}. Unlike {@link #isBlacklistedByAnyForm},
     * sibling hostnames for the same destination are not consulted; only the
     * given name and the known destination's own forms are.
     *
     * @param address the hostname, b32 or b64 address being checked
     * @param knownDestination the destination from the address book for the
     *                         address, or null if not known
     * @return true if the address or a known form of its destination is
     *         blacklisted
     * @since 0.9.72+
     */
    public boolean isBlacklisted(String address, Destination knownDestination) {
        if (isBlacklisted(address)) {
            return true;
        }
        if (knownDestination == null) {
            return isBlacklistedByAnyForm(address);
        }
        if (isBlacklisted(knownDestination.toBase64())) {
            return true;
        }
        Hash hash = knownDestination.calculateHash();
        if (isBlacklisted(hash.toBase32() + ".b32.i2p")) {
            return true;
        }
        return false;
    }

    /**
     * <p>Check if a hostname is blacklisted (exact match).
     * @param hostname the hostname to look for an exact match on
     * @return true if the hostname is in the blacklist, false otherwise
     */
    public boolean isHostnameBlacklisted(String hostname) {
        return isBlacklisted(hostname);
    }

    /**
     * <p>Check if a b32 address is blacklisted (exact match or hostname match).
     * @param b32 the b32 address to check
     * @return true if the b32 address or its resolved hostname is in the blacklist, false otherwise
     */
    public boolean isB32Blacklisted(String b32) {
        if (b32 == null) return false;

        // Check exact b32 match
        if (isBlacklisted(b32)) {
            return true;
        }

        // Try to resolve b32 to hostname and check if that hostname is blacklisted
        try {
            Destination dest = _context.namingService().lookup(b32);
            List<String> names = dest != null ? _context.namingService().reverseLookupAll(dest.calculateHash()) : null;
            if (names != null) {
                for (String name : names) {
                    if (isBlacklisted(name)) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            // Log at debug level only for HostChecker to avoid spam
            if (_log.shouldDebug()) {
                _log.debug("Error checking base32 address blacklist for " + b32 + ": " + DataHelper.messageOf(e));
            }
        }
        return false;
    }

    /**
     * <p>Check if a b64 address is blacklisted (exact match or hostname/b32 match).
     * @param b64 the b64 address to check
     * @return true if the b64 address or its resolved names are in the blacklist, false otherwise
     */
    public boolean isB64Blacklisted(String b64) {
        if (b64 == null) return false;

        // Check exact b64 match
        if (isBlacklisted(b64)) {
            return true;
        }

        Hash hash = null;
        try {
            // Convert b64 to Destination and try reverse lookups
            Destination dest = new Destination(b64);
            hash = dest.calculateHash();

            // Try b32 lookup
            String b32 = hash.toBase32() + ".b32.i2p";
            if (isBlacklisted(b32)) {
                return true;
            }

            // Try hostname reverse lookup
            List<String> names = _context.namingService().reverseLookupAll(hash);
            if (names != null) {
                for (String name : names) {
                    if (isBlacklisted(name)) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            // Log at debug level only for HostChecker to avoid spam
            if (_log.shouldDebug()) {
                // A destination is named in the logs by its LeaseSet hash in base32, in
                // brackets - the console links that form and not a prefix of the address.
                String name = hash != null ? "[" + hash.toBase32().substring(0, 8) + "]"
                                           : "not a base64 address";
                _log.debug(Log.packRow("Blacklist check failed -> Treating the name as not blacklisted",
                                       "Name: " + name, "Error: " + DataHelper.messageOf(e)));
            }
        }
        return false;
    }

    /**
     * <p>Enhanced blacklist check that tries hostname, b32, and b64 variations.
     * @param address the address to try as hostname, b32 and b64 in turn
     * @return true if the address is found in the blacklist in any form, false otherwise
     */
    public boolean isBlacklistedByAnyForm(String address) {
        if (isBlacklisted(address)) {
            return true;
        }

        // Try as b32
        if (address.endsWith(".b32.i2p")) {
            return isB32Blacklisted(address);
        }

        // Try as b64
        // shortest real b64 destinations are ~128 chars (EdDSA), DSA is 516
        if (address.length() >= 100) { // Rough b64 length check
            return isB64Blacklisted(address);
        }

        // Try as hostname - check if any of its destinations are blacklisted
        try {
            List<Destination> dests = _context.namingService().lookupAll(address);
            if (dests != null) {
                for (Destination dest : dests) {
                    if (isB64Blacklisted(dest.toBase64())) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            // Log at debug level only for HostChecker to avoid spam
            if (_log.shouldDebug()) {
                _log.debug("Error checking hostname blacklist for " + address + ": " + DataHelper.messageOf(e));
            }
        }

        return false;
    }

    /**
     * <p>Status messages for the UI.
     * @return HTML formatted status message
     */
    public String getMessages() {
        String message = "";
        if (action != null) {
            if (serial != null && serial.equals(lastSerial)) {
                if (action.equals(_t("Save"))) {
                    save();
                    message = _t("Blacklist saved.");
                }
                if (action.equals(_t("Reload"))) {
                    reloadBlacklist();
                    message = _t("Blacklist reloaded from file.");
                }
            } else {
                message = _t("Invalid form submission, probably because you used the \"back\" or \"reload\" button on your browser. Please resubmit.") + ' ' +
                          _t("If the problem persists, verify that you have cookies enabled in your browser.");
            }
            if (!message.isEmpty()) {message = "<p class=\"messages\">" + message + "</p>";}
        }
        return message;
    }

    /**
     * <p>Set the blacklist content.
     * @param content the new blacklist content
     */
    public void setContent(String content) {
        this.content = DataHelper.stripHTML(content);
    }

    /**
     * <p>Current blacklist content.
     * @return the blacklist content, or empty string if not loaded
     */
    public String getContent() {
        if (content == null) {
            reloadBlacklist();
        }
        return content != null ? content : "";
    }

    /**
     * <p>Add entries to the blacklist.
     * @param entries List of hostnames or addresses to add to the blacklist
     * @return Number of entries successfully added
     */
    public int addEntries(List<String> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        // Load current content from file (not cache) to avoid static field issues
        String currentContent = loadContentFromFile();
        Set<String> currentLines = linesFor(currentContent);
        int added = 0;
        List<String> newEntries = new ArrayList<>();
        for (String entry : entries) {
            if (entry != null && !entry.trim().isEmpty()) {
                String trimmedEntry = entry.trim();
                if (isValidI2PAddress(trimmedEntry) && !currentLines.contains(trimmedEntry.toLowerCase(Locale.ROOT))) {
                    newEntries.add(trimmedEntry);
                    added++;
                    debug("Added to blacklist: " + trimmedEntry);
                }
            }
        }
        if (added > 0) {
            appendEntriesToFile(newEntries, currentContent);
        }
        return added;
    }

    /**
     * <p>Load content directly from file, bypassing cache.
     * @return the file contents as a string, or empty string if file doesn't exist
     */
    private String loadContentFromFile() {
        File file = blacklistFile();
        if (file.isFile()) {
            StringBuilder buf = new StringBuilder();
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
                String line;
                while((line = br.readLine()) != null) {
                    buf.append(line);
                    buf.append("\n");
                }
                debug("Loaded blacklist from file: " + file.getAbsolutePath());
            } catch (IOException e) {
                warn(e);
            }
            finally {
                if (br != null) {
                    try {br.close();}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
            return buf.toString();
        }
        return "";
    }

    /**
     * <p>Append new entries to file.
     * @param newEntries the entries to add
     * @param currentContent the current content of the file
     */
    private void appendEntriesToFile(List<String> newEntries, String currentContent) {
        File file = blacklistFile();
        try {
            List<String> allEntries = new ArrayList<>();
            // Add existing entries
            if (currentContent != null && !currentContent.isEmpty()) {
                String[] lines = currentContent.split("\\n");
                for (String line : lines) {
                    line = line.trim();
                    if (!line.isEmpty() && isValidI2PAddress(line)) {
                        allEntries.add(line);
                    }
                }
            }
            // Add new entries
            allEntries.addAll(newEntries);
            // Sort all entries
            Collections.sort(allEntries, String.CASE_INSENSITIVE_ORDER);
            // Write to file
            try (PrintWriter out = new PrintWriter(new OutputStreamWriter(new SecureFileOutputStream(file), StandardCharsets.UTF_8))) {
                for (String entry : allEntries) {out.println(entry);}
                if (out.checkError()) {throw new IOException("Failed write to " + file);}
            }
            debug("Saved blacklist to file: " + file.getAbsolutePath() + " (" + allEntries.size() + " entries)");
            // Update static cache after saving
            synchronized(BlacklistBean.class) {
                cachedContent = null;
                lastModified = 0;
            }
        } catch (IOException e) {warn(e);}
    }
}
