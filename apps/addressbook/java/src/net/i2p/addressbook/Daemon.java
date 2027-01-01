// License: MIT. See docs/LICENSES.md
package net.i2p.addressbook;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.client.naming.HostTxtEntry;
import net.i2p.client.naming.NamingService;
import net.i2p.client.naming.SingleFileNamingService;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;
import net.i2p.util.FileUtil;
import net.i2p.util.OrderedProperties;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SystemVersion;

/**
 * <p>Main class of addressbook.  Performs updates, and runs the main loop.
 * As of 0.9.30, package private, run with {@link DaemonThread}.
 *
 */
public class Daemon {
    /**
     * <p>Constructor. The subscription sources are static defaults, so a bare
     * instance is what DaemonThread runs; the loop is driven by start().
     */
    public Daemon() {}

    /** <p>Version string. */
    public static final String VERSION = "2.0.4";
    /** <p>Cleared to stop the subscription checks. */
    private volatile boolean _running;
    /** <p>Checks the hosts the service will answer for. */
    private static HostChecker hostChecker;
    /**
     * <p>The router's log for the daemon's own failures. The host checker's lifecycle
     * used to be written to a file of its own beside the data directory; the
     * checker logs through the log manager, so that file was only ever a second copy
     * of what the router log already holds.
     */
    private final net.i2p.util.Log _log = I2PAppContext.getGlobalContext().logManager().getLog(Daemon.class);

    /** <p>Config key naming the addressbook's log file. */
    public static final String LOG_FILE_PROP = "log";

    /**
     * <p>The addressbook log file's name, used when the config does not name one.
     * It is a name, not a path - the log directory supplies the directory.
     */
    public static final String DEFAULT_LOG_FILE = "addressbook.log";

    /**
     * <p>The addressbook's log file: the one the daemon writes and the console's
     * addressbook log page reads. The configured value names the file and the log
     * directory supplies the directory, so a value that carries a directory of its
     * own - the <code>log.txt</code> that used to sit in the addressbook directory
     * - is reduced to its name.
     *
     * @param ctx the context whose log directory holds the log
     * @param name the configured log file name
     * @return the log file, which may not exist yet
     * @since 0.9.72+
     */
    public static File logFile(I2PAppContext ctx, String name) {
        return new File(ctx.getLogDir(), new File(name).getName());
    }
    /** <p>Subscriptions added on a first run. Keep in step with SubscriptionBean. */
    private static final String DEFAULT_SUB = "http://stats.i2p/cgi-bin/newhosts.txt" + "\n" +
                                              "http://skank.i2p/hosts.txt" + "\n" +
                                              "http://notbob.i2p/hosts.txt";
    /**
     * <p>The single-host subscription that releases before 0.9.12 used to ship as
     * the hardcoded default. It is retained only so ConfigParser can recognize
     * and drop the entry when migrating an old config file to the multi-host
     * DEFAULT_SUB list.
     *
     * @since 0.9.12
     */
    static final String OLD_DEFAULT_SUB = "http://www.i2p2.i2p/hosts.txt";
    /**
     * <p>Any properties we receive from the subscription, we store to the
     * addressbook with this prefix, so it knows it's part of the signature.
     * This is also chosen so that it can't be spoofed.
     */
    private static final String RCVD_PROP_PREFIX = "=";


    /**
     * <p>Update the router and published address books using remote data from the
     * subscribed address books listed in subscriptions.
     *
     * @param master
     *               The master AddressBook. This address book is never overwritten, so it is safe
     *               for the user to write to. It is only merged to the published addressbook. May be null.
     *
     * @param router
     *               The router AddressBook. This is the address book read by client applications.
     *
     * @param published
     *                  The published AddressBook. This address book is published on the user's eepsite
     *                  so that others may subscribe to it. May be null. If non-null, overwrite with the
     *                  new addressbook.
     *
     * @param subscriptions
     *                      A SubscriptionList listing the remote address books to update from.
     *
     * @param log
     *            The log to write changes and conflicts to. May be null.
     */
    public static void update(AddressBook master, AddressBook router,
        File published, SubscriptionList subscriptions, Log log) {
        for (AddressBook book : subscriptions) {router.merge(book, false, log);} // yes, the EepGet fetch() is done in next()
        router.write();
        if (published != null) {
            if (master != null) {router.merge(master, true, null);}
            router.write(published);
        }
        subscriptions.write();
    }

