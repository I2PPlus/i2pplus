package org.cybergarage.http;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/**
 * <p>How long a UPnP device gets to answer, and what is reported when it does not.
 *
 * <p>A control call is made to a device on the LAN that the router does not control: it
 * can accept the connection and then dribble bytes, or send a reply that stops in the
 * middle. A per-read socket timeout bounds neither, because each read succeeds, so the
 * call is held open for as long as the device keeps sending - long enough to stall the
 * console page that made it. A reply that does not parse has to be reported as a failure
 * too: the response object starts out as a 200 with no content, so a caller that is not
 * told otherwise acts on an answer that never arrived. And a connection the peer is not
 * answering on must not be kept: keep-alive is only worth a socket to a device that
 * answers.
 *
 * @since 0.9.72+
 */
public class HTTPRequestPostTest {

    /** <p>A reply that announces more body than it sends. */
    private static final String TRUNCATED_REPLY =
            "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nshort";

    /** <p>Runs the post cases; it holds no state. */
    public HTTPRequestPostTest() {}

    /** <p>A request for the fake device to answer.</p> */
    private static HTTPRequest request() {
        HTTPRequest req = new HTTPRequest();
        req.setURI("/control");
        return req;
    }

    /** <p>The end of a string with line endings spelled out, for a failure message.</p> */
    private static String tail(String text) {
        int from = Math.max(0, text.length() - 12);
        return text.substring(from).replace("\r", "\\r").replace("\n", "\\n");
    }

    /** <p>A fake device: accepts one connection, reads the request, then answers.</p> */
    private static final class Device implements AutoCloseable {

        private final ServerSocket listener;

        /** <p>Bytes of the request, once the device has read all of it. */
        private volatile byte[] received;

        /** <p>True once the client has closed the connection on its side. */
        private volatile boolean clientClosed;

        private Device() throws IOException {
            listener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        }

        private int port() {
            return listener.getLocalPort();
        }

        private String host() {
            return listener.getInetAddress().getHostAddress();
        }

        /** <p>Waits for the device to finish reading the request.</p> */
        private byte[] awaitRequest() {
            for (int n = 0; n < 50 && received == null; n++) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return received;
        }

        /** <p>Waits for the device to see the client close the connection.</p> */
        private boolean awaitClosed() {
            for (int n = 0; n < 60 && !clientClosed; n++) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return clientClosed;
        }

        /**
         * <p>Answers connections with the given bytes, a few at a time, and keeps serving
         * further requests on the same connection the way a keep-alive device does.
         *
         * @param reply the bytes to send, or null to answer nothing at all
         * @param chunkBytes how many bytes to hand over per write
         * @param gapMillis how long to pause between writes, 0 for none
         */
        private void serve(String reply, int chunkBytes, long gapMillis) {
            Thread thread = new Thread(
                    () -> {
                        try (Socket sock = listener.accept()) {
                            while (true) {
                                sock.setSoTimeout(400);
                                received = readRequest(sock.getInputStream());
                                if (reply != null) {
                                    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                                    for (int off = 0; off < bytes.length; off += chunkBytes) {
                                        int n = Math.min(chunkBytes, bytes.length - off);
                                        sock.getOutputStream().write(bytes, off, n);
                                        sock.getOutputStream().flush();
                                        if (gapMillis > 0) {
                                            Thread.sleep(gapMillis);
                                        }
                                    }
                                }
                                if (clientHangsUp(sock)) {
                                    clientClosed = true;
                                    break;
                                }
                            }
                        } catch (Exception e) {
                            // the client hung up first, which several tests are checking
                        }
                    },
                    "fake-device");
            thread.setDaemon(true);
            thread.start();
        }

        /**
         * <p>Reads until the client stops sending, which is where a request ends and its
         * answer begins.
         */
        private static byte[] readRequest(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[2048];
            try {
                while (true) {
                    int n = in.read(chunk);
                    if (n < 0) {
                        break;
                    }
                    buf.write(chunk, 0, n);
                }
            } catch (InterruptedIOException e) {
                // the read timeout: the request is over, the client is waiting for a reply
            }
            return buf.toByteArray();
        }

