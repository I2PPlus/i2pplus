package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.List;
import java.util.Properties;
import net.i2p.CoreVersion;
import net.i2p.client.I2PClient;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.BlindData;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.EncryptedLeaseSet;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.data.Payload;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.i2cp.BandwidthLimitsMessage;
import net.i2p.data.i2cp.BlindingInfoMessage;
import net.i2p.data.i2cp.CreateLeaseSet2Message;
import net.i2p.data.i2cp.CreateLeaseSetMessage;
import net.i2p.data.i2cp.CreateSessionMessage;
import net.i2p.data.i2cp.DestLookupMessage;
import net.i2p.data.i2cp.DestroySessionMessage;
import net.i2p.data.i2cp.GetBandwidthLimitsMessage;
import net.i2p.data.i2cp.GetDateMessage;
import net.i2p.data.i2cp.HostLookupMessage;
import net.i2p.data.i2cp.I2CPMessage;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.I2CPMessageReader;
import net.i2p.data.i2cp.MessageId;
import net.i2p.data.i2cp.MessagePayloadMessage;
import net.i2p.data.i2cp.MessageStatusMessage;
import net.i2p.data.i2cp.ReceiveMessageBeginMessage;
import net.i2p.data.i2cp.ReceiveMessageEndMessage;
import net.i2p.data.i2cp.ReconfigureSessionMessage;
import net.i2p.data.i2cp.SendMessageExpiresMessage;
import net.i2p.data.i2cp.SendMessageMessage;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.i2cp.SessionId;
import net.i2p.data.i2cp.SessionStatusMessage;
import net.i2p.data.i2cp.SetDateMessage;
import net.i2p.router.ClientTunnelSettings;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.PasswordManager;

/**
 * <p>Receive events from the client and handle them accordingly (updating the runner when
 * necessary).
 */
class ClientMessageEventListener implements I2CPMessageReader.I2CPMessageEventListener {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The router context. */
    protected final RouterContext _context;
    /** <p>The client connection runner. */
    protected final ClientConnectionRunner _runner;
    /** <p>True when the client must present credentials. */
    private final boolean  _enforceAuth;
    /** <p>True once the client has authenticated. */
    private volatile boolean _authorized;

    /** <p>Property naming the client's credentials. */
    private static final String PROP_AUTH = "i2cp.auth";
    /** <p>If true, user/pw must be in {@link GetDateMessage}. */
    private static final String PROP_AUTH_STRICT = "i2cp.strictAuth";

    /**
     * <p>Create a new event listener for the given client connection.
     *
     * @param context the router context
     * @param runner the client connection runner
     * @param enforceAuth set false for in-JVM, true for socket access
     */
    public ClientMessageEventListener(RouterContext context, ClientConnectionRunner runner, boolean enforceAuth) {
        _context = context;
        _log = _context.logManager().getLog(ClientMessageEventListener.class);
        _runner = runner;
        _enforceAuth = enforceAuth;
        if ((!_enforceAuth) || !_context.getBooleanProperty(PROP_AUTH)) {_authorized = true;}
    }

    /**
     * <p>Handle an incoming message and dispatch it to the appropriate handler.
     */
    @Override
    public void messageReceived(I2CPMessageReader reader, I2CPMessage message) {
        if (_runner.isDead()) {
            if (_log.shouldInfo()) {_log.info("Received an I2CP message for session " + message.sessionId() +
                   " but the runner is dead -> Dropping it");}
            return;
        }
        if (_log.shouldDebug()) {_log.debug("Message received:\n" + message);}
        int type = message.getType();
        if (!_authorized) {
            // Default true as of 0.9.16
            boolean strict = _context.getBooleanPropertyDefaultTrue(PROP_AUTH_STRICT);
            if ((strict && type != GetDateMessage.MESSAGE_TYPE) ||
                (type != CreateSessionMessage.MESSAGE_TYPE &&
                 type != GetDateMessage.MESSAGE_TYPE &&
                 type != DestLookupMessage.MESSAGE_TYPE &&
                 type != GetBandwidthLimitsMessage.MESSAGE_TYPE)) {
                _log.error("Received message type " + type + " without required authentication");
                _runner.disconnectClient("Authorization required");
                return;
            }
        }
        switch (message.getType()) {
            case GetDateMessage.MESSAGE_TYPE:
                handleGetDate((GetDateMessage)message);
                break;
            case SetDateMessage.MESSAGE_TYPE:
                handleSetDate((SetDateMessage)message);
                break;
            case CreateSessionMessage.MESSAGE_TYPE:
                handleCreateSession((CreateSessionMessage)message);
                break;
            case SendMessageMessage.MESSAGE_TYPE:
                handleSendMessage((SendMessageMessage)message);
                break;
            case SendMessageExpiresMessage.MESSAGE_TYPE:
                handleSendMessage((SendMessageExpiresMessage)message);
                break;
            case ReceiveMessageBeginMessage.MESSAGE_TYPE:
                handleReceiveBegin((ReceiveMessageBeginMessage)message);
                break;
            case ReceiveMessageEndMessage.MESSAGE_TYPE:
                handleReceiveEnd((ReceiveMessageEndMessage)message);
                break;
            case CreateLeaseSetMessage.MESSAGE_TYPE:
            case CreateLeaseSet2Message.MESSAGE_TYPE:
                handleCreateLeaseSet((CreateLeaseSetMessage)message);
                break;
            case DestroySessionMessage.MESSAGE_TYPE:
                handleDestroySession((DestroySessionMessage)message);
                break;
            case DestLookupMessage.MESSAGE_TYPE:
                handleDestLookup((DestLookupMessage)message);
                break;
            case HostLookupMessage.MESSAGE_TYPE:
                handleHostLookup((HostLookupMessage)message);
                break;
            case ReconfigureSessionMessage.MESSAGE_TYPE:
                handleReconfigureSession((ReconfigureSessionMessage)message);
                break;
            case GetBandwidthLimitsMessage.MESSAGE_TYPE:
                handleGetBWLimits((GetBandwidthLimitsMessage)message);
                break;
            case BlindingInfoMessage.MESSAGE_TYPE:
                handleBlindingInfo((BlindingInfoMessage)message);
                break;
            default:
                if (_log.shouldWarn()) {_log.warn("Unhandled I2CP type received: " + message.getType());}
        }
    }

