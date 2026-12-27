/*
 * free (adj.): unencumbered; not under the control of others
 * Written by mihi in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */
package net.i2p.client.naming;

import net.i2p.I2PAppContext;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Log;

import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * <p>Naming services create a subclass of this class.
 */
public abstract class NamingService {

    /** <p>The logger. */
    protected final Log _log;
    /** <p>The app context. */
    protected final I2PAppContext _context;
    /** <p>The listeners. */
    protected final Set<NamingServiceListener> _listeners;
    /** <p>The updaters. */
    protected final Set<NamingServiceUpdater> _updaters;

    /** <p>What classname should be used as the naming service impl? */
    public static final String PROP_IMPL = "i2p.naming.impl";

    /** <p>Naming service used when the property is unset. */
    private static final String DEFAULT_IMPL = "net.i2p.router.naming.BlockfileNamingService";
    /** <p>The previous default, still accepted. */
    private static final String OLD_DEFAULT_IMPL = "net.i2p.client.naming.BlockfileNamingService";
    /** <p>Service tried when the configured one fails. */
    private static final String BACKUP_IMPL = "net.i2p.client.naming.HostsTxtNamingService";

    /**
     * <p>The naming service should only be constructed and accessed through the
     * application context.  This constructor should only be used by the
     * appropriate application context itself.
     *
     * @param context the application context
     */
    protected NamingService(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(getClass());
        _listeners = new CopyOnWriteArraySet<>();
        _updaters = new CopyOnWriteArraySet<>();
    }

    /**
     * <p>Look up a hostname.
     *
     * @param hostname the host name to resolve, which may be a hostname,
                   an IPv4 address, or a Base 32 address
     * @return the Destination for this hostname, or
     *         <code>null</code> if name is unknown.
     */
    public Destination lookup(String hostname) {
        return lookup(hostname, null, null);
    }

    /**
     * <p>Reverse lookup a destination.
     * This implementation returns reverseLookup(dest, null).
     *
     * @param dest non-null destination to look up
     * @return a hostname for this Destination, or <code>null</code>
     *         if none is known. It is safe for subclasses to always return
     *         <code>null</code> if no reverse lookup is possible.
     */
    public String reverseLookup(Destination dest) {
        return reverseLookup(dest, null);
    }

    /**
     * <p>Reverse lookup a hash.
     * This implementation returns null.
     * Subclasses implementing reverse lookups should override.
     *
     * @param h non-null hash to look up
     * @return a hostname for this hash, or <code>null</code>
     *         if none is known. It is safe for subclasses to always return
     *         <code>null</code> if no reverse lookup is possible.
     */
    public String reverseLookup(Hash h) {
        return null;
    }

    /**
     * <p>If the hostname is a valid Base64 encoded destination, return the
     * decoded Destination. Useful as a "fallback" in custom naming
     * implementations.
     * This is misnamed as it isn't a "lookup" at all, but
     * a simple conversion from a Base64 string to a Destination.
     *
     * @param hostname 516+ character Base 64
     * @return Destination or null on error
     */
    protected Destination lookupBase64(String hostname) {
        try {
            Destination result = new Destination();
            result.fromBase64(hostname);
            return result;
        } catch (DataFormatException dfe) {
            // The hostname is 516+ characters of base64 - too long for a log row and
            // not a hash, so the row reports its length instead. No trace: the frames
            // are the decoder's, and its words say what was wrong with the text.
            if (_log.shouldWarn())
                _log.warn("Decoding a base64 destination failed -> Trying the next naming service" +
                          "\n* Length: " + hostname.length() + "B" + Log.errorWords(dfe));
            return null;
        }
    }

    /**
     * <p>Returns a string representation of this naming service.
     *
     * @return the class simple name
     */
    @Override
    public String toString() {
        return getClass().getSimpleName();
    }

    ///// New API Starts Here

    /**
     * <p>The name of this naming service.
     *
     * @return Class simple name by default
     * @since 0.8.7
     */
    public String getName() {
        return getClass().getSimpleName();
    }

