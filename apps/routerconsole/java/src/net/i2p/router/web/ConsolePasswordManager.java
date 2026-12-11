package net.i2p.router.web;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import net.i2p.router.RouterContext;
import net.i2p.router.util.RouterPasswordManager;
import net.i2p.data.DataHelper;

/**
 * <p>Manage both plaintext and salted/hashed password storage in
 * {@code router.config}.
 *
 * @since 0.9.4
 */
public class ConsolePasswordManager extends RouterPasswordManager {

    /** <p>Property marking the password migration as done. */
    private static final String PROP_MIGRATED = "routerconsole.passwordManager.migrated";
    /** <p>Old plaintext console password property, migrated to a hash. */
    private static final String PROP_CONSOLE_OLD = "consolePassword";
    /** <p>User name the console password is stored under. */
    private static final String CONSOLE_USER = "admin";
    /** <p>Suffix of the hashed password property. */
    private static final String PROP_PBKDF2 = ".pbkdf2";
    /** <p>PBKDF2 rounds used when hashing a password. */
    private static final int PBKDF2_ITERATIONS = 1000000;
    /** <p>Splits a stored hash into its parts. */
    private static final Pattern COLON_SPLIT = Pattern.compile(":");
    /** <p>Generates password salts. */
    private static final SecureRandom _random = new SecureRandom();

    /**
     * <p>Create a manager over the router's config store, migrating any legacy
     * plaintext "consolePassword" entry to the salted/hash form on the way in.
     *
     * @param ctx the router context whose config store holds the passwords
     */
    public ConsolePasswordManager(RouterContext ctx) {
        super(ctx);
        migrateConsole();
    }

/**
 * <p>Straight MD5. Compatible with Jetty.
 *
 * @param realm e.g. i2cp, routerconsole, etc.
 * @param subrealm the HTTP digest subrealm, hashed between the user and the password
 * @param user null or "" for no user, already trimmed
 * @param pw plain text, already trimmed
 * @return if pw verified
 */
    public boolean checkMD5(String realm, String subrealm, String user, String pw) {
        // Check PBKDF2 first (new format)
        if (checkPBKDF2(realm, user, pw))
            return true;
        // Fall back to MD5 for backward compatibility
        String pfx = realm;
        if (user != null && !user.isEmpty())
            pfx += '.' + user;
        String hex = _context.getProperty(pfx + PROP_MD5);
        if (hex == null)
            return false;
        return DataHelper.eqCT(md5Hex(subrealm, user, pw), hex);
    }

