// License: MIT. See docs/LICENSES.md
package net.i2p.addressbook;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import net.i2p.client.naming.HostTxtEntry;

import java.nio.charset.StandardCharsets;
import net.i2p.util.Log;

/**
 * <p>A class to iterate through a hosts.txt or config file without
 * reading the whole thing into memory.
 * Keys are always converted to lower case.
 * <p>
 * Callers should iterate all the way through or call {@link #close()}
 * to ensure the underlying stream is closed.
 * <p>
 * This is not used for config files.
 * It is only used for subscriptions.
 *
 * @since 0.8.7, renamed from ConfigIterator in 0.9.26
 */
class HostTxtIterator implements Iterator<Map.Entry<String, HostTxtEntry>>, Closeable {

    /** <p>The addressbook's own log. */
    private static final Log _log = new Log(HostTxtIterator.class);
    /** <p>The hosts.txt file being read. */
    private BufferedReader input;
    /** <p>The entry read ahead of the current position. */
    private MapEntry next;

    /**
     * <p>A dummy iterator in which {@link #hasNext()} is always false.
     */
    public HostTxtIterator() {
        // Default constructor
    }

    /**
     * <p>An iterator over the key/value pairs in the file.
     *
     * @param file the hosts.txt or subscription file to read, opened as UTF-8
     * @throws IOException if the file cannot be opened or read
     */
    public HostTxtIterator(File file) throws IOException {
            FileInputStream fileStream = new FileInputStream(file);
            input = new BufferedReader(new InputStreamReader(fileStream, StandardCharsets.UTF_8));
    }

    /**
     * <p>Return true if there is another entry to return.
     *
     * @return true if there is another entry
     */
    public boolean hasNext() {
        if (input == null) {return false;}
        if (next != null) {return true;}
        try {
            String inputLine;
            while ((inputLine = input.readLine()) != null) {
                HostTxtEntry he = HostTxtParser.parse(inputLine, true);
                if (he == null) {continue;}
                next = new MapEntry(he.getName(), he);
                return true;
            }
        } catch (IOException ioe) {
            // Log the error but continue with cleanup
            _log.error("Error reading from host file", ioe);
        }
        try {input.close();}
        catch (IOException ioe) {
            // Log warning but don't throw - we're cleaning up
            if (_log.shouldWarn())
                _log.warn("Closing the host file failed" + Log.errorWords(ioe));
        }
        input = null;
        next = null;
        return false;
    }

    /**
     * <p>Return the next entry. 'remove' entries will be returned with a null key,
     * and the value will contain a null name, null dest, and non-null props.
     *
     * @return the next entry
     * @throws NoSuchElementException if there is no next entry
     */
    public Map.Entry<String, HostTxtEntry> next() {
        if (!hasNext()) {throw new NoSuchElementException();}
        Map.Entry<String, HostTxtEntry> rv = next;
        next = null;
        return rv;
    }

    /**
     * <p>Not supported.
     *
     * @throws UnsupportedOperationException always; this iterator cannot remove
     */
    public void remove() {throw new UnsupportedOperationException();}

    /**
     * <p>Close the underlying stream, so a caller that stops before the end of the
     * file does not leave it open. Closing is idempotent, and after a close the
     * iterator reports no further entries rather than reading from a stream it
     * just closed - which it did, and the read failed, and the failure was logged
     * as an error reading the host file.
     */
    public void close() {
        if (input != null) {
            try {input.close();}
            catch (IOException ioe) { /* ignored */ }
            input = null;
            next = null;
        }
    }

    /**
     * <p>The object returned by the iterator.
     */
    private static class MapEntry implements Map.Entry<String, HostTxtEntry> {
        /** <p>The entry's subscription key. */
        private final String key;
        /** <p>The entry's address and timing. */
        private final HostTxtEntry value;

        /**
         * <p>Creates an immutable map entry.
         *
         * @param k the key
         * @param v the value
         */
        public MapEntry(String k, HostTxtEntry v) {
            key = k;
            value = v;
        }

        @Override
        public String getKey() {return key;}

        @Override
        public HostTxtEntry getValue() {return value;}

        @Override
        public HostTxtEntry setValue(HostTxtEntry v) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int hashCode() {return key.hashCode() ^ value.hashCode();}

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Map.Entry)) {return false;}
            @SuppressWarnings("unchecked")
            Map.Entry<Object, Object> e = (Map.Entry<Object, Object>) o;
            return key.equals(e.getKey()) && value.equals(e.getValue());
        }
    }

}