    /**
     * <p>Warning - unimplemented in any subclass.
     * Returns null always.
     *
     * @return NamingService-specific options or null
     * @since 0.8.7
     */
    public Properties getConfiguration() {
        return new Properties();
    }

    /**
     * <p>Warning - unimplemented in any subclass.
     * Returns true always.
     *
     * @param p the properties to set
     * @return always true; the properties are ignored
     * @since 0.8.7
     */
    public boolean setConfiguration(Properties p) {
        return true;
    }

    /**
     * <p>For daisy chaining (MetaNamingService).
     * This implementation returns null.
     * Subclasses implementing chaining should override.
     *
     * @return chained naming services or null
     * @since 0.8.7
     */
    public List<NamingService> getNamingServices() {
        return Collections.emptyList();
    }

    /**
     * <p>This implementation returns null.
     * Subclasses implementing chaining should override.
     *
     * @return parent naming service or null if this is the root
     * @since 0.8.7
     */
    public NamingService getParent() {
        return null;
    }

    /**
     * <p>Only for chaining-capable NamingServices. Add to end of the list.
     *
     * @param ns the naming service to add
     * @return as {@link #addNamingService(NamingService, boolean)} with head false
     * @since 0.8.7
     */
    public boolean addNamingService(NamingService ns) {
        return addNamingService(ns, false);
    }

    /**
     * <p>Only for chaining-capable NamingServices.
     * This implementation returns false.
     * Subclasses implementing chaining should override.
     *
     * @param ns the naming service to add
     * @param head true to prepend to the chain, false to append
     * @return true if ns was chained in; this base implementation always returns false
     * @since 0.8.7
     */
    public boolean addNamingService(NamingService ns, boolean head) {
        return false;
    }

    /**
     * <p>Only for chaining-capable NamingServices.
     * This implementation returns false.
     * Subclasses implementing chaining should override.
     *
     * @param ns the naming service to remove
     * @return true if ns was chained out; this base implementation always returns false
     * @since 0.8.7
     */
    public boolean removeNamingService(NamingService ns) {
        return false;
    }

    /**
     * <p>The number of entries in this naming service.
     *
     * @return number of entries or -1 if unknown
     * @since 0.8.7
     */
    public int size() {
        return size(null);
    }

    /**
     * <p>This implementation returns -1.
     * Most subclasses should override.
     *
     * @param options NamingService-specific, can be null
     * @return number of entries (matching the options if non-null) or -1 if unknown
     * @since 0.8.7
     */
    public int size(Properties options) {
        return -1;
    }

    /**
     * <p>Warning - This obviously brings the whole database into memory,
     * so use is discouraged.
     *
     * @return every stored hostname mapped to its Destination
     *         or empty Map if none;
     *         Returned Map is not necessarily sorted, implementation dependent
     *
     * @since 0.8.7
     */
    public Map<String, Destination> getEntries() {
        return getEntries(null);
    }

    /**
     * <p>Warning - This will bring the whole database into memory
     * if options is null, empty, or unsupported, use with caution.
     *
     * @param options NamingService-specific, can be null
     * @return all mappings (matching the options if non-null)
     *         or empty Map if none;
     *         Returned Map is not necessarily sorted, implementation dependent
     *
     * @since 0.8.7
     */
    public Map<String, Destination> getEntries(Properties options) {
        return Collections.emptyMap();
    }

    /**
     * <p>This may be more or less efficient than {@link #getEntries()},
     * depending on the implementation.
     * Warning - This will bring the whole database into memory
     * if options is null, empty, or unsupported, use with caution.
     * <p>
     * This implementation calls getEntries(options) and returns a SortedMap.
     * Subclasses should override if they store base64 natively.
     *
     * @param options NamingService-specific, can be null
     * @return all mappings (matching the options if non-null)
     *         or empty Map if none;
     *         Returned Map is not necessarily sorted, implementation dependent
     *
     * @since 0.8.7, implemented in 0.9.20
     */
    public Map<String, String> getBase64Entries(Properties options) {
        Map<String, Destination> entries = getEntries(options);
        if (entries.size() <= 0) return Collections.emptyMap();
        Map<String, String> rv = new TreeMap<>();
        for (Map.Entry<String, Destination> e : entries.entrySet()) {
            rv.put(e.getKey(), e.getValue().toBase64());
        }
        return rv;
    }