    /**
     * <p>Handle notification that there was an error.
     */
    @Override
    public void readError(I2CPMessageReader reader, Exception error) {
        if (_runner.isDead()) {return;}
        if (_log.shouldWarn()) {_log.warn("Unclassified error occurred -> Error: " + DataHelper.messageOf(error));}
        // Is this is a little drastic for an unknown message type?
        // Send the whole exception string over for diagnostics
        _runner.disconnectClient(error.toString());
        _runner.stopRunning();
    }

    public void disconnected(I2CPMessageReader reader) {
        if (_runner.isDead()) {return;}
        _runner.disconnected();
    }

    /**
     * <p>Defaults in GetDateMessage options are NOT honored.
     * Defaults are not serialized out-of-JVM, and the router does not recognize defaults in-JVM.
     * Client side must promote defaults to the primary map.
     *
     * @param message the client's date request carrying its version and options
     */
    private void handleGetDate(GetDateMessage message) {
        // sent by clients >= 0.8.7
        String clientVersion = message.getVersion();
        if (clientVersion != null) {_runner.setClientVersion(clientVersion);}
        Properties props = message.getOptions();
        if (!checkAuth(props)) {return;}
        try {
            // only send version if the client can handle it (0.8.7 or greater)
            _runner.doSend(new SetDateMessage(clientVersion != null ? CoreVersion.PUBLISHED_VERSION : null));
        } catch (I2CPMessageException ime) {
            if (_log.shouldError()) {_log.error("Error writing out SetDate message", ime);}
        }
    }

    /**
     * <p>Do not allow a client to set the router's clock.
     * As of 0.8.7 this handler deliberately does nothing.
     *
     * @param message the client's date request, ignored
     */
    private void handleSetDate(SetDateMessage message) {
        // intentionally empty - do not allow clients to set the router clock
    }

