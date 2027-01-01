/*
 * This file is part of SusDNS project for I2P
 * Copyright (C) 2005 <susi23@mail.i2p>
 * License: GPL2 or later
 */

package i2p.susi.dns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Writer;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.SortedMap;
import net.i2p.addressbook.HostChecker;
import net.i2p.addressbook.HostCheckerBridge;
import net.i2p.client.naming.NamingService;
import net.i2p.client.naming.SingleFileNamingService;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.servlet.RequestWrapper;
import net.i2p.util.Log;

/**
 * <p>Talk to the NamingService API instead of modifying the hosts.txt files directly,
 * except for the 'published' addressbook.
 *
 * @since 0.8.7
 */
public class NamingServiceBean extends AddressbookBean {
    /**
     * <p>A fresh bean: the display range is initialised by {@link AddressbookBean} and the
     * cached load and book-size entries below are empty, so the first query repopulates them.
     */
    public NamingServiceBean() {}

    /** <p>Logger for this class. */
    private static final Log _log = new Log(NamingServiceBean.class);
    /** <p>Naming service used when none is configured. */
    private static final String DEFAULT_NS = "BlockfileNamingService";
    /**
     * <p>How many characters of an uploaded file's name are kept for the entry's
     * source property. The addressbook file allows 4096 bytes per property value and
     * escaping a name can triple its metacharacters, and no path component on any
     * supported filesystem is anywhere near this long.
     */
    private static final int MAX_UPLOAD_NAME = 255;
    /** <p>Detail line shown for the service on the page. */
    private String detail;
    /** <p>Notes shown for the service on the page. */
    private String notes;
    /** <p>True if the lookup through this service failed. */
    private boolean fail = false;
    /** <p>How many found entries the blacklist removed. */
    private int filteredCount;
    /** <p>The entries that survived filtering. */
    private AddressBean[] fullFilteredEntries;

    /** <p>True when the last load applied skip/limit server-side; total is then {@link #totalSize()}. */
    private boolean _serverPaginated;
    /** <p>How long a cached addressbook load or book size is reused before the naming service is re-queried. */
    private static final long CACHE_TTL = 60*1000;
    /** <p>Key of the currently cached load (filter, search, category, pagination, book). */
    private String _loadKey;
    /** <p>When the cached load was performed. */
    private long _loadTime;
    /** <p>Message from the cached load, null until the first successful load. */
    private String _cachedLoadMessage;
    /** <p>Key of the currently cached book size. */
    private String _sizeKey;
    /** <p>When the cached book size was computed. */
    private long _sizeTime;
    /** <p>Cached book size, -1 until computed. */
    private int _cachedSize = -1;

    /**
     * <p>Check if the published addressbook is in use (direct file access).
     *
     * @return true if the book is "published"
     */
    private boolean isDirect() {return getBook().equals("published");}

    /**
     * <p>{@inheritDoc}
     * @return true when the entries came back already filtered by the naming
     *         service, so callers must not filter or paginate them again
     */
    @Override
    protected boolean isPrefiltered() {
        if (isDirect()) {return super.isPrefiltered();}
        // Only use server-side pagination for no filter AND no search
        // For status filters (alive/dead/latest), fetch all and filter client-side
        return (search == null || search.length() <= 0) &&
               (filter == null || filter.length() <= 0) &&
               getNamingService().getName().equals(DEFAULT_NS);
    }

    /**
     * <p>{@inheritDoc}
     */
    @Override
    protected int resultSize() {
        if (isDirect()) {return super.resultSize();}
        return entries != null ? entries.length : 0;
    }

    /**
     * <p>Gets the total count of filtered results for pagination display.
     * Returns the count BEFORE manual pagination is applied.
     *
     * @return the total count of filtered results
     */
    protected int getTotalFilteredCount() {
        if (isDirect()) {return resultSize();}
        if (_serverPaginated) {return totalSize();}
        if (fullFilteredEntries != null) {
            return fullFilteredEntries.length;
        }
        return filteredCount > 0 ? filteredCount : resultSize();
    }

    /**
     * <p>{@inheritDoc}
     */
    @Override
    protected int totalSize() {
        if (isDirect()) {return super.totalSize();}
        String key = getFileName();
        long now = _context.clock().now();
        synchronized (this) {
            if (_sizeKey != null && key.equals(_sizeKey) && now - _sizeTime < CACHE_TTL) {
                return _cachedSize;
            }
        }
        // only blockfile needs the list property
        Properties props = new Properties();
        props.setProperty("list", getFileName());
        int size = getNamingService().size(props);
        synchronized (this) {
            _sizeKey = key;
            _sizeTime = now;
            _cachedSize = size;
        }
        return size;
    }

