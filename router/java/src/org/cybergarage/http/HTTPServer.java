/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.http;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import org.cybergarage.util.Debug;
import org.cybergarage.util.ListenerList;

/**
 * <p>HTTP server implementation for the CyberLink HTTP framework.
 *
 * <p>This class provides a multithreaded HTTP server that can:
 *
 * <ul>
 *   <li>Accept incoming HTTP connections
 *   <li>Dispatch requests to registered listeners
 *   <li>Handle multiple concurrent connections
 *   <li>Support both IPv4 and IPv6 addresses
 * </ul>
 *
 * <p>The server must be initialized using {@link HTTPServer#open(InetAddress, int)} or {@link
 * HTTPServer#open(String, int)} before starting. Optionally, {@link HTTPRequestListener} instances
 * can be registered to handle incoming requests.
 *
 * @version 1.8
 * @since 1.0
 */
public class HTTPServer implements Runnable {

    /** <p>Constants */
    public static final String NAME = "CyberHTTP";

    /**
     * <p>Version of this HTTP server implementation.
     */
    public static final String VERSION = "1.0";
    /**
     * <p>Port the server listens on when none is given.
     */
    public static final int DEFAULT_PORT = 80;

    /**
     * <p>Default timeout connection for HTTP communication
     *
     * @since 1.8
     */
    public static final int DEFAULT_TIMEOUT = 10 * 1000; // I2P fix

    /**
     * <p>Builds the Server response header value from OS and library names.
     * @return the Server response header value, built as the OS name and version
     *         followed by the CyberHTTP name and version
     */
    public static String getName() {
        String osName = System.getProperty("os.name");
        String osVer = System.getProperty("os.version");
        return osName + "/" + osVer + " " + NAME + "/" + VERSION;
    }

    /**
     * <p>Creates a new HTTP server instance. The server must be opened before it can accept
     * connections.
     */
    public HTTPServer() {
        serverSock = null;
    }

    /** <p>ServerSocket */
    private ServerSocket serverSock = null;

    /** <p>Address the server listens on. */
    private InetAddress bindAddr = null;
    /** <p>Port the server listens on. */
    private int bindPort = 0;

    /**
     * <p>Store the current TCP timeout value The variable should be accessed by getter and setter
     * methods
     */
    protected int timeout = DEFAULT_TIMEOUT;

    /**
     * <p>Gets the server socket.
     *
     * @return the ServerSocket instance
     */
    public ServerSocket getServerSock() {
        return serverSock;
    }

    /**
     * <p>Gets the bind address as a string.
     *
     * @return the bind address string, or empty string if not bound
     */
    public String getBindAddress() {
        if (bindAddr == null) {
            return "";
        }
        return bindAddr.toString();
    }

    /**
     * <p>Gets the bind port.
     *
     * @return bind port number
     */
    public int getBindPort() {
        return bindPort;
    }

    /** <p>open/close */

    /**
     * <p>Gets the current socket timeout value.
     *
     * @return timeout in milliseconds
     * @since 1.8
     */
    public synchronized int getTimeout() {
        return timeout;
    }

    /**
     * <p>Sets the socket timeout value.
     *
     * @param timeout timeout in milliseconds
     * @since 1.8
     */
    public synchronized void setTimeout(int timeout) {
        this.timeout = timeout;
    }

    /**
     * <p>Opens the server on specified address and port.
     *
     * @param addr bind address for the server
     * @param port port number to bind to
     * @return true if server was opened successfully, false otherwise
     */
    public boolean open(InetAddress addr, int port) {
        if (serverSock != null) {
            return true;
        }
        try {
            bindAddr = addr;
            bindPort = port;
            serverSock = new ServerSocket(bindPort, 0, bindAddr);
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /**
     * <p>Opens the server on specified port with default bind address.
     *
     * @param addr bind address as hostname or IP address string
     * @param port port number to bind to
     * @return true if server was opened successfully, false otherwise
     */
    public boolean open(String addr, int port) {
        try {
            bindAddr = InetAddress.getByName(addr);
            bindPort = port;
            serverSock = new ServerSocket(bindPort, 0, bindAddr);
        } catch (IOException e) {
            Debug.warning("HTTP server open failed " + addr + " " + port, e);
            return false;
        }
        return true;
    }

    /**
     * <p>Closes the server socket and cleans up resources.
     *
     * @return true if server was closed successfully, false otherwise
     */
    public boolean close() {
        if (serverSock == null) {
            return true;
        }
        try {
            serverSock.close();
            serverSock = null;
            bindAddr = null;
            bindPort = 0;
        } catch (Exception e) {
            Debug.warning(e);
            return false;
        }
        return true;
    }

    /**
     * <p>Accepts an incoming connection from the server socket.
     *
     * @return accepted socket with timeout set, or null if no server socket
     */
    public Socket accept() {
        if (serverSock == null) {
            return null;
        }
        try {
            Socket sock = serverSock.accept();
            sock.setSoTimeout(getTimeout());
            return sock;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * <p>Checks if the server socket is opened.
     *
     * @return true if the server socket is not null
     */
    public boolean isOpened() {
        return (serverSock != null) ? true : false;
    }

    /* httpRequest */

    /** <p>Listeners notified of each request. */
    private ListenerList httpRequestListenerList = new ListenerList();

    /**
     * <p>Adds a request listener to receive HTTP request notifications.
     *
     * @param listener the request listener to add
     */
    public void addRequestListener(HTTPRequestListener listener) {
        httpRequestListenerList.add(listener);
    }

    /**
     * <p>Removes a request listener.
     *
     * @param listener the request listener to remove
     */
    public void removeRequestListener(HTTPRequestListener listener) {
        httpRequestListenerList.remove(listener);
    }

    /**
     * <p>Notifies all registered request listeners of an HTTP request.
     *
     * @param httpReq the HTTP request to notify listeners about
     */
    public void performRequestListener(HTTPRequest httpReq) {
        int listenerSize = httpRequestListenerList.size();
        for (int n = 0; n < listenerSize; n++) {
            HTTPRequestListener listener = (HTTPRequestListener) httpRequestListenerList.get(n);
            listener.httpRequestRecieved(httpReq);
        }
    }

    /** <p>run */
    private Thread httpServerThread = null;

    /**
     * <p>Serves queued requests while this thread owns the server.
     */
    public void run() {
        if (isOpened() == false) {
            return;
        }

        Thread thisThread = Thread.currentThread();

        while (httpServerThread == thisThread) {
            Thread.yield();
            Socket sock;
            try {
                Debug.message("accept ...");
                sock = accept();
                if (sock != null) {
                    Debug.message("sock = " + sock.getRemoteSocketAddress());
                }
            } catch (Exception e) {
                Debug.warning(e);
                break;
            }
            HTTPServerThread httpServThread = new HTTPServerThread(this, sock);
            httpServThread.start();
            Debug.message("httpServThread ...");
        }
    }

    /**
     * <p>Starts the HTTP server thread.
     *
     * @return true if started successfully
     */
    public boolean start() {
        StringBuffer name = new StringBuffer("Cyber.HTTPServer/");
        // I2P hide address from thread dumps
        httpServerThread = new Thread(this, name.toString());
        httpServerThread.setDaemon(true);
        httpServerThread.start();
        return true;
    }

    /**
     * <p>Stops the HTTP server thread.
     *
     * @return true if stopped successfully
     */
    public boolean stop() {
        httpServerThread = null;
        return true;
    }

    /** <p>I2P */
    /**
     * <p>Returns the bind address as string representation.
     *
     * @return bind address string
     */
    @Override
    public String toString() {
        return getBindAddress();
    }
}