        /** <p>Whether the client closed the connection rather than keeping it open.</p> */
        private static boolean clientHangsUp(Socket sock) {
            try {
                sock.setSoTimeout(2000);
                return sock.getInputStream().read() == -1;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public void close() {
            try {
                listener.close();
            } catch (IOException e) {
                // already closed
            }
        }
    }

    /**
     * <p>A device that accepts the connection and then says nothing is cut off by the
     * wall-clock deadline instead of holding the call open for the whole read timeout.
     *
     * @throws IOException if the fake device could not be bound
     */
    @Test
    public void aDeviceThatTricklesIsCutOffByTheDeadline() throws IOException {
        try (Device device = new Device()) {
            // 30 bytes at 300ms apart is nine seconds of trickle, every read of which
            // succeeds, so no per-read timeout can end this
            StringBuilder drip = new StringBuilder("HTTP/1.1 200 OK\r\n\r\n");
            while (drip.length() < 30) {
                drip.append('x');
            }
            device.serve(drip.toString(), 1, 300);
            HTTPRequest req = request();
            req.setResponseTimeout(1000);
            long start = System.currentTimeMillis();
            HTTPResponse res = req.post(device.host(), device.port(), false);
            long elapsed = System.currentTimeMillis() - start;
            assertTrue("took " + elapsed + "ms", elapsed < 4000);
            assertEquals(HTTPStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
        }
    }

    /**
     * <p>A reply that stops before the body it announced is a failure, not an empty
     * success: the response object starts as a 200, and a caller that is not told the
     * reply did not parse acts on an answer that never arrived.
     *
     * @throws IOException if the fake device could not be bound
     */
    @Test
    public void aReplyThatDoesNotParseIsNotAnEmptySuccess() throws IOException {
        try (Device device = new Device()) {
            device.serve(TRUNCATED_REPLY, 4096, 0);
            HTTPResponse res = request().post(device.host(), device.port(), false);
            assertEquals(HTTPStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
        }
    }

    /**
     * <p>A keep-alive connection is dropped when the reply on it fails to parse, so the
     * router does not hold a socket open for a device that is not answering properly.
     *
     * @throws IOException if the fake device could not be bound
     */
    @Test
    public void aFailedReplyClosesAKeepAliveConnection() throws IOException {
        try (Device device = new Device()) {
            device.serve(TRUNCATED_REPLY, 4096, 0);
            HTTPResponse res = request().post(device.host(), device.port(), true);
            assertEquals(HTTPStatus.INTERNAL_SERVER_ERROR, res.getStatusCode());
            assertTrue("the device saw the connection left open", device.awaitClosed());
        }
    }

    /**
     * <p>A chunked request ends its last chunk. A bare "0" line without the closing line
     * ending leaves the device waiting for the end of the message it was told had
     * arrived.
     *
     * @throws IOException if the fake device could not be bound
     */
    @Test
    public void aChunkedRequestEndsItsLastChunk() throws IOException {
        try (Device device = new Device()) {
            device.serve("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n", 4096, 0);
            HTTPRequest req = request();
            req.setHeader(HTTP.TRANSFER_ENCODING, "chunked");
            req.setContent("<Action/>", false);
            HTTPResponse res = req.post(device.host(), device.port(), false);
            assertEquals(200, res.getStatusCode());
            byte[] sent = device.awaitRequest();
            assertNotNull(sent);
            String text = new String(sent, StandardCharsets.UTF_8);
            assertTrue("request ended with " + tail(text),
                       text.endsWith("0" + HTTP.CRLF + HTTP.CRLF));
        }
    }

    /**
     * <p>A working device keeps its connection when keep-alive is asked for, so the
     * second call reuses it instead of reconnecting.
     *
     * @throws IOException if the fake device could not be bound
     */
    @Test
    public void aWorkingDeviceKeepsTheConnection() throws IOException {
        try (Device device = new Device()) {
            device.serve("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n", 4096, 0);
            HTTPRequest req = request();
            HTTPResponse first = req.post(device.host(), device.port(), true);
            assertEquals(200, first.getStatusCode());
            HTTPResponse second = req.post(device.host(), device.port(), true);
            assertEquals(200, second.getStatusCode());
        }
    }

    /** <p>A response budget of zero or less is a bug in the caller, not "no timeout".</p> */
    @Test
    public void aNonPositiveResponseBudgetIsRefused() {
        try {
            request().setResponseTimeout(0);
            fail("expected a zero budget to be refused");
        } catch (IllegalArgumentException e) {
            // expected
        }
    }
}