    /**
     * <p>{@inheritDoc}
     * @return whether not empty
     */
    @Override
    public boolean isNotEmpty() {
        if (isDirect()) {return super.isNotEmpty();}
        return totalSize() > 0;
    }

    /**
     * <p>{@inheritDoc}
     * @return the file name
     */
    @Override
    public String getFileName() {
        if (isDirect()) {return super.getFileName();}
        loadConfig();
        String filename = properties.getProperty(getBook() + "_addressbook");
        if (filename == null) {return getBook();}
        return basename(filename);
    }

    /**
     * <p>{@inheritDoc}
     * @return the display name
     */
    @Override
    public String getDisplayName() {
        if (isDirect()) {return super.getDisplayName();}
        loadConfig();
        return _t("{0} address book in {1} database", getFileName(), getNamingService().getName());
    }

    /**
     * <p>Perform a depth-first search for a naming service by name.
     *
     * @param ns the root naming service to search from
     * @param srch the name to search for
     * @return the matching NamingService, or null if not found
     */
    private static NamingService searchNamingService(NamingService ns, String srch) {
        String name = ns.getName();
        if (name.equals(srch) || basename(name).equals(srch) || name.equals(DEFAULT_NS)) {return ns;}
        List<NamingService> list = ns.getNamingServices();
        if (list != null) {
            for (NamingService nss : list) {
                NamingService rv = searchNamingService(nss, srch);
                if (rv != null) {return rv;}
            }
        }
        return null;
    }

    /**
     * <p>Get the basename of a file path.
     *
     * @param filename the full file path
     * @return the basename (part after the last '/')
     */
    private static String basename(String filename) {
        int slash = filename.lastIndexOf('/');
        if (slash >= 0) {filename = filename.substring(slash + 1);}
        return filename;
    }

    /**
     * <p>Get the NamingService for the current file name, or the root NamingService.
     *
     * @return the book matching the current file name, falling back to the root
     *         naming service when no book in the tree matches
     */
    private NamingService getNamingService() {
        NamingService root = _context.namingService();
        NamingService rv = searchNamingService(root, getFileName());
        return rv != null ? rv : root;
    }

    /**
     * <p>Key for the load cache; changes whenever an input that affects the
     * displayed entries changes.
     *
     * @return the cache key
     */
    private String loadKey() {
        return (filter != null ? filter : "") + '|' +
               (search != null ? search : "") + '|' +
               (category != null ? category : "") + '|' +
               beginIndex + '|' + endIndex + '|' + getFileName();
    }

    /**
     * <p>Drop cached load results and book size so the next access re-queries
     * the naming service. Called after actions that mutate the addressbook.
     */
    private void clearCaches() {
        synchronized (this) {
            _loadKey = null;
            _loadTime = 0;
            _cachedLoadMessage = null;
            _sizeKey = null;
            _sizeTime = 0;
            _cachedSize = -1;
            _serverPaginated = false;
        }
    }

