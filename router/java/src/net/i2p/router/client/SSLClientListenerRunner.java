package net.i2p.router.client;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import net.i2p.client.I2PClient;
import net.i2p.crypto.KeyStoreUtil;
import net.i2p.router.RouterContext;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PSSLSocketFactory;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;

/**
 * <p>SSL version of ClientListenerRunner.
 *
 * @since 0.8.3
 */
class SSLClientListenerRunner extends ClientListenerRunner {

    /** <p>Factory for the encrypted listener's sockets. */
    private SSLServerSocketFactory _factory;

    /** <p>Property holding the keystore's password. */
    private static final String PROP_KEYSTORE_PASSWORD = "i2cp.keystorePassword";
    /** <p>Property holding the key's password. */
    private static final String PROP_KEY_PASSWORD = "i2cp.keyPassword";
    /** <p>Alias of the key in the keystore. */
    private static final String KEY_ALIAS = "i2cp";
    /**
     * <p>The note on the row for a keystore this code could not create: the program it
     * calls out to, so a reader whose Java has no keytool knows which step failed.
     */
    private static final String KEYTOOL_NOTE =
            "This is for the Sun/Oracle keytool, others may be incompatible";
    /** <p>File the certificate is written out as text. */
    private static final String ASCII_KEYFILE = "i2cp.local.crt";
    /**
     * <p>Creates an SSL listener on the given port, opening the client manager.
     *
     * @param context the router context
     * @param manager the client manager to attach to the listener
     * @param port the SSL port to listen on
     */
    public SSLClientListenerRunner(RouterContext context, ClientManager manager, int port) {
        super(context, manager, port);
    }

    /**
     * <p>Verify the keystore exists and is usable, creating it if necessary.
     *
     * @param ks the keystore file to verify
     * @return success if it exists and we have a password, or it was created successfully.
     */
    private boolean verifyKeyStore(File ks) {
        if (ks.exists()) {
            boolean rv = _context.getProperty(PROP_KEY_PASSWORD) != null;
            if (!rv)
                _log.error(noKeyPasswordRow(configFile()));
            return rv;
        }
        File dir = ks.getParentFile();
        if (!dir.exists()) {
            File sdir = new SecureDirectory(dir.getAbsolutePath());
            if (!sdir.mkdir())
                return false;
        }
        boolean rv = createKeyStore(ks);

        // Now read it back out of the new keystore and save it in ascii form
        // where the clients can get to it.
        // Failure of this part is not fatal.
        if (rv)
            exportCert(ks);
        return rv;
    }

