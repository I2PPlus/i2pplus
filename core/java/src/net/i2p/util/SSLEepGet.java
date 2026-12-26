package net.i2p.util;

// License: BSD-3-Clause. See docs/LICENSES.md

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import net.i2p.I2PAppContext;
import net.i2p.crypto.CertUtil;
import net.i2p.crypto.KeyStoreUtil;
import net.i2p.data.DataHelper;
import net.i2p.socks.SOCKS4Client;
import net.i2p.socks.SOCKS5Client;

/**
 * <p>HTTPS only, no retries, no min and max size options, no timeout option
 * As of 0.9.45, supports redirect to https (redirect to http will still fail).
 * Fails on bad certs (must have a valid cert chain)
 * Self-signed certs or CAs not in the JVM key store must be loaded to be trusted.
 * <p>
 * Since 0.8.2, loads additional trusted CA certs from $I2P/certificates/ssl/ and ~/.i2p/certificates/ssl/
 * <p>
 * Since 0.9.33, HTTP proxies (CONNECT) supported. Proxy auth not supported.
 *
 * @since 0.7.10
 */
@SuppressWarnings("PMD.CloseResource")
public class SSLEepGet extends EepGet {
    /** <p>If true, save cert chain on cert error. */
    private int _saveCerts;

    /** <p>If true, don't do hostname verification. */
    private boolean _bypassVerification;

    /** <p>True if called from main(), used for logging. */
    private boolean _commandLine;

    /** <p>May be null if init failed. */
    private final SSLContext _sslContext;

    /** <p>May be null if init failed. */
    private SavingTrustManager _stm;

    /** <p>The type of proxy used for the connection. */
    private final ProxyType _proxyType;
    /** <p>Zero to ask the config, one off, two on, three on with IPv6. */
    private int _forceDoH;

    /** <p>Directory holding the saved SSL certificates. */
    private static final String CERT_DIR = "certificates/ssl";
    /** <p>Config key for DNS over HTTPS lookups. */
    private static final String PROP_USE_DNS_OVER_HTTPS = "eepget.useDNSOverHTTPS";
    /** <p>Whether DNS over HTTPS is used unless configured. */
    private static final boolean DEFAULT_USE_DNS_OVER_HTTPS = true;

    /**
     * <p>Not all may be supported.
     *
     * @since 0.9.33
     */
    public enum ProxyType {
        /** <p>No proxy. */
        NONE,
        /** <p>HTTP CONNECT proxy. */
        HTTP,
        /** <p>HTTPS proxy. */
        HTTPS,
        /** <p>Internal I2P HTTP proxy. */
        INTERNAL,
        /** <p>SOCKS4 proxy. */
        SOCKS4,
        /** <p>SOCKS5 proxy. */
        SOCKS5,
        /** <p>Transparent proxy. */
        TRANSPARENT
    }

    /**
     * <p>A new SSLEepGet with a new SSLState.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputStream stream to write the response body to; takes precedence over outputFile
     * @param url the https URL to fetch; redirects back to http are not followed
     */
    public SSLEepGet(I2PAppContext ctx, OutputStream outputStream, String url) {
        this(ctx, outputStream, url, null);
    }

    /**
     * <p>Create an SSLEepGet that writes to a stream, using an existing SSL state.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputStream stream to write the response body to; takes precedence over outputFile
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param state an SSLState retrieved from a previous SSLEepGet with {@link #getSSLState()}, or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     *
     * @since 0.8.2
     */
    public SSLEepGet(I2PAppContext ctx, OutputStream outputStream, String url, SSLState state) {
        this(ctx, null, outputStream, url, -1, state);
    }

    /**
     * <p>Create an SSLEepGet that writes to a stream, using an existing SSL state,
     * limited to a maximum response size.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputStream stream to write the response body to; takes precedence over outputFile
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param maxSize The maximum size of the response
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     *
     * @since 0.9.48
     */
    public SSLEepGet(I2PAppContext ctx, OutputStream outputStream, String url, long maxSize, SSLState state) {
        this(ctx, null, outputStream, url, maxSize, state);
    }

    /**
     * <p>A new SSLEepGet with a new SSLState.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @since 0.9.9
     */
    public SSLEepGet(I2PAppContext ctx, String outputFile, String url) {
        this(ctx, outputFile, url, null);
    }

    /**
     * <p>Create an SSLEepGet that writes to a file, using an existing SSL state.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     *
     * @since 0.9.9
     */
    public SSLEepGet(I2PAppContext ctx, String outputFile, String url, SSLState state) {
        this(ctx, outputFile, null, url, -1, state);
    }

    /**
     * <p>Create an SSLEepGet that writes to a file, limited to a maximum response
     * size. The limit is checked as the body arrives, so an oversized or
     * gzip-bombed response is stopped before it is buffered - a reseed SU3 is
     * signature-verified only after the download.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param maxSize the maximum content size in bytes, -1 for unlimited
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     * @since 0.9.72+
     */
    public SSLEepGet(I2PAppContext ctx, String outputFile, String url, long maxSize, SSLState state) {
        this(ctx, outputFile, null, url, maxSize, state);
    }

