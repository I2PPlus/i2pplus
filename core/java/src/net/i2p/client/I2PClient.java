package net.i2p.client;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.I2PException;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/**
 * <p>Define the standard means of interacting with the I2P system
 * <p>
 * An I2PClient contains no state, it is just a facility for creating private key files
 * and generating sessions from existing private key files.
 *
 */
public interface I2PClient {
    /** <p>Standard host property, defaulting to localhost if not specified. */
    public static final String PROP_TCP_HOST = "i2cp.tcp.host";

    /** <p>Standard port number property. */
    public static final String PROP_TCP_PORT = "i2cp.tcp.port";

    /** <p>Reliability property. */
    public static final String PROP_RELIABILITY = "i2cp.messageReliability";

    /** <p>Reliability value: best effort. */
    public static final String PROP_RELIABILITY_BEST_EFFORT = "BestEffort";

    /** <p>Reliability value: guaranteed. */
    public static final String PROP_RELIABILITY_GUARANTEED = "Guaranteed";

    /** <p>Reliability value: none. @since 0.8.1. */
    public static final String PROP_RELIABILITY_NONE = "none";

    /** <p>Destination signature type property. @since 0.9.12. */
    public static final String PROP_SIGTYPE = "i2cp.destination.sigType";

    /** <p>Default signature type. @since 0.9.12. */
    public static final SigType DEFAULT_SIGTYPE = SigType.EdDSA_SHA512_Ed25519;

    /**
     * <p>For router-&gt;client payloads.
     * <p>
     * If false, the router will send the MessageStatus,
     * the client must respond with a ReceiveMessageBegin,
     * the router will send the MessagePayload,
     * and the client respond with a ReceiveMessageEnd.
     * <p>
     * If true, the router will send the MessagePayload immediately,
     * and will not send a MessageStatus.
     * The client will not send ReceiveMessageBegin or ReceiveMessageEnd.
     * <p>
     * Default false, but the implementation in this package sets to true.
     *
     * @since 0.9.4
     */
    public static final String PROP_FAST_RECEIVE = "i2cp.fastReceive";

    /** <p>Enable SSL for I2CP connection. @since 0.9.44, was protected in I2PSessionImpl. */
    public static final String PROP_ENABLE_SSL = "i2cp.SSL";

    /** <p>Username for I2CP authentication. @since 0.9.44, was protected in I2PSessionImpl. */
    public static final String PROP_USER = "i2cp.username";

    /** <p>Password for I2CP authentication. @since 0.9.44, was protected in I2PSessionImpl. */
    public static final String PROP_PW = "i2cp.password";

    /** <p>Enable gzip compression for I2CP messages. @since 0.9.46. */
    public static final String PROP_GZIP = "i2cp.gzip";

    /**
     * <p>How many minutes to wait for the first lease set (tunnels) during session
     * connect before failing. Integer; 0 or unparsable values fall back to the
     * default of 60. @since 0.9.71+.
     */
    public static final String PROP_TUNNEL_BUILD_TIMEOUT = "i2cp.tunnelBuildTimeoutMinutes";

    /**
     * <p>7654.
     *
     * @since 0.9.38
     */
    public static final int DEFAULT_LISTEN_PORT = 7654;

    /** <p>Protocol flag that must be sent when opening the i2cp connection to the router. */
    public static final int PROTOCOL_BYTE = 0x2A;

    /**
     * <p>Create a new client session for the Destination stored at the destKeyStream
     * using the specified options to both connect to the router, to instruct
     * the router how to handle the new session, and to configure the end to end
     * encryption.
     * <p>
     * As of 0.9.19, defaults in options are honored.
     *
     * @param destKeyStream location from which to read the Destination, PrivateKey, and SigningPrivateKey from,
     *                      format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     *
     * @param options set of options to configure the router with, if null will use System properties
     * @return new session allowing a Destination to receive all of its messages and send messages to any other Destination.
     * @throws I2PSessionException if there is a problem creating the session
     */
    public I2PSession createSession(InputStream destKeyStream, Properties options) throws I2PSessionException;

    /**
     * <p>Create a new destination with the default certificate creation properties and store
     * it, along with the private encryption and signing keys at the specified location.
     * <p>
     * Caller must close stream.
     *
     * @param destKeyStream stream to write the destination and keys to
     * @return the new destination, whose keys have been written to the stream
     * @throws I2PException on I2P protocol error
     * @throws IOException on IO error
     */
    public Destination createDestination(OutputStream destKeyStream) throws I2PException, IOException;

    /**
     * <p>Create a destination with the given signature type.
     * It will have a null certificate for DSA 1024/160 and KeyCertificate otherwise.
     * This is not bound to the I2PClient, you must supply the data back again
     * in {@link #createSession}.
     * <p>
     * Caller must close stream.
     *
     * @param destKeyStream location to write out the destination, PrivateKey, and SigningPrivateKey,
     *                      format is specified in {@link net.i2p.data.PrivateKeyFile PrivateKeyFile}
     * @param type the signature type for the destination
     * @return the new destination, whose keys have been written to the stream
     * @throws I2PException on I2P protocol error
     * @throws IOException on IO error
     * @since 0.9.12
     */
    public Destination createDestination(OutputStream destKeyStream, SigType type) throws I2PException, IOException;

    /**
     * <p>Create a new destination with the given certificate and store it, along with the private
     * encryption and signing keys at the specified location.
     * <p>
     * Caller must close stream.
     *
     * @param destKeyStream stream to write the destination and keys to
     * @param cert certificate to tie to the destination
     * @return newly created destination
     * @throws I2PException on I2P protocol error
     * @throws IOException on IO error
     */
    public Destination createDestination(OutputStream destKeyStream, Certificate cert) throws I2PException, IOException;
}