    /**
     * <p>Handle a CreateSessionMessage.
     * On errors, we could perhaps send a SessionStatusMessage with STATUS_INVALID before
     * sending the DisconnectMessage... but right now the client will send _us_ a
     * DisconnectMessage in return, and not wait around for our DisconnectMessage.
     * So keep it simple.
     * <p>
     * Defaults in {@link SessionConfig} options are, in general, NOT honored.
     * In-JVM client side must promote defaults to the primary map.
     *
     * @param message the session creation request carrying the SessionConfig
     */
    private void handleCreateSession(CreateSessionMessage message) {
        SessionConfig in = message.getSessionConfig();
        Destination dest = in.getDestination();
        if (dest.getEncType() != EncType.ELGAMAL_2048) {
            // Enc type in key cert, proposal 145, unsupported
            _runner.disconnectClient("Non-ElGamal encryption type in key certificate unsupported");
            return;
        }
        if (in.verifySignature()) {
            if (_log.shouldDebug()) {_log.debug("Signature verified correctly on CreateSession message");}
        } else {
            // For now, we do NOT send a SessionStatusMessage - see javadoc above
            int itype = dest.getCertificate().getCertificateType();
            SigType stype = SigType.getByCode(itype);
            if (stype == null || !stype.isAvailable()) {
                _log.error("Client requested unsupported Signature type " + itype);
                _runner.disconnectClient("Unsupported Signature type " + itype);
            } else if (in.tooOld()) {
                long skew = _context.clock().now() - in.getCreationDate().getTime();
                String msg = "Create session message client clock skew? ";
                if (skew >= 0) {msg += DataHelper.formatDuration(skew) + " in the past";}
                else {msg += DataHelper.formatDuration(0 - skew) + " in the future";}
                _log.error(msg);
                _runner.disconnectClient(msg);
            } else if (in.getOfflineSignature() != null && in.getOfflineExpiration() < _context.clock().now()) {
                String msg = "Offline signature for tunnel expired " + DataHelper.formatTime(in.getOfflineExpiration());
                _log.log(Log.CRIT, msg);
                _runner.disconnectClient(msg);
            } else {
                _log.error("Signature verification failed on a create session message\n* " + in);
                _runner.disconnectClient("Invalid signature on CreateSessionMessage");
            }
            return;
        }

        // Auth, since 0.8.2
        Properties inProps = in.getOptions();
        if (!checkAuth(inProps)) {return;}

        SessionId id = _runner.getSessionId(dest.calculateHash());
        if (id != null) {
            _runner.disconnectClient("Already have session " + id);
            return;
        }

        // Copy over the whole config structure so we don't later corrupt it on
        // the client side if we change settings or later get a
        // ReconfigureSessionMessage
        SessionConfig cfg = new SessionConfig(dest);
        cfg.setSignature(in.getSignature());
        Properties props = new Properties();
        boolean isPrimary = _runner.getSessionIds().isEmpty();
        if (!isPrimary) {
            // all the primary options, then the overrides from the alias
            SessionConfig pcfg = _runner.getPrimaryConfig();
            if (pcfg != null) {props.putAll(pcfg.getOptions());}
            else {_log.error("Building the session config failed -> No primary config");}
        }
        props.putAll(inProps);
        String senc = props.getProperty("i2cp.leaseSetEncType");
        if (senc != null) {
            String[] senca = DataHelper.split(senc, ",");
            for (String sencaa : senca) {
                EncType type = EncType.parseEncType(sencaa);
                if (type != null) {
                    if (!type.isAvailable()) {
                        String msg = "Unsupported crypto type: " + type;
                        _log.error(msg);
                        _runner.disconnectClient(msg);
                        return;
                    }
                } else {
                    String msg = "Unsupported crypto type: " + sencaa;
                    _log.error(msg);
                    _runner.disconnectClient(msg);
                    return;
                }
            }
        }
        String lsType = props.getProperty("i2cp.leaseSetType");
        if ("5".equals(lsType)) {
            SigType stype = dest.getSigningPublicKey().getType();
            if (stype != SigType.EdDSA_SHA512_Ed25519 && stype != SigType.RedDSA_SHA512_Ed25519) {
                _runner.disconnectClient("Invalid sig type for encrypted LeaseSet");
                return;
            }
        } else if ("7".equals(lsType)) {
            // Prevent tunnel builds for Meta LS
            // more TODO
            props.setProperty("inbound.length", "0");
            props.setProperty("outbound.length", "0");
            props.setProperty("inbound.lengthVariance", "0");
            props.setProperty("outbound.lengthVariance", "0");
        } else if (lsType == null && props.getProperty(SessionConfig.PROP_OFFLINE_SIGNATURE) != null) {
            props.setProperty("i2cp.leaseSetType", "3"); // force type 3
        }
        // Ensure we have the nickname properties set
        String name = props.getProperty("inbound.nickname");
        if (name == null || name.trim().isEmpty()) {
            name = dest.toBase32();
            props.setProperty("inbound.nickname", name);
        }
        String name2 = props.getProperty("outbound.nickname");
        if (name2 == null || name2.trim().isEmpty()) {
            props.setProperty("outbound.nickname", name);
        }
        cfg.setOptions(props);
        // this sets the session id
        int status = _runner.sessionEstablished(cfg);
        if (status != SessionStatusMessage.STATUS_CREATED) {
            // For now, we do NOT send a SessionStatusMessage - see javadoc above
            String msg;
            if (status == SessionStatusMessage.STATUS_DUP_DEST) {msg = "Duplicate destination";}
            // not in spec, change to INVALID if we send it
            // status = SessionStatusMessage.STATUS_INVALID
            else if (status == SessionStatusMessage.STATUS_INVALID) {msg = "Bad session configuration parameters";}
            else if (status == SessionStatusMessage.STATUS_REFUSED) {msg = "Session limit exceeded";}
            else {msg = "unknown error";}
            // The code is an int a reader cannot decode at 3am, and the mapping is
            // right here, so log the words it stands for and keep the number beside
            // it for grepping.
            if (_log.shouldError()) {_log.error("Session establish failed -> " + msg + " (Status: " + status + ")");}
            _runner.disconnectClient(msg);
            return;
        }

        id = _runner.getSessionId(dest.calculateHash()); // get the new session ID

        if (_log.shouldInfo()) {
            _log.info("Session " + id + " established -> Destination: [" +
                      dest.calculateHash().toShortBase32() + "]");
        }
        if (isPrimary) {
            sendStatusMessage(id, status);
            startCreateSessionJob(cfg);
        } else {
            SessionConfig pcfg = _runner.getPrimaryConfig();
            if (pcfg != null) {
                ClientTunnelSettings settings = new ClientTunnelSettings(dest.calculateHash());
                settings.readFromProperties(props);
                // addAlias() sends the create lease set msg, so we have to send the SMS first
                sendStatusMessage(id, status);
                boolean ok = _context.tunnelManager().addAlias(dest, settings, pcfg.getDestination());
                if (!ok) {_log.error("Add alias failed");} // FIXME cleanup
            } else {
                _log.error("Adding the alias failed -> No primary config");
                status = SessionStatusMessage.STATUS_INVALID;
                sendStatusMessage(id, status);
            // FIXME cleanup
            }
        }
    }

