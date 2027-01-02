/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */
package net.i2p.router.client;

import java.util.Locale;
import net.i2p.crypto.Blinding;
import net.i2p.data.Base32;
import net.i2p.data.BlindData;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2cp.DestReplyMessage;
import net.i2p.data.i2cp.HostReplyMessage;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.SessionId;
import net.i2p.router.JobImpl;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Look up the lease of a hash, to convert it to a Destination for the client.
 * Or, since 0.9.11, lookup a host name in the naming service.
 */
class LookupDestJob extends JobImpl {
    /** <p>Logger for the destination lookup job. */
    private final Log _log;
    /** <p>The client runner that asked for the lookup. */
    private final ClientConnectionRunner _runner;
    /** <p>The client request id to reply to. */
    private final long _reqID;
    /** <p>Time allowed for the lookup. */
    private final long _timeout;
    /** <p>The hash being looked up. */
    private final Hash _hash;
    /** <p>The local name to look up, null if a hash was given. */
    private final String _name;
    /** <p>The session that asked for the lookup. */
    private final SessionId _sessID;
    /** <p>The local destination to search from, null if none. */
    private final Hash _fromLocalDest;
    /** <p>The blinded lookup data, null if not blinded. */
    private final BlindData _blindData;

    /** <p>Time allowed for a lookup unless given one. */
    private static final long DEFAULT_TIMEOUT = 15*1000L;
    /**
     * <p>Create a lookup job with the default timeout.
     *
     * @param context the router context
     * @param runner the client connection requesting the lookup
     * @param h the destination hash to look up
     * @param fromLocalDest the local destination to send the reply to, or null
     */
    public LookupDestJob(RouterContext context, ClientConnectionRunner runner, Hash h, Hash fromLocalDest) {
        this(context, runner, -1, DEFAULT_TIMEOUT, null, h, null, fromLocalDest);
    }

    /**
     * <p>One of h or name non-null.
     * <p>
     * For hash or b32 name, the dest will be returned if the LS can be found,
     * even if the dest uses unsupported crypto.
     *
     * @param context the router context the job runs against
     * @param runner the connection the resolved LeaseSet is handed to, or null if the caller only wants the lookup performed
     * @param reqID must be &gt;= 0 if name != null
     * @param timeout how long to wait for the LeaseSet or the name lookup, in milliseconds; DEFAULT_TIMEOUT (15000) is used by the short constructor
     * @param sessID must non-null if reqID &gt;= 0
     * @param h the destination hash to look up, mutually exclusive with name
     * @param name the base32 host name to resolve through the naming service, mutually exclusive with h
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.11
     */
    public LookupDestJob(RouterContext context, ClientConnectionRunner runner,
                         long reqID, long timeout, SessionId sessID, Hash h, String name,
                         Hash fromLocalDest) {
        super(context);
        _log = context.logManager().getLog(LookupDestJob.class);
        if ((h == null && name == null) ||
            (h != null && name != null) ||
            (reqID >= 0 && sessID == null) ||
            (reqID < 0 && name != null)) {
            if (_log.shouldWarn())
                _log.warn("Bad arguments");
            throw new IllegalArgumentException();
        }
        _runner = runner;
        _reqID = reqID;
        _timeout = timeout;
        _sessID = sessID;
        _fromLocalDest = fromLocalDest;
        BlindData bd = null;
        if (name != null && name.length() >= 60) {
            // convert a b32 lookup to a hash lookup
            String nlc = name.toLowerCase(Locale.US);
            if (nlc.endsWith(".b32.i2p")) {
                byte[] b = Base32.decode(nlc.substring(0, nlc.length() - 8));
                if (b != null) {
                    if (b.length == Hash.HASH_LENGTH) {
                        h = Hash.create(b);
                        if (_log.shouldDebug()) {
                        _log.debug("Converting name lookup " + name +
                                   " -> Destination: [" + h.toShortBase32() + "]");
                    }
                        name = null;
                    } else if (b.length >= 35) {
                        // encrypted LS2
                        // lookup the blinded hash
                        try {
                            bd = Blinding.decode(context, b);
                            SigningPublicKey spk = bd.getUnblindedPubKey();
                            BlindData bd2 = getContext().netDb().getBlindData(spk);
                            if (bd2 != null) {
                                // BlindData from database may have privkey or secret
                                // check if we need it but don't have it
                                if ((bd.getAuthRequired() && bd2.getAuthPrivKey() == null) ||
                                    (bd.getSecretRequired() && (bd2.getSecret() == null || bd2.getSecret().isEmpty()))) {
                                    // don't copy over existing info, this will force an immediate
                                    // failure in runJob()
                                    if (_log.shouldDebug()) {_log.debug("No auth or secret, immediate fail " + bd);}
                                } else {bd = bd2;}
                            } else {
                                long now = getContext().clock().now();
                                bd.setDate(now);
                                long exp = now + BlindData.lifetime(bd.getAuthRequired(), bd.getSecretRequired());
                                bd.setExpiration(exp);
                                getContext().netDb().setBlindData(bd);
                            }
                            h = bd.getBlindedHash();
                            if (_log.shouldDebug()) {
                                _log.debug("Converting name lookup " + name + " to blinded [" +
                                           h.toShortBase32() + "]" +
                                           "\n* Blind data: " + bd);
                            }
                            name = null;
                        } catch (RuntimeException re) {
                            if (_log.shouldWarn()) {_log.warn("Blinding name lookup failed -> Dropping lookup" +
                                                  " * Name: " + name + Log.errorWords(re));}
                            name = null; // Do NOT lookup as a name, naming service will call us again and infinite loop
                            // h and name both null, runJob will fail immediately
                        }
                    } else {
                        // The base32 decoded, but to a length no b32 form uses - neither a
                        // hash nor a blinded record. It is not a hostname either: sent to
                        // the naming service as one, it resolves back to this same string
                        // and asks us to look it up again.
                        name = null;
                    }
                } else {name = null;} // base32 decode fail
            }
        }
        _hash = h;
        _name = name;
        _blindData = bd;
    }
    /** <p>Return the name. */