    /**
     * <p>Load addressbook and apply filter, returning messages about this.
     * To control memory, don't load the whole addressbook if we can help it...
     * only load what is searched for.
     * Results are cached for {@link #CACHE_TTL} and reused while the inputs
     * (filter, search, category, pagination, book) are unchanged.
     *
     * @return messages about loading the address book
     */
    @Override
    public String getLoadBookMessages() {
        if (isDirect()) {return super.getLoadBookMessages();}
        String key = loadKey();
        long now = _context.clock().now();
        synchronized (this) {
            if (_loadKey != null && key.equals(_loadKey) && now - _loadTime < CACHE_TTL) {
                return _cachedLoadMessage;
            }
        }
        NamingService service = getNamingService();
        debug("[" + service + "] Performing search for: '" + search + "' with filter: '" + filter + "'");
        String message = "";
        boolean loaded = false;
        try {
            LinkedList<AddressBean> list = new LinkedList<>();
            Map<String, Destination> results;
            boolean sortByDate = "latest".equals(filter);
            Properties searchProps = new Properties();
            searchProps.setProperty("list", getFileName()); // only blockfile needs this
            // Only set startsWith for letter filters (A-Z, 0-9), not for status, category, or no filter
            if (filter != null && filter.length() > 0 && !sortByDate && !filter.equals("alive") && !filter.equals("dead") && category == null) {
                String startsAt = filter.equals("0-9") ? "[0-9]" : filter;
                searchProps.setProperty("startsWith", startsAt);
            }
            // Apply skip/limit server-side for the default book with no filter and no search.
            // isPrefiltered() is true only in that case, where getEntries() honors skip/limit
            // and the exact total comes from the cached totalSize(). Status and category filters
            // need the full result set; search and letter filters keep client-side pagination so
            // the filtered count stays exact.
            boolean serverPaginated = isPrefiltered() && category == null;
            if (serverPaginated) {
                if (beginIndex > 0) {searchProps.setProperty("skip", Integer.toString(beginIndex));}
                int limit = 1 + endIndex - beginIndex;
                if (limit > 0) {searchProps.setProperty("limit", Integer.toString(limit));}
            }

            debug("Search props for category='" + category + "' filter='" + filter + "': " + searchProps);
            Hash reverse = null;
            if (search != null && search.length() > 0) {
                if (search.length() == 60 && search.endsWith(".b32.i2p")) {
                    byte[] b = Base32.decode(search.substring(0,52));
                    if (b != null) {reverse = new Hash(b);}
                } else if (search.length() >= 516) {
                    byte[] b = Base64.decode(search);
                    if (b != null) {reverse = _context.sha().calculateHash(b);}
                }
                if (reverse == null) {
                    searchProps.setProperty("search", search.toLowerCase(Locale.US));
                }
            }
            if (reverse != null) {
                List<String> names = service.reverseLookupAll(reverse);
                if (names != null) {
                    results = new HashMap<>(names.size());
                    for (String name : names) {
                        Destination d = service.lookup(name, searchProps, null);
                        if (d != null) {results.put(name, d);}
                    }
                } else {results = Collections.emptyMap();}
            } else {results = service.getEntries(searchProps);}

            debug("Results returned by search: " + results.size());
            int blacklistedHosts = 0;
            // Reused for every host in the list; the bean caches the file content itself
            BlacklistBean blacklist = new BlacklistBean();
            // Hoist the cached ping result map once; it doesn't change during the loop.
            Map<String, HostChecker.PingResult> allPingResults = null;
            if (filter != null && (filter.equals("alive") || filter.equals("dead"))) {
                try {
                    allPingResults = HostCheckerBridge.getAllPingResults();
                } catch (Exception e) {
                    // treated as no results, matching the per-entry behavior below
                }
            }
            for (Map.Entry<String, Destination> entry : results.entrySet()) {
                String name = entry.getKey();

                // Check category filter first
                if (category != null) {
                    String hostCategory = null;
                    try {
                        HostChecker hostChecker = HostCheckerBridge.getInstance();
                        if (hostChecker != null) {
                            hostCategory = hostChecker.getCategory(name);
                        } else {
                            debug("HostChecker is null, cannot get category for: " + name);
                        }
                    } catch (Exception e) {
                        debug("Error getting category for " + name + ": " + e.getMessage());
                    }
                    if (hostCategory == null || !category.equalsIgnoreCase(hostCategory)) {
                        debug("Skipping " + name + " - category: " + hostCategory + " != filter: " + category);
                        continue;
                    }
                }

                if (filter != null && filter.length() > 0 && !sortByDate) {
                    if (filter.equals("0-9")) {
                        char first = name.charAt(0);
                        if (first < '0' || first > '9') {continue;}
                    }
                    else if (filter.equals("alive")) {
                        // Check if host is alive using cached ping results from HostCheckerBridge
                        boolean isAlive = false;
                        boolean haveResult = false;
                        if (allPingResults != null && !allPingResults.isEmpty()) {
                            haveResult = true;
                            HostChecker.PingResult pingResult = allPingResults.get(name);
                            if (pingResult != null && pingResult.reachable) {
                                isAlive = true;
                            }
                        }
                        if (haveResult && !isAlive) {continue;}
                    }
                    else if (filter.equals("dead")) {
                        boolean isDead = false;
                        boolean haveResult = false;
                        if (allPingResults != null && !allPingResults.isEmpty()) {
                            haveResult = true;
                            HostChecker.PingResult pingResult = allPingResults.get(name);
                            if (pingResult != null && !pingResult.reachable) {
                                isDead = true;
                            }
                        }
                        // Only show hosts that have been checked and are dead
                        // Hosts without any ping result are NOT dead (they're untested)
                        if (!haveResult || !isDead) {continue;}
                    }
                    else if (category == null && ! name.toLowerCase(Locale.US).startsWith(filter.toLowerCase(Locale.US))) {
                        continue;
                    }
                }
                if (search != null && search.length() > 0 && reverse == null && name.indexOf(search) == -1) {
                    continue;
                }

                // Check if host is blacklisted; the destination is already known,
                // so no naming-service lookups are needed for the alternate forms
                boolean isBlacklisted = blacklist.isBlacklisted(name, entry.getValue());
                if (isBlacklisted) {
                    blacklistedHosts++;
                    continue;
                }

                AddressBean bean = new AddressBean(name, entry.getValue());
                Properties p = new Properties();
                Destination d = service.lookup(name, searchProps, p);
                if (d != null) {bean.setProperties(p);}
                list.addLast(bean);
            }
            AddressBean[] array = list.toArray(new AddressBean[list.size()]);
            filteredCount = array.length;
            // Store the full filtered list BEFORE pagination for accurate count
            fullFilteredEntries = array;
            _serverPaginated = serverPaginated;
            if (serverPaginated) {
                // Entries already cover the requested page via server-side skip/limit;
                // keep the same name ordering the manual path would have produced
                Arrays.sort(array, sorter);
                entries = array;
            } else {
                int fromIndex;
                int toIndex;
                if (category == null) {
                    // Not filtering by category, use manual begin/end pagination
                    if (sortByDate) {
                        Arrays.sort(array, new AddressByDateSorter());
                    } else if (!(results instanceof SortedMap)) {
                        Arrays.sort(array, sorter);
                    }
                    fromIndex = Math.min(beginIndex, array.length);
                    toIndex = Math.min(fromIndex + (endIndex - beginIndex), array.length - 1);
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
            }
            if (_log.shouldDebug())
                _log.debug("Final entries count after filtering: " + (entries != null ? entries.length : 0) +
                           " of " + filteredCount + " total" +
                           (blacklistedHosts > 0 ? " (Blacklisted: " + blacklistedHosts + ")" : ""));
            message = generateLoadMessage();
            loaded = true;
        } catch (RuntimeException e) {warn(e);}
        if (!message.isEmpty()) {
            if ((filter != null && filter.length() > 0)) {
                message = "<span id=filtered>" + message; // span closed in AddressbookBean
            } else {message = "<span id=showing>" + message;}
        }
        synchronized (this) {
            if (loaded) {
                _loadKey = key;
                _loadTime = now;
                _cachedLoadMessage = message;
            }
        }
        return message;
    }

    /**
     * <p>{@inheritDoc}
     * Returns the entries with blacklist filtering and the current filter,
     * search, and pagination applied, loading or reusing the cached load.
     * @return the filtered, searched, and paginated entries, or null if no load
     *         has succeeded yet
     */
    @Override
    public AddressBean[] getEntries() {
        getLoadBookMessages();
        return entries;
    }

    /**
     * <p>Perform actions, returning messages about this.
     * @return messages about the performed actions
     */
    @Override
    public String getMessages() {
        if (isDirect()) {return super.getMessages();}
        // Loading config and addressbook moved into getLoadBookMessages()
        String message = "";

        if (action != null) {
            Properties nsOptions = new Properties();
            // only blockfile needs this
            nsOptions.setProperty("list", getFileName());
            if (serial != null && serial.equals(lastSerial)) {
                boolean changed = false;
                if (action.equals(_t("Add")) || action.equals(_t("Replace")) || action.equals(_t("Add Alternate"))) {
                    if (hostname != null && destination != null) {
                        try {
                            // throws IAE with translated message
                            String host = AddressBean.toASCII(hostname);
                            String displayHost = host.equals(hostname) ? hostname : hostname + " (" + host + ')';

                            Properties outProperties= new Properties();
                            Destination oldDest = getNamingService().lookup(host, nsOptions, outProperties);
                            if (oldDest != null && destination.equals(oldDest.toBase64())) {
                                message = _t("Host name {0} is already in address book, unchanged.", displayHost);
                            } else if (oldDest == null && action.equals(_t("Add Alternate"))) {
                                message = _t("Host name {0} is not in the address book.", displayHost);
                            } else if (oldDest != null && action.equals(_t("Add"))) {
                                message = _t("Host name {0} is already in address book with a different destination. Click \"Replace\" to overwrite.", displayHost);
                            } else {
                                boolean wasB32 = false;
                                try {
                                    Destination dest;
                                    if (destination.length() >= 516) {dest = new Destination(destination);}
                                    else if (destination.contains(".b32.i2p")) {
                                        wasB32 = true;
                                        if (destination.startsWith("http://") || destination.startsWith("https://")) {
                                            // do them a favor, pull b32 out of pasted URL
                                            try {
                                                URI uri = new URI(destination);
                                                String b32 = uri.getHost();
                                                if (b32 == null || !b32.endsWith(".b32.i2p") || b32.length() < 60) {
                                                    throw new DataFormatException("");
                                                }
                                                dest = _context.namingService().lookup(b32);
                                                if (dest == null) {
                                                    throw new DataFormatException(_t("Unable to resolve Base 32 address"));
                                                }
                                            } catch(URISyntaxException use) {throw new DataFormatException("");}
                                        } else if (destination.endsWith(".b32.i2p") && destination.length() >= 60) {
                                            dest = _context.namingService().lookup(destination);
                                            if (dest == null) {
                                                throw new DataFormatException(_t("Unable to resolve Base 32 address"));
                                            }
                                        } else {throw new DataFormatException("");}
                                    } else {throw new DataFormatException("");}
                                    if (oldDest != null) {
                                        nsOptions.putAll(outProperties);
                                        String now = Long.toString(_context.clock().now());
                                        if (action.equals(_t("Add Alternate"))) {nsOptions.setProperty("a", now);}
                                        else {nsOptions.setProperty("m", now);}
                                    }
                                    nsOptions.setProperty("s", _t("Manually added via SusiDNS"));
                                    boolean success;
                                    if (action.equals(_t("Add Alternate"))) {
                                        // check all for dups
                                        List<Destination> all = getNamingService().lookupAll(host);
                                        if (all == null || dest == null || !all.contains(dest)) {
                                            success = getNamingService().addDestination(host, dest, nsOptions);
                                        } else {success = false;} // will get generic message below
                                    } else {success = getNamingService().put(host, dest, nsOptions);}
                                    if (success) {
                                        changed = true;
                                        if (oldDest == null || action.equals(_t("Add Alternate"))) {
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
                                        message = _t("Failed to add Destination for {0} to naming service {1}", displayHost, getNamingService().getName()) + "<br>";
                                        fail = true;
                                    }
                                } catch (DataFormatException dfe) {
                                    String msg = dfe.getMessage();
                                    if (msg != null && !msg.isEmpty()) {message = msg;}
                                    else if (wasB32) {message = _t("Invalid Base 32 host name.");}
                                    else {message = _t("Invalid Base 64 destination.");}
                                    fail = true;
                                }
                            }
                        } catch (IllegalArgumentException iae) {
                            message = iae.getMessage();
                            if (message == null) {message = _t("Invalid host name \"{0}\".", hostname);}
                            fail = true;
                        }
                    } else {message = _t("Please enter a host name and destination");}
                    // clear search when adding
                    search = null;
                } else if (action.equals(_t("Delete Selected")) || action.equals(_t("Delete Entry"))) {
                    String name = null;
                    int deleted = 0;
                    Destination matchDest = null;
                    if (action.equals(_t("Delete Entry"))) {
                        // remove specified dest only in case there is more than one
                        if (destination != null) {
                            try {
                                matchDest = new Destination(destination);
                            } catch (DataFormatException dfe) {
                                /* ignored */
                            }
                        }
                    }
                    StringBuilder msgBuilder = new StringBuilder();
                    for (String n : deletionMarks) {
                        boolean success;
                        if (matchDest != null) {success = getNamingService().remove(n, matchDest, nsOptions);}
                        else {success = getNamingService().remove(n, nsOptions);}
                        String uni = AddressBean.toUnicode(n);
                        String displayHost = uni.equals(n) ? n :  uni + " (" + n + ')';
                        if (!success) {
                            msgBuilder.append(_t("Failed to delete Destination for {0} from naming service {1}", displayHost, getNamingService().getName())).append("<br>");
                            fail = true;
                        } else if (deleted++ == 0) {
                            changed = true;
                            name = displayHost;
                        }
                    }
                    message = msgBuilder.toString();
                    if (changed) {
                        if (deleted == 1) {message += _t("Destination {0} deleted.", name);} // parameter is a host name
                        else {message = ngettext("1 destination deleted.", "{0} destinations deleted.", deleted);} // parameter will always be >= 2
                    } else {message = _t("No valid entries selected to delete.");}
                    if (action.equals(_t("Delete Entry"))) {search = null;} // clear search when deleting
                } else if (action.equals(_t("Blacklist Selected"))) {
                    List<String> hostsToBlacklist = new ArrayList<>();
                    for (String n : deletionMarks) {
                        hostsToBlacklist.add(n);
                    }
                    BlacklistBean blacklist = new BlacklistBean();
                    int added = blacklist.addEntries(hostsToBlacklist);
                    if (added > 0) {
                        message = ngettext("1 destination blacklisted.", "{0} destinations blacklisted.", added);
                    } else {
                        message = _t("No valid entries selected to blacklist.");
                        fail = true;
                    }
                }
                if (changed) {
                    message += "<br>" + _t("Address book saved.");
                }
                // Blacklist changes affect the displayed entries even though they don't touch the addressbook
                if (changed || action.equals(_t("Blacklist Selected"))) {clearCaches();}
            }
            else {
                fail = true;
                message = _t("Invalid form submission, probably because you used the \"back\" or \"reload\" button on your browser. Please resubmit.") +
                          ' ' + _t("If the problem persists, verify that you have cookies enabled in your browser.");
            }
        }

        action = null;

        if (!message.isEmpty()) {message = styleMessage(message, fail);}
        return message;
    }

    /**
     * <p>Save notes for a destination.
     * @since 0.9.35
     */
    public void saveNotes() {
        if (action == null || !action.equals(_t("Save Notes")) ||
            destination == null || detail == null || isDirect() ||
            serial == null || !serial.equals(lastSerial)) {
            return;
        }
        Properties nsOptions = new Properties();
        List<Properties> propsList = new ArrayList<>(4);
        nsOptions.setProperty("list", getFileName());
        List<Destination> dests = getNamingService().lookupAll(detail, nsOptions, propsList);
        if (dests == null) {return;}
        for (int i = 0; i < dests.size(); i++) {
            if (!dests.get(i).toBase64().equals(destination)) {continue;}
            Properties props = propsList.get(i);
            if (notes != null && !notes.isEmpty()) {
                byte[] nbytes = DataHelper.getUTF8(notes);
                    if (nbytes.length > 255) { // violently truncate, possibly splitting a char
                    byte[] newbytes = new byte[255];
                    System.arraycopy(nbytes, 0, newbytes, 0, 255);
                    notes = DataHelper.getUTF8(newbytes);
                    // drop replacement char or split pair
                    int last = notes.length() - 1;
                    char lastc = notes.charAt(last);
                    if (lastc == (char) 0xfffd || Character.isHighSurrogate(lastc)) {
                        notes = notes.substring(0, last);
                    }
                }
                props.setProperty("notes", notes);
            } else {props.setProperty("notes", "");}

            props.setProperty("list", getFileName());
            String now = Long.toString(_context.clock().now());
            props.setProperty("m", now);
            if (dests.size() > 1) {
                // we don't have any API to update properties on a single dest
                // so remove and re-add
                getNamingService().remove(detail, dests.get(i), nsOptions);
                getNamingService().addDestination(detail, dests.get(i), props);
            } else {getNamingService().put(detail, dests.get(i), props);}
            clearCaches();
            return;
        }
    }

    /**
     * <p>Sets the hostname for lookup.
     * @param h the hostname to set
     */
    public void setH(String h) {this.detail = DataHelper.stripHTML(h);}

    /**
     * <p>Sets the notes for the destination.
     * @param n the notes to set
     * @since 0.9.35
     */
    public void setNofilter_notes(String n) {notes = n;}

    /**
     * <p>Lookup a single destination by hostname.
     * @return the AddressBean for the destination, or null if not found
     */
    public AddressBean getLookup() {
        if (this.detail == null) {return null;}
        if (isDirect()) {
            // go to some trouble to make this work for the published addressbook
            this.filter = this.detail.substring(0, 1);
            this.search = this.detail;
            // we don't want the messages, we just want to populate entries
            super.getLoadBookMessages();
            for (int i = 0; i < this.entries.length; i++) {
                if (this.search.equals(this.entries[i].getName())) {return this.entries[i];}
            }
            return null;
        }
        Properties nsOptions = new Properties();
        Properties outProps = new Properties();
        nsOptions.setProperty("list", getFileName());
        Destination dest = getNamingService().lookup(this.detail, nsOptions, outProps);
        if (dest == null) {return null;}
        AddressBean rv = new AddressBean(this.detail, dest);
        rv.setProperties(outProps);
        return rv;
    }

    /**
     * <p>Lookup all destinations for a hostname.
     * @return list of AddressBeans for all destinations, or null if not found
     * @since 0.9.26
     */
    public List<AddressBean> getLookupAll() {
        if (this.detail == null) {return null;}
        if (isDirect()) {
            AddressBean ab = getLookup(); // won't work for the published addressbook
            if (ab != null) {
                // Check if host is blacklisted
                BlacklistBean blacklist = new BlacklistBean();
                if (blacklist.isBlacklistedByAnyForm(this.detail)) {
                    return null;
                }
                return Collections.singletonList(ab);
            }
            return null;
        }
        Properties nsOptions = new Properties();
        List<Properties> propsList = new ArrayList<>(4);
        nsOptions.setProperty("list", getFileName());
        List<Destination> dests = getNamingService().lookupAll(this.detail, nsOptions, propsList);
        if (dests == null) {return null;}

        // Check if host is blacklisted
        BlacklistBean blacklist = new BlacklistBean();
        if (blacklist.isBlacklistedByAnyForm(this.detail)) {
            return null;
        }

        List<AddressBean> rv = new ArrayList<>(dests.size());
        for (int i = 0; i < dests.size(); i++) {
            AddressBean ab = new AddressBean(this.detail, dests.get(i));
            ab.setProperties(propsList.get(i));
            rv.add(ab);
        }
        return rv;
    }

    /**
     * <p>Export address book entries to a writer.
     * @param out the writer to export to
     * @throws IOException if an I/O error occurs
     * @since 0.9.20
     */
    public void export(Writer out) throws IOException {
        Properties searchProps = new Properties();
        // BlockfileNamingService requires the list property; others ignore it
        searchProps.setProperty("list", getFileName());
        // Phase 1: Server-side filtering via NamingService API
        // Only letter filters and search are applied here; status/category are client-side
        boolean sortByDate = "latest".equals(filter);
        if (filter != null && !sortByDate && !filter.equals("alive") && !filter.equals("dead") && category == null) {
            String startsAt = filter.equals("0-9") ? "[0-9]" : filter;
            searchProps.setProperty("startsWith", startsAt);
        }
        if (search != null && search.length() > 0) {
            searchProps.setProperty("search", search.toLowerCase(Locale.US));
        }

        // Query the naming service with server-side filters applied
        Map<String, Destination> allEntries = getNamingService().getEntries(searchProps);
        if (allEntries != null) {
            BlacklistBean blacklist = new BlacklistBean();
            // Phase 2: Client-side filtering (status, category, blacklist)
            for (Map.Entry<String, Destination> entry : allEntries.entrySet()) {
                String name = entry.getKey();
                Destination dest = entry.getValue();

                // Skip blacklisted entries; the destination is already known,
                // so no naming-service lookups are needed for the alternate forms
                if (blacklist.isBlacklisted(name, dest)) {
                    continue;
                }

                // Apply status filters (alive/dead) using cached ping results
                if (filter != null && filter.length() > 0 && !sortByDate) {
                    if (filter.equals("0-9")) {
                        char first = name.charAt(0);
                        if (first < '0' || first > '9') {continue;}
                    } else if (filter.equals("alive")) {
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
                        if (haveResult && !isAlive) {continue;}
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
                            continue;
                        }
                        if (!haveResult || !isDead) {continue;}
                    } else if (category == null && !name.toLowerCase(Locale.US).startsWith(filter.toLowerCase(Locale.US))) {
                        continue;
                    }
                }

                // Apply category filter
                if (category != null) {
                    String hostCategory = null;
                    try {
                        HostChecker hostChecker = HostCheckerBridge.getInstance();
                        if (hostChecker != null) {
                            hostCategory = hostChecker.getCategory(name);
                        }
                    } catch (Exception e) {
                        continue;
                    }
                    if (hostCategory == null || !category.equalsIgnoreCase(hostCategory)) {
                        continue;
                    }
                }

                // Entry passed all filters - write to output
                out.write(name);
                out.write('=');
                out.write(dest.toBase64());
                out.write('\n');
            }
        }
    }

    /**
     * <p>The uploaded file's name in the form the addressbook may store it. The name
     * is whatever the browser put in the multipart part, and the XSS request wrapper
     * never looks at a part name, so the value is escaped here, at the one write
     * path, before it becomes the entry's source property - the details page renders
     * that property as markup. Only the last element of a path is kept, because a
     * browser may send the whole path; control characters are dropped, because the
     * property is written into the addressbook file and re-read from it; and the name
     * is capped at {@link #MAX_UPLOAD_NAME} characters.
     * <p>
     * Package-visible for testing.
     *
     * @param filename the submitted file name, or null if the part carried none
     * @return the name to store, empty if the name held nothing storable, null only
     *         if the input was null
     * @since 0.9.72+
     */
    static String sanitizeUploadName(String filename) {
        if (filename == null) {return null;}
        int sep = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        if (sep >= 0) {filename = filename.substring(sep + 1);}
        StringBuilder buf = new StringBuilder(MAX_UPLOAD_NAME);
        for (int i = 0; i < filename.length() && buf.length() < MAX_UPLOAD_NAME; i++) {
            char c = filename.charAt(i);
            // above 0x7f is kept: a real file name may be internationalised
            if (c >= 0x20 && c != 0x7f) {buf.append(c);}
        }
        return DataHelper.escapeHTML(buf.toString().trim());
    }

    /**
     * <p>Import entries from a file upload.
     * @param wrequest the request wrapper containing the file
     * @return messages about the import operation
     * @throws IOException if an I/O error occurs
     * @since 0.9.40
     */
    public String importFile(RequestWrapper wrequest) throws IOException {
        InputStream in = wrequest.getInputStream("file");
        OutputStream out = null;
        File tmp = null;
        SingleFileNamingService sfns = null;
        try {
            // non-null but zero bytes if no file entered, don't know why
            // in.available() is not a reliable emptiness test for upload streams
            if (in == null) {
                fail = true;
                return styleMessage(_t("You must enter a file"), fail);
            }
            int first = in.read();
            if (first < 0) {
                fail = true;
                return styleMessage(_t("You must enter a file"), fail);
            }
            // copy to temp file
            tmp = new File(_context.getTempDir(), "susidns-import-" + _context.random().nextLong() + ".txt");
            out = new FileOutputStream(tmp);
            out.write(first);
            DataHelper.copy(in, out);
            in.close();
            in = null;
            out.close();
            out = null;
            // new SingleFileNamingService
            sfns = new SingleFileNamingService(_context, tmp.getAbsolutePath());
            // getEntries, copy over
            Map<String, Destination> entries = sfns.getEntries();
            int count = entries.size();
            if (count <= 0) {
                fail = true;
                return styleMessage(_t("No entries found in file"), fail);
            }
            else {
                NamingService service = getNamingService();
                int added = 0;
                int dup = 0;
                Properties nsOptions = new Properties();
                nsOptions.setProperty("list", getFileName());
                String now = Long.toString(_context.clock().now());
                nsOptions.setProperty("m", now);
                String filename = sanitizeUploadName(wrequest.getFilename("file"));
                if (filename != null && !filename.isEmpty()) {nsOptions.setProperty("s", _t("Imported from file {0}", filename));}
                else {nsOptions.setProperty("s", _t("Imported from file"));}
                for (Map.Entry<String, Destination> e : entries.entrySet()) {
                    String host = e.getKey();
                    Destination dest = e.getValue();
                    boolean ok = service.putIfAbsent(host, dest, nsOptions);
                    if (ok) {added++;}
                    else {dup++;}
                }
                StringBuilder buf = new StringBuilder(128);
                if (added > 0) {
                    buf.append(styleMessage(ngettext("Loaded {0} entry from file",
                                                     "Loaded {0} entries from file",
                                                     added), fail));
                }
                if (dup > 0) {
                    buf.append(styleMessage(ngettext("Skipped {0} duplicate entry from file",
                                                     "Skipped {0} duplicate entries from file",
                                                     dup), fail));
                }
                return buf.toString();
            }
        } catch (IOException ioe) {
            fail = true;
            return styleMessage(_t("Import from file failed") + " - " + ioe, fail);
        } finally {
            if (in != null) {
                try {in.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            if (out != null) {
                try {out.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            // shutdown SFNS
            if (sfns != null) {sfns.shutdown();}
            if (tmp != null) {tmp.delete();}
        }
    }

    /**
     * <p>Style a message for display in the UI.
     *
     * @param message the text for the messages paragraph, inserted verbatim and not escaped
     * @param fail true if the message indicates a failure
     * @return the styled HTML message
     * @since 0.9.40
     */
    private static String styleMessage(String message, boolean fail) {
        return "<p class=\"messages" + (fail ? " fail" : "") + "\">" + message + "</p>";
    }

    /**
     * <p>Check if the imagegen service is available.
     * @return true if imagegen is registered
     * @since 0.9.34
     */
    public boolean haveImagegen() {
        return _context.portMapper().isRegistered("imagegen");
    }
}