    /**
     * <p>Side effect - sets _authorized.
     * Side effect - disconnects session if not authorized.
     *
     * @param props contains {@code i2cp.username} and {@code i2cp.password}, may be null
     * @return true if the session is authorized; false if authentication is
     * enforced and failed, which disconnects the client
     * @since 0.9.11
     */
    private boolean checkAuth(Properties props) {
        if (_authorized) {return true;}
        if (_enforceAuth && _context.getBooleanProperty(PROP_AUTH)) {
            String user = null;
            String pw = null;
            if (props != null) {
                user = props.getProperty(I2PClient.PROP_USER);
                pw = props.getProperty(I2PClient.PROP_PW);
            }
            if (user == null || user.isEmpty() || pw == null || pw.isEmpty()) {
                _log.logAlways(Log.WARN, "I2CP authentication failed");
                _runner.disconnectClient("Authorization required, specify i2cp.username and i2cp.password in options");
                _authorized = false;
                return false;
            }
            PasswordManager mgr = new PasswordManager(_context);
            if (!mgr.checkHash(PROP_AUTH, user, pw)) {
                String msg = "I2CP authentication failed -> User: " + user + " on " + _runner.getAddress();
                _log.logAlways(Log.WARN, msg);
                try { Thread.sleep(3000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                _runner.disconnectClient(msg);
                _authorized = false;
                return false;
            }
            if (_log.shouldInfo()) {_log.info("I2CP auth success for user: " + user);}
        }
        _authorized = true;
        return true;
    }

    /**
     * <p>Override for testing.
     *
     * @param config the session config
     * @since 0.9.8
     */
    protected void startCreateSessionJob(SessionConfig config) {
        _context.jobQueue().addJob(new CreateSessionJob(_context, config));
    }

    /**
     * <p>Handle a SendMessageMessage: give it a message Id, have the ClientManager distribute
     * it, and send the client an ACCEPTED message.
     *
     * @param message the outbound message with its session id and payload
     */
    private void handleSendMessage(SendMessageMessage message) {
        SessionId sid = message.getSessionId();
        SessionConfig cfg = _runner.getConfig(sid);
        if (cfg == null) {
            List<SessionId> current = _runner.getSessionIds();
            String msg = "SendMessage invalid session: " + sid + " current: " + current;
            if (_log.shouldError()) {_log.error(msg);}
            // Just drop the message for now, don't kill the whole socket...
            // bugs on client side, esp. prior to 0.9.21, may cause sending
            // of messages before the session is established
            // do this instead:
            if (sid != null && message.getNonce() > 0) {
                MessageStatusMessage status = new MessageStatusMessage();
                status.setMessageId(_runner.getNextMessageId());
                status.setSessionId(sid.getSessionId());
                status.setSize(0);
                status.setNonce(message.getNonce());
                status.setStatus(MessageStatusMessage.STATUS_SEND_FAILURE_BAD_SESSION);
                try {_runner.doSend(status);}
                catch (I2CPMessageException ime) {
                    if (_log.shouldWarn()) {
                        _log.warn("Sending message status failed -> Reporting bad session" +
                                  Log.errorWords(ime));
                    }
                }
            }
            return;
        }
        if (_log.shouldDebug()) {_log.debug("Handling a client send-message request");}
        long beforeDistribute = _context.clock().now();
        MessageId id;
        try {
            // ClientMessagePool runs OCMOSJ inline
            // don't let bugs there kill the whole session
            id = _runner.distributeMessage(message);
        } catch (Exception e) {
            _log.error("Error sending message", e);
            MessageStatusMessage status = new MessageStatusMessage();
            status.setMessageId(_runner.getNextMessageId());
            if (sid != null) {status.setSessionId(sid.getSessionId());}
            status.setSize(0);
            status.setNonce(message.getNonce());
            status.setStatus(MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER);
            try {_runner.doSend(status);}
            catch (I2CPMessageException ime) {
                if (_log.shouldWarn()) {_log.warn("Sending message status failed -> Reporting router failure" +
                                  Log.errorWords(ime));}
            }
            return;
        }
        long timeToDistribute = _context.clock().now() - beforeDistribute;
        // session already validated above: cfg was non-null or we returned
        _runner.ackSendMessage(sid, id, message.getNonce());
        if ((timeToDistribute > 50) && (_log.shouldDebug())) {
            _log.debug("Took too long to distribute the message (which holds up the ACK): " + timeToDistribute);
        }
    }

    /**
     * <p>Outcome of validating a client-supplied receive request against the state
     * the router holds for this connection.
     *
     * @since 0.9.72+
     */
    enum ReceiveRequest {
        /** <p>The session is live and a payload is retained; serve or release it. */
        ALLOWED,
        /** <p>The message names no live session on this connection. */
        UNKNOWN_SESSION,
        /** <p>The session is live but no payload is retained for the message id. */
        NO_PAYLOAD
    }

    /**
     * <p>Validate a ReceiveMessageBeginMessage before any retained payload is read.
     * <p>The router keeps a single payload map per connection, not per session, so
     * a message that names a message id alone is not enough to authorize access.
     * The message must also name a live session on this connection. Session-level
     * validation is the right granularity because every session on a connection
     * must already share one keypair, so sessions of one connection are not
     * mutually untrusted.
     *
     * @param cfg the session named by the message, or null if there is no such session
     * @param payload the retained payload for the message id, or null if none is retained
     * @return the request outcome, never null
     * @since 0.9.72+
     */
    static ReceiveRequest classifyReceiveBegin(SessionConfig cfg, Payload payload) {
        if (cfg == null) {return ReceiveRequest.UNKNOWN_SESSION;}
        if (payload == null) {return ReceiveRequest.NO_PAYLOAD;}
        return ReceiveRequest.ALLOWED;
    }

    /**
     * <p>Validate a ReceiveMessageEndMessage before the retained payload is released.
     * <p>Uses the same rule as {@link #classifyReceiveBegin}: the message must name
     * a live session on this connection, and the payload must actually be retained.
     * A message id that is not retained needs no action, so it is reported
     * separately from a rejected session.
     *
     * @param cfg the session named by the message, or null if there is no such session
     * @param payload the retained payload for the message id, or null if none is retained
     * @return the request outcome, never null
     * @since 0.9.72+
     */
    static ReceiveRequest classifyReceiveEnd(SessionConfig cfg, Payload payload) {
        return classifyReceiveBegin(cfg, payload);
    }

    /**
     * <p>The client asked for a message, so we send it to them.
     * <p>
     * This is only when not in fast receive mode.
     * In the default fast receive mode, data is sent in {@link MessageReceivedJob}.
     * <p>
     * A message naming no live session is dropped, as is a message for which no
     * payload is retained; see {@link #classifyReceiveBegin}.
     *
     * @param message the request naming the message id to deliver
     */
    private void handleReceiveBegin(ReceiveMessageBeginMessage message) {
        if (_runner.isDead()) {return;}
        if (_log.shouldDebug()) {_log.debug("Handling receive begin -> Id: " + message.getMessageId());}
        Payload payload = _runner.getPayload(new MessageId(message.getMessageId()));
        ReceiveRequest request = classifyReceiveBegin(_runner.getConfig(message.sessionId()), payload);
        if (request != ReceiveRequest.ALLOWED) {
            // The unknown-session case is a debug line, so it must not sit behind
            // the warn gate, where it would never print at debug level.
            if (request == ReceiveRequest.UNKNOWN_SESSION) {
                if (_log.shouldDebug())
                    _log.debug("ReceiveBegin for unknown session " + message.sessionId() +
                               " (MsgID " + message.getMessageId() + ") -> Message ignored");
            } else if (_log.shouldWarn()) {
                _log.warn("Payload for MsgID " + message.getMessageId() + " is null -> Message ignored");
            }
            return;
        }
        MessagePayloadMessage msg = new MessagePayloadMessage(message.getSessionId(), message.getMessageId(), payload);
        try {_runner.doSend(msg);}
        catch (I2CPMessageException ime) {
            String emsg = "Sending data to client failed -> Dropping payload" +
                        " * Destination: " + _runner.getDestHash();
            if (_log.shouldWarn()) {_log.warn(emsg + Log.errorWords(ime));}
            else {_log.logAlways(Log.WARN, emsg);}
            _runner.removePayload(new MessageId(message.getMessageId()));
        }
    }

    /**
     * <p>The client told us that the message has been received completely, so the
     * retained payload is released.
     * <p>
     * The message must name a live session on this connection. The payload map
     * is per connection rather than per session, so a message id alone would
     * otherwise let a client release a payload it was never sent.
     *
     * @param message the confirmation naming the fully received message id
     */
    private void handleReceiveEnd(ReceiveMessageEndMessage message) {
        Payload payload = _runner.getPayload(new MessageId(message.getMessageId()));
        ReceiveRequest request = classifyReceiveEnd(_runner.getConfig(message.sessionId()), payload);
        if (request == ReceiveRequest.UNKNOWN_SESSION) {
            if (_log.shouldDebug()) {
                _log.debug("ReceiveEnd for unknown session " + message.sessionId() +
                           " (MsgID " + message.getMessageId() + ") -> Payload not released");
            }
            return;
        }
        if (request == ReceiveRequest.NO_PAYLOAD) {return;}
        _runner.removePayload(new MessageId(message.getMessageId()));
    }

    /**
     * <p>Tears down the session the client asked to destroy.
     *
     * @param message the request to act on
     */
    private void handleDestroySession(DestroySessionMessage message) {
        // spec says to respond with a SessionStatusMessage(destroyed)
        // but we don't do that, we just close the session here,
        // and disconnect if no sessions left.
        // Our client-side code would not handle the response correctly,
        // and unclear what other client libs would do.
        SessionId id = message.getSessionId();
        if (id != null) {_runner.removeSession(id);} // if session is primary, this removes all subsessions also
        else if (_log.shouldWarn()) {_log.warn("Destroyed session with null ID");}
        int left = _runner.getSessionIds().size();
        if (left <= 0 || id == null) {_runner.stopRunning();}
        else if (_log.shouldInfo()) {_log.info("Still " + left + " sessions left");}
    }

    /**
     * <p>Handle a CreateLeaseSet message. Override for testing.
     *
     * @param message the client request supplying the LeaseSet, its signing
     *                keys, and the session it applies to
     */
    protected void handleCreateLeaseSet(CreateLeaseSetMessage message) {
        LeaseSet ls = message.getLeaseSet();
        if (ls == null) {
            if (_log.shouldError())
                {_log.error(missingLeaseSetRow("LeaseSet", message.sessionId().getSessionId()));}
            _runner.disconnectClient("Invalid CreateLeaseSetMessage - null LeaseSet");
            return;
        }
        int type = ls.getType();
        if (type != DatabaseEntry.KEY_TYPE_META_LS2 &&
            type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 &&
            message.getPrivateKey() == null) {
            if (_log.shouldError())
                {_log.error(missingLeaseSetRow("private keys", message.sessionId().getSessionId()));}
            _runner.disconnectClient("Invalid CreateLeaseSetMessage - null private keys");
            return;
        }
        if (type == DatabaseEntry.KEY_TYPE_LEASESET && message.getSigningPrivateKey() == null) {
            // revocation keys only in LS1
            if (_log.shouldError())
                {_log.error(missingLeaseSetRow("revocation signing key",
                                               message.sessionId().getSessionId()));}
            _runner.disconnectClient("Invalid CreateLeaseSetMessage - null private keys");
            return;
        }
        SessionId id = message.getSessionId();
        SessionConfig cfg = _runner.getConfig(id);
        if (cfg == null) {
            List<SessionId> current = _runner.getSessionIds();
            String msg = "CreateLeaseSet invalid session: " + id + " current: " + current;
            // The client is sent the string above; the log gets the same facts in the shape every
            // other row here uses - the outcome after the arrow, each value under its own key.
            if (_log.shouldError()) {_log.error(unknownSessionRow(id.getSessionId(), current));}
            _runner.disconnectClient(msg);
            return;
        }
        Destination dest = cfg.getDestination();
        if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            // so we can decrypt it
            // secret must be set before destination
            String secret = cfg.getOptions().getProperty("i2cp.leaseSetSecret");
            if (secret != null) {
                EncryptedLeaseSet encls = (EncryptedLeaseSet) ls;
                secret = DataHelper.getUTF8(Base64.decode(secret));
                encls.setSecret(secret);
            }
            try {ls.setDestination(dest);}
            catch (RuntimeException re) {
                if (_log.shouldError()) {_log.error("Setting the LeaseSet destination failed", re);}
                _runner.disconnectClient(re.toString());
                return;
            }
            // per-client auth
            // we have to do this before verifySignature()
            String pk = cfg.getOptions().getProperty("i2cp.leaseSetPrivKey");
            if (pk != null) {
                byte[] priv = Base64.decode(pk);
                PrivateKey privkey = new PrivateKey(EncType.ECIES_X25519, priv);
                EncryptedLeaseSet encls = (EncryptedLeaseSet) ls;
                encls.setClientPrivateKey(privkey);
            }
            // we have to do this before checking encryption keys below
            if (!ls.verifySignature()) {
                if (_log.shouldError()) {_log.error("Verifying the LeaseSet signature failed");}
                _runner.disconnectClient("Error decrypting LeaseSet from client");
                return;
            }
        } else {
            Destination ndest = ls.getDestination();
            if (dest == null || !dest.equals(ndest)) {
                if (_log.shouldError()) {_log.error("Different destination in LeaseSet");}
                _runner.disconnectClient("Different destination in LeaseSet");
                return;
            }
        }
        if (type != DatabaseEntry.KEY_TYPE_META_LS2) {
            LeaseSetKeys keys = _context.keyManager().getKeys(dest);
            if (keys == null || !message.getPrivateKey().equals(keys.getDecryptionKey())) {
                // Verify and register crypto keys if new or if changed
                // Private crypto key should never change, and if it does,
                // one of the checks below will fail
                if (type == DatabaseEntry.KEY_TYPE_LEASESET) { // LS1
                    PublicKey pk;
                    try {pk = message.getPrivateKey().toPublic();}
                    catch (IllegalArgumentException iae) {
                        String msg = "Bad private key in LeaseSet";
                        if (_log.shouldError()) {_log.error(msg);}
                        _runner.disconnectClient(msg);
                        return;
                    }
                    if (!pk.equals(ls.getEncryptionKey())) {
                        String msg = "Private/public crypto key mismatch in LeaseSet";
                        if (_log.shouldError()) {_log.error(msg);}
                        _runner.disconnectClient(msg);
                        return;
                    }
                    // just register new SPK, don't verify, unused
                    _context.keyManager().registerKeys(dest, message.getSigningPrivateKey(), message.getPrivateKey());
                } else { // LS2
                    LeaseSet2 ls2 = (LeaseSet2) ls;
                    CreateLeaseSet2Message msg2 = (CreateLeaseSet2Message) message;
                    List<PublicKey> eks = ls2.getEncryptionKeys();
                    List<PrivateKey> pks = msg2.getPrivateKeys();
                    for (int i = 0; i < eks.size(); i++) {
                        PublicKey ek = eks.get(i);
                        PublicKey pk;
                        try {pk = pks.get(i).toPublic();}
                        catch (IllegalArgumentException iae) {
                            String msg = "Bad private key in LeaseSet: " + i;
                            if (_log.shouldError()) {_log.error(msg);}
                            _runner.disconnectClient(msg);
                            return;
                        }
                        if (!pk.equals(ek)) {
                            String msg = "Private/public crypto key mismatch in LeaseSet for key: " + i;
                            if (_log.shouldError()) {_log.error(msg);}
                            _runner.disconnectClient(msg);
                            return;
                        }
                    }
                    // just register new SPK, don't verify, unused
                    _context.keyManager().registerKeys(dest, message.getSigningPrivateKey(), pks);
                }
            } else if (message.getSigningPrivateKey() != null &&
                       !message.getSigningPrivateKey().equals(keys.getRevocationKey())) {
                // just register new SPK, don't verify, unused
                _context.keyManager().registerKeys(dest, message.getSigningPrivateKey(), message.getPrivateKey());
            }
        }
        try {
            if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                // so the client manager knows it's a local hash
                // we could put this in runner.leaseSetCreated(), but
                // need to set it before calling publish()
                Hash newHash = ls.getHash();
                boolean ok = _runner.registerEncryptedLS(newHash);
                if (!ok) {
                    _runner.disconnectClient("Duplicate hash of encrypted LS2");
                    return;
                }
            }
            if (_log.shouldInfo()) {
                long now = _context.clock().now();
                StringBuilder sb = new StringBuilder("CLS inbound [type=");
                sb.append(type);
                sb.append("] leaseCount=").append(ls.getLeaseCount());
                if (ls instanceof LeaseSet2) {
                    LeaseSet2 ls2 = (LeaseSet2) ls;
                    sb.append(" published=").append(DataHelper.formatDuration(ls2.getPublished() - now));
                    sb.append(" expires=").append(DataHelper.formatDuration(ls2.getExpires() - now));
                    sb.append(" earliest=").append(DataHelper.formatDuration(ls2.getEarliestLeaseDate() - now));
                    sb.append(" latest=").append(DataHelper.formatDuration(ls2.getLatestLeaseDate() - now));
                } else {
                    sb.append(" earliest=").append(DataHelper.formatDuration(ls.getEarliestLeaseDate() - now));
                    sb.append(" latest=").append(DataHelper.formatDuration(ls.getLatestLeaseDate() - now));
                }
                for (int i = 0; i < ls.getLeaseCount(); i++) {
                    long end = ls.getLease(i).getEndTime();
                    sb.append(" | l[").append(i).append("]=")
                      .append(DataHelper.formatDuration(end - now))
                      .append(" (raw=").append(end).append("ms)");
                }
                _log.info(sb.toString());
            }
            _runner.getFloodfillNetworkDatabaseFacade().publish(ls);
            if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
                // store the decrypted ls also
                EncryptedLeaseSet encls = (EncryptedLeaseSet) ls;
                if (_log.shouldDebug()) {_log.debug("Storing decrypted: " + encls.getDecryptedLeaseSet());}
                if (dest != null) {_runner.getFloodfillNetworkDatabaseFacade().store(dest.getHash(), encls.getDecryptedLeaseSet());}
            }
        } catch (IllegalArgumentException iae) {
            // Detect lease expiry rejections without relying on a single keyword:
            // KNDF.validateLeaseSetExpiry() throws "expiry date in the past",
            // which does not contain the literal "expired".
            String msg = iae.getMessage();
            boolean isExpired = msg != null &&
                    (msg.contains("expired") || msg.contains("expiry date"));
            String destDesc = dest != null ? dest.toBase32().substring(0, Math.min(8, dest.toBase32().length())) + "..." : "unknown";
            if (isExpired) {
                // Transient: re-queue the pending request so the client mints a
                // fresh LS promptly instead of waiting out the full timeout
                // check. Disconnecting here would kill every tunnel on the
                // session (seen with slow external I2CP clients such as
                // BiglyBT), so log and return instead.
                boolean rerequest = _runner.rerequestAfterTransientPublishFailure(dest);
                if (_log.shouldWarn()) {
                    _log.warn("Rejected expired LeaseSet from [" + destDesc + "] (" +
                              (rerequest ? "rerequesting" : "no pending request") + "): " +
                              DataHelper.messageOf(iae));
                }
                return;
            }
            if (_log.shouldError()) {
                _log.error("Invalid LeaseSet from client", iae);
            }
            _runner.disconnectClient("Invalid LeaseSet: " + iae.getMessage() + " [dest: " + destDesc + "]");
            return;
        }
        if (_log.shouldInfo()) {_log.info("New LeaseSet created\n* " + dest);}

