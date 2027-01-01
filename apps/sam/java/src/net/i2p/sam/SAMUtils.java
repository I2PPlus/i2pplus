package net.i2p.sam;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by human in 2004 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.I2PClient;
import net.i2p.client.I2PClientFactory;
import net.i2p.client.I2PSession;
import net.i2p.client.naming.NamingService;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;

/**
 * <p>Protocol helpers for SAM: destination/key parsing, naming lookups,
 * SAM parameter parsing, and random destination generation.
 */
class SAMUtils {

     /**
      * <p>The parsers and key helpers below are static, and so is the logger, so an
      * instance carries nothing.
      */
     SAMUtils() {}

     /** <p>Logger for this class. */
     private final static Log _log = new Log(SAMUtils.class);

    /** <p>The key for the command portion of a parsed SAM message. */
    public static final String COMMAND = "\"\"COMMAND\"\"";

    /** <p>The key for the opcode portion of a parsed SAM message. */
    public static final String OPCODE = "\"\"OPCODE\"\"";

    /**
     * <p>Message a SAM stream connect reports for a base32 address with no
     * leaseset. SAM clients match the text of a failed connect, so it is pinned
     * here and used by both the router-side naming lookup and the session-side
     * lookup, which must read the same to a client.
     */
    static final String LEASESET_NOT_FOUND = "Leaseset not found: ";

    /**
     * <p>Message a SAM stream connect reports when the session's own leaseset
     * lookup does not complete, as opposed to completing and finding nothing.
     */
    static final String LEASESET_LOOKUP_FAILED = "Leaseset lookup failed: ";

    /**
     * <p>How wide the finding line of a failed-connect row may run, the house limit
     * for one emitted log line.
     *
     * @since 0.9.72+
     */
    private static final int CONNECT_LINE_MAX = 100;

    /**
     * <p>An I2CP protocol number as the word a client uses for it, so a log row
     * never prints a bare protocol int.
     *
     * @param proto one of the {@link I2PSession} protocol constants
     * @return a name for the log, never null
     * @since 0.9.72+
     */
    static String protocolName(int proto) {
        switch (proto) {
            case I2PSession.PROTO_STREAMING: return "streaming";
            case I2PSession.PROTO_DATAGRAM: return "datagram";
            case I2PSession.PROTO_DATAGRAM_RAW: return "raw datagram";
            case I2PSession.PROTO_DATAGRAM2: return "datagram2";
            case I2PSession.PROTO_DATAGRAM3: return "datagram3";
            default: return "any";
        }
    }

    /**
     * <p>The row written for a failed STREAM CONNECT: what was attempted, to whom,
     * why it failed, and the SAM result code the client was handed. The exception's
     * own class name is left out - the message says what happened, and the class adds
     * a package the reader has to decode.
     * <p>The code goes on a segment of its own, not in a parenthetical beside the
     * reason. The reason is a sentence another subsystem wrote, and the longest one
     * measured on a live router - "Connection failed: No LeaseSet for destination",
     * 390 occurrences in one 2.5-hour window - put the row at 102 characters with the
     * code in brackets after it. A reason still too long for the log page is cut at a
     * word boundary, with no marker: the guide bans an ellipsis, and a row that ends
     * mid-sentence reads as one that was cut.
     *
     * @param status the SAM result code sent to the client, e.g. CANT_REACH_PEER
     * @param e the failure, not null; its message is the reason, and its simple
     *          class name is used when there is no message
     * @param label the destination's log label, already bracketed in the short
     *              base32 form the console links to a destination
     * @return the row on two lines, the first never past {@value #CONNECT_LINE_MAX}
     *         characters
     * @since 0.9.72+
     */
    static String connectFailureLine(String status, Exception e, String label) {
        String reason = e.getMessage();
        if (reason == null || reason.isEmpty())
            reason = e.getClass().getSimpleName();
        String lead = "STREAM CONNECT to " + label + " failed -> ";
        int room = CONNECT_LINE_MAX - lead.length();
        if (reason.length() > room) {
            int cut = reason.lastIndexOf(' ', room);
            reason = cut > 0 ? reason.substring(0, cut) : reason.substring(0, room);
        }
        return lead + reason + "\n* Result: " + status;
    }

    /** <p>A destination label for a destination with no usable hash. */
    static final String DEST_LABEL_UNKNOWN = "[unknown]";

