package net.i2p.i2pcontrol.security;
/*
 * Copyright 2011 hottuna (dev@robertfoss.se)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Iterator;
import net.i2p.I2PAppContext;
import net.i2p.crypto.SHA256Generator;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.i2pcontrol.servlets.configuration.ConfigurationManager;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import org.mindrot.jbcrypt.BCrypt;

/**
 * <p>Manage the password storing for I2PControl.
 */
public class SecurityManager {
    /**
     * <p>Seed password stored when no auth.password has been configured yet.
     */
    public final static String DEFAULT_AUTH_PASSWORD = "itoopie";
    /** <p>Live tokens, by token string. */
    private final HashMap<String, AuthToken> authTokens;
    /** <p>Expires the tokens as they age out. */
    private final SimpleTimer2.TimedEvent timer;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Supplies the configured passwords. */
    private final ConfigurationManager _conf;
    /** <p>The context the manager runs in. */
    private final I2PAppContext _context;

    /**
     * <p>Create the security manager and start the sweeper that expires auth
     * tokens; no token store is loaded here.
     *
     * @param ctx the application context supplying the logger, random source and SHA-256 generator
     * @param ksp may be null (if webapp); currently unused, kept for the API
     * @param conf the configuration manager holding the persisted salt and password hash
     */
    public SecurityManager(I2PAppContext ctx, KeyStoreProvider ksp, ConfigurationManager conf) {
        _context = ctx;
        _conf = conf;
        _log = ctx.logManager().getLog(SecurityManager.class);
        authTokens = new HashMap<>();

        timer = new Sweeper();
    }

    /** <p>Stop the periodic auth token cleanup timer and clear all tokens */
    public void stopTimedEvents() {
        timer.cancel();
        synchronized (authTokens) {
            authTokens.clear();
        }
    }

    /**
     * <p>Hash pwd with using BCrypt with the default salt.
     * @param pwd the plaintext password to hash; it is combined with the
               persisted BCrypt salt, never stored in the clear
     * @return BCrypt hash of salt and input string
     */
    public String getPasswdHash(String pwd) {
        String salt;
        synchronized(_conf) {
            salt = _conf.getConf("auth.salt", "");
            if (salt.isEmpty()) {
                salt = BCrypt.gensalt(10, _context.random());
                _conf.setConf("auth.salt", salt);
                _conf.writeConfFile();
            }
        }
        return BCrypt.hashpw(pwd, salt);
    }

    /**
     * <p>Get saved password hash. Stores if not previously set.
     * @return BCrypt hash of salt and password
     */
    private String getSavedPasswdHash() {
        String pw;
        synchronized(_conf) {
            pw = _conf.getConf("auth.password", "");
            if (pw.isEmpty()) {
                pw = getPasswdHash(DEFAULT_AUTH_PASSWORD);
                _conf.setConf("auth.password", pw);
                _conf.writeConfFile();
            }
        }
        return pw;
    }

    /**
     * <p>Hash input one time with SHA-256, return Base64 encoded string.
     * @param string the value to hash, read as UTF-8 bytes before hashing
     * @return Base64 encoded string
     */
    public String getHash(String string) {
        SHA256Generator hashGen = _context.sha();
        byte[] bytes = string.getBytes(StandardCharsets.UTF_8);
        bytes = hashGen.calculateHash(bytes).toByteArray();
        return Base64.encode(bytes);
    }

    /**
     * <p>Is this password correct?
     * @param pwd the plaintext password to compare against the stored BCrypt hash
     * @return true if password is valid.
     */
    public boolean isValid(String pwd) {
        String storedPass = getSavedPasswdHash();
        byte[] p1 = DataHelper.getASCII(getPasswdHash(pwd));
        byte[] p2 = DataHelper.getASCII(storedPass);
        return p1.length == p2.length && DataHelper.eqCT(p1, 0, p2, 0, p1.length);
    }

    /**
     * <p>Is this password correct?
     * @return true if password is valid.
     */
    public boolean isDefaultPasswordValid() {
        return isValid(DEFAULT_AUTH_PASSWORD);
    }

    /**
     * <p>Add a Authentication Token if the provided password is valid.
     * The token will be valid for one day.
     * @param pwd the plaintext password to check; if it matches, a one-day token is issued
     * @return AuthToken if password is valid. If password is invalid null will be returned.
     */
    public AuthToken validatePasswd(String pwd) {
        if (isValid(pwd)) {
            AuthToken token = new AuthToken(this, pwd);
            synchronized (authTokens) {
                authTokens.put(token.getId(), token);
            }
            return token;
        } else {
            // A wrong password used to be silent, so an online guess against the
            // API left no trace at any level.
            _log.warnThrottled("i2pcontrol-auth-failed",
                               "API password rejected -> No token issued");
            return null;
        }
    }

    /**
     * <p>
     * Set new password. Old tokens will NOT remain valid, to encourage the new password being tested.
     * @param newPasswd the replacement plaintext password, hashed and stored
                    through the same BCrypt path as the existing one
     * @return Returns true if a new password was set.
     */
    public boolean setPasswd(String newPasswd) {
        String newHash = getPasswdHash(newPasswd);
        String oldHash = getSavedPasswdHash();

        if (!newHash.equals(oldHash)) {
            _conf.setConf("auth.password", newHash);
            _conf.writeConfFile();
            synchronized (authTokens) {
                authTokens.clear();
            }
            return true;
        }
        return false;
    }

    /**
     * <p>
     * Checks whether the AuthToken with the given ID exists and if it does whether is has expired.
     * @param tokenID - The token to validate
     * @throws InvalidAuthTokenException if no token with that ID is known
     * @throws ExpiredAuthTokenException if the token is known but past its
     *                                   expiry, in which case it is also removed from the store
     */
    public void verifyToken(String tokenID) throws InvalidAuthTokenException, ExpiredAuthTokenException {
        synchronized (authTokens) {
            AuthToken token = authTokens.get(tokenID);
            if (token == null)
                throw new InvalidAuthTokenException("AuthToken with ID: " + tokenID + " couldn't be found.");
            if (!token.isValid()) {
                authTokens.remove(tokenID);
                throw new ExpiredAuthTokenException("AuthToken with ID: " + tokenID + " expired " + token.getExpiryTime(), token.getExpiryTime());
            }
        }
        // Everything is fine. :)
    }

    /**
     * <p>Clean up old authorization tokens to keep the token store slim and fit.
     */
    private class Sweeper extends SimpleTimer2.TimedEvent {
        /**
         * <p>Schedule the cleanup pass, starting one day after startup and
         * repeating every 30 minutes.
         */
        public Sweeper() {
            super(_context.simpleTimer2(), AuthToken.VALIDITY_TIME * 24*60*60*1000L);
        }

        /**
         * <p>Drops every expired token from the store, then schedules the next pass.
         */
        public void timeReached() {
            if (_log.shouldDebug())
                _log.debug("Starting cleanup job..");
            synchronized (authTokens) {
                for (Iterator<AuthToken> iter = authTokens.values().iterator(); iter.hasNext(); ) {
                    AuthToken token = iter.next();
                    if (!token.isValid())
                        iter.remove();
                }
            }
            if (_log.shouldDebug())
                _log.debug("Cleanup job done.");
            schedule(30*60*1000L);
        }
    }
}