    /**
     * <p>Update the router and published address books using remote data from the
     * subscribed address books listed in subscriptions.
     * Merging of the "master" addressbook is NOT supported.
     *
     * @param router
     *               The NamingService to update, generally the root NamingService from the context.
     *
     * @param published
     *                  The published AddressBook. This address book is published on the user's eepsite
     *                  so that others may subscribe to it. May be null. If non-null, overwrite with the
     *                  new addressbook.
     *
     * @param subscriptions
     *                      A SubscriptionList listing the remote address books to update from.
     *
     * @param log
     *            The log to write changes and conflicts to. May be null.
     * @since 0.8.7
     */
    public static void update(NamingService router, File published, SubscriptionList subscriptions, Log log) {
        /*
         * If the NamingService is a database, we look up as we go.
         * If it is a text file, we do things differently, to avoid O(n**2) behavior
         * when scanning large subscription results (i.e. those that return the whole file, not just the new entries) -
         * we load all the known hostnames into a Set one time.
         * This also has the advantage of not flushing the NamingService's LRU cache.
         */
        String nsClass = router.getClass().getSimpleName();
        boolean isTextFile = "HostsTxtNamingService".equals(nsClass) || "SingleFileNamingService".equals(nsClass);
        Set<String> knownNames;
        if (isTextFile) {
            // load the hostname set
            Properties opts = new Properties();
            opts.setProperty("file", "hosts.txt");
            knownNames = router.getNames(opts);
        } else {knownNames = null;}
        NamingService publishedNS;
        if (published != null) {
            publishedNS = new SingleFileNamingService(I2PAppContext.getGlobalContext(), published.getAbsolutePath());
        } else {publishedNS = null;}

        Iterator<AddressBook> iter = subscriptions.iterator();
        while (iter.hasNext()) { // yes, the EepGet fetch() is done in next()
            AddressBook addressbook = iter.next();
            Iterator<Map.Entry<String, HostTxtEntry>> iter2 = addressbook.iterator();
            try {
                update(router, knownNames, publishedNS, addressbook, iter2, log);
            } finally {
                if (iter2 instanceof HostTxtIterator) {((HostTxtIterator) iter2).close();}
                addressbook.delete();
            }
        }  // subscriptions
        subscriptions.write();
    }

