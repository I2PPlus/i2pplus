package org.cybergarage.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * <p>What it means for this server to be stopped, and how many connections it may be
 * holding while it runs.
 *
 * <p>The router reconfigures this server whenever its interfaces change, so a stopped
 * server has to stop: the listening socket closed, the accept loop ended, and the
 * connections already accepted closed with it. A connection thread only ends when its
 * socket does, so a close that takes down just the listening socket leaves the old
 * interface answering requests after the router has decided it should not. The
 * connection cap is the other half: every connection is a thread, and a peer on the
 * LAN can open them faster than the router needs to answer.
 *
 * @since 0.9.72+
 */
public class HTTPServerConnectionTest {

    /** <p>How long a test waits for the server to act before calling it a failure, in ms. */
    private static final int WAIT_MS = 4000;

    /** <p>Runs the server cases; it holds no state. */
    public HTTPServerConnectionTest() {}

    /**
     * <p>Opens a server on a loopback port the OS picks.
     *
     * @return the open server, bound and ready to start
     * @throws IOException if no loopback port could be bound
     */
    private static HTTPServer openServer() throws IOException {
        HTTPServer server = new HTTPServer();
        if (!server.open(InetAddress.getLoopbackAddress(), 0)) {
            fail("could not bind a loopback server socket");
        }
        return server;
    }

    /** <p>The port a server is actually listening on.</p> */
    private static int portOf(HTTPServer server) {
        return server.getServerSock().getLocalPort();
    }

    /**
     * <p>Connects to a server and asks the socket to give up rather than block a test
     * forever.
     *
     * @param server the server to reach
     * @return the connected client socket
     * @throws IOException if the connection could not be made
     */
    private static Socket connect(HTTPServer server) throws IOException {
        Socket sock = new Socket(InetAddress.getLoopbackAddress(), portOf(server));
        sock.setSoTimeout(WAIT_MS);
        return sock;
    }

    /**
     * <p>Reads one byte, reporting whether the server closed the connection.
     *
     * @param sock the client socket to read from
     * @return true if the server ended the connection
     * @throws IOException if the read failed for another reason
     */
    private static boolean closedByServer(Socket sock) throws IOException {
        try {
            assertEquals(-1, sock.getInputStream().read());
            return true;
        } catch (SocketTimeoutException e) {
            return false;
        }
    }

    /**
     * <p>A server with nothing listening on it does not report itself started, so the
     * caller can tell that the accept loop is not running.
     */
    @Test
    public void aServerThatIsNotOpenDoesNotStart() {
        assertFalse(new HTTPServer().start());
    }

    /**
     * <p>Stopping the server closes the listening socket, so a connection arriving
     * afterwards is refused rather than accepted by a socket nobody is serving any
     * more.
     *
     * @throws IOException if the server socket could not be bound or a read failed
     */
    @Test
    public void stoppingClosesTheListeningSocket() throws IOException {
        HTTPServer server = openServer();
        server.start();
        int port = portOf(server);
        assertTrue(server.stop());
        try {
            Socket sock = new Socket(InetAddress.getLoopbackAddress(), port);
            sock.close();
            fail("a stopped server accepted a connection");
        } catch (ConnectException e) {
            // expected
        }
    }

    /**
     * <p>Closing the server closes the connections it already accepted. It used to close
     * only the listening socket, and the thread serving a connection ends when that
     * connection does, so an interface the router had stopped serving kept answering
     * until the peer chose to hang up.
     *
     * @throws IOException if the server socket could not be bound or a read failed
     */
    @Test
    public void closingClosesAnAcceptedConnection() throws IOException {
        HTTPServer server = openServer();
        server.start();
        Socket client = connect(server);
        try {
            // the accept loop hands the connection on within a few yields
            Thread.sleep(200);
            server.close();
            assertTrue(closedByServer(client));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting for the accept loop");
        } finally {
            client.close();
            server.stop();
        }
    }

    /**
     * <p>Connections past the cap are refused at once instead of being given another
     * thread: the cap is what stops a LAN peer from buying threads faster than the
     * router can answer them.
     *
     * @throws IOException if the server socket could not be bound or a read failed
     */
    @Test
    public void connectionsPastTheCapAreRefused() throws IOException {
        HTTPServer server = openServer();
        server.start();
        List<Socket> clients = new ArrayList<>(HTTPServer.MAX_CONNECTIONS + 1);
        try {
            for (int i = 0; i < HTTPServer.MAX_CONNECTIONS; i++) {
                clients.add(connect(server));
            }
            Socket extra = connect(server);
            clients.add(extra);
            assertTrue(closedByServer(extra));
        } finally {
            for (Socket sock : clients) {
                try {
                    sock.close();
                } catch (IOException e) {
                    // already closed by the server
                }
            }
            server.stop();
        }
    }

    /**
     * <p>A connection the server refused is closed by the server, not left half open: a
     * peer that gets no answer at all still needs to learn that it got no answer.
     *
     * @throws IOException if the server socket could not be bound or a read failed
     */
    @Test
    public void aRefusedConnectionIsClosedNotLeftOpen() throws IOException {
        HTTPServer server = openServer();
        server.start();
        List<Socket> clients = new ArrayList<>(HTTPServer.MAX_CONNECTIONS + 2);
        try {
            for (int i = 0; i < HTTPServer.MAX_CONNECTIONS + 2; i++) {
                clients.add(connect(server));
            }
            // every connection over the cap is closed, so reading any of the last two
            // reports the close instead of waiting for a response that will not come
            for (int i = HTTPServer.MAX_CONNECTIONS; i < clients.size(); i++) {
                assertTrue(closedByServer(clients.get(i)));
            }
        } finally {
            for (Socket sock : clients) {
                try {
                    sock.close();
                } catch (IOException e) {
                    // already closed by the server
                }
            }
            server.stop();
        }
    }

    /**
     * <p>An interface this router cannot bind is that interface's problem: the servers
     * already listening on the other interfaces stay up. It used to be fatal to the
     * whole list, which took down a working server on one interface because a second
     * address could not be bound.
     *
     * @throws UnknownHostException if the non-local example address could not be parsed
     */
    @Test
    public void oneUnbindableAddressDoesNotTakeDownTheOthers() throws UnknownHostException {
        // 240.0.0.0/4 is not a local address on any host, so binding it always fails
        InetAddress[] binds = {InetAddress.getLoopbackAddress(),
                               InetAddress.getByName("240.0.0.1")};
        HTTPServerList list = new HTTPServerList(binds, 0);
        int opened = list.open();
        try {
            assertEquals(1, opened);
            assertEquals(1, list.size());
        } finally {
            list.close();
        }
    }
}
