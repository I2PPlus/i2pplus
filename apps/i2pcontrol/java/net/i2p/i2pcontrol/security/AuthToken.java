package net.i2p.i2pcontrol.security;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Locale;

/**
 * <p>Authentication token for I2PControl API access.
 * Provides time-limited authentication tokens for secure API access.
 */
public class AuthToken {
    /** <p>The VALIDITY_TIME. */
    static final int VALIDITY_TIME = 1; // Measured in days
    /** <p>Format for writing and reading the expiry date. */
    private static final ThreadLocal<DateFormat> EXPIRY_FORMAT = ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US));
    /** <p>The manager that issued this token. */
    private final SecurityManager _secMan;
    /** <p>Identifies the user the token belongs to. */
    private final String id;
    /** <p>When the token stops being accepted. */
    private final Date expiry;

    /**
     * <p>Creates a token from a password hash.
     *
     * @param secMan the security manager
     * @param password the password to hash
     */
    public AuthToken(SecurityManager secMan, String password) {
        _secMan = secMan;
        String hash = _secMan.getPasswdHash(password);
        this.id = _secMan.getHash(hash + System.currentTimeMillis());
        this.expiry = Date.from(Instant.now().plus(VALIDITY_TIME, ChronoUnit.DAYS));
    }

    /**
     * <p>The unique token ID.
     *
     * @return the token ID
     */
    public String getId() {
        return id;
    }

    /**
     * <p>Checks whether the AuthToken has expired.
     *
     * @return True if AuthToken hasn't expired. False in any other case.
     */
    public boolean isValid() {
        return new Date().before(expiry);
    }

    /**
     * <p>The expiry time as a formatted string.
     *
     * @return the expiry time string
     */
    public String getExpiryTime() {
        return EXPIRY_FORMAT.get().format(expiry);
    }

    /**
     * <p>The token ID as a string.
     *
     * @return the token ID
     */
    @Override
    public String toString() {
        return id;
    }

    /**
     * <p>Hash code based on the token ID.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return id.hashCode();
    }

    /**
     * <p>Equality based on the token ID.
     *
     * @param o the object to compare
     * @return true if equal
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AuthToken)) return false;
        AuthToken other = (AuthToken) o;
        return id.equals(other.id);
    }
}
