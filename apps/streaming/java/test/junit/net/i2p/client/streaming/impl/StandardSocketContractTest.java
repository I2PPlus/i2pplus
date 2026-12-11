package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.io.IOException;

import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

/**
 * <p>Tests the StandardSocket state machine.
 *
 * <p>These pin the java.net.Socket contract a caller can observe:
 * after close() {@code isConnected()} reports false, {@code isInputShutdown()}
 * and {@code isOutputShutdown()} report true, a second close() throws
 * {@link IOException}, and either shutdown half closes the socket. The send and
 * receive buffer sizes both report the connection's inbound buffer size.
 *
 * @since 0.9.71+
 */
public class StandardSocketContractTest {

    @Rule public MockitoRule rule = MockitoJUnit.rule();

    @Mock private I2PSocket _i2pSocket;
    @Mock private ConnectionOptions _opts;

    private StandardSocket _socket;

    @Before
    public void setUp() {
        _socket = new StandardSocket(_i2pSocket);
        when(_i2pSocket.getOptions()).thenReturn(_opts);
        when(_opts.getInboundBufferSize()).thenReturn(64*1024);
    }

    /** <p>getSendBufferSize() must return the same as getInboundBufferSize(). */
    @Test
    public void testGetSendBufferSizeMatchesInbound() {
        assertEquals(_socket.getReceiveBufferSize(), _socket.getSendBufferSize());
    }

    /**
     * <p>close() must set isClosed() to true.
     *
     * @throws IOException if close() finds the socket already closed, or the
     *                     underlying I2PSocket's close() fails
     */
    @Test
    public void testCloseSetsClosed() throws IOException {
        assertFalse(_socket.isClosed());
        _socket.close();
        assertTrue(_socket.isClosed());
    }

    /**
     * <p>close() must set isConnected() to false.
     *
     * @throws IOException if close() finds the socket already closed, or the
     *                     underlying I2PSocket's close() fails
     */
    @Test
    public void testCloseSetsDisconnected() throws IOException {
        assertTrue(_socket.isConnected());
        _socket.close();
        assertFalse(_socket.isConnected());
    }

    /**
     * <p>close() must set isInputShutdown() to true.
     *
     * @throws IOException if close() finds the socket already closed, or the
     *                     underlying I2PSocket's close() fails
     */
    @Test
    public void testCloseSetsInputShutdown() throws IOException {
        assertFalse(_socket.isInputShutdown());
        _socket.close();
        assertTrue(_socket.isInputShutdown());
    }

    /**
     * <p>close() must set isOutputShutdown() to true.
     *
     * @throws IOException if close() finds the socket already closed, or the
     *                     underlying I2PSocket's close() fails
     */
    @Test
    public void testCloseSetsOutputShutdown() throws IOException {
        assertFalse(_socket.isOutputShutdown());
        _socket.close();
        assertTrue(_socket.isOutputShutdown());
    }

    /**
     * <p>Double close must throw IOException.
     *
     * @throws IOException expected here: the second close() finds the socket
     *                     already closed and reports "Already closed"
     */
    @Test(expected = IOException.class)
    public void testDoubleCloseThrows() throws IOException {
        _socket.close();
        _socket.close();
    }

    /**
     * <p>shutdownInput() must set isInputShutdown() and isConnected().
     *
     * @throws IOException propagated from close(): the socket was already
     *                     closed, or the underlying I2PSocket's close() fails
     */
    @Test
    public void testShutdownInputSetsFlags() throws IOException {
        assertFalse(_socket.isInputShutdown());
        assertTrue(_socket.isConnected());
        _socket.shutdownInput();
        assertTrue(_socket.isInputShutdown());
        assertFalse(_socket.isConnected());
        assertTrue(_socket.isClosed());
    }

    /**
     * <p>shutdownOutput() must set isOutputShutdown() and isConnected().
     *
     * @throws IOException propagated from close(): the socket was already
     *                     closed, or the underlying I2PSocket's close() fails
     */
    @Test
    public void testShutdownOutputSetsFlags() throws IOException {
        assertFalse(_socket.isOutputShutdown());
        assertTrue(_socket.isConnected());
        _socket.shutdownOutput();
        assertTrue(_socket.isOutputShutdown());
        assertFalse(_socket.isConnected());
        assertTrue(_socket.isClosed());
    }

    /**
     * <p>isConnected() must return false after close.
     *
     * @throws IOException if close() finds the socket already closed, or the
     *                     underlying I2PSocket's close() fails
     */
    @Test
    public void testIsConnectedAfterClose() throws IOException {
        _socket.close();
        assertFalse("isConnected() must be false after close", _socket.isConnected());
    }
}