        // leaseSetCreated takes care of all the LeaseRequestState stuff (including firing any jobs)
        _runner.leaseSetCreated(ls);
    }

    /**
     * <p>Handle a DestLookup message. Override for testing.
     *
     * @param message the request naming the RouterInfo hash to resolve
     */
    protected void handleDestLookup(DestLookupMessage message) {
        // no session id in DLM
        _context.jobQueue().addJob(new LookupDestJob(_context, _runner, message.getHash(),
                                                     _runner.getDestHash()));
    }

    /**
     * <p>Handle a HostLookup message. Override for testing.
     *
     * @param message the lookup request supplying the session and request ID
     * @since 0.9.11
     */
    protected void handleHostLookup(HostLookupMessage message) {
        SessionId sid = message.getSessionId();
        Hash h;
        if (sid != null) {h = _runner.getDestHash(sid);}
        else {
            if (message.getReqID() >= 0) {sid = new SessionId(65535);} // fixup if necessary
            h = null;
        }
        if (h == null) {h = _runner.getDestHash();} // h may still be null, an LS lookup for b32 will go out expl. tunnels
        _context.jobQueue().addJob(new LookupDestJob(_context, _runner, message.getReqID(),
                                                     message.getTimeout(), sid,
                                                     message.getHash(), message.getHostname(), h));
    }

    /**
     * <p>Message's Session ID ignored. This doesn't support removing previously set options.
     * Nor do we bother with message.getSessionConfig().verifySignature() ... should we?
     * Nor is the Date checked.
     * <p>
     * Note that this does NOT update the few options handled in
     * {@link net.i2p.router.client.ClientConnectionRunner#sessionEstablished}. Those can't be changed later.
     * <p>
     * Defaults in SessionConfig options are, in general, NOT honored.
     * In-JVM client side must promote defaults to the primary map.
     *
     * @param message the reconfiguration request with the session id and new config
     */
    private void handleReconfigureSession(ReconfigureSessionMessage message) {
        SessionId id = message.getSessionId();
        SessionConfig cfg = _runner.getConfig(id);
        if (cfg == null) {
            List<SessionId> current = _runner.getSessionIds();
            String msg = "ReconfigureSession invalid session: " + id + " current: " + current;
            if (_log.shouldError()) {_log.error(msg);}
            //sendStatusMessage(id, SessionStatusMessage.STATUS_INVALID);
            _runner.disconnectClient(msg);
            return;
        }
        if (_log.shouldInfo()) {
            _log.info("Updating session options for session " + message.getSessionId());
            if (_log.shouldDebug())
                _log.debug("Session options -> Old: " + cfg + " * New: " + message.getSessionConfig());
        }
        if (!message.getSessionConfig().getDestination().equals(cfg.getDestination())) {
            _log.error("Destination mismatch");
            sendStatusMessage(id, SessionStatusMessage.STATUS_INVALID);
            _runner.stopRunning();
            return;
        }
        Hash dest = cfg.getDestination().calculateHash();
        cfg.getOptions().putAll(message.getSessionConfig().getOptions());
        ClientTunnelSettings settings = new ClientTunnelSettings(dest);
        Properties props = new Properties();
        props.putAll(cfg.getOptions());
        settings.readFromProperties(props);
        _context.tunnelManager().setInboundSettings(dest, settings.getInboundSettings());
        _context.tunnelManager().setOutboundSettings(dest, settings.getOutboundSettings());
        sendStatusMessage(id, SessionStatusMessage.STATUS_UPDATED);
    }

    /**
     * <p>Sends a status report to the client.
     *
     * @param id the session the status is about
     * @param status the status code to send
     */
    private void sendStatusMessage(SessionId id, int status) {
        SessionStatusMessage msg = new SessionStatusMessage();
        msg.setSessionId(id);
        msg.setStatus(status);
        try {_runner.doSend(msg);}
        catch (I2CPMessageException ime) {
            if (_log.shouldWarn()) {_log.warn("Sending session status failed -> Client is not told" +
                                  Log.errorWords(ime));}
        }
    }

    /**
     * <p>Divide router limit by 1.5 for overhead.
     * This could someday give a different answer to each client.
     * But it's not enforced anywhere.
     * <p>
     * protected for unit test override.
     *
     * @param message the client's bandwidth query, which carries no data
     */
    protected void handleGetBWLimits(GetBandwidthLimitsMessage message) {
        if (_log.shouldInfo()) {_log.info("Received Bandwidth Limits request");}
        int in = _context.bandwidthLimiter().getInboundKBytesPerSecond();
        int out = _context.bandwidthLimiter().getOutboundKBytesPerSecond();
        int inb = _context.bandwidthLimiter().getInboundBurstKBytesPerSecond();
        int outb = _context.bandwidthLimiter().getOutboundBurstKBytesPerSecond();
        BandwidthLimitsMessage msg = new BandwidthLimitsMessage(in * 2 / 3, out * 2 / 3, in, inb, out, outb, 1);
        try {_runner.doSend(msg);}
        catch (I2CPMessageException ime) {
            if (_log.shouldWarn()) {_log.warn("Sending bandwidth limits failed -> Client is not told" +
                                  Log.errorWords(ime));}
        }
    }

    /**
     * <p>Handle blinded-lookup info from a peer.
     *
     * @param message the blinding data sent by the client
     * @since 0.9.43
     */
    private void handleBlindingInfo(BlindingInfoMessage message) {
        if (_log.shouldInfo()) {_log.info("Got Blinding info");}
        BlindData bd = message.getBlindData();
        if (bd == null) {
            // hash or hostname lookup? don't support for now
            if (_log.shouldWarn())
                {_log.warn(noBlindingRow("blind data", message.sessionId().getSessionId()));}
            return;
        }
        SigningPublicKey spk = bd.getUnblindedPubKey();
        if (spk == null) {
            // hash or hostname lookup? don't support for now
            if (_log.shouldWarn())
                {_log.warn(noBlindingRow("unblinded public key", message.sessionId().getSessionId()));}
            return;
        }
        BlindData obd = _context.netDb().getBlindData(spk);
        if (obd == null) {
            _context.netDb().setBlindData(bd);
            if (_log.shouldInfo())
                _log.info("Stored new blinding data for [" + bd.getBlindedHash().toShortBase32() +
                          "] -> Kept in the netDB");
        } else {
            // update if changed
            PrivateKey okey = obd.getAuthPrivKey();
            PrivateKey nkey = bd.getAuthPrivKey();
            String osec = obd.getSecret();
            String nsec = bd.getSecret();
            if ((nkey != null && !nkey.equals(okey)) || (nsec != null && !nsec.equals(osec))) {
                // don't lose destination
                if (obd.getDestination() != null && bd.getDestination() == null) {
                    try {bd.setDestination(obd.getDestination());}
                    catch (IllegalArgumentException iae) {
                        if (_log.shouldWarn())
                            _log.warn("Blinding destination mismatch for [" +
                                      obd.getBlindedHash().toShortBase32() +
                                      "] -> Kept the stored entry: " + DataHelper.messageOf(iae));
                        return;
                    }
                }
                _context.netDb().setBlindData(obd);
                if (_log.shouldInfo())
                    _log.info("Updated blinding data for [" + bd.getBlindedHash().toShortBase32() +
                              "] -> Replaced in the netDB");
            } else {
                long oexp = obd.getExpiration();
                long nexp = bd.getExpiration();
                if (nexp > oexp) {
                    obd.setExpiration(nexp);
                    // to force save at shutdown
                    _context.netDb().setBlindData(bd);
                    if (_log.shouldInfo())
                        _log.info("Extended the blinding expiration for [" +
                                  obd.getBlindedHash().toShortBase32() + "] -> By " +
                                  DataHelper.formatDuration(nexp - oexp));
                } else if (_log.shouldDebug()) {
                    _log.debug("Blinding data unchanged for [" +
                               obd.getBlindedHash().toShortBase32() + "]");
                }
            }
        }
    }

    /**
     * <p>The row for a create-lease-set message that is missing something it needs, which ends
     * the session.
     * <p>The two rows for a missing key used to be the same words, so the log could not tell the
     * LS1 revocation key apart from the case where the message carried no keys at all, and both
     * wrote the session as {@code [session SessionID 123]} - brackets on a non-hash, which the log
     * page reads as a broken link, and the word "session" twice.
     *
     * @param part what the message is missing, in prose
     * @param session the client session the message named
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String missingLeaseSetRow(String part, int session) {
        return "CreateLeaseSetMessage has no " + part + " -> Disconnecting the client" +
               " * Session: " + session;
    }

    /**
     * <p>The row for a blinding-info request this router cannot use, naming the part that was
     * absent. The two cases used to write the same words.
     *
     * @param part what the message is missing, in prose
     * @param session the client session the message came from
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String noBlindingRow(String part, int session) {
        return "BlindingInfo request has no " + part + " -> Ignored * Session: " + session;
    }

    /**
     * <p>The row for a create-lease-set message naming a session that does not exist, with the
     * sessions that do.
     *
     * @param session the session id the message named
     * @param current the sessions this client connection has open now
     * @return the row, on two lines, the session list on its own, never null
     * @since 0.9.72+
     */
    static String unknownSessionRow(int session, List<SessionId> current) {
        return "CreateLeaseSetMessage names an unknown session -> Disconnecting the client" +
               " * Session: " + session + "\n* Sessions now: " + current;
    }

}
