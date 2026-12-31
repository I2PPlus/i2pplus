package net.i2p.sam;

import java.util.Properties;
import java.util.regex.Pattern;
import net.i2p.I2PAppContext;
import net.i2p.util.Log;
import net.i2p.util.PasswordManager;

/**
 *
 * <p>This is the "default" implementation of the SAMSecureSession @interface
 * that behaves exactly like SAM without interactive authentication. It uses
 * the i2cp username and password properties for authentication. Implementers
 * can add their own means of authentication by substituting this interface
 * for their own.
 *
 * @since 1.8.0
 */
public class SAMSecureSession implements SAMSecureSessionInterface {
    /** <p>Logger for this class. */
    private final Log log = I2PAppContext.getGlobalContext().logManager().getLog(SAMHandlerFactory.class);

    /**
     * <p>The only field is the logger, which the field initialiser takes from the global
     * context, so a bare instance is ready to authenticate.
     */
    public SAMSecureSession() {}

    /**
     * <p>Authenticate based on the i2cp username/password.
     *
     * @param i2cpProps the I2CP session properties
     * @param props the SAM connection properties containing USER and PASSWORD
     * @return true if authentication succeeds
     * @throws SAMException if USER/PASSWORD not provided or authentication fails
     * @since 1.8.0
     */
    public boolean approveOrDenySecureSession(Properties i2cpProps, Properties props) throws SAMException {
        String user = props.getProperty("USER");
        String pw = props.getProperty("PASSWORD");
        if (user == null || pw == null) {
            log.warnThrottled("sam-auth-incomplete",
                              "SAM authentication refused -> " +
                              (user == null ? "No user name sent" : "No password sent"));
            throw new SAMException("USER and PASSWORD required");
        }
        String savedPW = i2cpProps.getProperty(SAMBridge.PROP_PW_PREFIX + user + SAMBridge.PROP_PW_SUFFIX);
        if (savedPW == null) {
            log.warnThrottled("sam-auth-no-account",
                              NO_ACCOUNT + loggableUser(user) + '"');
            throw new SAMException("Authorization failed");
        }
        PasswordManager pm = new PasswordManager(I2PAppContext.getGlobalContext());
        if (!pm.checkHash(savedPW, pw)) {
            log.warnThrottled("sam-auth-bad-password",
                              BAD_PASSWORD + loggableUser(user) + '"');
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            throw new SAMException("Authorization failed");
        }
        return true;
    }

    /** <p>Columns an emitted refusal row may spend. */
    static final int ROW_BUDGET = 100;

    /** <p>Refusal row for an account name this router has no password for. */
    static final String NO_ACCOUNT = "SAM authentication refused -> No account named \"";

    /** <p>Refusal row for a password that does not match the stored hash. */
    static final String BAD_PASSWORD = "SAM authentication refused -> Wrong password for \"";

    /**
     * <p>Characters of a client-supplied user name the row carries - what the
     * budget leaves once the longer row's own words and its closing quote are
     * paid for, so the widest row this path can emit is knowable.
     */
    static final int USER_MAX =
            ROW_BUDGET - Math.max(NO_ACCOUNT.length(), BAD_PASSWORD.length()) - 1;

    /**
     * <p>One run of whitespace, for normalizing a client-supplied name onto a
     * single line. Static because {@link String#replaceAll} compiles its pattern
     * on every call.
     */
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

    /**
     * <p>A client-supplied user name in the form the log carries it: whitespace
     * runs collapsed to single spaces, the name cut to what the {@value #ROW_BUDGET}
     * column row budget leaves. USER arrives on a line the client writes, up to
     * the 8192-byte SAM line limit, so an unbounded value both sprays the ring and
     * can start a row of its own with an embedded newline. The name itself is
     * kept: it is the actor of an auth refusal, and the credential this path
     * protects is the password, which is never written.
     *
     * @param user the name as sent, may be null
     * @return the name to write, "no user name" when there was nothing to name
     * @since 0.9.72+
     */
    static String loggableUser(String user) {
        if (user == null) {return "no user name";}
        String s = WHITESPACE_RUN.matcher(user).replaceAll(" ").trim();
        if (s.isEmpty()) {return "no user name";}
        return s.length() <= USER_MAX ? s : s.substring(0, USER_MAX);
    }
}