    /**
     * <p>Call out to keytool to create a new keystore with a keypair in it.
     * Trying to do this programatically is a nightmare, requiring either BouncyCastle
     * libs or using proprietary Sun libs, and it's a huge mess.
     * If successful, stores the keystore password and key password in {@code router.config}.
     *
     * @param ks the keystore file to create
     * @return true if the keystore was created and its passwords saved
     */
    private boolean createKeyStore(File ks) {
        // make a random 48 character password (30 * 8 / 5)
        String keyPassword = KeyStoreUtil.randomString();
        String cname = "localhost";

        boolean success = KeyStoreUtil.createKeys(ks, KEY_ALIAS, cname, "I2CP", keyPassword);
        if (success) {
            success = ks.exists();
            if (success) {
                Map<String, String> changes = new HashMap<>();
                changes.put(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
                changes.put(PROP_KEY_PASSWORD, keyPassword);
                _context.router().saveConfig(changes, null);
            }
        }
        if (success) {
            _log.logAlways(Log.INFO, KeyStoreUtil.createdCertRow(cname, FileUtil.displayPath(ks)));
        } else {
            _log.error(KeyStoreUtil.keystoreFailedRow("the I2CP SSL keystore",
                                                      PROP_KEYSTORE_PASSWORD + " and " + PROP_KEY_PASSWORD,
                                                      configFile(), KEYTOOL_NOTE));
        }
        return success;
    }

    /**
     * <p>The row for the I2CP key password missing from the config: the parameter to set
     * and the file it belongs in.
     * <p>Both places that found it missing named the config file by its absolute path -
     * forty columns of install directory and the account that owns it, in a log the reader
     * pastes for help. The two rows also disagreed about the same condition, one calling it
     * an "I2CP SSL error" and the other a missing password.
     *
     * @param configFile the config file, as {@link FileUtil#displayPath(File)} renders it
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String noKeyPasswordRow(String configFile) {
        return "No key password for I2CP SSL -> Set " + PROP_KEY_PASSWORD + " in " + configFile;
    }

    /**
     * <p>The router's config file, named as a log should name it - from the data directory
     * the reader is already standing in.
     *
     * @return the path to log, never null
     * @since 0.9.72+
     */
    private String configFile() {
        return FileUtil.displayPath(new File(_context.getConfigDir(), "router.config"));
    }

    /**
     * <p>Pull the cert back OUT of the keystore and save it as ascii
     * so the clients can get to it.
     *
     * @param ks the keystore to export the certificate from
     */
    private void exportCert(File ks) {
        File sdir = new SecureDirectory(_context.getConfigDir(), "certificates/i2cp");
        if (sdir.exists() || sdir.mkdirs()) {
            String ksPass = _context.getProperty(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
            File out = new File(sdir, ASCII_KEYFILE);
            boolean success = KeyStoreUtil.exportCert(ks, ksPass, KEY_ALIAS, out);
            if (!success)
                _log.error("Error getting SSL cert to save as ASCII");
        } else {
            _log.error("Error saving ASCII SSL keys");
        }
    }

    /**
     * <p>The SSLContext and socket factory set up from the given keystore.
     *
     * @param ks the keystore to read the key material from
     * @return true if the factory was built and stored, false if the keystore could not be read
     */
    private boolean initializeFactory(File ks) {
        String ksPass = _context.getProperty(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
        String keyPass = _context.getProperty(PROP_KEY_PASSWORD);
        if (keyPass == null) {
            _log.error(noKeyPasswordRow(configFile()));
            return false;
        }
        try (InputStream fis = new BufferedInputStream(new FileInputStream(ks))) {
            SSLContext sslc = SSLContext.getInstance("TLS");
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(fis, ksPass.toCharArray());
            KeyStoreUtil.logCertExpiration(keyStore, FileUtil.displayPath(ks), 180*24*60*60*1000L);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, keyPass.toCharArray());
            sslc.init(kmf.getKeyManagers(), null, _context.random());
            _factory = sslc.getServerSocketFactory();
            return true;
        } catch (GeneralSecurityException gse) {
            _log.error("Error loading SSL keys", gse);
        } catch (IOException ioe) {
            _log.error("Error loading SSL keys", ioe);
        }
        return false;
    }

    /**
     * <p>A SSLServerSocket from the configured socket factory.
     * @return the server socket
     */
    @Override
    protected ServerSocket getServerSocket() throws IOException {
        ServerSocket rv;
        if (_bindAllInterfaces) {
            if (_log.shouldInfo())
                _log.info("Listening on port " + _port + " on all interfaces");
            rv = _factory.createServerSocket(_port);
        } else {
            String listenInterface = _context.getProperty(ClientManagerFacadeImpl.PROP_CLIENT_HOST,
                                                          ClientManagerFacadeImpl.DEFAULT_HOST);
            if (_log.shouldInfo())
                _log.info("Listening on port " + _port + " of the specific interface: " + listenInterface);
            rv = _factory.createServerSocket(_port, 0, InetAddress.getByName(listenInterface));
        }
        I2PSSLSocketFactory.setProtocolsAndCiphers((SSLServerSocket) rv);
        return rv;
    }

    /**
     * <p>Create (if necessary) and load the key store, then run.
     */
    @Override
    protected void runServer() {
        File keyStore = _context.keystoreFile("i2cp.ks");
        if (verifyKeyStore(keyStore) && initializeFactory(keyStore)) {
            super.runServer();
        } else {
            _log.error("SSL I2CP server error - Failed to create or open key store");
        }
    }

    /**
     * <p>Overridden because SSL handshake may need more time,
     * and available() in super doesn't work.
     * The handshake doesn't start until a read().
     */
    @Override
    protected boolean validate(Socket socket) {
        try {
            InputStream is = socket.getInputStream();
            int oldTimeout = socket.getSoTimeout();
            socket.setSoTimeout(4 * CONNECT_TIMEOUT);
            boolean rv = is.read() == I2PClient.PROTOCOL_BYTE;
            socket.setSoTimeout(oldTimeout);
            return rv;
        } catch (IOException ioe) { /* ignored */ }
        if (_log.shouldInfo())
             _log.info("Peer did not authenticate as I2CP quickly enough -> Dropping the connection");
        return false;
    }
}