    public String getName() { return _name != null ?
                                     "Lookup Hostname for Client" :
                                     "Lookup LeaseSet for Client";
    }
    /** <p>Execute the job. */

    public void runJob() {
        if (_blindData != null) {
            boolean fail1 = _blindData.getAuthRequired() && _blindData.getAuthPrivKey() == null;
            boolean fail2 = _blindData.getSecretRequired() &&
                            (_blindData.getSecret() == null || _blindData.getSecret().isEmpty());
            if (fail1 || fail2) {
                int code;
                if (fail1 && fail2) {code = HostReplyMessage.RESULT_SECRET_AND_KEY_REQUIRED;}
                else if (fail1) {code = HostReplyMessage.RESULT_KEY_REQUIRED;}
                else {code = HostReplyMessage.RESULT_SECRET_REQUIRED;}
                if (_log.shouldDebug()) {
                    _log.debug("Failed B33 lookup " + _blindData.getUnblindedPubKey() + " with code " + code);
                }
                returnFail(code);
                return;
            }
            // do this after the fail checks above, because even if we
            // have the dest, it won't help get a LS.
            Destination d = _blindData.getDestination();
            if (d != null) {
                if (_log.shouldDebug()) {
                    _log.debug("Found cached B33 lookup " + _blindData.getUnblindedPubKey() + " to " + d);
                }
                returnDest(d);
                return;
            }
        }
        if (_name != null) {
            // inline, ignore timeout
            Destination d = getContext().namingService().lookup(_name);
            if (d != null) {
                if (_log.shouldDebug()) {
                    _log.debug("Successful name lookup -> Hostname: " + _name);
                }
                returnDest(d);
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("Failed name lookup -> Address: " + _name.replace("\n", ""));
                }
                returnFail();
            }
        } else if (_hash != null) {
            DoneJob done = new DoneJob(getContext());
            // shorten timeout so we can respond before the client side times out
            long timeout = _timeout;
            if (timeout > 1500) {timeout -= 500;}
            // TODO tell router this is an encrypted lookup, skip 38 or earlier ffs?
            NetworkDatabaseFacade db = _runner.getFloodfillNetworkDatabaseFacade();
            if (db == null) {db = getContext().netDb();}
            db.lookupDestination(_hash, done, timeout, _fromLocalDest);
        } else {returnFail(HostReplyMessage.RESULT_DECRYPTION_FAILURE);} // blinding decode fail
    }

    /** <p>Job cleaning up when the lookup finishes. */
    private class DoneJob extends JobImpl {
        /**
         * <p>Builds the done job.
         *
         * @param enclosingContext the router context
         */
        public DoneJob(RouterContext enclosingContext) {super(enclosingContext);}
        /** <p>Return the name. */

        public String getName() {return "Lookup LeaseSet &amp; Reply to Client";}
        /** <p>Execute the job. */

        public void runJob() {
            NetworkDatabaseFacade db = _runner.getFloodfillNetworkDatabaseFacade();
            if (db == null) {db = getContext().netDb();}
            Destination dest = db.lookupDestinationLocally(_hash);
            if (dest == null && _blindData != null) {
                // TODO store and lookup original hash instead
                LeaseSet ls = db.lookupLeaseSetLocally(_hash);
                if (ls != null && ls.getType() == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                    // already decrypted
                    EncryptedLeaseSet encls = (EncryptedLeaseSet) ls;
                    LeaseSet decls = encls.getDecryptedLeaseSet();
                    if (decls != null) {dest = decls.getDestination();}
                }
            }
            if (dest != null) {
                if (_log.shouldDebug()) {_log.debug("Successful destination lookup " + dest);}
                returnDest(dest);
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("Failed destination lookup -> Destination: [" +
                               _hash.toShortBase32() + "]");
                }
                returnFail();
            }
        }
    }

    /**
     * <p>Sends the destination found to the client.
     *
     * @param d the destination to return, null if none was found
     */
    private void returnDest(Destination d) {
        I2CPMessage msg;
        if (_reqID >= 0) {msg = new HostReplyMessage(_sessID, d, _reqID, null);}
        else {msg = new DestReplyMessage(d);}
        try {_runner.doSend(msg);}
        catch (I2CPMessageException ime) { /* ignored */ }
    }

    /**
     * <p>Return the request ID or failed hash so the client can correlate replies with requests.
     *
     * @since 0.8.3
     */
    private void returnFail() {returnFail(HostReplyMessage.RESULT_FAILURE);}

    /**
     * <p>Return the request ID or failed hash so the client can correlate replies with requests.
     *
     * @param code failure code, greater than zero, only used for HostReplyMessage
     * @since 0.9.43
     */
    private void returnFail(int code) {
        I2CPMessage msg;
        if (_reqID >= 0) {msg = new HostReplyMessage(_sessID, code, _reqID);}
        else if (_hash != null) {msg = new DestReplyMessage(_hash);}
        else {return;} // shouldn't happen
        try {_runner.doSend(msg);}
        catch (I2CPMessageException ime) { /* ignored */ }
    }

}
