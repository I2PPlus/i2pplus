// License: GPLv2+. See docs/LICENSES.md
package i2p.susi.dns;

import java.net.IDN;
import java.util.Locale;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Base32;
import net.i2p.data.Base64;
import net.i2p.data.Certificate;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;

/**
 * <p>Bean representing an I2P address entry with hostname and destination.
 * Provides methods for handling I2P addresses and their properties.
 */
public class AddressBean {
    /** <p>The name being resolved. */
    private final String name;
    /** <p>The destination bytes, if the name has one. */
    private final byte[] dest;
    /** <p>Properties stored with the destination, if any. */
    private Properties props;
    /** <p>Available as of Java 6. */
    static final boolean haveIDN;

    static {
        boolean h;
        try {
            Class.forName("java.net.IDN", false, ClassLoader.getSystemClassLoader());
            h = true;
        } catch (ClassNotFoundException cnfe) {h = false;}
        haveIDN = h;
    }

    /**
     * <p>Constructs an AddressBean with hostname and base64 encoded destination.
     * @param name the ASCII (Punycode) hostname
     * @param destination the base64 encoded destination
     */
    public AddressBean(String name, String destination) {
        this(name, Base64.decode(destination));
    }

    /**
     * <p>Constructs an AddressBean with hostname and destination object.
     * @param name the ASCII (Punycode) hostname
     * @param destination the {@link Destination} being published
     * @since 0.9.66
     */
    public AddressBean(String name, Destination destination) {
        this(name, destination.toByteArray());
    }

    /**
     * <p>Constructs an AddressBean with hostname and destination as byte array.
     * @param name the ASCII (Punycode) hostname
     * @param destination the 387-byte destination being published
     * @since 0.9.66
     */
    public AddressBean(String name, byte[] destination) {
        this.name = name;
        dest = destination;
        if (dest == null || dest.length < 387) {
            throw new IllegalArgumentException();
        }
    }

    /**
     * <p>Gets the destination as base64 encoded string.
     * @return the base64 encoded destination
     */
    public String getDestination() {return Base64.encode(dest);}

    /**
     * <p>The ASCII (Punycode) name.
     * @return the name exactly as supplied, not Punycode-decoded
     */
    public String getName() {return name;}

    /**
     * <p>The Unicode name, translated from Punycode.
     * @return the original string on error
     * @since 0.8.7
     */
    public String getDisplayName() {return toUnicode(name);}

    /**
     * <p>The Unicode name, translated from Punycode.
     * @param host the hostname to convert
     * @return the original string on error
     * @since 0.8.7
     */
    public static String toUnicode(String host) {
        if (haveIDN) {return IDN.toUnicode(host, IDN.ALLOW_UNASSIGNED);}
        return host;
    }

    /**
     * <p>Is the ASCII name Punycode-encoded?
     * @return true if the name is Punycode-encoded
     * @since 0.8.7
     */
    public boolean isIDN() {
        return haveIDN && !IDN.toUnicode(name, IDN.ALLOW_UNASSIGNED).equals(name);
    }

    /** <p>ASCII dot separating name labels. */
    private static final char DOT = '.';
    /** <p>Ideographic dot treated as a label separator too. */
    private static final char DOT2 = 0x3002;
    /** <p>Fullwidth dot treated as a label separator too. */
    private static final char DOT3 = 0xFF0E;
    /** <p>Halfwidth ideographic dot treated as a label separator too. */
    private static final char DOT4 = 0xFF61;