    /**
     * <p>Export in a hosts.txt format.
     * Output is not necessarily sorted, implementation dependent.
     * Output may or may not contain comment lines, implementation dependent.
     * Caller must close writer.
     * <p>
     * This implementation calls {@link #getBase64Entries}.
     * Subclasses should override if they store in a hosts.txt format natively.
     *
     * @param out the writer to export to
     * @throws IOException if an I/O error occurs
     * @since 0.9.20
     */
    public void export(Writer out) throws IOException {
        export(out, null);
    }

    /**
     * <p>Export in a hosts.txt format.
     * Output is not necessarily sorted, implementation dependent.
     * Output may or may not contain comment lines, implementation dependent.
     * Caller must close writer.
     * <p>
     * This implementation calls getBase64Entries(options).
     * Subclasses should override if they store in a hosts.txt format natively.
     *
     * @param out the writer to export to
     * @param options NamingService-specific, can be null
     * @throws IOException if an I/O error occurs
     * @since 0.9.20
     */
    public void export(Writer out, Properties options) throws IOException {
        Map<String, String> entries = getBase64Entries(options);
        out.write("# Address book: ");
        out.write(getName());
        if (options != null) {
            String list = options.getProperty("list");
            if (list != null) out.write(" (" + list + ')');
        }
        final String nl = System.getProperty("line.separator", "\n");
        out.write(nl);
        int sz = entries.size();
        if (sz <= 0) {
            out.write("# No entries");
            out.write(nl);
            return;
        }
        out.write("# Exported: ");
        out.write(Instant.now().toString());
        out.write(nl);
        if (sz > 1) {
            out.write("# " + sz + " entries");
            out.write(nl);
        }
        for (Map.Entry<String, String> e : entries.entrySet()) {
            out.write(e.getKey());
            out.write('=');
            out.write(e.getValue());
            out.write(nl);
        }
    }

    /**
     * <p>All known hostnames.
     *
     * @return all known hostnames or empty Set if none;
     *         Returned Set is not necessarily sorted, implementation dependent
     *
     * @since 0.8.7
     */
    public Set<String> getNames() {
        return getNames(null);
    }

    /**
     * <p>All known hostnames matching the specified options.
     *
     * @param options NamingService-specific, can be null
     * @return all known hostnames (matching the options if non-null)
     *         or empty Set if none;
     *         Returned Set is not necessarily sorted, implementation dependent
     *
     * @since 0.8.7
     */
    public Set<String> getNames(Properties options) {
        return Collections.emptySet();
    }

    /**
     * <p>Add a hostname and Destination to the addressbook.
     * Overwrites old entry if it exists.
     * See also {@link #putIfAbsent} and update().
     *
     * @param hostname the host name to map to the destination, overwriting any existing entry
     * @param d the destination for the hostname
     * @return true if the entry was stored
     * @since 0.8.7
     */
    public boolean put(String hostname, Destination d) {
        return put(hostname, d, null);
    }

    /**
     * <p>Add a hostname and Destination to the addressbook.
     * Overwrites old entry if it exists.
     * See also putIfAbsent() and {@link #update}.
     *
     * @param hostname the host name to map to the destination, overwriting any existing entry
     * @param d the destination for the hostname
     * @param options NamingService-specific, can be null
     * @return true if the entry was stored; this base implementation always
     *         returns false
     * @since 0.8.7
     */
    public boolean put(String hostname, Destination d, Properties options) {
        return false;
    }