    /**
     * <p>A destination as the router writes it in a log line: its hash in the
     * short base32 form, in brackets, the only form the console log links to a
     * destination. A SAM session's own destination is not the router's, so
     * naming it leaks nothing.
     *
     * @param dest the destination to name, may be null
     * @return e.g. "[tc73n4ki]", {@link #DEST_LABEL_UNKNOWN} with no hash to name it by
     * @since 0.9.72+
     */
    static String destLabel(Destination dest) {
        if (dest == null) {return DEST_LABEL_UNKNOWN;}
        try {
            Hash h = dest.calculateHash();
            if (h == null) {return DEST_LABEL_UNKNOWN;}
            String b32 = h.toShortBase32();
            return b32 != null ? '[' + b32 + ']' : DEST_LABEL_UNKNOWN;
        } catch (IllegalStateException e) {
            // keys not initialized, so there is no hash to name it by
            return DEST_LABEL_UNKNOWN;
        }
    }

    /**
     * <p>Generate a random destination key using DSA_SHA1 signature type.
     * Caller must close streams. Fails silently.
     *
     * @param priv Stream used to write the destination and private keys
     * @param pub Stream used to write the destination (may be null)
     */
    public static void genRandomKey(OutputStream priv, OutputStream pub) {
        genRandomKey(priv, pub, SigType.DSA_SHA1);
    }

    /**
     * <p>Generate a random destination key.
     * Caller must close streams. Fails silently.
     *
     * @param priv Stream used to write the destination and private keys
     * @param pub Stream used to write the destination (may be null)
     * @param sigType what signature type
     * @since 0.9.14
     */
    public static void genRandomKey(OutputStream priv, OutputStream pub, SigType sigType) {
        try {
            I2PClient c = I2PClientFactory.createClient();
            Destination d = c.createDestination(priv, sigType);
            priv.flush();

            if (pub != null) {
                d.writeBytes(pub);
                pub.flush();
            }
        } catch (I2PException e) {
            _log.error("Generating a random SAM destination failed", e);
        } catch (IOException e) {
            _log.error("Generating a random SAM destination failed", e);
        }
    }

    /**
     * <p>Check whether a base64-encoded {dest,privkey,signingprivkey[,offlinesig]} is valid
     * <p>
     * This only checks that the length is correct. It does not validate
     * for pubkey/privkey match, or check the signatures.
     *
     * @param dest The base64-encoded destination and keys to be checked (same format as PrivateKeyFile)
     * @return true if valid
     */
    public static boolean checkPrivateDestination(String dest) {
        byte[] b = Base64.decode(dest);
        if (b == null || b.length < 663) {return false;}
        ByteArrayInputStream destKeyStream = new ByteArrayInputStream(b);
        try {
            Destination d = Destination.create(destKeyStream);
            new PrivateKey().readBytes(destKeyStream);
            SigType dtype = d.getSigningPublicKey().getType();
            SigningPrivateKey spk = new SigningPrivateKey(dtype);
            spk.readBytes(destKeyStream);
            if (spk.isOffline()) {
                // offlineExpiration
                DataHelper.readLong(destKeyStream, 4);
                int itype = (int) DataHelper.readLong(destKeyStream, 2);
                SigType type = SigType.getByCode(itype);
                if (type == null) {return false;}
                SigningPublicKey transientSigningPublicKey = new SigningPublicKey(type);
                transientSigningPublicKey.readBytes(destKeyStream);
                Signature offlineSignature = new Signature(dtype);
                offlineSignature.readBytes(destKeyStream);
                // replace spk
                spk = new SigningPrivateKey(type);
                spk.readBytes(destKeyStream);
            }
        } catch (DataFormatException e) {return false;}
        catch (IOException e) {return false;}
        return destKeyStream.available() == 0;
    }

    /**
     * <p>Resolved the specified hostname.
     * @param name Hostname to be resolved
     * @return the Destination for the specified hostname, or null if not found
     */
    private static Destination lookupHost(String name) {
        NamingService ns = I2PAppContext.getGlobalContext().namingService();
        return ns.lookup(name);
    }

    /**
     * <p>Resolve the destination from a key or a hostname.
     * @param s Hostname or key to be resolved
     * @return the Destination for the specified hostname, non-null
     * @throws DataFormatException on bad Base64 or name not found
     */
    public static Destination getDest(String s) throws DataFormatException {
        // NamingService caches b64 so just use it for everything
        // TODO: Add a static local cache here so SAM doesn't flush the
        // NamingService cache
        Destination d = lookupHost(s);
        if (d == null) {
            String msg;
            if (s.length() >= 516) {msg = "Bad Base64 destination: ";}
            else if (isB32Address(s)) {msg = LEASESET_NOT_FOUND;}
            else {msg = "Hostname not found: ";}
            throw new DataFormatException(msg + s);
        }
        return d;
    }