    /**
     * <p>Ref: java.net.IDN and RFC 3490.
     * @param host will be converted to lower case
     * @return name converted to lower case and punycoded if necessary
     * @throws IllegalArgumentException on various errors or if IDN is needed but not available
     * @since 0.8.7
     */
    static String toASCII(String host) throws IllegalArgumentException {
        host = host.toLowerCase(Locale.US);

        boolean needsIDN = false;
        // Here we do easy checks and throw translated exceptions.
        // We do checks on the whole host name, not on each "label", so
        // we allow '.', and some untranslated errors will be thrown by IDN.toASCII()
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x2c ||
                c == 0x2f ||
                c >= 0x3a && c <= 0x40 ||
                c >= 0x5b && c <= 0x60 ||
                c >= 0x7b && c <= 0x7f) {
                String bad = "\"" + c + "\" (0x" + Integer.toHexString(c) + ')';
                throw new IllegalArgumentException(_t("Host name \"{0}\" contains illegal character {1}", host, bad));
            }
            if (c == DOT2) {host = host.replace(DOT2, DOT);}
            else if (c == DOT3) {host = host.replace(DOT3, DOT);}
            else if (c == DOT4) {host = host.replace(DOT4, DOT);}
            else if (c > 0x7f) {needsIDN = true;}
        }
        if (host.startsWith("-")) {
            throw new IllegalArgumentException(_t("Host name cannot start with \"{0}\"", "-"));
        }
        if (host.startsWith(".")) {
            throw new IllegalArgumentException(_t("Host name cannot start with \"{0}\"", "."));
        }
        if (host.endsWith("-")) {
            throw new IllegalArgumentException(_t("Host name cannot end with \"{0}\"", "-"));
        }
        if (host.endsWith(".")) {
            throw new IllegalArgumentException(_t("Host name cannot end with \"{0}\"", "."));
        }
        if (needsIDN) {
            if (host.startsWith("xn--")) {
                throw new IllegalArgumentException(_t("Host name cannot start with \"{0}\"", "xn--"));
            }
            if (host.contains(".xn--")) {
                throw new IllegalArgumentException(_t("Host name cannot contain \"{0}\"", ".xn--"));
            }
            if (haveIDN) {return IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);}
            throw new IllegalArgumentException(_t("Host name \"{0}\" requires conversion to ASCII but the conversion library is unavailable in this JVM", host));
        }
        return host;
    }

    /**
     * <p>Gets the base32 hash address for this destination.
     * @return the base32 hash address
     * @since 0.8.7
     */
    public String getB32() {
        byte[] hash = I2PAppContext.getGlobalContext().sha().calculateHash(dest).getData();
        return Base32.encode(hash) + ".b32.i2p";
    }

    /**
     * <p>Gets the base64 hash of the destination.
     * @return the base64 hash
     * @since 0.9
     */
    public String getB64() {
        return I2PAppContext.getGlobalContext().sha().calculateHash(dest).toBase64();
    }

    /**
     * <p>Sets the properties for this address entry.
     * @param p the properties to set
     * @since 0.8.7
     */
    public void setProperties(Properties p) {props = p;}

    /**
     * <p>Gets the source URL or name for this address entry.
     * @return the source URL or name
     * @since 0.8.7
     */
    public String getSource() {
        // The source is the name of an imported hosts.txt file or an address-helper URL,
        // and a subscription's host.txt may set it itself as an entry property, so it is
        // somebody else's text. details.jsp writes the result straight into the page as
        // markup, so escape it first - escaping leaves a scheme alone, the test below
        // still sees http:// - or a quote or angle bracket in it opens a tag of its own.
        String rv = DataHelper.escapeHTML(getProp("s"));
        if (rv.startsWith("http://")) {rv = "<a href=\"" + rv + "\" target=_top>" + rv + "</a>";}
        return rv;
    }

    /**
     * <p>Gets the source URL with hostname as display text for this address entry.
     * @return the source URL with hostname as display text
     * @since 0.9.66
     */
    public String getSourceHostname() {
        String rv = getProp("s");
        if (rv.startsWith("http://") || rv.startsWith("https://")) {
            try {
                java.net.URL url = new java.net.URL(rv);
                // Escaped for the page - the URL is an entry property a subscription may
                // have set itself, and the host name is read out of it, so either can
                // carry markup that would otherwise open a tag or break out of the title
                String href = DataHelper.escapeHTML(rv);
                String hostname = DataHelper.escapeHTML(url.getHost());
                rv = "<a href=\"" + href + "\" target=_blank title=\"" + _t("Source") + ": " + hostname + "\">" + hostname + "</a>";
            } catch (java.net.MalformedURLException e) {
                // If URL parsing fails, fall back to original behavior
                String esc = DataHelper.escapeHTML(rv);
                rv = "<a href=\"" + esc + "\" target=_blank title=\"" + _t("Source") + ": " + esc + "\">" + esc + "</a>";
            }
        } else if (rv.startsWith(_t("Imported from"))) {
           rv = "<a class=hostsImport title=\"" + _t("Imported from file") + "\"></a>";
        } else if (_t("Manually added via SusiDNS").equals(rv)) {
           rv = "<a class=manualAdd title=\"" + _t("Manually added") + "\"></a>";
        } else if (_t("Added via address helper").equals(rv)) {
            rv = "<a class=viaHelper title=\"" + _t("Via helper") + "\"></a>";
        } else if (rv.startsWith("Added via address helper from ")) {
            String remaining = rv.substring("Added via address helper from ".length());
            if (remaining.startsWith("<a href=\"") && remaining.contains("</a>")) {
                // Extract URL from existing HTML anchor
                int hrefStart = remaining.indexOf("href=\"") + 6;
                int hrefEnd = remaining.indexOf("\"", hrefStart);
                String urlPart = remaining.substring(hrefStart, hrefEnd);
                try {
                    java.net.URL url = new java.net.URL(urlPart);
                    String hostname = DataHelper.escapeHTML(url.getHost());
                    rv = "<a class=viaHelper title=\"" + _t("Via helper from") + ' ' + hostname + "\"></a>";
                } catch (java.net.MalformedURLException e) {
                    // If URL parsing fails, fall back to original behavior
                    rv = "<a class=viaHelper title=\"" + _t("Via helper from") + ' ' + DataHelper.escapeHTML(remaining) + "\"></a>";
                }
            } else if (remaining.startsWith("http://") || remaining.startsWith("https://")) {
                try {
                    java.net.URL url = new java.net.URL(remaining);
                    String hostname = DataHelper.escapeHTML(url.getHost());
                    rv = "<a class=viaHelper title=\"" + _t("Via helper from") + ' ' + hostname + "\"></a>";
                } catch (java.net.MalformedURLException e) {
                    // If URL parsing fails, fall back to original behavior
                     rv = "<a class=viaHelper title=\"" + _t("Via helper from") + ' ' + DataHelper.escapeHTML(remaining) + "\"></a>";
                }
            }
        }
        return rv;
    }

    /**
     * <p>Gets the date when this address was added.
     * @return the date when added
     * @since 0.8.7
     */
    public String getAdded() {return getDate("a");}

    /**
     * <p>Gets the date when this address was last modified.
     * @return the date when modified
     * @since 0.8.7
     */
    public String getModded() {return getDate("m");}

    /**
     * <p>Checks if this address has been validated.
     * @return true if validated
     * @since 0.9.26
     */
    public boolean isValidated() {return Boolean.parseBoolean(getProp("v"));}

    /**
     * <p>Gets the notes for this address entry, HTML escaped.
     * @return the notes, HTML escaped
     * @since 0.8.7
     */
    public String getNotes() {return DataHelper.escapeHTML(getProp("notes"));}

    /**
     * <p>Do this the easy way.
     * @return the certificate type as a string
     * @since 0.8.7
     */
    public String getCert() {
        int type = dest[384] & 0xff;
        switch (type) {
            case Certificate.CERTIFICATE_TYPE_NULL:
                return _t("None");

            case Certificate.CERTIFICATE_TYPE_HIDDEN:
                return _t("Hidden");
            case Certificate.CERTIFICATE_TYPE_SIGNED:
                return _t("Signed");
            case Certificate.CERTIFICATE_TYPE_KEY:
                return _t("Key");
            default:
                return _t("Type {0}", type);
        }
    }

    /**
     * <p>Do this the easy way.
     * @return the signature type as a string
     * @since 0.9.12
     */
    public String getSigType() {
        int type = dest[384] & 0xff;
        if (type != Certificate.CERTIFICATE_TYPE_KEY) {return _t("DSA 1024 bit");}
        int st = ((dest[387] & 0xff) << 8) | (dest[388] & 0xff);
        if (st == 0) {return _t("DSA 1024 bit");}
        SigType stype = SigType.getByCode(st);
        if (stype == null) {return _t("Type {0}", st);}
        return stype.toString();
    }

    /**
     * <p>Do this the easy way.
     * @return the encryption type as a string
     * @since 0.9.66
     */
    public String getEncType() {
        int type = dest[384] & 0xff;
        if (type != Certificate.CERTIFICATE_TYPE_KEY) {return _t("ElGamal 2048 bit");}
        int st = ((dest[389] & 0xff) << 8) | (dest[390] & 0xff);
        if (st == 0) {return _t("ElGamal 2048 bit");}
        EncType etype = EncType.getByCode(st);
        if (etype == null) {return _t("Type {0}", st);}
        return etype.toString();
    }

    /**
     * <p>Gets a property value for this address entry.
     * @param p the property key
     * @return non-null, "" if not found
     * @since 0.8.7, package private since 0.9.66
     */
    String getProp(String p) {
        if (props == null) {return "";}
        String rv = props.getProperty(p);
        return rv != null ? rv : "";
    }

    /**
     * <p>Parse a date property from the bean map.
     *
     * @param key the property key
     * @return the formatted date
     * @since 0.8.7
     */
    private String getDate(String key) {
        String d = getProp(key);
        if (!d.isEmpty()) {
            try {d = DataHelper.formatTime(Long.parseLong(d));}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
        return d;
    }

    /**
     * <p>Translate a string.
     *
     * @param s the string to translate
     * @return the translated string
     */
    private static String _t(String s) {return Messages.getString(s);}

    /**
     * <p>Translate a string with one parameter.
     *
     * @param s the string to translate
     * @param o the value substituted for the {0} placeholder in s
     * @return the translated string
     */
    private static String _t(String s, Object o) {return Messages.getString(s, o);}

    /**
     * <p>Translate a string with two parameters.
     *
     * @param s the string to translate
     * @param o the first parameter
     * @param o2 the second parameter
     * @return the translated string
     */
    private static String _t(String s, Object o, Object o2) {return Messages.getString(s, o, o2);}

}