    /**
     * <p>Add a hostname and Destination to the addressbook.
     * Fails if entry previously exists.
     * See also put() and update().
     *
     * @param hostname the host name to map to the destination, which must not already be present
     * @param d the destination for the hostname
     * @return true if no entry existed and the new one was stored
     * @since 0.8.7
     */
    public boolean putIfAbsent(String hostname, Destination d) {
        return putIfAbsent(hostname, d, null);
    }

    /**
     * <p>Add a hostname and Destination to the addressbook.
     * Fails if entry previously exists.
     * See also put() and update().
     *
     * @param hostname the host name to map to the destination, which must not already be present
     * @param d the destination for the hostname
     * @param options NamingService-specific, can be null
     * @return true if no entry existed and the new one was stored; this base
     *         implementation always returns false
     * @since 0.8.7
     */
    public boolean putIfAbsent(String hostname, Destination d, Properties options) {
        return false;
    }

    /**
     * <p>Put all the entries, each with the given options.
     * This implementation calls put() for each entry.
     * Subclasses may override if a more efficient implementation is available.
     *
     * @param entries host name to Destination mappings to add, one put() per entry
     * @param options NamingService-specific, can be null
     * @return total success, or false if any put failed
     * @since 0.8.7
     */
    public boolean putAll(Map<String, Destination> entries, Properties options) {
        boolean rv = true;
        for (Map.Entry<String, Destination> entry : entries.entrySet()) {
            if (!put(entry.getKey(), entry.getValue(), options)) rv = false;
        }
        return rv;
    }

    /**
     * <p>Fails if entry did not previously exist.
     * Warning - unimplemented in any subclass.
     * This implementation returns false.
     *
     * @param hostname the host name whose existing entry is to be updated
     * @param d may be null if only options are changing
     * @param options NamingService-specific, can be null
     * @return true if an existing entry was updated; this base implementation
     *         always returns false
     * @since 0.8.7
     */
    public boolean update(String hostname, Destination d, Properties options) {
        return false;
    }

    /**
     * <p>Delete the entry.
     *
     * @param hostname the host name whose entry is to be deleted
     * @return true if removed successfully, false on error or if it did not exist
     * @since 0.8.7
     */
    public boolean remove(String hostname) {
        return remove(hostname, (Properties) null);
    }

    /**
     * <p>Delete the entry.
     *
     * @param hostname the host name whose entry is to be deleted
     * @param options NamingService-specific, can be null
     * @return true if removed successfully, false on error or if it did not exist
     * @since 0.8.7
     */
    public boolean remove(String hostname, Properties options) {
        return false;
    }

    /**
     * <p>Ask any registered updaters to update now.
     *
     * @param options NamingService- or updater-specific, may be null
     * @since 0.8.7
     */
    public void requestUpdate(Properties options) {
        for (NamingServiceUpdater nsu : _updaters) {
            nsu.update(options);
        }
    }

    /**
     * <p>Register a listener for naming service changes.
     *
     * @param nsl the listener to register
     * @since 0.8.7
     */
    public void registerListener(NamingServiceListener nsl) {
        _listeners.add(nsl);
    }

    /**
     * <p>Unregister a listener for naming service changes.
     *
     * @param nsl the listener to unregister
     * @since 0.8.7
     */
    public void unregisterListener(NamingServiceListener nsl) {
        _listeners.remove(nsl);
    }

    /**
     * <p>Register an updater for the naming service.
     *
     * @param nsu the updater to register
     * @since 0.8.7
     */
    public void registerUpdater(NamingServiceUpdater nsu) {
        _updaters.add(nsu);
    }

    /**
     * <p>Unregister an updater for the naming service.
     *
     * @param nsu the updater to unregister
     * @since 0.8.7
     */
    public void unregisterUpdater(NamingServiceUpdater nsu) {
        _updaters.remove(nsu);
    }