    /**
     * <p>PBKDF2 hash for password storage.
     * Backward compatible - checks PBKDF2 first, falls back to MD5.
     *
     * @param realm e.g. i2cp, routerconsole, etc.
     * @param user null or "" for no user, already trimmed
     * @param pw plain text, already trimmed
     * @return if pw verified
     * @since 0.9.70+
     */
    private boolean checkPBKDF2(String realm, String user, String pw) {
        String pfx = realm;
        if (user != null && !user.isEmpty())
            pfx += '.' + user;
        String stored = _context.getProperty(pfx + PROP_PBKDF2);
        if (stored == null)
            return false;
        try {
            String[] parts = COLON_SPLIT.split(stored);
            if (parts.length != 3)
                return false;
            int iterations = Integer.parseInt(parts[0]);
            byte[] salt = HexDecode(parts[1]);
            byte[] hash = HexDecode(parts[2]);
            PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), salt, iterations, hash.length * 8);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] computed = skf.generateSecret(spec).getEncoded();
            return MessageDigest.isEqual(hash, computed);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            return false;
        }
    }

    /**
     * <p>Decode a fixed-width hex string into exactly hex.length()/2 bytes.
     * <p>
     * DELIBERATE DEVIATION from the DataHelper canonical-source rule:
     * {@link net.i2p.data.DataHelper#fromHexString} decodes via BigInteger and returns the
     * minimum-length, sign-aware representation - a leading '0' nibble is
     * stripped and a first nibble of 8-f gains an extra 0x00 byte. Password
     * salts and hashes must round-trip at their exact stored width; using
     * fromHexString here corrupted ~15/16 of PBKDF2 credentials and locked
     * users out of the console.
     *
     * @param hex even-length hex string, either case, no prefix
     * @return decoded bytes, always exactly hex.length()/2 long
     * @throws IllegalArgumentException on odd length or non-hex character
     * @since 0.9.70+
     */
    static byte[] HexDecode(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) {
            throw new IllegalArgumentException("Odd-length hex string");
        }
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex character in: " + hex);
            }
            out[i / 2] = (byte) ((hi << 4) + lo);
        }
        return out;
    }

    /**
     * <p>Get all MD5 usernames and passwords. Compatible with Jetty.
     * Any "null" user is NOT included..
     *
     * @param realm e.g. i2cp, routerconsole, etc.
     * @return Map of usernames to passwords (hex with leading zeros, 32 characters)
     */
    public Map<String, String> getMD5(String realm) {
        String pfx = realm + '.';
        Map<String, String> rv = new HashMap<>(4);
        for (Map.Entry<String, String> e : _context.router().getConfigMap().entrySet()) {
            String prop = e.getKey();
            if (prop.startsWith(pfx) && prop.endsWith(PROP_MD5)) {
                String user = prop.substring(0, prop.length() - PROP_MD5.length()).substring(pfx.length());
                String hex = e.getValue();
                if (!user.isEmpty() && hex.length() == 32)
                    rv.put(user, hex);
            }
        }
        return rv;
    }

    /**
     * <p>Get all users with PBKDF2 passwords.
     *
     * @param realm e.g. {@code routerconsole.auth.i2prouter}
     * @return Map of usernames to PBKDF2 hashes
     */
    public Map<String, String> getPBKDF2(String realm) {
        String pfx = realm + '.';
        Map<String, String> rv = new HashMap<>(4);
        for (Map.Entry<String, String> e : _context.router().getConfigMap().entrySet()) {
            String prop = e.getKey();
            if (prop.startsWith(pfx) && prop.endsWith(PROP_PBKDF2)) {
                String user = prop.substring(0, prop.length() - PROP_PBKDF2.length()).substring(pfx.length());
                String hash = e.getValue();
                if (!user.isEmpty() && hash != null && !hash.isEmpty())
                    rv.put(user, hash);
            }
        }
        return rv;
    }

    /**
     * <p>Migrate from plaintext to MD5 hash
     * Ref: RFC 2617.
     *
     * @return success or nothing to migrate
     */
    private boolean migrateConsole() {
        synchronized(ConsolePasswordManager.class) {
            if (_context.getBooleanProperty(PROP_MIGRATED))
                return true;
            // consolePassword
            String pw = _context.getProperty(PROP_CONSOLE_OLD);
            if (pw != null) {
                Map<String, String> toAdd = new HashMap<>(2);
                if (!pw.isEmpty()) {
                    saveMD5(RouterConsoleRunner.PROP_CONSOLE_PW, RouterConsoleRunner.JETTY_REALM,
                            CONSOLE_USER, pw);
                    toAdd.put(RouterConsoleRunner.PROP_PW_ENABLE, "true");
                }
                toAdd.put(PROP_MIGRATED, "true");
                List<String> toDel = Collections.singletonList(PROP_CONSOLE_OLD);
                return _context.router().saveConfig(toAdd, toDel);
            }
            return true;
        }
    }

    /**
     * <p>Straight MD5, no salt
     * Compatible with Jetty and RFC 2617.
     * <p>
     * Upgrades to PBKDF2 on save (subrealm is unused for PBKDF2).
     *
     * @param realm The full realm, e.g. {@code routerconsole.auth.i2prouter}, etc.
     * @param subrealm unused (for backward compatibility)
     * @param user non-null, non-empty, already trimmed
     * @param pw the plain text password to hash
     * @return true if the PBKDF2 entry reached {@code router.config}; false if the
     * JCE provider rejects PBKDF2 or the key spec
     */
    public boolean saveMD5(String realm, String subrealm, String user, String pw) {
        // Upgrade to PBKDF2 on save
        return savePBKDF2(realm, subrealm, user, pw);
    }

    /**
     * <p>Save password as PBKDF2 hash.
     * Backward compatible - saves new PBKDF2, keeps old MD5 for migration.
     *
     * @param realm The full realm
     * @param subrealm unused for PBKDF2
     * @param user non-null, non-empty
     * @param pw the plain text password to hash
     * @return true if the PBKDF2 entry reached {@code router.config}; false if the
     * JCE provider rejects PBKDF2 or the key spec
     * @since 0.9.70+
     */
    private boolean savePBKDF2(String realm, String subrealm, String user, String pw) {
        String pfx = realm;
        if (user != null && !user.isEmpty())
            pfx += '.' + user;
        try {
            byte[] salt = new byte[16];
            _random.nextBytes(salt);
            PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), salt, PBKDF2_ITERATIONS, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] hash = skf.generateSecret(spec).getEncoded();
            String stored = PBKDF2_ITERATIONS + ":" + HexEncode(salt) + ":" + HexEncode(hash);
            Map<String, String> toAdd = Collections.singletonMap(pfx + PROP_PBKDF2, stored);
            List<String> toDel = new ArrayList<>(4);
            toDel.add(pfx + PROP_PW);
            toDel.add(pfx + PROP_B64);
            toDel.add(pfx + ".crypt");
            toDel.add(pfx + PROP_SHASH);
            return _context.router().saveConfig(toAdd, toDel);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            return false;
        }
    }

    /**
     * <p>Encode a byte array to a lowercase hex string.
     * Two hex characters per byte with leading zeros.
     *
     * @param data the byte array to encode
     * @return lowercase hex string
     * @since 0.9.71+
     */
    static String HexEncode(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

}