    /**
     * <p>Use a proxy.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param type proxy scheme used to reach the origin, or NONE for a direct connection
     * @param proxyHost Must be valid hostname or literal IPv4/v6.
     *                  If type is INTERNAL, set to "localhost".
     *
     * @param proxyPort Must be valid, -1 disallowed, no default.
     *                  If type is INTERNAL, set to 4444.
     *
     * @param outputStream stream to write the response body to; takes precedence over outputFile
     * @param url the https URL to fetch; redirects back to http are not followed
     * @since 0.9.33
     */
    public SSLEepGet(
            I2PAppContext ctx, ProxyType type, String proxyHost, int proxyPort, OutputStream outputStream, String url) {
        this(ctx, type, proxyHost, proxyPort, outputStream, url, null);
    }

    /**
     * <p>Use a proxy.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param type proxy scheme used to reach the origin, or NONE for a direct connection
     * @param proxyHost Must be valid hostname or literal IPv4/v6.
     *                  If type is INTERNAL, set to "localhost".
     *
     * @param proxyPort Must be valid, -1 disallowed, no default.
     *                  If type is INTERNAL, set to 4444.
     *
     * @param outputStream stream to write the response body to; takes precedence over outputFile
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     *
     * @since 0.9.33
     */
    public SSLEepGet(
            I2PAppContext ctx,
            ProxyType type,
            String proxyHost,
            int proxyPort,
            OutputStream outputStream,
            String url,
            SSLState state) {
        // we're using this constructor:
        // public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort, int numRetries, long
        // minSize, long maxSize, String outputFile, OutputStream outputStream, String url, boolean allowCaching, String
        // etag, String postData) {
        super(ctx, type != ProxyType.NONE, proxyHost, proxyPort, 0, -1, -1, null, outputStream, url, true, null, null);
        if (type != ProxyType.NONE && !_shouldProxy) throw new IllegalArgumentException("Bad proxy params");
        _proxyType = type;
        _sslContext = contextOrFallback(state);
    }

    /**
     * <p>Use a proxy.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param type proxy scheme used to reach the origin, or NONE for a direct connection
     * @param proxyHost Must be valid hostname or literal IPv4/v6.
     *                  If type is INTERNAL, set to "localhost".
     *
     * @param proxyPort Must be valid, -1 disallowed, no default.
     *                  If type is INTERNAL, set to 4444.
     *
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @since 0.9.33
     */
    public SSLEepGet(
            I2PAppContext ctx, ProxyType type, String proxyHost, int proxyPort, String outputFile, String url) {
        this(ctx, type, proxyHost, proxyPort, outputFile, url, null);
    }

    /**
     * <p>Use a proxy.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param type proxy scheme used to reach the origin, or NONE for a direct connection
     * @param proxyHost Must be valid hostname or literal IPv4/v6.
     *                  If type is INTERNAL, set to "localhost".
     *
     * @param proxyPort Must be valid, -1 disallowed, no default.
     *                  If type is INTERNAL, set to 4444.
     *
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     *
     * @since 0.9.33
     */
    public SSLEepGet(
            I2PAppContext ctx,
            ProxyType type,
            String proxyHost,
            int proxyPort,
            String outputFile,
            String url,
            SSLState state) {
        this(ctx, type, proxyHost, proxyPort, outputFile, url, -1, state);
    }

    /**
     * <p>Use a proxy, limited to a maximum response size. The limit is checked as the
     * body arrives, so an oversized or gzip-bombed response is stopped before it
     * is buffered.
     *
     * @param ctx the router context supplying config, logging, and the cert directories
     * @param type proxy scheme used to reach the origin, or NONE for a direct connection
     * @param proxyHost Must be valid hostname or literal IPv4/v6.
     *                  If type is INTERNAL, set to "localhost".
     *
     * @param proxyPort Must be valid, -1 disallowed, no default.
     *                  If type is INTERNAL, set to 4444.
     *
     * @param outputFile path of the file to write the response body to; takes precedence over outputStream
     * @param url the https URL to fetch; redirects back to http are not followed
     * @param maxSize the maximum content size in bytes, -1 for unlimited
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     *              This makes repeated fetches from the same host MUCH faster,
     *              and prevents repeated key store loads even for different hosts.
     * @since 0.9.72+
     */
    public SSLEepGet(
            I2PAppContext ctx,
            ProxyType type,
            String proxyHost,
            int proxyPort,
            String outputFile,
            String url,
            long maxSize,
            SSLState state) {
        // we're using this constructor:
        // public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort, int numRetries, long
        // minSize, long maxSize, String outputFile, OutputStream outputStream, String url, boolean allowCaching, String
        // etag, String postData) {
        super(ctx, type != ProxyType.NONE, proxyHost, proxyPort, 0, -1, maxSize, outputFile, null, url, true, null, null);
        if (type != ProxyType.NONE && !_shouldProxy) throw new IllegalArgumentException("Bad proxy params");
        _proxyType = type;
        _sslContext = contextOrFallback(state);
    }