    /**
     * <p>Same as lookup(hostname) but with in and out options
     * Note that whether this (and lookup(hostname)) resolve Base 32 addresses
     * in the form {52 chars}.b32.i2p is NamingService-specific.
     *
     * @param hostname the host name to resolve, which may be a hostname,
                   an IPv4 address, or a Base 32 address
     * @param lookupOptions input parameter, NamingService-specific, can be null
     * @param storedOptions output parameter, NamingService-specific, any stored properties will be added if non-null
     * @return dest or null
     * @since 0.8.7
     */
    public abstract Destination lookup(String hostname, Properties lookupOptions, Properties storedOptions);

    /**
     * <p>Same as reverseLookup(dest) but with options
     * This implementation returns null.
     * Subclasses implementing reverse lookups should override.
     *
     * @param d non-null destination to look up
     * @param options NamingService-specific, can be null
     * @return hostname or null
     * @since 0.8.7
     */
    public String reverseLookup(Destination d, Properties options) {
        return null;
    }

    /**
     * <p>Lookup a Base 32 address. This may require the router to fetch the LeaseSet,
     * which may take quite a while.
     * This implementation returns null.
     * See also lookup(Hash, int).
     *
     * @param hostname must be {52 chars}.b32.i2p
     * @param timeout in seconds; &lt;= 0 means use router default
     * @return dest or null
     * @since 0.8.7
     */
    public Destination lookupBase32(String hostname, int timeout) {
        return null;
    }

    /**
     * <p>Same as {@link #lookupBase32} but with the SHA256 Hash precalculated
     * This implementation returns null.
     *
     * @param hash the hash to look up
     * @param timeout in seconds; &lt;= 0 means use router default
     * @return dest or null
     * @since 0.8.7
     */
    public Destination lookup(Hash hash, int timeout) {
        return null;
    }

    /**
     * <p>Parent will call when added.
     * If this is the root naming service, the core will start it.
     * Should not be called by others.
     *
     * @since 0.8.7
     */
    public void start() {}

    /**
     * <p>Parent will call when removed.
     * If this is the root naming service, the core will stop it.
     * Should not be called by others.
     *
     * @since 0.8.7
     */
    public void shutdown() {}

    //// End New API

    //// Begin new API for multiple Destinations

    /**
     * <p>For NamingServices that support multiple Destinations for a single hostname,
     * return all of them.
     * <p>
     * It is recommended that the returned list is in order of priority, highest-first,
     * but this is NamingService-specific.
     * <p>
     * Not recommended for resolving Base 32 addresses;
     * whether this does resolve Base 32 addresses
     * in the form {52 chars}.b32.i2p is NamingService-specific.
     *
     * @param hostname the host name to resolve, for which every known destination is returned
     * @return non-empty List of Destinations, or null if nothing found
     * @since 0.9.26
     */
    public List<Destination> lookupAll(String hostname) {
        return lookupAll(hostname, null, null);
    }

    /**
     * <p>
     * For NamingServices that support multiple Destinations and Properties for a single hostname,
     * return all of them.
     * <p>
     * It is recommended that the returned list is in order of priority, highest-first,
     * but this is NamingService-specific.
     * <p>
     * If storedOptions is non-null, it must be a List that supports null entries.
     * If the returned value (the List of Destinations) is non-null,
     * the same number of Properties objects will be added to storedOptions.
     * If no properties were found for a given Destination, the corresponding
     * entry in the storedOptions list will be null.
     * <p>
     * Not recommended for resolving Base 32 addresses;
     * whether this does resolve Base 32 addresses
     * in the form {52 chars}.b32.i2p is NamingService-specific.
     * <p>
     * This implementation simply calls {@link #lookup}.
     * Subclasses implementing multiple destinations per hostname should override.
     *
     * @param hostname the host name to resolve, for which every known destination is returned
     * @param lookupOptions input parameter, NamingService-specific, may be null
     * @param storedOptions output parameter, NamingService-specific, any stored properties will be added if non-null
     * @return non-empty List of Destinations, or null if nothing found
     * @since 0.9.26
     */
    public List<Destination> lookupAll(String hostname, Properties lookupOptions, List<Properties> storedOptions) {
        Properties props = storedOptions != null ? new Properties() : null;
        Destination d = lookup(hostname, lookupOptions, props);
        List<Destination> rv;
        if (d != null) {
            rv = Collections.singletonList(d);
            if (storedOptions != null) storedOptions.add(props.isEmpty() ? null : props);
        } else {
            rv = null;
        }
        return rv;
    }

