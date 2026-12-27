package net.i2p.sam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import org.junit.Test;

import net.i2p.client.streaming.I2PSocket;

/**
 * <p>The marker that ends a SAM subsession's accept queue. A subsession's
 * acceptor and forwarder threads block in acceptSocket(), and close() must not
 * close the server socket because the primary session and the other subsessions
 * still own it, so it releases the waiters by offering one marker each.
 *
 * @since 0.9.72+
 */
public class SAMAcceptQueueTeardownTest {

    /** <p>A socket on a real port, or on any other port, is not the marker. */
    @Test
    public void testLiveSocketIsNotPoison() {
        assertFalse(SAMv3StreamSession.isPoison(socketWithPort(0)));
        assertFalse(SAMv3StreamSession.isPoison(socketWithPort(-2)));
        assertFalse(SAMv3StreamSession.isPoison(socketWithPort(8080)));
    }

    /** <p>A poll timeout hands back null, which means re-poll, not stop. */
    @Test
    public void testNullIsNotPoison() {
        assertFalse(SAMv3StreamSession.isPoison(null));
    }

    /** <p>The marker is recognized by its port, and every accessor is inert. */
    @Test
    public void testMarkerIsRecognizedAndInert() throws Exception {
        I2PSocket poison = new SAMv3StreamSession.PoisonSocket();
        assertTrue(SAMv3StreamSession.isPoison(poison));
        assertEquals(SAMv3StreamSession.PoisonSocket.POISON, poison.getPort());
        assertEquals(SAMv3StreamSession.PoisonSocket.POISON, poison.getLocalPort());
        assertTrue(poison.isClosed());
        assertEquals(-1, poison.getReadTimeout());
        assertNull(poison.getThisDestination());
        assertNull(poison.getPeerDestination());
        assertNull(poison.getInputStream());
        assertNull(poison.getOutputStream());
        assertNull(poison.getOptions());
        poison.setOptions(null);
        poison.setReadTimeout(1000);
        poison.reset();
        poison.close();
        assertEquals("POISON", poison.toString());
    }

    /**
     * <p>One marker per waiter, plus one for a thread that is about to enter the
     * poll, so a close never leaves a thread blocked for the full poll timeout.
     */
    @Test
    public void testOneMarkerPerWaiter() {
        assertEquals(1, SAMv3StreamSession.poisonCount(0));
        assertEquals(2, SAMv3StreamSession.poisonCount(1));
        assertEquals(5, SAMv3StreamSession.poisonCount(4));
    }

    /**
     * <p>An I2PSocket reporting only the port, which is all the marker check reads.
     *
     * @param port the value {@code getPort()} returns
     * @return a socket that answers getPort() with port and nothing else
     */
    private static I2PSocket socketWithPort(final int port) {
        InvocationHandler handler = (proxy, method, args) -> {
            if ("getPort".equals(method.getName()))
                return port;
            return null;
        };
        return (I2PSocket) Proxy.newProxyInstance(SAMAcceptQueueTeardownTest.class.getClassLoader(),
                                                  new Class<?>[] {I2PSocket.class}, handler);
    }
}
