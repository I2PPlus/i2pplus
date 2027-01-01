// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.dns;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import net.i2p.addressbook.HostChecker;
import net.i2p.addressbook.HostCheckerBridge;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;

import java.nio.charset.StandardCharsets;
/**
 * <p>Bean for managing I2P address books.
 * Provides functionality for loading, filtering, and managing address entries.
 */
public class AddressbookBean extends BaseBean {
    /** <p>Logger instance. */
    private static final Log _log = new Log(AddressbookBean.class);

    /** <p>The address book name. */
    protected String book;
    /** <p>The filter string. */
    protected String filter;
    /** <p>The search string. */
    protected String search;
    /** <p>The hostname. */
    protected String hostname;
    /** <p>The destination. */
    protected String destination;
    /** <p>The category filter string. */
    protected String category;
    /** <p>Valid category names. */
    private static final String[] VALID_CATEGORIES = {
        "cryptocoin",
        "drugs",
        "ebook",
        "filehost",
        "fileshare",
        "forum",
        "gallery",
        "game",
        "git",
        "help",
        "humanrights",
        "i2p",
        "news",
        "pastebin",
        "personal",
        "radio",
        "search",
        "software",
        "stats",
        "tool",
        "tracker",
        "uhoh",
        "unknown",
        "video",
        "wiki",
        "wip"
    };
    /** <p>Beginning index for pagination. */
    protected int beginIndex;
    /** <p>Ending index for pagination. */
    protected int endIndex;

    /** <p>Subscriptions by name. */
    private Properties addressbook;
    /** <p>Parsed #! properties per hostname, built once per load. */
    private Map<String, Properties> _propsByHost;
    /** <p>List of entries marked for deletion. */
    protected final LinkedList<String> deletionMarks;
    /** <p>Comparator for sorting addresses. */
    protected static final Comparator<AddressBean> sorter;

    /** <p>Subscriptions listed on one page. */
    private static final int DISPLAY_SIZE = 100;

    static {
        sorter = new AddressByNameSorter();
    }
    /**
     * <p>Returns the search string.
     * @return the search string
     */
    public String getSearch() {
        return search;
    }

    /**
     * <p>Sets the search string.
     * @param s the search string to set
     */
    public void setSearch(String s) {
        search = DataHelper.stripHTML(s).trim(); // XSS
        if (search.startsWith("http://")) {
            search = search.substring(7);
        } else if (search.startsWith("https://")) {
            search = search.substring(8);
        }
        int slash = search.indexOf('/');
        if (slash > 0) {
            search = search.substring(0, slash);
        }
    }

    /**
     * <p>Returns whether a filter is active.
     * @return true if a filter is active
     */
    public boolean isHasFilter() {
        return filter != null && !filter.isEmpty();
    }

    /**
     * <p>Returns whether the address book is empty.
     * @return true if the address book is empty
     */
    public boolean isIsEmpty() {
        return !isNotEmpty();
    }

    /**
     * <p>Returns whether the address book is not empty.
     * @return true if the address book is not empty
     */
    public boolean isNotEmpty() {
        return addressbook != null && !addressbook.isEmpty();
    }

    /** <p>Creates an empty addressbook bean. */
    public AddressbookBean() {
        super();
        deletionMarks = new LinkedList<>();
        beginIndex = 0;
        endIndex = DISPLAY_SIZE - 1;
    }

    /**
     * <p>Returns the file name for the address book.
     * @return the file name
     */
    public String getFileName() {
        loadConfig();
        String filename = properties.getProperty(getBook() + "_addressbook");
        File path = new File(addressbookDir(), filename); // clean up the ../ with getCanonicalPath()
        try {
            return path.getCanonicalPath();
        } catch (IOException ioe) { /* ignored */ }
        return filename;
    }

    /**
     * <p>Load properties for a hostname from the raw hosts.txt file.
     * This parses the #! format for properties.
     * @param bean the AddressBean to set properties on
     * @param hostname the host whose hosts.txt entry is to be parsed
     */
    private void loadPropertiesFromFile(AddressBean bean, String hostname) {
        if (_propsByHost == null) {
            _propsByHost = parsePropertiesFromFile();
        }
        Properties p = _propsByHost.get(hostname);
        if (p != null) {
            bean.setProperties(p);
        }
    }