    /**
     * <p>Add, update or remove subscriptions in the router naming service.
     *
     * @param router the router's naming service to add, change or delete entries in
     * @param knownNames only non-null if router book is a text file
     * @param publishedNS only non-null if we have a published address book
     * @param addressbook the source addressbook, used only to name it in log messages
     * @param iter iterator over the subscription entries to apply
     * @param log where to log progress, or null for no logging
     * @since 0.9.33 split out from above
     */
    private static void update(NamingService router, Set<String> knownNames,
                               NamingService publishedNS, AddressBook addressbook,
                               Iterator<Map.Entry<String, HostTxtEntry>> iter, Log log) {
            int old = 0;
            int nnew = 0;
            int invalid = 0;
            int conflict = 0;
            int total = 0;
            int deleted = 0;
            while(iter.hasNext()) {
                Map.Entry<String, HostTxtEntry> entry = iter.next();
                total++;
                // may be null for 'remove' entries
                String key = entry.getKey();
                boolean isKnown;
                Destination oldDest;
                if (knownNames != null) {
                    isKnown = key != null ? knownNames.contains(key) : false;
                    oldDest = null;
                } else {
                    oldDest = key != null ? router.lookup(key) : null;
                    isKnown = oldDest != null;
                }
                try {
                    HostTxtEntry he = entry.getValue();
                    Properties hprops = he.getProps();
                    boolean mustValidate = hprops != null;
                    String action = hprops != null ? hprops.getProperty(HostTxtEntry.PROP_ACTION) : null;
                    if (key == null && !he.hasValidRemoveSig()) {
                        if (log != null) {
                            log.append("Bad signature of action " + action + " for key " +
                                       (hprops != null ? hprops.getProperty(HostTxtEntry.PROP_NAME) : "null") +
                                       ". [" + addressbook.getLocation() + "]");
                        }
                        invalid++;
                    } else if (key != null && mustValidate && !he.hasValidSig()) {
                        if (log != null) {
                            log.append("Bad signature of action " + action + " for key " + key +
                                       ". [" + addressbook.getLocation() + "]");
                        }
                        invalid++;
                    } else if (action != null || !isKnown) {
                        if (key != null && AddressBook.isValidKey(key)) {
                            Destination dest = new Destination(he.getDest());
                            Properties props = new OrderedProperties();
                            props.setProperty("s", addressbook.getLocation());
                            boolean allowExistingKeyInPublished = false;
                            if (mustValidate) {
                                // sig checked above
                                props.setProperty("v", "true");
                            }
                            if (hprops != null) {
                                // merge in all the received properties
                                for (Map.Entry<Object, Object> e : hprops.entrySet()) {
                                    // Add prefix to indicate received property
                                    props.setProperty(RCVD_PROP_PREFIX + e.getKey(), (String) e.getValue());
                                }
                            }
                            if (action != null) {
                                // Process commands. hprops is non-null.
                                // Must handle isKnown in each case.
                                if (action.equals(HostTxtEntry.ACTION_ADDDEST)) {
                                    // Add an alternate destination (new crypto) for existing hostname
                                    // Requires new NamingService support if the key exists
                                    String polddest = hprops.getProperty(HostTxtEntry.PROP_OLDDEST);
                                    if (polddest != null) {
                                        Destination pod = new Destination(polddest);
                                        List<Destination> pod2 = router.lookupAll(key);
                                        if (pod2 == null) {
                                            // we didn't know it before, so we'll add it
                                            // check inner sig anyway
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                        } else if (pod2.contains(dest)) {
                                            // we knew it before, with the same dest
                                            old++;
                                            continue;
                                        } else if (pod2.contains(pod)) {
                                            // checks out, so verify the inner sig
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                            // TODO Requires NamingService support
                                            // if (isTextFile), do we replace or not? check sigType.isAvailable()
                                            boolean success = router.addDestination(key, dest, props);
                                            if (log != null) {
                                                if (success)
                                                    log.append("Additional address for " + key +
                                                               " [" + addressbook.getLocation() + "]");
                                                else
                                                    log.append("Failed to add additional address for " + key +
                                                               " [" + addressbook.getLocation() + "]");
                                            }
                                            // now update the published addressbook
                                            if (publishedNS != null) {
                                                // A published addressbook holds one
                                                // destination per key, and this is an
                                                // additional destination for a key that is
                                                // already there, so addDestination()
                                                // (putIfAbsent()) always fails here and is
                                                // reported to the user. Replacing the entry
                                                // would be wrong, so the additional
                                                // destination is not published.
                                                success = publishedNS.addDestination(key, dest, props);
                                                if (log != null && !success)
                                                    log.append("Failed to add " + key + " to published addressbook [" + publishedNS.getName() + "]");
                                            }
                                            nnew++;
                                            continue;
                                        } else {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod2, he.getDest(), addressbook);
                                            invalid++;
                                            continue;
                                        }
                                    } else {
                                        logMissing(log, action, key, addressbook);
                                        invalid++;
                                        continue;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_ADDNAME)) {
                                    // Add an alias for an existing hostname, same dest
                                    if (isKnown) {
                                        // could be same or different dest
                                        old++;
                                        continue;
                                    }
                                    String poldname = hprops.getProperty(HostTxtEntry.PROP_OLDNAME);
                                    if (poldname != null) {
                                        List<Destination> pod = router.lookupAll(poldname);
                                        if (pod == null) {
                                            // we didn't have the old one, so we'll add the new one
                                        } else if (pod.contains(dest)) {
                                            // checks out, so we'll add the new one
                                        } else {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod, he.getDest(), addressbook);
                                            invalid++;
                                            continue;
                                        }
                                    } else {
                                        logMissing(log, action, key, addressbook);
                                        invalid++;
                                        continue;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_ADDSUBDOMAIN)) {
                                    // add a subdomain with verification
                                    if (isKnown) {
                                        old++;
                                        continue;
                                    }
                                    String polddest = hprops.getProperty(HostTxtEntry.PROP_OLDDEST);
                                    String poldname = hprops.getProperty(HostTxtEntry.PROP_OLDNAME);
                                    if (polddest != null && poldname != null) {
                                        // check for valid subdomain
                                        if (!AddressBook.isValidKey(poldname) ||
                                            key.indexOf('.' + poldname) <= 0) {
                                            if (log != null)
                                                log.append("Action: " + action + " failed because" +
                                                           " old name " + poldname +
                                                           " is invalid" +
                                                           ". [" + addressbook.getLocation() + "]");
                                            invalid++;
                                            continue;
                                        }
                                        Destination pod = new Destination(polddest);
                                        List<Destination> pod2 = router.lookupAll(poldname);
                                        if (pod2 == null) {
                                            // we didn't have the old name
                                            // check inner sig anyway
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                        } else if (pod2.contains(pod)) {
                                            // checks out, so verify the inner sig
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                        } else {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod2, polddest, addressbook);
                                            invalid++;
                                            continue;
                                        }
                                    } else {
                                        logMissing(log, action, key, addressbook);
                                        invalid++;
                                        continue;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_CHANGEDEST)) {
                                    // change destination on an existing entry
                                    // This removes all previous destinations under that hostname,
                                    // is this what we want?
                                    String polddest = hprops.getProperty(HostTxtEntry.PROP_OLDDEST);
                                    if (polddest != null) {
                                        Destination pod = new Destination(polddest);
                                        List<Destination> pod2 = router.lookupAll(key);
                                        if (pod2 == null) {
                                            // we didn't have the old name
                                            // check inner sig anyway
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                        } else if (pod2.contains(dest)) {
                                            // we already have the new dest
                                            old++;
                                            continue;
                                        } else if (pod2.contains(pod)) {
                                            // checks out, so verify the inner sig
                                            if (!he.hasValidInnerSig()) {
                                                logInner(log, action, key, addressbook);
                                                invalid++;
                                                continue;
                                            }
                                            if (log != null) {
                                                if (pod2.size() == 1)
                                                    log.append("Changing destination for " + key +
                                                               ". [" + addressbook.getLocation() + "]");
                                                else
                                                    log.append("Replacing " + pod2.size() + " destinations for " + key +
                                                               " [" + addressbook.getLocation() + "]");
                                            }
                                            allowExistingKeyInPublished = true;
                                            props.setProperty("m", Long.toString(I2PAppContext.getGlobalContext().clock().now()));
                                        } else {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod2, polddest, addressbook);
                                            invalid++;
                                            continue;
                                        }
                                    } else {
                                        logMissing(log, action, key, addressbook);
                                        invalid++;
                                        continue;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_CHANGENAME)) {
                                    // Delete old name, replace with new
                                    // This removes all previous destinations under that hostname,
                                    // is this what we want?
                                    if (isKnown) {
                                        old++;
                                        continue;
                                    }
                                    String poldname = hprops.getProperty(HostTxtEntry.PROP_OLDNAME);
                                    if (poldname != null) {
                                        List<Destination> pod = router.lookupAll(poldname);
                                        if (pod == null) {
                                            // we didn't have the old name
                                        } else if (pod.contains(dest)) {
                                            // checks out, so we'll delete it
                                            if (knownNames != null)
                                                knownNames.remove(poldname);
                                            boolean success = router.remove(poldname, dest);
                                            if (success)
                                                deleted++;
                                            if (log != null) {
                                                if (success)
                                                    log.append("Removed: " + poldname +
                                                               " to be replaced with " + key +
                                                               " [" + addressbook.getLocation() + "]");
                                                else
                                                    log.append("Remove failed for: " + poldname +
                                                               " to be replaced with " + key +
                                                               " [" + addressbook.getLocation() + "]");
                                            }
                                            // now update the published addressbook
                                            if (publishedNS != null) {
                                                success = publishedNS.remove(poldname, dest);
                                                if (log != null && !success)
                                                    log.append("Remove from published addressbook " + publishedNS.getName() + " failed for " + poldname);
                                            }
                                        } else {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod, he.getDest(), addressbook);
                                            continue;
                                        }
                                    } else {
                                        logMissing(log, action, key, addressbook);
                                        invalid++;
                                        continue;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_REMOVE) ||
                                           action.equals(HostTxtEntry.ACTION_REMOVEALL)) {
                                    // w/o name=dest handled below
                                    if (log != null)
                                        log.append("Action: " + action + " with name=dest invalid" +
                                                   " [" + addressbook.getLocation() + "]");
                                    invalid++;
                                    continue;
                                } else if (action.equals(HostTxtEntry.ACTION_UPDATE)) {
                                    if (isKnown) {
                                        if (!oldDest.equals(dest)) {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, Collections.singletonList(oldDest), dest.toBase64(), addressbook);
                                            invalid++;
                                            continue;
                                        }
                                        allowExistingKeyInPublished = true;
                                        props.setProperty("m", Long.toString(I2PAppContext.getGlobalContext().clock().now()));
                                    }
                                } else {
                                    if (log != null)
                                        log.append("Action: " + action + " unrecognized" +
                                                   " [" + addressbook.getLocation() + "]");
                                    invalid++;
                                    continue;
                                }
                            } // action != null
                            boolean success = router.put(key, dest, props);
                            if (log != null) {
                                if (success)
                                    log.append("New domain " + key + " [" + addressbook.getLocation() + "]");
                                else
                                    log.append("Save to naming service " + router + " failed for new key " + key);
                            }
                            // now update the published addressbook
                            if (publishedNS != null) {
                                if (allowExistingKeyInPublished)
                                    success = publishedNS.put(key, dest, props);
                                else
                                    success = publishedNS.putIfAbsent(key, dest, props);
                                if (log != null && !success) {
                                    log.append("Failed to save " + key + " to published addressbook [" + publishedNS.getName() + "]");
                                }
                            }
                            if (knownNames != null) {
                                // keep track for later dup check
                                knownNames.add(key);
                            }
                            nnew++;
                        } else if (key == null) {
                            // 'remove' actions
                            // isKnown is false
                            if (action != null) {
                                // Process commands. hprops is non-null.
                                if (action.equals(HostTxtEntry.ACTION_REMOVE)) {
                                    // delete this entry
                                    String polddest = hprops.getProperty(HostTxtEntry.PROP_DEST);
                                    String poldname = hprops.getProperty(HostTxtEntry.PROP_NAME);
                                    if (polddest != null && poldname != null) {
                                        Destination pod = new Destination(polddest);
                                        List<Destination> pod2 = router.lookupAll(poldname);
                                        if (pod2 != null && pod2.contains(pod)) {
                                            if (knownNames != null && pod2.size() == 1)
                                                knownNames.remove(poldname);
                                            boolean success = router.remove(poldname, pod);
                                            if (success)
                                                deleted++;
                                            if (log != null) {
                                                if (success)
                                                    log.append("Removed: " + poldname +
                                                               " as requested" +
                                                               " [" + addressbook.getLocation() + "]");
                                                else
                                                    log.append("Remove failed for: " + poldname +
                                                               " as requested" +
                                                               " [" + addressbook.getLocation() + "]");
                                            }
                                            // now update the published addressbook
                                            if (publishedNS != null) {
                                                success = publishedNS.remove(poldname, pod);
                                                if (log != null && !success)
                                                    log.append("Failed to remove " + poldname + " from published addressbook [" + publishedNS.getName() + "]");
                                            }
                                        } else if (pod2 != null) {
                                            // mismatch, disallow
                                            logMismatch(log, action, key, pod2, polddest, addressbook);
                                            invalid++;
                                        } else {
                                            old++;
                                        }
                                    } else {
                                        logMissing(log, action, "delete", addressbook);
                                        invalid++;
                                    }
                                } else if (action.equals(HostTxtEntry.ACTION_REMOVEALL)) {
                                    // delete all entries with this destination
                                    String polddest = hprops.getProperty(HostTxtEntry.PROP_DEST);
                                    // oldname is optional, but nice because not all books support reverse lookup
                                    if (polddest != null) {
                                        Destination pod = new Destination(polddest);
                                        String poldname = hprops.getProperty(HostTxtEntry.PROP_NAME);
                                        if (poldname != null) {
                                            List<Destination> pod2 = router.lookupAll(poldname);
                                            if (pod2 != null && pod2.contains(pod)) {
                                                if (knownNames != null)
                                                    knownNames.remove(poldname);
                                                boolean success = router.remove(poldname, pod);
                                                if (success)
                                                    deleted++;
                                                if (log != null) {
                                                    if (success)
                                                        log.append("Removed: " + poldname +
                                                                   " as requested" +
                                                                   " [" + addressbook.getLocation() + "]");
                                                    else
                                                        log.append("Remove failed for: " + poldname +
                                                                   " as requested" +
                                                                   " [" + addressbook.getLocation() + "]");
                                                }
                                                // now update the published addressbook
                                                if (publishedNS != null) {
                                                    success = publishedNS.remove(poldname, pod);
                                                    if (log != null && !success)
                                                        log.append("Failed to remove " + poldname + " from published addressbook [" + publishedNS.getName() + "]");
                                                }
                                            } else if (pod2 != null) {
                                                // mismatch, disallow
                                                logMismatch(log, action, key, pod2, polddest, addressbook);
                                                invalid++;
                                            } else {
                                                old++;
                                            }
                                        }
                                        // reverse lookup, delete all
                                        List<String> revs = router.reverseLookupAll(pod);
                                        if (revs != null) {
                                            for (String rev : revs) {
                                                if (knownNames != null)
                                                    knownNames.remove(rev);
                                                boolean success = router.remove(rev, pod);
                                                if (success)
                                                    deleted++;
                                                if (log != null) {
                                                    if (success)
                                                        log.append("Removed: " + rev +
                                                                   " as requested" +
                                                                   " [" + addressbook.getLocation() + "]");
                                                    else
                                                        log.append("Remove failed for: " + rev +
                                                                   " as requested" +
                                                                   " [" + addressbook.getLocation() + "]");
                                                }
                                                // now update the published addressbook
                                                if (publishedNS != null) {
                                                    success = publishedNS.remove(rev, pod);
                                                    if (log != null && !success)
                                                        log.append("Failed to remove " + rev + " from published addressbook [" + publishedNS.getName() + "]");
                                                }
                                            }
                                        }
                                    } else {
                                        logMissing(log, action, "delete", addressbook);
                                        invalid++;
                                    }
                                } else {
                                    if (log != null)
                                        log.append("Action: " + action + " without name=dest unrecognized" +
                                                   " [" + addressbook.getLocation() + "]");
                                    invalid++;
                                }
                                continue;
                            } else {
                                if (log != null)
                                    log.append("No action in command line" + " [" + addressbook.getLocation() + "]");
                                invalid++;
                                continue;
                            }
                        } else if (log != null) {
                            log.append("Bad hostname " + key + " [" + addressbook.getLocation() + "]");
                            invalid++;
                        }
                    } else {
                        old++;
                    }
                } catch (DataFormatException | RuntimeException dfe) {
                    // A peer-supplied entry either fails to parse or, for an unknown
                    // certificate type or a key length that does not match its type,
                    // throws runtime. Either way it is one bad entry: letting a runtime
                    // error out of here loses every entry after it in the file.
                    if (log != null)
                        log.append("Invalid b64 for " + key + " [" + addressbook.getLocation() + "]");
                    invalid++;
                }
            }  // entries
    }

    /**
     * <p>Log an addressbook change.
     *
     * @param log where to append the message, or null to skip logging
     * @param action the subscription action that was attempted
     * @param name the key whose inner signature check failed
     * @param addressbook the source addressbook, named in the log message
     * @since 0.9.26
     */
    private static void logInner(Log log, String action, String name, AddressBook addressbook) {
        if (log != null) {
            log.append("Action: " + action + " failed because" +
                       " inner signature for key " + name +
                       " failed" +
                       " [" + addressbook.getLocation() + "]");
        }
    }

    /**
     * <p>Log a subscription missing from the router.
     *
     * @param log where to append the message, or null to skip logging
     * @param action the subscription action that was attempted
     * @param name the subscription whose required parameters are missing
     * @param addressbook the source addressbook, named in the log message
     * @since 0.9.26
     */
    private static void logMissing(Log log, String action, String name, AddressBook addressbook) {
        if (log != null) {
            log.append("Action: " + action + " for " + name +
                       " failed, missing required parameters" +
                       " [" + addressbook.getLocation() + "]");
        }
    }

    /**
     * <p>Log a destination mismatch with the router.
     *
     * @param log where to append the message, or null to skip logging
     * @param action the subscription action that was attempted
     * @param name the subscription whose destinations conflict
     * @param dests the destinations from the subscription, listed in the message
     * @param olddest the router's current destination base64, truncated for the message
     * @param addressbook the source addressbook, named in the log message
     * @since 0.9.26
     */
    private static void logMismatch(Log log, String action, String name, List<Destination> dests,
                                    String olddest, AddressBook addressbook) {
        if (log != null) {
            StringBuilder buf = new StringBuilder(16);
            final int sz = dests.size();
            for (int i = 0; i < sz; i++) {
                buf.append('[').append(dests.get(i).toBase64().substring(0, 6)).append(']');
                if (i != sz - 1)
                    buf.append(", ");
            }
            log.append("Action: " + action + " failed because" +
                       " destinations for " + name +
                       " (" + buf + ')' +
                       " do not include" +
                       " [" + olddest.substring(0, 6) + ']' +
                       " [" + addressbook.getLocation() + "]");
        }
    }

    /**
     * <p>Run an update, using the Map settings to provide the parameters.
     *
     * @param settings
     *                 A Map containg the parameters needed by update.
     * @param home
     *             The directory containing addressbook's configuration files.
     */
    public static void update(Map<String, String> settings, String home) {
        File published = null;
        boolean shouldPublish = Boolean.parseBoolean(settings.get("should_publish"));
        if (shouldPublish)
            published = new File(home, settings.get("published_addressbook"));
        File subscriptionFile = new File(home, settings.get("subscriptions"));
        // The log is named in the settings, but it lives with the other logs, not
        // among the addressbook's data files.
        File logFile = logFile(I2PAppContext.getGlobalContext(),
                               settings.getOrDefault(LOG_FILE_PROP, DEFAULT_LOG_FILE));
        File etagsFile = new File(home, settings.get("etags"));
        File lastModifiedFile = new File(home, settings.get("last_modified"));
        File lastFetchedFile = new File(home, settings.get("last_fetched"));
        long delay;
        try {
            delay = Long.parseLong(settings.get("update_delay"));
        } catch (NumberFormatException nfe) {
            delay = 12;
        }
        delay *= 60 * 60 * 1000;

        List<String> defaultSubs = new ArrayList<>(4);
        defaultSubs.add(DEFAULT_SUB);
        int proxyPort = 4444;
        try {
            proxyPort = Integer.parseInt(settings.get("proxy_port"));
        } catch (NumberFormatException nfe) {
            proxyPort = 4444;
        }
        SubscriptionList subscriptions = new SubscriptionList(subscriptionFile,
                                                              etagsFile, lastModifiedFile, lastFetchedFile,
                                                              delay, defaultSubs, settings.get("proxy_host"),
                                                              proxyPort);
        Log log = SystemVersion.isAndroid() ? null : new Log(logFile);

        // If false, add hosts via naming service; if true, write hosts.txt file directly
        // Default false
        if (Boolean.parseBoolean(settings.get("update_direct"))) {
            // Direct hosts.txt access
            File routerFile = new File(home, settings.get("router_addressbook"));
            AddressBook master;
            if (shouldPublish) {
                File masterFile = new File(home, settings.get("master_addressbook"));
                master = new AddressBook(masterFile);
            } else {
                master = null;
            }
            AddressBook router = new AddressBook(routerFile);
            update(master, router, published, subscriptions, log);
        } else {
            // Naming service - no merging of master to router and published is supported.
            update(getNamingService(settings.get("naming_service")), published, subscriptions, log);
        }
    }

    /**
     * <p>Depth-first search of the naming service tree.
     *
     * @param ns the naming service node to search, including its children
     * @param srch the name to find, matched against the full name or the last
     *             path segment
     * @return the matching naming service, or null if the tree has no such name
     */
    private static NamingService searchNamingService(NamingService ns, String srch) {
        String name = ns.getName();
        if (name.equals(srch) || name.endsWith('/' + srch) || name.endsWith('\\' + srch)) {
            return ns;
        }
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
     * <p>Find the configured NamingService, or return the root.
     *
     * @param srch the naming service name to search for in the tree
     * @return the configured NamingService, or the root NamingService
     */
    private static NamingService getNamingService(String srch) {
        NamingService root = I2PAppContext.getGlobalContext().namingService();
        NamingService rv = searchNamingService(root, srch);
        return rv != null ? rv : root;
    }

    /**
     * <p>Load the settings, set the proxy, then enter into the main loop. The main
     * loop performs an immediate update, and then an update every number of
     * hours, as configured in the settings file.
     *
     * @param args
     *             Command line arguments. If there are any arguments provided,
     *             the first is taken as addressbook's home directory, and the
     *             others are ignored.
     */
    public static void main(String[] args) {
        Daemon daemon = new Daemon();
        if (args.length > 0 && "test".equals(args[0])) {daemon.test();}
        else {daemon.run(args);}
    }

    /**
     * <p>Run a self-test: create a context, run one update cycle, and flush logs.
     * @since 0.9.26
     */
    public static void test() {
        Properties ctxProps = new Properties();
        String propForce = "i2p.naming.blockfile.writeInAppContext";
        ctxProps.setProperty(propForce, "true");
        I2PAppContext ctx = new I2PAppContext(ctxProps);
        NamingService ns = getNamingService("hosts.txt");
        File published = new File("test-published.txt");
        Log log = new Log(new File("test-log.txt"));
        SubscriptionList subscriptions = new SubscriptionList("test-sub.txt");
        update(ns, published, subscriptions, log);
        ctx.logManager().flush();
    }

    /**
     * <p>Start the addressbook daemon: resolve the home directory, load or create
     * config.txt there, and run the update loop until shutdown. Called on its own
     * thread by DaemonThread.
     *
     * @param args
     *             the command line arguments; when non-empty, args[0] names the addressbook
     *             home directory, resolved against the router directory if not an absolute
     *             path. May be null or empty, in which case the current working directory
     *             is used.
     */
    public void run(String[] args) {
        _running = true;
        String settingsLocation = "config.txt";
        File homeFile;
        if (args != null && args.length > 0) {
            homeFile = new SecureDirectory(args[0]);
            if (!homeFile.isAbsolute()) {
                homeFile = new SecureDirectory(I2PAppContext.getGlobalContext().getRouterDir(), args[0]);
            }
        } else {homeFile = new SecureDirectory(System.getProperty("user.dir"));}

        Map<String, String> defaultSettings = new HashMap<>();
        defaultSettings.put("proxy_host", "127.0.0.1");
        defaultSettings.put("proxy_port", "4444");
        defaultSettings.put("master_addressbook", "userhosts.txt");
        defaultSettings.put("router_addressbook", "hosts.txt");
        defaultSettings.put("published_addressbook", "../eepsite/docroot/hosts.txt");
        defaultSettings.put("should_publish", "false");
        defaultSettings.put(LOG_FILE_PROP, DEFAULT_LOG_FILE);
        defaultSettings.put("subscriptions", "subscriptions.txt");
        defaultSettings.put("etags", "etags");
        defaultSettings.put("last_modified", "last_modified");
        defaultSettings.put("last_fetched", "last_fetched");
        defaultSettings.put("update_delay", "3");
        defaultSettings.put("update_direct", "false");
        defaultSettings.put("naming_service", "hosts.txt");

        if (!homeFile.exists()) {
            boolean created = homeFile.mkdirs();
            if (!created && _log.shouldWarn())
                _log.warn("Addressbook directory could not be created -> Using the default settings" +
                          "\n* Directory: " + FileUtil.displayPath(homeFile));
        }

        File settingsFile = new File(homeFile, settingsLocation);

        Map<String, String> settings = ConfigParser.parse(settingsFile, defaultSettings);
        // Initialize HostChecker for address book monitoring
        try {
            hostChecker = new HostChecker();
            // Set the instance in HostCheckerBridge to avoid duplicate instances
            HostCheckerBridge.setInstance(hostChecker);
            hostChecker.start();
        } catch (Exception e) {
            // The daemon keeps running without it: the subscriptions are still
            // fetched, only the expiry checks are missing.
            if (_log.shouldWarn())
                _log.warn("HostChecker could not be started -> Hosts are not checked for expiry" +
                          net.i2p.util.Log.errorWords(e));
        }

        // wait
        try {
            Thread.sleep(5*60*1000 + I2PAppContext.getGlobalContext().random().nextLong(5 * (long) 60 * 1000));
        } catch (InterruptedException ie) { /* ignored */ }

        while (_running) {
            long delay;
            try {
                delay = Long.parseLong(settings.get("update_delay"));
            } catch (NumberFormatException nfe) {
                delay = 3;
            }
            if (delay < 1) {delay = 1;}

            try {
                update(settings, homeFile.getAbsolutePath());
            } catch (RuntimeException re) {
                // One subscription's response must not end the daemon. With
                // this thread gone, nothing is fetched again until the router
                // restarts, and the failure was one host's HTTP response.
                if (_log.shouldWarn())
                    _log.warn("Addressbook update failed -> The loop runs the next cycle as planned" +
                              net.i2p.util.Log.errorWords(re));
            }
            try {
                synchronized (this) {wait(delay * 60 * 60 * 1000);}
            } catch (InterruptedException exp) { /* ignored */ }
            if (!_running) {break;}
            settings = ConfigParser.parse(settingsFile, defaultSettings);
        }
    }

    /**
     * <p>Call this to get the addressbook to reread its config and
     * refetch its subscriptions.
     */
    public void wakeup() {
        synchronized (this) {notifyAll();}
    }

    /**
     * <p>Stop the daemon.
     */
    public void stop() {
        synchronized (this) {
            _running = false;
            notifyAll();
        }
        if (hostChecker != null) {
            try {
                hostChecker.stop();
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Stopping HostChecker failed" + net.i2p.util.Log.errorWords(e));
            }
        }
    }

    /**
     * <p>Get the HostChecker instance for use by web applications.
     * @return HostChecker instance or null if not initialized
     */
    public static HostChecker getHostChecker() {
        return hostChecker;
    }

}