    /**
     * <p>True if the destination string is a base32 address, i.e. it ends in
     * .b32.i2p and is too short to be a full base64 destination already carrying
     * the leases. Such a string names no leases of its own, so a session that
     * wants to reach it over its own tunnels must look the leaseset up.
     *
     * @param dest the destination string from a SAM command, not null
     * @return true if this is a base32 address needing a leaseset lookup
     * @since 0.9.72+
     */
    public static boolean isB32Address(String dest) {
        return dest.length() < 516 && dest.toLowerCase(Locale.US).endsWith(".b32.i2p");
    }

    /**
     * <p>Parse SAM parameters, and put them into a Properties object
     * <p>
     * Modified from EepGet.
     * COMMAND and OPCODE are mapped to upper case; keys, values, and ping data are not.
     * Double quotes around values are stripped.
     * <p>
     * Possible input:
     * <pre>
     *  COMMAND
     *  COMMAND OPCODE
     *  COMMAND OPCODE [key=val]...
     *  COMMAND OPCODE [key=" val with spaces "]...
     *  PING
     *  PONG
     *  PING any   thing goes
     *  PONG any   thing   goes
     *
     * Escaping is allowed with a backslash, e.g. \"
     *  No spaces before or after '=' allowed
     *  Keys may not be quoted
     *  COMMAND, OPCODE, and keys may not have '=' or whitespace unless escaped
     *  Duplicate keys not allowed
     * </pre>
     * <p>
     * A key without a value is not allowed by the spec, but is
     * returned with the value "true".
     * <p>
     * COMMAND is returned as the value of the key ""COMMAND"".
     * OPCODE, or the remainder of the PING/PONG line if any, is returned as the value of the key ""OPCODE"".
     *
     * @param args non-null
     * @return non-null, may be empty. Does not throw on missing COMMAND or OPCODE; caller must check.
     * @throws SAMException on some errors but not all
     */
    public static Properties parseParams(String args) throws SAMException {
        if (args == null) {
            if (_log.shouldWarn())
                _log.warn("Parsing SAM parameters failed -> No command given");
            return new Properties();
        }
        final Properties rv = new Properties();
        final StringBuilder buf = new StringBuilder(32);
        final int length = args.length();
        boolean isQuoted = false;
        String key = null;
        // We go one past the end to force a fake trailing space
        // to make things easier, so we don't need cleanup at the end
        for (int i = 0; i <= length; i++) {
            char c = (i < length) ? args.charAt(i) : ' ';
            switch (c) {
                case '"':
                    if (isQuoted) {
                        // keys never quoted
                        if (key != null) {
                            if (rv.setProperty(key, buf.length() > 0 ? buf.toString() : "true") != null) {
                                throw new SAMException("Duplicate parameter " + key);
                            }
                            key = null;
                        }
                        buf.setLength(0);
                    }
                    isQuoted = !isQuoted;
                    break;

                case '\r':
                case '\n':
                    break;

                case ' ':
                case '\b':
                case '\f':
                case '\t':
                    // whitespace - if we're in a quoted section, keep this as part of the quote, otherwise use it as a delim
                    if (isQuoted) {buf.append(c);}
                    else {
                        if (key != null) {
                            if (rv.setProperty(key, buf.length() > 0 ? buf.toString() : "true") != null) {
                                throw new SAMException("Duplicate parameter " + key);
                            }
                            key = null;
                        } else if (buf.length() > 0) {
                            // key without value
                            String k = buf.toString();
                            if (rv.isEmpty()) {
                                k =  k.toUpperCase(Locale.US);
                                rv.setProperty(COMMAND, k);
                                if (k.equals("PING") || k.equals("PONG")) {
                                    // eat the rest of the line
                                    if (i + 1 < args.length()) {
                                        String pingData = args.substring(i + 1);
                                        rv.setProperty(OPCODE, pingData);
                                    }
                                    i = length + 1; // this will force an end of the loop
                                }
                            } else if (rv.size() == 1) {
                                rv.setProperty(OPCODE, k.toUpperCase(Locale.US));
                            } else {
                                if (rv.setProperty(k, "true") != null) {
                                    throw new SAMException("Duplicate parameter " + k);
                                }
                            }
                        }
                        buf.setLength(0);
                    }
                    break;

                case '=':
                    if (isQuoted) {buf.append(c);}
                    else if (key != null) {buf.append(c);} // '=' in a value
                    else {
                        if (buf.length() == 0) {throw new SAMException("Empty parameter name");}
                        key = buf.toString();
                        buf.setLength(0);
                    }
                    break;

                case '\\':
                    if (++i >= length) {throw new SAMException("Unterminated escape");}
                    c = args.charAt(i);
                    // fall through...

                default:
                    buf.append(c);
                    break;
            }
        }
        // Nothing needed here, as we forced a trailing space in the loop
        // unterminated quoted content will be lost
        if (isQuoted) {throw new SAMException("Unterminated quote");}
        return rv;
    }

}