    /**
     * <p>Output file and output stream: one null, one non-null.
     *
     * @param ctx the application context, may be null
     * @param outputFile the file to write the content to, or null to use the stream
     * @param outputStream the stream to write the content to, or null to use the file
     * @param url the https URL to fetch
     * @param maxSize the maximum content size in bytes, -1 for unlimited
     * @param state an SSLState retrieved from a previous SSLEepGet with getSSLState(), or null.
     * This makes repeated fetches from the same host MUCH faster,
     * and prevents repeated key store loads even for different hosts.
     *
     * @since 0.9.9
     */
    private SSLEepGet(
            I2PAppContext ctx, String outputFile, OutputStream outputStream, String url, long maxSize, SSLState state) {
        // we're using this constructor:
        // public EepGet(I2PAppContext ctx, boolean shouldProxy, String proxyHost, int proxyPort, int numRetries, long
        // minSize, long maxSize, String outputFile, OutputStream outputStream, String url, boolean allowCaching, String
        // etag, String postData) {
        super(ctx, false, null, -1, 0, -1, maxSize, outputFile, outputStream, url, true, null, null);
        _proxyType = ProxyType.NONE;
        _sslContext = contextOrFallback(state);
    }

    /**
     * <p>The SSL context for a fetch: the caller's saved one when it holds a
     * context, otherwise one built here, and null (the JVM default) when that
     * build fails. One row per construction, not one per constructor.
     *
     * @param state the saved state from an earlier fetch, or null to build a context
     * @return the context to use, or null for the JVM default
     * @since 0.9.72+
     */
    private SSLContext contextOrFallback(SSLState state) {
        if (state != null && state.context != null) {return state.context;}
        SSLContext ctx = initSSLContext();
        if (ctx == null && _log.shouldError()) {
            _log.error("Building the custom SSL context failed -> Using the default context");
        }
        return ctx;
    }

    /**
     * <p>Loads certs from location of javax.net.ssl.keyStore property,
     * else from $JAVA_HOME/lib/security/jssacacerts,
     * else from $JAVA_HOME/lib/security/cacerts.
     * <p>
     * Then adds certs found in the $I2P/certificates/ssl/ directory
     * and in the ~/.i2p/certificates/ssl/ directory.
     *
     * @return null on failure
     * @since 0.8.2
     */
    private SSLContext initSSLContext() {
        KeyStore ks = KeyStoreUtil.loadSystemKeyStore();
        if (ks == null) {
            _log.error("Loading the system key store failed -> No custom SSL context");
            return null;
        }
        if (_log.shouldInfo()) {
            int count = KeyStoreUtil.countCerts(ks);
            _log.info("Loaded " + count + " default trusted certificates");
        }

        File dir = new File(_context.getBaseDir(), CERT_DIR);
        int adds = KeyStoreUtil.addCerts(dir, ks);
        int totalAdds = adds;
        if (adds > 0 && _log.shouldInfo())
            _log.info("Loaded " + adds + " trusted certificates from " + dir.getAbsolutePath());
        if (!_context.getBaseDir()
                .getAbsolutePath()
                .equals(_context.getConfigDir().getAbsolutePath())) {
            dir = new File(_context.getConfigDir(), CERT_DIR);
            adds = KeyStoreUtil.addCerts(dir, ks);
            totalAdds += adds;
            if (adds > 0 && _log.shouldInfo())
                _log.info("Loaded " + adds + " trusted certificates from " + dir.getAbsolutePath());
        }
        dir = new File(System.getProperty("user.dir"));
        if (!_context.getBaseDir().getAbsolutePath().equals(dir.getAbsolutePath())) {
            dir = new File(_context.getConfigDir(), CERT_DIR);
            adds = KeyStoreUtil.addCerts(dir, ks);
            totalAdds += adds;
            if (adds > 0 && _log.shouldInfo())
                _log.info("Loaded " + adds + " trusted certificates from " + dir.getAbsolutePath());
        }
        if (_log.shouldInfo()) _log.info("Loaded total of " + totalAdds + " new trusted certificates");

        try {
            SSLContext sslc = SSLContext.getInstance("TLS");
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            X509TrustManager defaultTrustManager = (X509TrustManager) tmf.getTrustManagers()[0];
            _stm = new SavingTrustManager(defaultTrustManager);
            sslc.init(null, new TrustManager[] {_stm}, null);

            return sslc;
        } catch (GeneralSecurityException gse) {
            _log.error("Building the SSL context from the key store failed", gse);
        } catch (ExceptionInInitializerError eiie) {
            // java 9 b134 see ../crypto/CryptoCheck for example
            // Catching this may be pointless, fetch still fails
            _log.error("Building the SSL context failed -> A JVM security class is not initialized", eiie);
        }
        return null;
    }