    /**
     * <p>Add a Destination to an existing hostname's entry in the addressbook.
     *
     * @param hostname the host name whose existing entry is to be extended
     * @param d the destination to add
     * @return true if d was added to the hostname's entry
     * @since 0.9.26
     */
    public boolean addDestination(String hostname, Destination d) {
        return addDestination(hostname, d, null);
    }

    /**
     * <p>Add a Destination to an existing hostname's entry in the addressbook.
     * This implementation simply calls putIfAbsent().
     * Subclasses implementing multiple destinations per hostname should override.
     *
     * @param hostname the host name whose existing entry is to be extended
     * @param d the destination to add
     * @param options NamingService-specific, may be null
     * @return as putIfAbsent(), so d is added only when the hostname has no
     *         entry yet
     * @since 0.9.26
     */
    public boolean addDestination(String hostname, Destination d, Properties options) {
        return putIfAbsent(hostname, d, options);
    }

    /**
     * <p>Remove a hostname's entry only if it contains the Destination d.
     * If the NamingService supports multiple Destinations per hostname,
     * and this is the only Destination, removes the entire entry.
     * If additional Destinations remain, it only removes the
     * specified Destination from the entry.
     *
     * @param hostname the host name whose entry holds the destination to remove
     * @param d the destination that must be present
     * @return true if entry containing d was successfully removed.
     * @since 0.9.26
     */
    public boolean remove(String hostname, Destination d) {
        return remove(hostname, d, null);
    }

    /**
     * <p>Remove a hostname's entry only if it contains the Destination d.
     * If the NamingService supports multiple Destinations per hostname,
     * and this is the only Destination, removes the entire entry.
     * If additional Destinations remain, it only removes the
     * specified Destination from the entry.
     * <p>
     * This implementation simply calls lookup() and {@link #remove}.
     * Subclasses implementing multiple destinations per hostname,
     * or with more efficient implementations, should override.
     * Fails if entry previously exists.
     *
     * @param hostname the host name whose entry holds the destination to remove
     * @param d the destination that must be present
     * @param options NamingService-specific, may be null
     * @return true if entry containing d was successfully removed.
     * @since 0.9.26
     */
    public boolean remove(String hostname, Destination d, Properties options) {
        Destination old = lookup(hostname, options, null);
        if (!d.equals(old)) return false;
        return remove(hostname, options);
    }

    /**
     * <p>Reverse lookup a hash.
     * This implementation returns the result from reverseLookup, or null.
     * Subclasses implementing reverse lookups should override.
     *
     * @param h non-null
     * @return a non-empty list of hostnames for this hash, or <code>null</code>
     *         if none is known. It is safe for subclasses to always return
     *         <code>null</code> if no reverse lookup is possible.
     *
     * @since 0.9.26
     */
    public List<String> reverseLookupAll(Hash h) {
        String s = reverseLookup(h);
        return (s != null) ? Collections.singletonList(s) : null;
    }

    /**
     * <p>Reverse lookup a destination
     * This implementation returns reverseLookupAll(dest, null).
     *
     * @param dest non-null destination to look up
     * @return a non-empty list of hostnames for this Destination, or <code>null</code>
     *         if none is known. It is safe for subclasses to always return
     *         <code>null</code> if no reverse lookup is possible.
     *
     * @since 0.9.26
     */
    public List<String> reverseLookupAll(Destination dest) {
        return reverseLookupAll(dest, null);
    }

    /**
     * <p>Same as reverseLookupAll(dest) but with options
     * This implementation returns the result from reverseLookup, or null.
     * Subclasses implementing reverse lookups should override.
     *
     * @param d non-null
     * @param options NamingService-specific, can be null
     * @return a non-empty list of hostnames for this Destination, or <code>null</code>
     * @since 0.9.26
     */
    public List<String> reverseLookupAll(Destination d, Properties options) {
        String s = reverseLookup(d, options);
        return (s != null) ? Collections.singletonList(s) : null;
    }

