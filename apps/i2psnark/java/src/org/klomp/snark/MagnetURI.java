package org.klomp.snark;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.i2p.data.Base32;
/**
 * <p>Magnet URI parser and handler for BitTorrent magnet links.
 *
 * @since 0.9.4 moved from I2PSnarkServlet
 */
public class MagnetURI {

    /** <p>Trackers named in the link. */
    private final List<String> _trackers;
    /** <p>Torrent name, null if the link gives none. */
    private final String _name;
    /** <p>The info hash, if the link gives one. */
    private final byte[] _ih;
    /** <p>Total length, -1 if the link gives none. */
    private final long _length;

    /** <p>BEP 9 magnet prefix. */
    public static final String MAGNET = "magnet:";

    /** <p>Full magnet URI prefix with info hash parameter. */
    public static final String MAGNET_FULL = MAGNET + "?xt=urn:btih:";

    /** <p>Maggot protocol prefix. */
    public static final String MAGGOT = "maggot://";

    /**
     * <p>Link will contain two xt params.
     * Duplicate xt params are not parsed yet, needed for dual v1/v2
     * links.
     * See also: <a href="https://blog.libtorrent.org/2020/09/bittorrent-v2/">BitTorrent v2</a>
     *
     * @since 0.9.48
     */
    public static final String MAGNET_FULL_V2 = MAGNET + "?xt=urn:btmh:";

    /**
     * <p>Parse a magnet or maggot URI.
     *
     * @param util supplies the localized "Magnet" prefix used to name the torrent
     * @param url non-null
     */
    public MagnetURI(I2PSnarkUtil util, String url) throws IllegalArgumentException {
        String ihash;
        String name;
        List<String> trackerURLs = null;
        long length = 0;
        if (url.startsWith(MAGNET)) {
            // magnet:?xt=urn:btih:0691e40aae02e552cfcb57af1dca56214680c0c5&tr=http://tracker2.postman.i2p/announce.php
            String xt = getParam("xt", url);
            // TODO btmh
            if (xt == null || !xt.startsWith("urn:btih:")) {
                throw new IllegalArgumentException();
            }
            ihash = xt.substring("urn:btih:".length());
            ihash = ihash.toUpperCase(Locale.US);
            trackerURLs = getTrackerParam(url);
            name = util.getString("Magnet") + ' ' + ihash;
            String dn = getParam("dn", url);
            if (dn != null) {
                name += " (" + dn + ')';
            }
            String xl = getParam("xl", url);
            if (xl != null) {
                try {
                    length = Long.parseLong(xl);
                } catch (NumberFormatException nfe) { /* unparseable "xl"; length stays 0 (unknown) */ }
            }
        } else if (url.startsWith(MAGGOT)) {
            // maggot://0691e40aae02e552cfcb57af1dca56214680c0c5:0b557bbdf8718e95d352fbe994dec3a383e2ede7
            ihash = url.substring(MAGGOT.length()).trim();
            int col = ihash.indexOf(':');
            if (col >= 0) {
                ihash = ihash.substring(0, col);
            }
            ihash = ihash.toUpperCase(Locale.US);
            name = util.getString("Magnet") + ' ' + ihash;
        } else {
            throw new IllegalArgumentException();
        }
        byte[] ih = null;
        if (ihash.length() == 32) {
            ih = Base32.decode(ihash);
        } else if (ihash.length() == 40) {
            //  Like DataHelper.fromHexString() but ensures no loss of leading zero bytes
            ih = new byte[20];
            try {
                for (int i = 0; i < 20; i++) {
                    ih[i] =
                            (byte)
                                    (Integer.parseInt(ihash.substring(i * 2, (i * 2) + 2), 16)
                                            & 0xff);
                }
            } catch (NumberFormatException nfe) {
                ih = null;
            }
        }
        if (ih == null || ih.length != 20) {
            throw new IllegalArgumentException();
        }
        _ih = ih;
        _name = name;
        _trackers = trackerURLs;
        _length = length;
    }

    /**
     * <p>Returns the 20-byte info hash of the torrent.
     *
     * @return 20 bytes or null
     */
    public byte[] getInfoHash() {
        return _ih;
    }

    /**
     * <p>Returns the length from the xl parameter of the magnet link.
     *
     * @return the length or 0 if not specified.
     * @since 0.9.71
     */
    public long getLength() {
        return _length;
    }

    /**
     * <p>Returns the display name for this magnet link.
     *
     * @return pretty name or null, NOT HTML escaped
     */
    public String getName() {
        return _name;
    }

