package net.i2p.client;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.BlindData;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.TunnelId;

import java.io.InputStream;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * <p>Define the standard means of sending and receiving messages on the
 * I2P network by using the I2CP (the client protocol).  This is done over a
 * bidirectional TCP socket.
 * <p>
 * End to end encryption in I2PSession was disabled in release 0.6.
 * <p>
 * Periodically the router will ask the client to authorize a new set of
 * tunnels to be allocated to the client, which the client can accept by sending a
 * {@link net.i2p.data.LeaseSet} signed by the {@link net.i2p.data.Destination}.
 * In addition, the router may on occasion provide the client with an updated
 * clock offset so that the client can stay in sync with the network (even if
 * the host computer's clock is off).</p>
 */
public interface I2PSession {

     /**
      * <p>Send a new message to the given destination, containing the specified
      * payload, returning true if the router feels confident that the message
      * was delivered.
      * <p>
      * WARNING: It is recommended that you use a method that specifies the protocol and ports.
      *
      * @param dest location to send the message
      * @param payload body of the message to be sent (unencrypted)
      * @return whether it was accepted by the router for delivery or not
      * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
      */
     public boolean sendMessage(Destination dest, byte[] payload) throws I2PSessionException;

     /**
      * <p>Send a new message to the given destination, containing the specified
      * payload, returning true if the router feels confident that the message
      * was delivered.
      * <p>
      * WARNING: It is recommended that you use a method that specifies the protocol and ports.
      *
      * @param dest location to send the message
      * @param payload body of the message to be sent (unencrypted)
      * @param offset offset into the payload
      * @param size number of bytes to send
      * @return whether the router accepted the message for delivery
      * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
      */
     public boolean sendMessage(Destination dest, byte[] payload, int offset, int size) throws I2PSessionException;

    /**
     * <p>See I2PSessionMuxedImpl for proto/port details.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param proto 1-254, or 0 for unset; 255 disallowed
     * @param fromport source port, 1-65535 or 0 for unset
     * @param toport destination port, 1-65535 or 0 for unset
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.7.1
     */
    public boolean sendMessage(Destination dest, byte[] payload, int proto, int fromport, int toport) throws I2PSessionException;

    /**
     * <p>End-to-End Crypto is disabled, tags and keys are ignored!
     * <p>
     * Like sendMessage above, except the key used and the tags sent are exposed to the
     * application.  <p>
     * If some application layer message delivery confirmation is used,
     * rather than i2p's (slow) built in confirmation via guaranteed delivery mode, the
     * application can update the SessionKeyManager, ala:
     *  <pre>
     *  SessionKeyManager.getInstance().tagsDelivered(dest.getPublicKey(), keyUsed, tagsSent);
     * </pre>
     * If an application is using guaranteed delivery mode, this is not useful, but for
     * applications using best effort delivery mode, if they can know with certainty that a message
     * was delivered and can update the SessionKeyManager appropriately, a significant performance
     * boost will occur (subsequent message encryption and decryption will be done via AES and a SessionTag,
     * rather than ElGamal+AES, which is 1000x slower).
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param keyUsed UNUSED, IGNORED. Session key delivered to the destination for association with the tags sent.  This is essentially
     *                an output parameter - keyUsed.getData() is ignored during this call, but after the call completes,
     *                it will be filled with the bytes of the session key delivered.  Typically the key delivered is the
     *                same one as the key encrypted with, but not always.  If this is null then the key data will not be
     *                exposed.
     *
     * @param tagsSent UNUSED, IGNORED. Set of tags delivered to the peer and associated with the keyUsed.  This is also an output parameter -
     *                 the contents of the set is ignored during the call, but afterwards it contains a set of SessionTag
     *                 objects that were sent along side the given keyUsed.
     *
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     */
    public boolean sendMessage(Destination dest, byte[] payload, SessionKey keyUsed, Set<SessionTag> tagsSent) throws I2PSessionException;

    /**
     * <p>End-to-End Crypto is disabled, tags and keys are ignored.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param keyUsed UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param tagsSent UNUSED, IGNORED, as end-to-end crypto is disabled
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent) throws I2PSessionException;

    /**
     * <p>End-to-End Crypto is disabled, tags and keys are ignored.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param keyUsed UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param tagsSent UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param expire absolute expiration timestamp, NOT interval from now
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.7.1
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expire) throws I2PSessionException;

    /**
     * <p>See I2PSessionMuxedImpl for proto/port details.
     * End-to-End Crypto is disabled, tags and keys are ignored.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param keyUsed UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param tagsSent UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.7.1
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, int proto, int fromPort, int toPort) throws I2PSessionException;

    /**
     * <p>See I2PSessionMuxedImpl for proto/port details.
     * End-to-End Crypto is disabled, tags and keys are ignored.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param keyUsed UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param tagsSent UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param expire absolute expiration timestamp, NOT interval from now
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.8.4
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expire, int proto, int fromPort, int toPort) throws I2PSessionException;

    /**
     * <p>See I2PSessionMuxedImpl for proto/port details.
     * End-to-End Crypto is disabled, tags and keys are ignored.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param keyUsed UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param tagsSent UNUSED, IGNORED, as end-to-end crypto is disabled
     * @param expire absolute expiration timestamp, NOT interval from now
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @param flags packed {@link SendMessageOptions} bits to send with the message
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.8.4
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, SessionKey keyUsed, Set<SessionTag> tagsSent, long expire, int proto, int fromPort, int toPort, int flags) throws I2PSessionException;

    /**
     * <p>See I2PSessionMuxedImpl for proto/port details.
     * See SendMessageOptions for option details.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @param options to be passed to the router
     * @return whether the router accepted the message for delivery
     * @throws I2PSessionException if the session is not open or closed, or the write queue stays full
     * @since 0.9.2
     */
    public boolean sendMessage(Destination dest, byte[] payload, int offset, int size, int proto, int fromPort, int toPort, SendMessageOptions options) throws I2PSessionException;

    /**
     * <p>Send a message and request an asynchronous notification of delivery status.
     * Notifications will be delivered at least up to the expiration specified in the options,
     * or 60 seconds if not specified.
     * <p>
     * See I2PSessionMuxedImpl for proto/port details.
     * See SendMessageOptions for option details.
     *
     * @param dest location to send the message
     * @param payload body of the message to be sent (unencrypted)
     * @param offset offset into the payload
     * @param size number of bytes to send
     * @param proto 1-254 or 0 for unset; recommended:
     *              I2PSession.PROTO_UNSPECIFIED
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param fromPort 1-65535 or 0 for unset
     * @param toPort 1-65535 or 0 for unset
     * @param options to be passed to the router
     * @param listener for delivery status notification
     * @return the message ID to be used for later notification to the listener
     * @throws I2PSessionException on all errors
     * @since 0.9.14
     */
    public long sendMessage(Destination dest, byte[] payload, int offset, int size, int proto, int fromPort, int toPort, SendMessageOptions options, SendMessageStatusListener listener) throws I2PSessionException;

    /**
     * <p>Receive a message that the router has notified the client about, returning
     * the payload.
     * This may only be called once for a given msgId (until the counter wraps).
     *
     * @param msgId message to fetch
     * @return unencrypted body of the message, or null if not found
     * @throws I2PSessionException declared but never thrown; failures return null instead
     */
     public byte[] receiveMessage(int msgId) throws I2PSessionException;

    /**
     * <p>Throw away the received message, we don't want it.
     * Use instead of {@link #receiveMessage} to avoid gunzip overhead.
     *
     * @param msgId message whose payload should be dropped rather than returned
     * @since 0.9.71
     */
    public void discardMessage(int msgId);

    /**
     * <p>Instruct the router that the message received was abusive (including how
     * abusive on a 1-100 scale) in the hopes the router can do something to
     * minimize receiving abusive messages like that in the future.
     * <p>
     * Unused. Not fully implemented.
     *
     * @param msgId message that was abusive (or -1 for not message related)
     * @param severity abuse rating from 1 (mildest) to 100 (worst)
     * @throws I2PSessionException if the session is not open or closed
     */
     public void reportAbuse(int msgId, int severity) throws I2PSessionException;

    /**
     * <p>Instruct the I2PSession where it should send event notifications
     * <p>
     * WARNING: It is recommended that you use a method that specifies the protocol and ports.
     *
     * @param lsnr listener to retrieve events
     */
    public void setSessionListener(I2PSessionListener lsnr);

    /**
     * <p>Tear down the session and release any resources.
     *
     * @throws I2PSessionException declared but never thrown; errors are logged instead
     */
     public void destroySession() throws I2PSessionException;

    /**
     * <p>Add a subsession.
     *
     * @param privateKeyStream null for transient, if non-null must have same encryption keys as primary session
     * @param opts subsession options if any, may be null
     * @return a new subsession, non-null
     * @throws I2PSessionException if the router does not support sub-sessions, or
     *                             a sub-session request is pending or the same key was already added
     * @since 0.9.21
     */
    public I2PSession addSubsession(InputStream privateKeyStream, Properties opts) throws I2PSessionException;

    /**
     * <p>Remove a subsession.
     *
     * @param session the subsession to remove
     * @since 0.9.21
     */
    public void removeSubsession(I2PSession session);

    /**
     * <p>Get the list of subsessions.
     *
     * @return a list of subsessions, non-null, does not include the primary session
     * @since 0.9.21
     */
    public List<I2PSession> getSubsessions();

    /**
     * <p>Actually connect the session and start receiving/sending messages.
     * Connecting a primary session will not automatically connect subsessions.
     * Connecting a subsession will automatically connect the primary session
     * if not previously connected.
     *
     * @throws I2PSessionException if the router cannot be reached or the session
     *                             closes mid-connect, or the calling thread is interrupted
     */
     public void connect() throws I2PSessionException;

     /**
      * <p>Have we closed the session?
      *
      * @return true if the session is closed, OR {@link #connect()} has not been called yet
      */
     public boolean isClosed();

     /**
      * <p>Retrieve the Destination this session serves as the endpoint for.
      * Returns null if no destination is available.
      *
      * @return the Destination, or null
      */
     public Destination getMyDestination();

     /**
      * <p>Retrieve the decryption PrivateKey associated with the Destination.
      * Obsolete — retained for PrivateKeyFile compatibility.
      *
      * @return the decryption key
      */
     public PrivateKey getDecryptionKey();

     /**
      * <p>Retrieve the signing SigningPrivateKey associated with the Destination.
      * As of 0.9.38, this will be the transient key if offline signed.
      *
      * @return the signing key
      */
     public SigningPrivateKey getPrivateKey();

     /**
      * <p>Does this session have offline and transient keys?
      *
      * @return true if offline
      * @since 0.9.38
      */
     public boolean isOffline();

    /**
     * <p>Get the offline expiration.
     *
     * @return Java time (ms) or 0 if not initialized or does not have offline keys
     * @since 0.9.38
     */
    public long getOfflineExpiration();

    /**
     * <p>Get the offline signature.
     *
     * @return null on error or if not initialized or does not have offline keys
     * @since 0.9.38
     */
     public Signature getOfflineSignature();

     /**
      * <p>Get the transient signing public key.
      *
      * @return null on error or if not initialized or does not have offline keys
      * @since 0.9.38
      */
     public SigningPublicKey getTransientSigningPublicKey();

    /**
     * <p>Lookup a Destination by Hash.
     * Blocking. Waits a max of 10 seconds by default.
     *
     * @param h the hash to look up
     * @return the Destination, or null on failure
     * @throws I2PSessionException if the calling thread is interrupted while waiting
     */
     public Destination lookupDest(Hash h) throws I2PSessionException;

     /**
      * <p>Lookup a Destination by Hash.
      * Blocking.
      *
      * @param h the hash to look up
      * @param maxWait milliseconds to wait for the router's reply before giving up
      * @return null on failure
      * @throws I2PSessionException if the calling thread is interrupted while waiting
      * @since 0.8.3
      */
     public Destination lookupDest(Hash h, long maxWait) throws I2PSessionException;

     /**
      * <p>Ask the router to lookup a Destination by host name.
      * Blocking. Waits a max of 10 seconds by default.
      * <p>
      * This only makes sense for a b32 hostname, OR outside router context.
      * Inside router context, just query the naming service.
      * Outside router context, this does NOT query the context naming service.
      * Do that first if you expect a local addressbook.
      * <p>
      * This will log a warning for non-b32 in router context.
      * <p>
      * Suggested implementation:
      * <pre>
      *  if (name.length() == 60 &amp;&amp; name.toLowerCase(Locale.US).endsWith(".b32.i2p")) {
      *      if (session != null)
      *          return session.lookup(Hash.create(Base32.decode(name.toLowerCase(Locale.US).substring(0, 52))));
      *      else
      *          return ctx.namingService().lookup(name); // simple session for xxx.b32.i2p handled by naming service (optional if you need lookup w/o an existing session)
      *  } else if (ctx.isRouterContext()) {
      *      return ctx.namingService().lookup(name); // hostname from router's naming service
      *  } else {
      *      Destination d = ctx.namingService().lookup(name); // local naming svc, optional
      *      if (d != null)
      *          return d;
      *      if (session != null)
      *          return session.lookup(name);
      *      // simple session (optional if you need lookup w/o an existing session)
      *      Destination rv = null;
      *      I2PClient client = new I2PSimpleClient();
      *      Properties opts = new Properties();
      *      opts.put(I2PClient.PROP_TCP_HOST, host);
      *      opts.put(I2PClient.PROP_TCP_PORT, port);
      *      I2PSession session = null;
      *      try {
      *          session = client.createSession(null, opts);
      *          session.connect();
      *          rv = session.lookupDest(name);
      *      } finally {
      *          if (session != null)
      *              session.destroySession();
      *      }
      *      return rv;
      *  }
      * </pre>
      * <p>
      * Requires router side to be 0.9.11 or higher. If the router is older,
      * this will return null immediately.
      *
      * @param name the hostname to look up
      * @return the Destination, or null on failure
      * @throws I2PSessionException if the calling thread is interrupted while waiting
      * @since 0.9.11
      */
     public Destination lookupDest(String name) throws I2PSessionException;

     /**
      * <p>Ask the router to lookup a Destination by host name.
      * Blocking. See above for details.
      *
      * @param name the hostname to look up
      * @param maxWait milliseconds to wait for the router's reply before giving up
      * @return null on failure
      * @throws I2PSessionException if the calling thread is interrupted while waiting
      * @since 0.9.11
      */
     public Destination lookupDest(String name, long maxWait) throws I2PSessionException;

    /**
     * <p>Ask the router to lookup a Destination by host name.
     * Blocking. See above for details.
     * Same as {@link #lookupDest} but with a failure code in the return value.
     *
     * @param name the hostname to look up
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @return non-null
     * @throws I2PSessionException if the calling thread is interrupted while waiting
     * @since 0.9.43
     */
     public LookupResult lookupDest2(String name, long maxWait) throws I2PSessionException;

    /**
     * <p>Lookup a Destination by hash.
     * Non-blocking.
     * If the result is cached or there is an immediate failure,
     * the result code will be something other than RESULT_DEFERRED, and the callback will NOT be called.
     *
     * @param h the hash to look up
     * @param maxWait milliseconds to wait for the router's reply before giving up
     * @param callback to return the result, non-null
     * @return non-null. If result code is RESULT_DEFERRED, callback will be called later
     * @throws I2PSessionException if the router predates 0.9.11 and has no HostLookup
     * @since 0.9.67
     */
     public LookupResult lookupDest(Hash h, long maxWait, LookupCallback callback) throws I2PSessionException;

     /**
      * <p>Lookup a Destination by hostname.
      * Non-blocking.
      * If the result is cached or there is an immediate failure,
      * the result code will be something other than RESULT_DEFERRED, and the callback will NOT be called.
      *
      * @param name the hostname to look up
      * @param maxWait milliseconds to wait for the router's reply before giving up
      * @param callback to return the result, non-null
      * @return non-null. If result code is RESULT_DEFERRED, callback will be called later
      * @throws I2PSessionException if the router predates 0.9.11 and has no HostLookup
      * @since 0.9.67
      */
     public LookupResult lookupDest(String name, long maxWait, LookupCallback callback) throws I2PSessionException;

    /**
     * <p>Pass updated options to the router.
     * Does not remove properties previously present but missing from this options parameter.
     * Fails silently if session is not connected.
     *
     * @param options non-null
     * @since 0.8.4
     */
    public void updateOptions(Properties options);

    /**
     * <p>Current bandwidth limits; blocks until the response arrives.
     *
     * @return int array of [inbound, outbound] Bps, or null on error
     * @throws I2PSessionException if the calling thread is interrupted while waiting
     * @since 0.8.3
     */
     public int[] bandwidthLimits() throws I2PSessionException;

    /**
     * <p>Send blinding info to the router.
     *
     * @param bd the blind data
     * @throws I2PSessionException if the router predates 0.9.43 and has no BlindingInfo
     * @since 0.9.43
     */
     public void sendBlindingInfo(BlindData bd) throws I2PSessionException;

    /**
     * <p>Always valid in RouterContext. Returns null if not yet connected in I2PAppContext.
     *
     * @return null if unknown
     * @since 0.9.46
     */
    public String getRouterVersion();

    /**
     * <p>Listen on specified protocol and port.
     * <p>
     * An existing listener with the same proto and port is replaced.
     * Only the listener with the best match is called back for each message.
     *
     * @param lsnr the listener to add
     * @param proto 1-254 or PROTO_ANY (0) for all; recommended:
     *              I2PSession.PROTO_STREAMING
     *              I2PSession.PROTO_DATAGRAM
     *              255 disallowed
     *
     * @param port 1-65535 or PORT_ANY (0) for all
     * @since 0.7.1
     */
     public void addSessionListener(I2PSessionListener lsnr, int proto, int port);

     /**
      * <p>Listen on specified protocol and port, and receive notification
      * of proto, fromPort, and toPort for every message.
      *
      * @param l the listener to add
      * @param proto 1-254 or PROTO_ANY (0) for all; 255 disallowed
      * @param port 1-65535 or PORT_ANY (0) for all
      * @since 0.7.1
      */
     public void addMuxedSessionListener(I2PSessionMuxedListener l, int proto, int port);

     /**
      * <p>Removes the specified listener (only).
      *
      * @param proto 1-254, or PROTO_ANY (0) to match any protocol
      * @param port 1-65535, or PORT_ANY (0) to match any port
      * @since 0.7.1
      */
     public void removeListener(int proto, int port);

    /**
     * <p>Add a listener for tunnel status changes.
     * This is used by the streaming library to react to tunnel failures and removals.
     *
     * @param lsnr the listener to add
     * @since 0.9.69
     */
    public void addTunnelStatusListener(TunnelStatusListener lsnr);

    /**
     * <p>Remove a tunnel status listener.
     *
     * @param lsnr the listener to remove
     * @since 0.9.69
     */
    public void removeTunnelStatusListener(TunnelStatusListener lsnr);

    /**
     * <p>Force immediate tunnel rebuild.
     * This triggers the tunnel pool to build new tunnels to replace failed ones.
     * Useful when a connection fails and we want to ensure fresh tunnels before retry.
     *
     * @since 0.9.69+
     */
    public void rebuildTunnels();

    /**
     * <p>Switch to a new tunnel for this session.
     * This forces the session to abandon its current tunnels and acquire fresh ones.
     * Useful when connections are failing and we need to switch to better tunnels.
     *
     * @return true if switch was initiated successfully
     * @since 0.9.69+
     */
    public boolean switchToNewTunnel();

    /**
     * <p>Get the tunnel IDs currently in use by this session.
     * This allows the streaming library to track which tunnels are being used
     * and react when those specific tunnels are removed.
     *
     * @return TunnelPair containing inbound and outbound tunnel IDs, or null if none
     * @since 0.9.69+
     */
    public TunnelPair getCurrentTunnelPair();

/**
 * <p>Simple holder for tunnel pair information.
 *
 * @since 0.9.69+
 */
    public static class TunnelPair {
        /** <p>The tunnel messages arrive on. */
        private final TunnelId _inboundTunnelId;
        /** <p>The tunnel messages are sent on. */
        private final TunnelId _outboundTunnelId;

        /**
         * <p>Inbound tunnel ID.
         * @param inbound inbound tunnel ID
         * @param outbound outbound tunnel ID
         */
        public TunnelPair(TunnelId inbound, TunnelId outbound) {
            _inboundTunnelId = inbound;
            _outboundTunnelId = outbound;
        }

        /**
         * <p>Inbound tunnel for this pair.
         * @return the inbound tunnel ID
         */
        public TunnelId getInboundTunnelId() { return _inboundTunnelId; }
        /**
         * <p>Outbound tunnel for this pair.
         * @return the outbound tunnel ID
         */
        public TunnelId getOutboundTunnelId() { return _outboundTunnelId; }
        /**
         * <p>Whether neither tunnel is set.
         * @return true if both tunnel IDs are null
         */
        public boolean isEmpty() { return _inboundTunnelId == null && _outboundTunnelId == null; }
    }

    /**
     * <p>Tunnel IDs actively in use by this session.
     * Called by the streaming library when it learns which tunnels are being used.
     *
     * @param pair the tunnel pair in use
     * @since 0.9.69+
     */
    public void setCurrentTunnelPair(TunnelPair pair);

    /** <p>Any port. */
    public static final int PORT_ANY = 0;
    /** <p>Unspecified port. */
    public static final int PORT_UNSPECIFIED = 0;
    /** <p>Any protocol. */
    public static final int PROTO_ANY = 0;
    /** <p>Unspecified protocol. */
    public static final int PROTO_UNSPECIFIED = 0;
    /** <p>Streaming protocol. */
    public static final int PROTO_STREAMING = 6;

    /** <p>A repliable and signed datagram. */
    public static final int PROTO_DATAGRAM = 17;

    /**
     * <p>A raw (unsigned, unrepliable) datagram.
     *
     * @since 0.9.2
     */
    public static final int PROTO_DATAGRAM_RAW = 18;

    /**
     * <p>A repliable and signed datagram.
     * See Proposal 163 and datagrams/Datagram2.
     *
     * @since 0.9.66
     */
    public static final int PROTO_DATAGRAM2 = 19;

    /**
     * <p>A repliable but unsigned datagram.
     * See Proposal 163 and datagrams/Datagram3.
     *
     * @since 0.9.66
     */
    public static final int PROTO_DATAGRAM3 = 20;
}