    //// End new API for multiple Destinations

    /**
     * <p>Is this an i2p hostname?
     * <p>
     * ref: https://www.rfc-editor.org/rfc/rfc9476.html
     *
     * @param hostname non-null
     * @return true if hostname (case insensitive) ends with .i2p or .i2p.alt
     * @since 0.9.66
     */
    public static boolean isI2PHost(String hostname) {
        String lc = hostname.toLowerCase(Locale.US);
        return lc.endsWith(".i2p") || lc.endsWith(".i2p.alt");
    }

    /**
     * <p>Is this a b32 hostname?
     * Does NOT validate the base32 part except for length.
     * <p>
     * ref: https://www.rfc-editor.org/rfc/rfc9476.html
     *
     * @param hostname non-null
     * @return true if hostname (case insensitive) ends with .b32.i2p or .b32.i2p.alt
     *         and is long enough. May or may not be blinded.
     *
     * @since 0.9.66
     */
    public static boolean isB32Host(String hostname) {
        int len = hostname.length();
        if (len < 60) return false;
        String lc = hostname.toLowerCase(Locale.US);
        return lc.endsWith(".b32.i2p") || (len >= 64 && lc.endsWith(".b32.i2p.alt"));
    }

    /**
     * <p>Is this a blinded ("b33") hostname?
     * Does NOT validate the base32 part except for length.
     * See {@link net.i2p.crypto.Blinding#decode} for full validation.
     * <p>
     * ref: https://www.rfc-editor.org/rfc/rfc9476.html
     *
     * @param hostname non-null
     * @return true if hostname (case insensitive) ends with .b32.i2p or .b32.i2p.alt
     * and is long enough.
     *
     * @since 0.9.66
     */
    public static boolean isBlindedHost(String hostname) {
        int len = hostname.length();
        if (len < 64) return false;
        String lc = hostname.toLowerCase(Locale.US);
        return lc.endsWith(".b32.i2p") || (len >= 68 && lc.endsWith(".b32.i2p.alt"));
    }

    /**
     * <p>WARNING - for use by {@link I2PAppContext} only - others must use
     * {@link net.i2p.I2PAppContext#namingService}.
     *
     * <p>
     * Create a naming service instance, choosing the implementation from the
     * "{@code i2p.naming.impl}" system property (defaulting to the router or client
     * implementation according to the context type). This is a factory, not a
     * cache: every call constructs and returns a new instance, and no
     * deduplication happens here. {@link net.i2p.I2PAppContext#namingService} owns the
     * single instance per context, so call this at most once per context.
     *
     * @param context the application context
     * @return a new NamingService instance
     * @throws RuntimeException if the naming service cannot be loaded
     */
    public static final synchronized NamingService createInstance(I2PAppContext context) {
        NamingService instance = null;
        String dflt = context.isRouterContext() ? DEFAULT_IMPL : BACKUP_IMPL;
        String impl = context.getProperty(PROP_IMPL, dflt);
        if (impl.equals(OLD_DEFAULT_IMPL)) impl = dflt;
        try {
            Class<?> cls = Class.forName(impl);
            Constructor<?> con = cls.getConstructor(I2PAppContext.class);
            instance = (NamingService) con.newInstance(context);
        } catch (Exception ex) {
            Log log = context.logManager().getLog(NamingService.class);
            // Blockfile may throw RuntimeException but HostsTxt won't
            if (!impl.equals(BACKUP_IMPL)) {
                log.error("Cannot load naming service " + impl + ", using HostsTxtNamingService", ex);
                instance = new HostsTxtNamingService(context);
            } else {
                log.error("Cannot load naming service " + impl + ", only .b32.i2p lookups will succeed", ex);
                instance = new DummyNamingService(context);
            }
        }
        return instance;
    }
}
