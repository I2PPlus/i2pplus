package net.i2p.client;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.client.impl.I2PSimpleSession;
import net.i2p.crypto.SigType;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/**
 * <p>Simple client implementation with no Destination,
 * just used to talk to the router.
 */
public class I2PSimpleClient implements I2PClient {
    /**
     * <p>Constructor. Sessions are created by {@link #createSession} against the router
     * named in the properties it is handed, so a bare instance is ready to connect.
     */
    public I2PSimpleClient() {}

    /**
     * <p>This method is not supported.
     *
     * @deprecated Don't do this
     * @throws UnsupportedOperationException always, as this method is unsupported
     */
    @Deprecated
    @Override
    public Destination createDestination(OutputStream destKeyStream) throws I2PException, IOException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>This method is not supported.
     *
     * @deprecated Don't do this
     * @throws UnsupportedOperationException always, as this method is unsupported
     * @since 0.9.12
     */
    @Deprecated
    @Override
    public Destination createDestination(OutputStream destKeyStream, SigType type) throws I2PException, IOException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>This method is not supported.
     *
     * @deprecated Don't do this
     * @throws UnsupportedOperationException always, as this method is unsupported
     */
    @Deprecated
    @Override
    public Destination createDestination(OutputStream destKeyStream, Certificate cert) throws I2PException, IOException {
        throw new UnsupportedOperationException();
    }

    /**
     * <p>Create a new session (though do not connect it yet).
     *
     * @param destKeyStream stream containing the private key data
     * @param options set of options to configure the router with
     * @return the new session
     */
    @Override
    public I2PSession createSession(InputStream destKeyStream, Properties options) throws I2PSessionException {
        return createSession(I2PAppContext.getGlobalContext(), options);
    }

    /**
     * <p>Create a new session (though do not connect it yet).
     *
     * @param context the application context
     * @param options set of options to configure the router with
     * @return the new session
     * @throws I2PSessionException if the session cannot be created
     */
    public I2PSession createSession(I2PAppContext context, Properties options) throws I2PSessionException {
        return new I2PSimpleSession(context, options);
    }
}
