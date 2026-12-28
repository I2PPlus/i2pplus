/*
 * CyberHTTP for Java
 * Copyright (C) Satoshi Konno 2002-2003
 */

package org.cybergarage.http;

import java.net.Socket;

/**
 * <p>A thread that handles HTTP requests for an HTTPServer. Each thread manages a single client
 * connection, reading requests and delegating them to the server's request listeners.
 */
public class HTTPServerThread extends Thread {
    /** <p>The server handling the request. */
    private HTTPServer httpServer;
    /** <p>The client connection being served. */
    private Socket sock;
    /** <p>Whether the connection holds one of the server's connection permits. */
    private boolean admitted;

    /**
     * <p>Creates a new HTTPServerThread to handle a client connection.
     *
     * @param httpServer the HTTPServer that will handle the requests
     * @param sock the client socket
     */
    public HTTPServerThread(HTTPServer httpServer, Socket sock) {
        super("CyberHTTP");
        this.httpServer = httpServer;
        this.sock = sock;
    }

    /**
     * <p>Creates a thread for a connection the server admitted within its connection cap.
     *
     * @param httpServer the HTTPServer that will handle the requests
     * @param sock the client socket
     * @param admitted true when the connection holds one of the server's permits, which
     *                 this thread has to hand back when the connection ends
     */
    HTTPServerThread(HTTPServer httpServer, Socket sock, boolean admitted) {
        this(httpServer, sock);
        this.admitted = admitted;
    }

    /**
     * <p>Runs the thread to handle HTTP requests from the client. Reads requests continuously until
     * the connection is closed or keep-alive is not requested.
     */
    public void run() {
        HTTPSocket httpSock = new HTTPSocket(sock);
        try {
            if (httpSock.open() == false) return;
            HTTPRequest httpReq = new HTTPRequest();
            httpReq.setSocket(httpSock);
            while (httpReq.read() == true) {
                httpServer.performRequestListener(httpReq);
                if (httpReq.isKeepAlive() == false) break;
            }
        } finally {
            httpSock.close();
            if (admitted) {
                httpServer.connectionClosed(sock);
            }
        }
    }
}