    /**
     * <p>Returns the first valid I2P tracker URL from the magnet link.
     *
     * @return first valid tracker url or null
     */
    public String getTrackerURL() {
        return _trackers != null ? _trackers.get(0) : null;
    }

    /**
     * <p>Returns all valid I2P tracker URLs from the magnet link.
     *
     * @return all valid tracker urls or null if none
     */
    public List<String> getTrackerURLs() {
        return _trackers;
    }

    /**
     * <p>The first decoded parameter, or null.
     *
     * @param key the parameter name to look for
     * @param uri the magnet URI to search
     * @return first decoded parameter or null
     */
    private static String getParam(String key, String uri) {
        int idx = uri.indexOf('?' + key + '=');
        if (idx >= 0) {
            idx += key.length() + 2;
        } else {
            idx = uri.indexOf('&' + key + '=');
            if (idx >= 0) {
                idx += key.length() + 2;
            }
        }
        if (idx < 0 || idx > uri.length()) {
            return null;
        }
        String rv = uri.substring(idx);
        idx = rv.indexOf('&');
        if (idx >= 0) {
            rv = rv.substring(0, idx);
        } else {
            rv = rv.trim();
        }
        return decode(rv);
    }

    /**
     * <p>All decoded parameters, or null.
     *
     * @param key the parameter name to look for
     * @param uri the magnet URI to search
     * @return all decoded parameters or null
     * @since 0.9.1
     */
    private static List<String> getMultiParam(String key, String uri) {
        int idx = uri.indexOf('?' + key + '=');
        if (idx >= 0) {
            idx += key.length() + 2;
        } else {
            idx = uri.indexOf('&' + key + '=');
            if (idx >= 0) {
                idx += key.length() + 2;
            }
        }
        if (idx < 0 || idx > uri.length()) {
            return null;
        }
        List<String> rv = new ArrayList<>();
        while (true) {
            String p = uri.substring(idx);
            uri = p;
            idx = p.indexOf('&');
            if (idx >= 0) {
                p = p.substring(0, idx);
            } else {
                p = p.trim();
            }
            rv.add(decode(p));
            idx = uri.indexOf('&' + key + '=');
            if (idx < 0) {
                break;
            }
            idx += key.length() + 2;
        }
        return rv;
    }

    /**
     * <p>All valid I2P trackers, or null if none.
     *
     * @param uri the magnet URI whose tr parameters are filtered
     * @return all valid I2P trackers or null if none
     * @since 0.9.1
     */
    private static List<String> getTrackerParam(String uri) {
        List<String> trackers = getMultiParam("tr", uri);
        if (trackers == null) {
            return null;
        }

        List<String> rv = new ArrayList<>(trackers.size());
        for (String t : trackers) {
            try {
                URI u = new URI(t);
                String protocol = u.getScheme();
                String host = u.getHost();
                if (protocol == null || host == null) {
                    continue;
                }
                protocol = protocol.toLowerCase(Locale.US);
                if (!(protocol.equals("http") || protocol.equals("udp"))
                        || !host.toLowerCase(Locale.US).endsWith(".i2p")) {
                    continue;
                }
                rv.add(t);
            } catch (URISyntaxException use) { /* ignored */ }
        }
        return rv.isEmpty() ? null : rv;
    }

    /**
     * <p>Decode %xx encoding, convert to UTF-8 if necessary. Copied from i2ptunnel LocalHTTPServer.
     * Also converts '+' to ' ' so the dn parameter comes out right These are coming in via a
     * application/x-www-form-urlencoded form so the pluses are in there... hopefully any real + is
     * encoded as %2B.
     *
     * @param s the string to decode, %xx escapes and + for space
     * @return the decoded string, s unchanged if it contains neither % nor +
     * @since 0.9.1
     */
    private static String decode(String s) {
        if (!(s.contains("%") || s.contains("+"))) {
            return s;
        }
        StringBuilder buf = new StringBuilder(s.length());
        boolean utf8 = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+') {
                buf.append(' ');
            } else if (c != '%') {
                buf.append(c);
            } else {
                try {
                    int val = Integer.parseInt(s.substring(++i, (++i) + 1), 16);
                    if ((val & 0x80) != 0) {
                        utf8 = true;
                    }
                    buf.append((char) val);
                } catch (IndexOutOfBoundsException ioobe) {
                    break;
                } catch (NumberFormatException nfe) {
                    break;
                }
            }
        }
        if (utf8) {
            return new String(buf.toString().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        }
        return buf.toString();
    }
}