    /**
     * <p>From http://blogs.sun.com/andreas/resource/InstallCert.java
     * This just saves the certificate chain for later inspection.
     *
     * @since 0.8.2
     */
    private static class SavingTrustManager implements X509TrustManager {
        /** <p>The trust manager this one delegates to. */
        private final X509TrustManager tm;
        /** <p>The certificate chain received from the peer. */
        private X509Certificate[] chain;

        /**
         * <p>Wraps the trust manager to save the chain.
         *
         * @param tm the trust manager to delegate to
         */
        SavingTrustManager(X509TrustManager tm) {
            this.tm = tm;
        }

        /**
         * <p>Issuers accepted by the wrapped trust manager.
         *
         * @return the accepted issuers
         */
        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        /**
         * <p>Reject all client certificates.
         */
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException();
        }

        /**
         * <p>Save the presented chain, delegating to the wrapped trust manager.
         */
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            this.chain = chain;
            tm.checkServerTrusted(chain, authType);
        }
    }

    /**
     * <p>Modified from http://blogs.sun.com/andreas/resource/InstallCert.java
     *
     * @param host the server host name, used to name the saved .crt files
     * @param stm the trust manager holding the captured server certificate chain
     * @since 0.8.2
     */
    private static void saveCerts(String host, SavingTrustManager stm) {
        X509Certificate[] chain = stm.chain;
        if (chain == null) {
            System.out.println("Could not obtain server certificate chain");
            return;
        }
        for (int k = 0; k < chain.length; k++) {
            X509Certificate cert = chain[k];
            String name = host + '-' + (k + 1) + ".crt";
            System.out.println("NOTE: Saving X509 certificate as " + name);
            System.out.println("      Issuer:     " + cert.getIssuerX500Principal());
            System.out.println("      Valid From: " + cert.getNotBefore());
            System.out.println("      Valid To:   " + cert.getNotAfter());
            try {
                cert.checkValidity();
            } catch (GeneralSecurityException e) {
                System.out.println("      WARNING: Certificate is not currently valid, it cannot be used");
            }
            CertUtil.saveCert(cert, new File(name));
        }
        System.out.println(
                "NOTE: To trust them, copy the certificate file(s) to the certificates directory" +
                        "\n* Then rerun without the -s option");
    }

    /**
     * <p>An opaque class for the caller to pass to repeated instantiations of SSLEepGet.
     *
     * @since 0.8.2
     */
    public static class SSLState {
        /** <p>The SSL context being cached. */
        private final SSLContext context;

        /**
         * <p>Caches one SSL context.
         *
         * @param ctx the SSL context to cache
         */
        private SSLState(SSLContext ctx) {
            context = ctx;
        }
    }

    /**
     * <p>Pass this back to the next SSLEepGet constructor for faster fetches.
     * This may be called either after the constructor or after the fetch.
     *
     * @return the SSL state
     * @since 0.8.2
     */
    public SSLState getSSLState() {
        return new SSLState(_sslContext);
    }

    /**
     * <p>Override the config setting, force DNSoverHTTPS on or off
     * Call before the fetch.
     *
     * @param on true to force DoH on, false to force it off, overriding eepget.useDNSOverHTTPS
     * @since 0.9.49
     */
    public void forceDNSOverHTTPS(boolean on) {
        forceDNSOverHTTPS(on, false);
    }

    /**
     * <p>Override the config setting, force DNSoverHTTPS on or off
     * Call before the fetch.
     *
     * @param on true to force DoH on, false to force it off, overriding eepget.useDNSOverHTTPS
     * @param forceIPv6 use IPv6 for BOTH the connection to the DoH server
     *                  AND for the queried address. on must be true.
     *
     * @since 0.9.66
     */
    public void forceDNSOverHTTPS(boolean on, boolean forceIPv6) {
        _forceDoH = on ? (forceIPv6 ? 3 : 2) : 1;
    }

    /**
     * <p>Fetch the resource over SSL.
     */
    @Override
    protected void doFetch(SocketTimeout timeout) throws IOException {
        _aborted = false;
        readHeaders();
        if (_aborted) throw new IOException("Timed out reading the HTTP headers");

        // _proxy is the socket, even if not proxied.
        // We never use the timeout inactivity timer; only socket SoTimeout.
        if (timeout != null) {
            if (_fetchTotalTimeout > 0) {
                timeout.resetTimer();
            } else {
                // we don't need the timeout any more, we'll use soTimeout
                timeout.cancel();
                timeout = null;
            }
        }
        if (_fetchInactivityTimeout > 0) _proxy.setSoTimeout(_fetchInactivityTimeout);
        else _proxy.setSoTimeout(DEFAULT_INACTIVITY_TIMEOUT);

        if (_redirectLocation != null) {
            if (!_redirectLocation.startsWith("https://"))
                throw new IOException("Server redirect to " + _redirectLocation + " not allowed");
            _redirects.incrementAndGet();
            if (_redirects.get() > 5) {
                throw new IOException("Too many redirects to " + urlLabel(_redirectLocation));
            }
            if (_log.shouldInfo()) _log.info("Redirecting to " + _redirectLocation);
            _actualURL = _redirectLocation;
            AuthState as = _authState;
            if (as != null) as.authSent = false;
            // reset some important variables, we don't want to save the values from the redirect
            _bytesRemaining = -1;
            _redirectLocation = null;
            _etag = _etagOrig;
            _lastModified = _lastModifiedOrig;
            _contentType = null;
            _encodingChunked = false;
            sendRequest(timeout);
            doFetch(timeout);
            return;
        }

        if (_log.shouldDebug()) _log.debug("Headers read completely, reading " + _bytesRemaining);

        boolean strictSize = (_bytesRemaining >= 0);

        Thread pusher = null;
        _decompressException = null;
        OutputStream pipeSink = null;
        // no sink means no output was opened for this attempt's body (an
        // early-return status such as a deferred 416); a stale or
        // error-body gzip flag must not start a decompressor with
        // nowhere to write, or persist a marker for bytes never written
        if (_isGzippedResponse && _out != null) {
            if (_outputStream == null)
                markGzipPartial(new File(_outputFile));
            PipedInputStream pi = new PipedInputStream(64 * 1024);
            PipedOutputStream po = new PipedOutputStream(pi);
            pusher = new I2PAppThread(new Gunzipper(pi, _out), "EepGunzip");
            _out = po;
            pipeSink = po;
            pusher.start();
        }

        long remaining = _bytesRemaining;
        byte[] buf = new byte[16 * 1024];
        try {
        while (_keepFetching && ((remaining > 0) || !strictSize) && !_aborted) {
            int toRead = buf.length;
            if (strictSize && toRead > remaining) toRead = (int) remaining;
            int read = _proxyIn.read(buf, 0, toRead);
            if (read == -1) break;
            if (timeout != null) timeout.resetTimer();
            // Checked here, not only at the end of the fetch: the response is
            // written as it arrives, and a gzip bomb or an oversized reseed SU3
            // has to stop before it fills the disk.
            checkSizeLimit(getMaxSize(), _alreadyTransferred, read);
            _out.write(buf, 0, read);
            _bytesTransferred += read;

            remaining -= read;
            if (remaining == 0 && _encodingChunked) {
                int char1 = _proxyIn.read();
                if (char1 == '\r') {
                    int char2 = _proxyIn.read();
                    if (char2 == '\n') {
                        remaining = readChunkLength();
                    } else {
                        _out.write(char1);
                        _out.write(char2);
                        _bytesTransferred += 2;
                        remaining -= 2;
                        read += 2;
                    }
                } else {
                    _out.write(char1);
                    _bytesTransferred++;
                    remaining--;
                    read++;
                }
            }
            if (timeout != null) timeout.resetTimer();
            if (_bytesRemaining >= read) { // else chunked?
                _bytesRemaining -= read;
            }
            if (read > 0) {
                for (int i = 0; i < _listeners.size(); i++)
                    _listeners
                            .get(i)
                            .bytesTransferred(
                                    _alreadyTransferred,
                                    read,
                                    _bytesTransferred,
                                    _encodingChunked ? -1 : _bytesRemaining,
                                    _url);
                // This seems necessary to properly resume a partial download into a stream,
                // as nothing else increments _alreadyTransferred, and there's no file length to check.
                // Do this after calling the listeners to keep the total correct
                _alreadyTransferred += read;
            }
        }
        } catch (RuntimeException | IOException e) {
            if (pipeSink != null) {
                try { pipeSink.close(); } catch (IOException ioe) { /* sink already closed or the file is gone; the pusher is still joined below */ }
                // let the decompressor drain and finish before a retry reopens the file
                try { pusher.join(); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            throw e;
        }

        if (_isGzippedResponse && pusher != null) {
            IOException closeFailure = null;
            if (_out != null) {
                try {
                    _out.close();
                } catch (IOException ioe) {
                    closeFailure = ioe;
                }
            }
            _out = null;
            try {
                pusher.join();
            } catch (InterruptedException ie) { /* ignored */ }
            if (_decompressException != null) {
                // we can't resume from here
                _keepFetching = false;
                throw _decompressException;
            }
            if (closeFailure != null)
                throw closeFailure;
        } else if (_out != null) {
            _out.close();
            _out = null;
        }

        if (_aborted) throw new IOException("Timed out reading the HTTP data");

        if (timeout != null) timeout.cancel();

        if (_transferFailed) {
            // 404, etc - transferFailed is called after all attempts fail, by fetch() above
            for (int i = 0; i < _listeners.size(); i++)
                _listeners
                        .get(i)
                        .attemptFailed(
                                _url,
                                _bytesTransferred,
                                _bytesRemaining,
                                _currentAttempt,
                                _numRetries,
                                new Exception("Attempt failed"));
        } else if ((_bytesRemaining == -1) || (remaining == 0)) {
            for (int i = 0; i < _listeners.size(); i++)
                _listeners
                        .get(i)
                        .transferComplete(
                                _alreadyTransferred,
                                _bytesTransferred,
                                _encodingChunked ? -1 : _bytesRemaining,
                                _url,
                                _outputFile,
                                _notModified);
        } else {
            // The reason alone - the attempt number and the bytes moved are on the
            // row the listeners print. See EepGet's matching throw.
            throw new IOException("Disconnected");
        }
    }

    /**
     * <p>Send the HTTP request over SSL.
     */
    @Override
    protected void sendRequest(SocketTimeout timeout) throws IOException {
        if (_outputStream != null) {
            // We are reading into a stream supplied by a caller,
            // for which we cannot easily determine how much we've written.
            // Assume that _alreadyTransferred holds the right value
            // (we should never be restarted to work on an old stream).
        } else {
            _alreadyTransferred = getResumeOffset(new File(_outputFile));
        }

        String req = getRequest();

        String host;
        int port;
        try {
            URI url = new URI(_actualURL);
            if ("https".equals(url.getScheme())) {
                host = url.getHost();
                if (host == null) throw new MalformedURLException("Bad URL");
                if (host.toLowerCase(Locale.US).endsWith(".i2p"))
                    throw new MalformedURLException("I2P addresses unsupported");
                port = url.getPort();
                if (port == -1) port = 443;

                String originalHost = host;
                boolean useDNSOverHTTPS;
                if (_forceDoH == 1 || _shouldProxy) useDNSOverHTTPS = false;
                else if (_forceDoH >= 2) useDNSOverHTTPS = true;
                else useDNSOverHTTPS = _context.getProperty(PROP_USE_DNS_OVER_HTTPS, DEFAULT_USE_DNS_OVER_HTTPS);
                // This duplicates checks in DNSOverHTTPS.lookup() but do it here too so
                // we don't even construct it if we don't need it
                String ip = null;
                if (useDNSOverHTTPS && !host.equals("dns.google") && !Addresses.isIPAddress(host)) {
                    DNSOverHTTPS doh = new DNSOverHTTPS(_context, getSSLState());
                    if (_forceDoH == 3) ip = doh.lookup(host, DNSOverHTTPS.Type.V6_ONLY);
                    else ip = doh.lookup(host);
                    if (ip != null) {
                        // will be used below
                        if (_log.shouldDebug()) _log.debug("DNS over HTTPS lookup succeeded for " + host + ' ' + ip);
                    } else {
                        if (_log.shouldWarn()) _log.warn("DNS over HTTPS lookup failed for " + host);
                    }
                }

                if (_shouldProxy) {
                    if (_log.shouldDebug()) _log.debug("Connecting to " + _proxyType + " proxy");
                    switch (_proxyType) {
                        case HTTP:
                            httpProxyConnect(host, port);
                            break;

                        case INTERNAL:
                            internalHttpProxyConnect(host, port);
                            break;

                        case SOCKS4:
                            if (useSocks5Fallback(_proxyType, host)) {
                                warnThrottledSocks4IPv6(host, port);
                                socksProxyConnect(true, host, port);
                            } else {
                                socksProxyConnect(false, host, port);
                            }
                            break;

                        case SOCKS5:
                            socksProxyConnect(true, host, port);
                            break;

                        case HTTPS:
                        case TRANSPARENT:
                        default:
                            throw new IOException("Unsupported proxy type " + _proxyType);
                    }

                    // wrap the socket in an SSLSocket
                    if (_sslContext != null)
                        _proxy = _sslContext.getSocketFactory().createSocket(_proxy, host, port, true);
                    else
                        _proxy = ((SSLSocketFactory) SSLSocketFactory.getDefault())
                                .createSocket(_proxy, host, port, true);
                    if (_log.shouldDebug())
                        _log.debug("Proxy headers read completely for " + _proxyType);
                } else if (ip != null) {
                    // DoH, create the socket with the IP, then create the SSL socket with the host
                    // So that SNI and cert validation works
                    if (_fetchHeaderTimeout > 0) {
                        _proxy = new Socket();
                        _proxy.setSoTimeout(_fetchHeaderTimeout);
                        _proxy.connect(new InetSocketAddress(ip, port), _fetchHeaderTimeout);
                    } else {
                        _proxy = new Socket(ip, port);
                    }
                    if (_sslContext != null)
                        _proxy = _sslContext.getSocketFactory().createSocket(_proxy, host, port, true);
                    else
                        _proxy = ((SSLSocketFactory) SSLSocketFactory.getDefault())
                                .createSocket(_proxy, host, port, true);
                } else {
                    // Warning, createSocket() followed by connect(InetSocketAddress)
                    // disables SNI, at least on Java 7.
                    // So we must do createSocket(host, port) and then setSoTimeout;
                    // we can't create a disconnected socket and then call setSoTimeout, sadly.
                    if (_sslContext != null)
                        _proxy = _sslContext.getSocketFactory().createSocket(host, port);
                    else _proxy = SSLSocketFactory.getDefault().createSocket(host, port);
                    if (_fetchHeaderTimeout > 0) {
                        _proxy.setSoTimeout(_fetchHeaderTimeout);
                    }
                }
                if (timeout != null) timeout.setSocket(_proxy);

                SSLSocket socket = (SSLSocket) _proxy;
                I2PSSLSocketFactory.setProtocolsAndCiphers(socket);
                if (!_bypassVerification) {
                    String vhost = originalHost;
                    if (vhost.startsWith("[") && vhost.endsWith("]")) {
                        // URI.getHost() does not strip []
                        vhost = vhost.substring(1, vhost.length() - 1);
                    }
                    try {
                        I2PSSLSocketFactory.verifyHostname(_context, socket, vhost);
                    } catch (SSLException ssle) {
                        if (_saveCerts > 0 && _stm != null) saveCerts(host, _stm);
                        throw ssle;
                    }
                }
            } else {
                throw new MalformedURLException("Only https supported: " + _actualURL);
            }
        } catch (URISyntaxException use) {
            IOException ioe = new MalformedURLException("Redirected to invalid URL");
            ioe.initCause(use);
            throw ioe;
        }

        _proxyIn = _proxy.getInputStream();
        _proxyOut = _proxy.getOutputStream();

        // This is where the cert errors happen
        try {
            _proxyOut.write(DataHelper.getUTF8(req));
            _proxyOut.flush();
            if (_saveCerts > 1 && _stm != null) saveCerts(host, _stm);
        } catch (SSLException sslhe) {
            // this maybe would be better done in the catch in super.fetch(), but
            // then we'd have to copy it all over here.
            _log.error(
                    "SSL negotiation failed with " + host + ':' + port
                            + " -> Self-signed certificate or an untrusted authority",
                    sslhe);
            if (_saveCerts > 0 && _stm != null) saveCerts(host, _stm);
            else if (_commandLine) {
                System.out.println(
                        "FAILED (probably due to untrusted certificates) - Run with -s option to save certificates");
            }
            // this is an IOE
            throw sslhe;
        }

        _proxyIn = new BufferedInputStream(_proxyIn);

        if (_log.shouldDebug()) _log.debug("Request flushed");
    }

    /**
     * <p>Connect to a HTTP proxy.
     * Proxy address must be in _proxyHost and _proxyPort.
     * Side effects: Sets _proxy, _proxyIn, _proxyOut,
     * and other globals via readHeaders().
     *
     * @param host what the proxy should connect to
     * @param port what the proxy should connect to
     * @throws IOException if connecting to the proxy fails
     * @since 0.9.33
     */
    private void httpProxyConnect(String host, int port) throws IOException {
        // connect to the proxy
        // _proxyPort validated in superconstrutor, no need to set default here
        if (_fetchHeaderTimeout > 0) {
            _proxy = new Socket();
            _proxy.setSoTimeout(_fetchHeaderTimeout);
            _proxy.connect(new InetSocketAddress(_proxyHost, _proxyPort), _fetchHeaderTimeout);
        } else {
            _proxy = new Socket(_proxyHost, _proxyPort);
        }
        httpProxyConnect(_proxy, host, port);
    }

    /**
     * <p>Connect to a HTTP proxy.
     * Proxy address must be in _proxyHost and _proxyPort.
     * Side effects: Sets _proxy, _proxyIn, _proxyOut,
     * and other globals via readHeaders().
     *
     * @param host what the proxy should connect to
     * @param port what the proxy should connect to, probably 4444
     * @throws IOException if connecting to the proxy fails
     * @since 0.9.33
     */
    private void internalHttpProxyConnect(String host, int port) throws IOException {
        // connect to the proxy
        _proxy = InternalSocket.getSocket(_proxyHost, _proxyPort);
        httpProxyConnect(_proxy, host, port);
    }

    /**
     * <p>Connect to a HTTP proxy.
     * Proxy address must be in _proxyHost and _proxyPort.
     * Side effects: Sets _proxyIn, _proxyOut,
     * and other globals via readHeaders().
     *
     * @param proxy the connected proxy socket to send the CONNECT request over
     * @param host what the proxy should connect to
     * @param port what the proxy should connect to
     * @throws IOException if the proxy header read times out or the proxy
     *                     response is not 200
     * @since 0.9.33
     */
    private void httpProxyConnect(Socket proxy, String host, int port) throws IOException {
        _proxyIn = _proxy.getInputStream();
        _proxyOut = _proxy.getOutputStream();
        StringBuilder buf = new StringBuilder(64);
        buf.append("CONNECT ")
                .append(host)
                .append(':')
                .append(port)
                .append(" HTTP/1.1\r\n" + "Host: ")
                .append(host)
                .append(':')
                .append(port)
                .append("\r\n");
        // TODO if we need extra headers to the proxy, add a new method and list.
        // Standard extra headers go the server, not the proxy
        //        buf.append(hdr).append("\r\n");
        if (_authState != null && _authState.authMode != AUTH_MODE.NONE) {
            // TODO untested, is this right?
            buf.append("Proxy-Authorization: ");
            buf.append(_authState.getAuthHeader("CONNECT", host));
            buf.append("\r\n");
        }
        buf.append("\r\n");
        _proxyOut.write(DataHelper.getUTF8(buf.toString()));
        _proxyOut.flush();

        // read the proxy response
        _aborted = false;
        readHeaders();
        if (_aborted) throw new IOException("Timed out reading the proxy headers");
        if (_responseCode == 407) {
            // TODO
            throw new IOException("Authorization unsupported on HTTP Proxy");
        } else if (_responseCode != 200) {
            // readHeaders() will throw on most errors, but here we ensure it is 200
            throw new IOException("Invalid proxy response: " + _responseCode + ' ' + _responseText);
        }
        if (_redirectLocation != null) throw new IOException("Proxy redirect not allowed");
    }

    /**
     * <p>Whether a connect must use SOCKS 5 even though the configured proxy type is
     * SOCKS 4.
     * <p>
     * SOCKS 4 has no way to name an IPv6 destination: {@link
     * net.i2p.socks.SOCKS4Client#connect} throws "IPv6 not supported in SOCKS 4"
     * while building the request, before the proxy is asked anything, so a SOCKS 4
     * proxy cannot reach an IPv6 site at all while the same proxy speaks SOCKS 5
     * happily. Upgrading that one connect cannot turn a working fetch into a failing
     * one - the alternative is an exception before the proxy is contacted - and it
     * carries proxy credentials too, which SOCKS 4 refuses outright.
     *
     * @param type the configured proxy type, may be null
     * @param host the host the proxy should connect to, may be null
     * @return true to use SOCKS 5 for this connect instead
     * @since 0.9.72+
     */
    static boolean useSocks5Fallback(ProxyType type, String host) {
        return type == ProxyType.SOCKS4 && host != null && Addresses.isIPv6Address(host);
    }

    /**
     * <p>Says out loud that a SOCKS 4 proxy was upgraded to SOCKS 5 for one connect.
     * Throttled because a proxy that cannot do SOCKS 4 over IPv6 is asked on every
     * fetch, not once.
     *
     * @param host the IPv6 host the proxy was asked for
     * @param port the port the proxy was asked for
     * @since 0.9.72+
     */
    private void warnThrottledSocks4IPv6(String host, int port) {
        _log.warnThrottled("socks4-ipv6-fallback",
                           "SOCKS 4 proxy cannot name an IPv6 destination -> Connecting through SOCKS 5" +
                           "\n* Target: " + host + " * Port: " + port +
                           " * Proxy: " + _proxyHost + ':' + _proxyPort);
    }

    /**
     * <p>Connects to a SOCKS proxy and asks it to reach the URL's host and port.
     * <p>
     * Side effects: opens the TCP connection to <code>_proxyHost</code>:
     * <code>_proxyPort</code>, runs the SOCKS handshake over it, then stores the
     * socket in <code>_proxy</code> and its streams in <code>_proxyIn</code> and
     * <code>_proxyOut</code>. No HTTP is exchanged here - the caller writes its own
     * request over those streams once the proxy has built the circuit.
     *
     * @param isSocks5 true to use SOCKS 5, false for SOCKS 4
     * @param host what the proxy should connect to
     * @param port what the proxy should connect to
     * @throws IOException if the connection to the proxy fails, the proxy refuses
     *                     the circuit, or credentials are set while using SOCKS 4
     * @since 0.9.33
     */
    private void socksProxyConnect(boolean isSocks5, String host, int port) throws IOException {
        if (_fetchHeaderTimeout > 0) {
            _proxy = new Socket();
            _proxy.setSoTimeout(_fetchHeaderTimeout);
            _proxy.connect(new InetSocketAddress(_proxyHost, _proxyPort), _fetchHeaderTimeout);
        } else {
            _proxy = new Socket(_proxyHost, _proxyPort);
        }
        if (_authState != null) {
            if (!isSocks5) throw new IOException("Authorization unsupported on SOCKS 4");
            SOCKS5Client.connect(_proxy, host, port, _authState.getUsername(), _authState.getPassword());
        } else {
            if (isSocks5) SOCKS5Client.connect(_proxy, host, port);
            else SOCKS4Client.connect(_proxy, host, port);
        }
        _proxyIn = _proxy.getInputStream();
        _proxyOut = _proxy.getOutputStream();
    }
}
