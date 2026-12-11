// License: MIT. See docs/LICENSES.md
package net.i2p.addressbook;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>A list of Subscriptions loaded from a file.
 */
class SubscriptionList implements Iterable<AddressBook> {

    /** <p>The subscriptions, in file order. */
    private final List<Subscription> subscriptions;
    /** <p>Where each subscription's ETag is remembered. */
    private final File etagsFile;
    /** <p>Where each subscription's last-modified date is remembered. */
    private final File lastModifiedFile;
    /** <p>Where each subscription's last fetch time is remembered. */
    private final File lastFetchedFile;
    /** <p>Pause between fetches, in ms. */
    private final long delay;
    /** <p>Proxy used for the fetches, null for none. */
    private final String proxyHost;
    /** <p>Port of that proxy. */
    private final int proxyPort;

    /**
     * <p>Construct a SubscriptionList using the urls from locationsFile and, if
     * available, the etags and last-modified headers loaded from etagsFile and
     * lastModifiedFile.
     *
     * @param locationsFile
     *            A file containing one url on each line.
     * @param etagsFile
     *            A file containg the etag headers used for conditional GET. The
     *            file is in the format "url=etag".
     * @param lastModifiedFile
     *            A file containg the last-modified headers used for conditional
     *            GET. The file is in the format "url=leastmodified".
     * @param lastFetchedFile
     *            A file containing the last-fetched timestamps used to enforce the
     *            minimum delay between fetches. The file is in the format
     *            "url=lastfetched".
     * @param delay the minimum delay since last fetched for the iterator to actually fetch
     * @param defaultSubs default subscription file
     * @param proxyHost proxy hostname, null for no proxy
     * @param proxyPort proxy port number
     */
    public SubscriptionList(File locationsFile, File etagsFile,
            File lastModifiedFile, File lastFetchedFile, long delay, List<String> defaultSubs, String proxyHost,
            int proxyPort) {
        this.subscriptions = new ArrayList<>(4);
        this.etagsFile = etagsFile;
        this.lastModifiedFile = lastModifiedFile;
        this.lastFetchedFile = lastFetchedFile;
        this.delay = delay;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
        Map<String, String> etags;
        Map<String, String> lastModified;
        Map<String, String> lastFetched;
        List<String> locations = ConfigParser.parseSubscriptions(locationsFile,
                defaultSubs);
        try {
            etags = ConfigParser.parseSubscriptionMetadata(etagsFile);
        } catch (IOException exp) {
            etags = Collections.<String, String>emptyMap();
        }
        try {
            lastModified = ConfigParser.parseSubscriptionMetadata(lastModifiedFile);
        } catch (IOException exp) {
            lastModified = Collections.<String, String>emptyMap();
        }
        try {
            lastFetched = ConfigParser.parseSubscriptionMetadata(lastFetchedFile);
        } catch (IOException exp) {
            lastFetched = Collections.<String, String>emptyMap();
        }
        for (String location : locations) {
            this.subscriptions.add(new Subscription(location, etags.get(location),
                                   lastModified.get(location),
                                   lastFetched.get(location)));
        }
    }

    /**
     * <p>Testing only.
     *
     * @param hoststxt path to a local file used as the test 'subscription' input
     * @since 0.9.26
     */
    public SubscriptionList(String hoststxt) {
        File dummy = new File("/dev/null");
        this.etagsFile = dummy;
        this.lastModifiedFile = dummy;
        this.lastFetchedFile = dummy;
        this.delay = 0;
        this.proxyHost = "127.0.0.1";
        this.proxyPort = 4444;
        Subscription sub = new Subscription("file:" + hoststxt, null, null, null);
        this.subscriptions = Collections.singletonList(sub);
    }

    /**
     * <p>Return an iterator over the AddressBooks represented by the Subscriptions
     * in this SubscriptionList.
     *
     * @return an iterator over the AddressBooks of every subscription
     */
    @Override
    public SubscriptionIterator iterator() {
        return new SubscriptionIterator(this.subscriptions, this.delay, this.proxyHost,
                this.proxyPort);
    }

    /**
     * <p>The subscriptions, in the order their locations were read from the
     * locations file. Package-visible so a test can read the metadata each one
     * was loaded with - the public surface only offers the iterator, and that
     * fetches.
     *
     * @return an unmodifiable view of the subscriptions
     * @since 0.9.72+
     */
    List<Subscription> getSubscriptions() {
        return Collections.unmodifiableList(this.subscriptions);
    }

    /**
     * <p>Write the etag and last-modified headers,
     * and the last-fetched time, for each Subscription to files.
     * The keys are the subscription URLs, escaped by the parser so a cgi URL
     * containing an '=' is read back whole.
     */
    public void write() {
        int sz = subscriptions.size();
        Map<String, String> etags = new HashMap<>(sz);
        Map<String, String> lastModified = new HashMap<>(sz);
        Map<String, String> lastFetched = new HashMap<>(sz);
        for (Subscription sub : this.subscriptions) {
            if (sub.getEtag() != null) {
                etags.put(sub.getLocation(), sub.getEtag());
            }
            if (sub.getLastModified() != null) {
                lastModified.put(sub.getLocation(), sub.getLastModified());
            }
            lastFetched.put(sub.getLocation(), Long.toString(sub.getLastFetched()));
        }
        try {
            ConfigParser.write(etags, this.etagsFile);
        } catch (IOException exp) { /* ignored */ }
        try {
            ConfigParser.write(lastModified, this.lastModifiedFile);
        } catch (IOException exp) { /* ignored */ }
        try {
            ConfigParser.write(lastFetched, this.lastFetchedFile);
        } catch (IOException exp) { /* ignored */ }
    }
}