    /**
     * <p>Parse the #! properties from the raw hosts.txt file in one pass.
     * Called once per load and reused for every entry.
     *
     * @return the map of hostname to parsed properties, may be empty
     */
    private Map<String, Properties> parsePropertiesFromFile() {
        Map<String, Properties> rv = new HashMap<>();
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(new BufferedInputStream(new FileInputStream(getFileName())), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // Check if this line has properties
                int propsIndex = line.indexOf(net.i2p.client.naming.HostTxtEntry.PROPS_SEPARATOR);
                if (propsIndex <= 0) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String hostname = line.substring(0, eq);
                String propsStr = line.substring(propsIndex + 2); // Skip #!
                Properties props = new Properties();
                // Parse the properties in format key1=value1#key2=value2
                String[] propPairs = propsStr.split("#");
                for (String pair : propPairs) {
                    int eqIndex = pair.indexOf('=');
                    if (eqIndex > 0) {
                        String key = pair.substring(0, eqIndex);
                        String value = pair.substring(eqIndex + 1);
                        props.setProperty(key, value);
                    }
                }
                if (!props.isEmpty()) {
                    rv.put(hostname, props);
                }
            }
        } catch (IOException e) {
            // Ignore errors, properties will remain empty
        }
        return rv;
    }

    /**
     * <p>Returns the display name for the address book.
     * @return the display name
     */
    public String getDisplayName() {
        return getFileName();
    }

    /** <p>Array of address entries. */
    protected AddressBean[] entries;

    /**
     * <p>Returns the address entries.
     * @return the address entries
     */
    public AddressBean[] getEntries() {
        return entries;
    }

    /**
     * <p>This always returns a valid book, non-null.
     * @return the book name
     */
    public String getBook() {
        if (book == null
                || (!book.equalsIgnoreCase("master")
                        && !book.equalsIgnoreCase("local")
                        && !book.equalsIgnoreCase("router")
                        && !book.equalsIgnoreCase("private")
                        && !book.equalsIgnoreCase("published"))) book = "router";
        return book;
    }

    /**
     * <p>Set the address book to display, normalizing unknown names to "router".
     * @param book the book name to set
     */
    public void setBook(String book) {
        if ("local".equals(book)) {
            book = "master";
        }
        this.book = DataHelper.stripHTML(book); // XSS
    }

    /**
     * <p>Load addressbook and apply filter, returning messages about this.
     * @return messages about loading the address book
     */
    public String getLoadBookMessages() {
        loadConfig(); // Config and addressbook now loaded here, not needed in getMessages()
        addressbook = new Properties();

        String message = "";
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(getFileName());
            addressbook.load(fis);
            // Reused for every host in the list; the bean caches the file content itself
            BlacklistBean blacklist = new BlacklistBean();
            LinkedList<AddressBean> list = new LinkedList<>();
            for (Map.Entry<Object, Object> entry : addressbook.entrySet()) {
                String name = (String) entry.getKey();
                String destination = (String) entry.getValue();

                // Check category filter first
                if (category != null) {
                    String hostCategory = null;
                    try {
                        HostChecker hostChecker =
                                HostCheckerBridge.getInstance();
                        if (hostChecker != null) {
                            hostCategory = hostChecker.getCategory(name);
                        } else {
                            if (_log.shouldWarn())
                                _log.warn("HostChecker is null, cannot get category for: " + name);
                        }
                    } catch (Exception e) {
                        _log.error("Error getting category for " + name + ": " + DataHelper.messageOf(e));
                    }
                    if (hostCategory == null || !category.equalsIgnoreCase(hostCategory)) {
                        if (_log.shouldDebug())
                            _log.debug("Skipping " + name + " - category: " + hostCategory + " != filter: " + category);
                        continue;
                    }
                }

                if (filter != null && !filter.isEmpty()) {
                    if (filter.equals("0-9")) {
                        char first = name.charAt(0);
                        if (first < '0' || first > '9') {
                            continue;
                        }
                    } else if (filter.equals("alive")) {
                        // Check if host is alive using cached ping results from HostCheckerBridge
                        boolean isAlive = false;
                        boolean haveResult = false;
                        try {
                            Map<String, HostChecker.PingResult> allResults =
                                    HostCheckerBridge.getAllPingResults();
                            if (allResults != null && !allResults.isEmpty()) {
                                haveResult = true;
                                HostChecker.PingResult pingResult = allResults.get(name);
                                if (pingResult != null && pingResult.reachable) {
                                    isAlive = true;
                                }
                            }
                        } catch (Exception e) {
                            continue;
                        }
                        if (haveResult && !isAlive) {
                            continue;
                        }
                    } else if (filter.equals("dead")) {
                        boolean isDead = false;
                        boolean haveResult = false;
                        try {
                            Map<String, HostChecker.PingResult> allResults =
                                    HostCheckerBridge.getAllPingResults();
                            if (allResults != null && !allResults.isEmpty()) {
                                haveResult = true;
                                HostChecker.PingResult pingResult = allResults.get(name);
                                if (pingResult != null && !pingResult.reachable) {
                                    isDead = true;
                                }
                            }
                        } catch (Exception e) {
                            // If we can't get status, skip this host for dead filter
                            continue;
                        }
                        if (haveResult && !isDead) {
                            continue;
                        }
                    } else if (category == null
                            && !name.toLowerCase(Locale.US).startsWith(filter.toLowerCase(Locale.US))) {
                        continue;
                    }
                }
                if (search != null && !search.isEmpty() && name.indexOf(search) == -1) {
                    continue;
                }

                // Check if host is blacklisted
                boolean isBlacklisted = blacklist.isBlacklisted(name);
                if (_log.shouldDebug()) {
                    _log.debug("Addressbook checking host " + name + " - blacklisted: " + isBlacklisted);
                }
                if (isBlacklisted) {
                    if (_log.shouldWarn())
                        _log.warn("Addressbook filtering out blacklisted host: " + name);
                    continue;
                }
                AddressBean bean = new AddressBean(name, destination);
                // For published addressbook, we need to parse properties from the raw file
                // since Properties.load() doesn't preserve the hosts.txt format with #! properties
                loadPropertiesFromFile(bean, name);
                list.addLast(bean);
            }
            AddressBean[] array = list.toArray(new AddressBean[list.size()]);
            // Apply pagination - only apply manual pagination when NOT filtering by category
            int fromIndex;
            int toIndex;
            if (category == null) {
                // Not filtering by category, use manual begin/end pagination
                Arrays.sort(array, sorter);
                fromIndex = Math.max(0, Math.min(beginIndex, array.length));
                toIndex = Math.min(endIndex, array.length - 1);
                List<AddressBean> paginatedList = Arrays.asList(Arrays.copyOfRange(array, fromIndex, toIndex + 1));
                entries = paginatedList.toArray(new AddressBean[paginatedList.size()]);
            } else {
                // When filtering by category, ensure alphabetical sorting by hostname
                Arrays.sort(array, new AddressByNameSorter());
                fromIndex = Math.min(beginIndex, array.length);
                toIndex = Math.min(fromIndex + (endIndex - beginIndex), array.length - 1);
                List<AddressBean> paginatedList = Arrays.asList(Arrays.copyOfRange(array, fromIndex, toIndex + 1));
                entries = paginatedList.toArray(new AddressBean[paginatedList.size()]);
            }

            message = generateLoadMessage();
        } catch (IOException e) {
            warn(e);
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (IOException ioe) { /* ignored */ }
            }
        }
        if (!message.isEmpty()) {
            message = "<p id=filtered>" + message + "</p>";
        }
        return message;
    }

    /**
     * <p>Format a message about filtered addressbook size, and the number of displayed entries
     * addressbook.jsp catches the case where the whole book is empty.
     *
     * @return message about loading
     */
    protected String generateLoadMessage() {
        String message;
        String filterArg = "";
        int resultCount = resultSize();
        if (filter != null && !filter.isEmpty()) {
            if (search != null && !search.isEmpty()) {
                message = ngettext(
                        "Search for <span class=active>" + search + "</span> with filter <span class=active>" + filter
                                + "</span> returned 1 result",
                        "Search for <span class=active>" + search + "</span> with filter <span class=active>" + filter
                                + "</span> returned {0} results",
                        getTotalFilteredCount());
                message = "</span><span id=results>" + message + "</span>";
            } else {
                message = ngettext(
                                "Filtered list contains 1 entry.",
                                "Filtered list contains {0} entries.",
                                getTotalFilteredCount())
                        .replace(".", "");
            }
            filterArg = "&amp;filter=" + filter;
        } else if (search != null && !search.isEmpty()) {
            message = ngettext(
                    "One result for: " + "<span class=active>" + search + "</span>",
                    "{0} results for: " + "<span class=active>" + search + "</span>",
                    resultCount);
            message = "</span><span id=results>" + message + "</span>";
        } else if (category != null) {
            message = ngettext(
                            "Filtered list contains 1 entry.",
                            "Filtered list contains {0} entries.",
                            getTotalFilteredCount())
                    .replace(".", "");
        } else {
            if (resultCount <= 0) {
                message = "";
            } // covered in jsp
            else {
                message = ngettext("Book contains 1 entry", "Book contains {0} entries", getTotalFilteredCount());
            }
        }
        if (resultCount <= 0) { /* ignored */ } // nothing to display
        else if (getPageBegin() == 0 && getEndInt() >= getTotalFilteredCount() - 1) {
            message += "</span>";
        } else {
            message += "</span><span id=paginate>";
            int pageBegin = getPageBegin();
            int totalCount = getTotalFilteredCount();
            int pageEnd = Math.min(pageBegin + DISPLAY_SIZE - 1, totalCount - 1);
            if (pageBegin > 0) {
                int newBegin = Math.max(0, pageBegin - DISPLAY_SIZE);
                int newEnd = Math.max(0, pageBegin - 1);
                message += " <span id=prev><a href=\"addressbook?book=" + getBook() + filterArg + "&amp;begin="
                        + newBegin + "&amp;end=" + newEnd + "\">" + (newBegin + 1) + " - "
                        + (newEnd + 1) + "</a></span> | ";
            } else {
                message += " <span id=prev class=inactive></span> | ";
            }
            message += " <span id=current>" + (pageBegin + 1) + " - " + (pageEnd + 1) + "</span>";
            if (pageEnd < totalCount - 1) {
                message += " | ";
                int nextBegin = pageBegin + DISPLAY_SIZE;
                int nextEnd = Math.min(nextBegin + DISPLAY_SIZE - 1, totalCount - 1);
                message += "<span id=next><a href=\"addressbook?book=" + getBook() + filterArg + "&amp;begin="
                        + nextBegin + "&amp;end=" + nextEnd + "\">" + (nextBegin + 1) + " - "
                        + (nextEnd + 1) + "</a></span>";
            } else {
                message += "<span id=next class=inactive></span>";
            }
            message += "</span>"; // close #showing span in NamingServiceBean
        }
        return message;
    }

    /**
     * <p>Perform actions, returning messages about this.
     * @return messages about the performed actions
     */
    public String getMessages() {
        String message = ""; // Loading config and addressbook moved into getLoadBookMessages()
        boolean fail = false;
        if (action != null) {
            if (serial != null && serial.equals(lastSerial)) {
                boolean changed = false;
                if (action.equals(_t("Add")) || action.equals(_t("Replace"))) {
                    if (addressbook != null && hostname != null && destination != null) {
                        try {
                            // throws IAE with translated message
                            String host = AddressBean.toASCII(hostname);
                            String displayHost = host.equals(hostname) ? hostname : hostname + " (" + host + ')';
                            String oldDest = (String) addressbook.get(host);
                            if (destination.equals(oldDest)) {
                                message = _t("Host name {0} is already in address book, unchanged.", displayHost);
                            } else if (oldDest != null && !action.equals(_t("Replace"))) {
                                message = _t(
                                        "Host name {0} is already in address book with a different destination. Click"
                                                + " \"Replace\" to overwrite.",
                                        displayHost);
                                fail = true;
                            } else {
                                boolean valid = true;
                                boolean wasB32 = false;
                                try {
                                    if (destination.length() >= 516) {
                                        new Destination(destination);
                                    } // just to check validity
                                    else if (destination.contains(".b32.i2p")) {
                                        wasB32 = true;
                                        Destination dest;
                                        if (destination.startsWith("http://") || destination.startsWith("https://")) {
                                            try { // do them a favor, pull b32 out of pasted URL
                                                URI uri = new URI(destination);
                                                String b32 = uri.getHost();
                                                if (b32 == null || !b32.endsWith(".b32.i2p") || b32.length() < 60) {
                                                    throw new DataFormatException("");
                                                }
                                                dest = _context.namingService().lookup(b32);
                                                if (dest == null) {
                                                    throw new DataFormatException(
                                                            _t("Unable to resolve Base 32 address"));
                                                }
                                            } catch (URISyntaxException use) {
                                                throw new DataFormatException("");
                                            }
                                        } else if (destination.endsWith(".b32.i2p") && destination.length() >= 60) {
                                            dest = _context.namingService().lookup(destination);
                                            if (dest == null) {
                                                throw new DataFormatException(_t("Unable to resolve Base 32 address"));
                                            }
                                        } else {
                                            throw new DataFormatException("");
                                        }
                                        destination = dest.toBase64();
                                    } else {
                                        throw new DataFormatException("");
                                    }
                                } catch (DataFormatException dfe) {
                                    valid = false;
                                    fail = true;
                                    String msg = dfe.getMessage();
                                    if (msg != null) {
                                        message = msg;
                                    }
                                }
                                if (valid) {
                                    addressbook.put(host, destination);
                                    changed = true;
                                    if (oldDest == null) {
                                        message = _t("Destination added for {0}.", displayHost);
                                    } else {
                                        message = _t("Destination changed for {0}.", displayHost);
                                    }
                                    if (!host.endsWith(".i2p")) {
                                        message += "<br>" + _t("Warning - host name does not end with \".i2p\"");
                                    }
                                    // clear form
                                    hostname = null;
                                    destination = null;
                                } else {
                                    if (message.length() <= 0) {
                                        if (wasB32) {
                                            message = _t("Invalid Base 32 host name.");
                                        } else {
                                            message = _t("Invalid Base 64 destination.");
                                        }
                                        fail = true;
                                    }
                                }
                            }
                        } catch (IllegalArgumentException iae) {
                            message = iae.getMessage();
                            if (message == null) {
                                message = _t("Invalid host name \"{0}\".", hostname);
                            }
                            fail = true;
                        }
                    } else {
                        message = _t("Please enter a host name and destination");
                    }
                    search = null; // clear search when adding
                } else if (action.equals(_t("Add Alternate"))) {
                    message = _t("Unsupported");
                }
                if (changed) {
                    try {
                        save();
                        message += "<br>" + _t("Address book saved.");
                    } catch (IOException e) {
                        warn(e);
                        message += "<br>" + _t("ERROR: Could not write addressbook file.");
                        fail = true;
                    }
                }
            } else {
                message = _t("Invalid form submission, probably because you used the \"back\" or \"reload\" button"
                                + " on your browser. Please resubmit.")
                        + "<br>" + _t("If the problem persists, verify that you have cookies enabled in your browser.");
                fail = true;
            }
        }

        action = null;

        if (!message.isEmpty()) {
            message = "<p class=\"messages" + (fail ? " fail" : "") + "\">" + message + "</p>";
        }
        return message;
    }

    /**
     * <p>Writes the subscriptions back to the file.
     *
     * @throws IOException if the file cannot be written
     */
    private void save() throws IOException {
        String filename = properties.getProperty(getBook() + "_addressbook");
        FileOutputStream fos = null;
        try {
            fos = new SecureFileOutputStream(new File(addressbookDir(), filename));
            addressbook.store(fos, null);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ioe) { /* ignored */ }
            }
        }
    }

    /**
     * <p>The search filter narrowing the displayed entries.
     * @return the filter string
     */
    public String getFilter() {
        return filter;
    }

    /**
     * <p>Because the following from addressbook.jsp fails parsing in the new EL:
     * javax.el.ELException: Failed to parse the expression
     * Can't figure out why, so just replace it with book.validBook:
     * <pre><code>&lt;c:if test="${book.master || book.router || book.published || book.private}"&gt;</code></pre>
     *
     * This always returns true anyway, because {@link #getBook()} always returns a valid book.
     *
     * @return true if the book is one of router, master, local, published or private
     * @since 0.9.28
     */
    public boolean isValidBook() {
        String s = getBook().toLowerCase(Locale.US);
        return s.equals("router")
                || s.equals("master")
                || s.equals("local")
                || s.equals("published")
                || s.equals("private");
    }

    /**
     * <p>Set the search filter; "none" clears it, and a category name selects that category.
     * @param filter filter string to set
     */
    public void setFilter(String filter) {
        if (filter != null && (filter.isEmpty() || filter.equalsIgnoreCase("none"))) {
            filter = null;
            search = null;
        }
        this.filter = DataHelper.stripHTML(filter); // XSS
        // Reset category - will be set if filter is a category name
        this.category = null;
        // Check if filter is a category name (but not "xn--" which is a letter filter for non-ASCII)
        if (filter != null && !filter.equals("none") && !filter.equals("xn--")) {
            for (String validCat : VALID_CATEGORIES) {
                if (filter.equalsIgnoreCase(validCat)) {
                    this.category = filter.toLowerCase(Locale.US);
                    break;
                }
            }
        }
    }

    /**
     * <p>The destination for the add or edit form, as entered.
     * @return the destination string
     */
    public String getDestination() {
        return destination;
    }

    /**
     * <p>Set the destination for the add or edit form.
     * @param destination the destination string to store, stripped of any HTML
     */
    public void setDestination(String destination) {
        this.destination = DataHelper.stripHTML(destination).trim();
    } // XSS

    /**
     * <p>The category filter, set when the search filter names a category.
     * @return the category filter string
     */
    public String getCategoryFilter() {
        return category;
    }

    /**
     * <p>The hostname for the add or edit form, as entered.
     * @return the hostname string
     */
    public String getHostname() {
        return hostname;
    }

    /**
     * <p>Resets the deletion marks.
     * @param dummy unused, required by the JavaBeans setter convention
     */
    public void setResetDeletionMarks(String dummy) {
        deletionMarks.clear();
    }

    /**
     * <p>Marks an entry for deletion.
     * @param name the name of the entry to mark for deletion
     */
    public void setMarkedForDeletion(String name) {
        deletionMarks.addLast(DataHelper.stripHTML(name));
    } // XSS

    /**
     * <p>Set the hostname for the add or edit form.
     * @param hostname the hostname string to store, stripped of any HTML
     */
    public void setHostname(String hostname) {
        this.hostname = DataHelper.stripHTML(hostname).trim();
    } // XSS

    /**
     * <p>The first displayed entry index, clamped to the result set.
     * @return the beginning index
     */
    protected int getBeginInt() {
        return Math.max(0, Math.min(resultSize() - 1, beginIndex));
    }

    /**
     * <p>The clamped first displayed entry index, as a string for the JSP.
     * @return the beginning index as string
     */
    public String getBegin() {
        return Integer.toString(getBeginInt());
    }

    /**
     * <p>Gets the beginning index into results for display purposes.
     * Returns the actual page start index, not clamped to {@link #resultSize()}.
     * @return the page start index (0-based)
     * @since 0.9.60
     */
    public int getPageBegin() {
        return beginIndex;
    }

    /**
     * <p>Set the page start index from a form string, ignoring garbage.
     * @param s the beginning index as string
     */
    public void setBegin(String s) {
        try {
            beginIndex = Integer.parseInt(s);
        } catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>The last displayed entry index, clamped to the result set.
     * @return the ending index
     */
    protected int getEndInt() {
        return Math.max(0, Math.max(getBeginInt(), Math.min(resultSize() - 1, endIndex)));
    }

    /**
     * <p>The clamped last displayed entry index, as a string for the JSP.
     * @return the ending index as string
     */
    public String getEnd() {
        return Integer.toString(getEndInt());
    }

    /**
     * <p>The index of the first entry in the result set, as a string.
     * @return beginning index into results
     * @since 0.8.7
     */
    public String getResultBegin() {
        if (isPrefiltered()) {
            return "0";
        }
        return "0";
    }

    /**
     * <p>The index of the last entry in the result set, as a string.
     * @return ending index into results
     * @since 0.8.7
     */
    public String getResultEnd() {
        if (isPrefiltered()) {
            int size = resultSize();
            return size > 0 ? Integer.toString(size - 1) : "0";
        }
        int size = entries != null ? entries.length : 0;
        return size > 0 ? Integer.toString(size - 1) : "0";
    }

    /**
     * <p>Set the page end index from a form string, ignoring garbage.
     * @param s the ending index as string
     */
    public void setEnd(String s) {
        try {
            endIndex = Integer.parseInt(s);
        } catch (NumberFormatException nfe) { /* ignored */ }
    }

    /**
     * <p>Checks if entries are pre-filtered.
     * @return true if pre-filtered
     * @since 0.8.7
     */
    protected boolean isPrefiltered() {
        return false;
    }

    /**
     * <p>The number of entries in the current result set.
     * @return the size of the lookup result
     * @since 0.8.7
     */
    protected int resultSize() {
        return entries.length;
    }

    /**
     * <p>Gets the total count of filtered results for pagination display.
     * Subclasses can override to return the count before manual pagination.
     * @return the total count of filtered results
     * @since 0.9.60
     */
    protected int getTotalFilteredCount() {
        return resultSize();
    }

    /**
     * <p>The total number of entries in the book.
     * @return the total size of the address book
     * @since 0.8.7
     */
    protected int totalSize() {
        return entries.length;
    }
}
