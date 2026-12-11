package net.i2p.i2ptunnel.socks;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.Properties;

import net.i2p.I2PAppContext;
import net.i2p.socks.SOCKSException;
import net.i2p.socks.SOCKS5Constants.AddressType;
import net.i2p.socks.SOCKS5Constants.Command;
import net.i2p.socks.SOCKS5Constants.Reply;

/**
 * <p>Tests the SOCKS5 request validation helpers checkCommand() and
 * parseAddressType().
 *
 * @since 0.9.70+
 */
public class SOCKS5ServerTest {

    /**
     * <p>Test instance; each test drives one SOCKS5 request through the server's
     * command check or address parser and reads back the fields it filled in and
     * the reply bytes it wrote.
     */
    public SOCKS5ServerTest() {
    }

    /** <p>The reply written when a command the server will not serve is rejected. */
    private static final byte[] REJECT_REPLY = {
        0x05, 0x07, 0x00, 0x03, 0x07,
        '0', '.', '0', '.', '0', '.', '0',
        0x00, 0x00
    };
    /** <p>The reply written when the address type byte is not one we parse. */
    private static final byte[] BAD_ADDRTYPE_REPLY = {
        0x05, 0x08, 0x00, 0x03, 0x07,
        '0', '.', '0', '.', '0', '.', '0',
        0x00, 0x00
    };

    /** <p>A server with no username configured and no IP-to-domain mappings. */
    private static SOCKS5Server newServer() {
        return new SOCKS5Server(I2PAppContext.getGlobalContext(), new Socket(), new Properties());
    }

    /**
     * <p>Calls one of the server's private parsers reflectively, unwrapping what it
     * threw so the test can assert on the protocol exception itself.
     *
     * @param server the server to drive
     * @param name the method to call
     * @param types the method's parameter types
     * @param args the arguments to pass
     * @return whatever the method returned
     * @throws Throwable the exception the parser threw, unwrapped
     */
    private static Object invoke(SOCKS5Server server, String name, Class<?>[] types, Object... args) throws Throwable {
        Method m = SOCKS5Server.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(server, args);
        } catch (InvocationTargetException ite) {
            throw ite.getCause();
        }
    }

    /**
     * <p>CONNECT is served, and accepting a command writes nothing to the client.
     *
     * @throws Throwable on reflection failure
     */
    @Test
    public void testCheckCommandConnect() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Object rv = invoke(server, "checkCommand",
                           new Class<?>[] {int.class, DataOutputStream.class},
                           Command.CONNECT, new DataOutputStream(baos));
        assertEquals(Command.CONNECT, rv);
        assertEquals(0, baos.size());
    }

    /**
     * <p>TOR_RESOLVE is served as well - torsocks sends it before the CONNECT that
     * carries the same host.
     *
     * @throws Throwable on reflection failure
     */
    @Test
    public void testCheckCommandTorResolve() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Object rv = invoke(server, "checkCommand",
                           new Class<?>[] {int.class, DataOutputStream.class},
                           Command.TOR_RESOLVE, new DataOutputStream(baos));
        assertEquals(Command.TOR_RESOLVE, rv);
        assertEquals(0, baos.size());
    }

    /**
     * <p>BIND is not served, and refusing it writes the reply the client is told
     * with - the parser leaves nothing half-read behind the refusal.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testCheckCommandBindRejected() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            invoke(server, "checkCommand",
                   new Class<?>[] {int.class, DataOutputStream.class},
                   Command.BIND, new DataOutputStream(baos));
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertTrue(se.getMessage().contains("BIND"));
            assertArrayEquals(REJECT_REPLY, baos.toByteArray());
        }
    }

    /**
     * <p>A command byte outside the set the protocol defines is refused with the
     * same reply, so a client that sends a malformed request is not left waiting.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testCheckCommandUnknownRejected() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            invoke(server, "checkCommand",
                   new Class<?>[] {int.class, DataOutputStream.class},
                   0x42, new DataOutputStream(baos));
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertArrayEquals(REJECT_REPLY, baos.toByteArray());
        }
    }

    /**
     * <p>An IPV4 request is read as four bytes and kept as the dotted-quad text the
     * rest of the code matches mappings against.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testParseIpv4() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(new byte[] {0x01, 10, 0, 0, 1})),
               Command.CONNECT, new DataOutputStream(baos));
        assertEquals("10.0.0.1", server.connHostName);
        assertEquals(AddressType.IPV4, server.addressType);
        assertEquals(0, baos.size());
    }

    /**
     * <p>A DOMAINNAME request keeps the host text the client sent, byte for byte.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testParseDomainName() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] req = {0x03, 4, 't', 'e', 's', 't'};
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(req)),
               Command.CONNECT, new DataOutputStream(baos));
        assertEquals("test", server.connHostName);
        assertEquals(AddressType.DOMAINNAME, server.addressType);
        assertEquals(0, baos.size());
    }

    /**
     * <p>A DOMAINNAME of zero length is not a host, and the request is refused
     * rather than left to connect to an empty name.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testParseDomainNameZeroLength() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            invoke(server, "parseAddressType",
                   new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
                   new DataInputStream(new ByteArrayInputStream(new byte[] {0x03, 0})),
                   Command.CONNECT, new DataOutputStream(baos));
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertTrue(se.getMessage().contains("DOMAINNAME"));
        }
    }

    /**
     * <p>An IPV6 request consumes all 16 address bytes and renders them, so the port
     * that follows is read from the port and not from the address.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testParseIpv6() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] req = {0x04, 0x20, 0x01, 0x0d, (byte) 0xb8,
                      0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(req)),
               Command.CONNECT, new DataOutputStream(baos));
        assertTrue(server.connHostName.startsWith("2001:db8"));
        assertEquals(AddressType.IPV6, server.addressType);
    }

    /**
     * <p>An address type the protocol does not define is refused with the
     * address-type reply, and the request bytes are not guessed at.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testParseUnknownAddressType() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            invoke(server, "parseAddressType",
                   new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
                   new DataInputStream(new ByteArrayInputStream(new byte[] {0x09})),
                   Command.CONNECT, new DataOutputStream(baos));
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertArrayEquals(BAD_ADDRTYPE_REPLY, baos.toByteArray());
        }
    }

    /**
     * <p>A DOMAINNAME is text from the client, so it may carry a CR or an LF that
     * would forge a log line, and its length is bounded only by the 255-byte
     * field that carries it. The logged copy is capped and stripped; the value
     * used to connect is the one the client sent, so a long but legal host name
     * still reaches the naming service whole.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testHostileDomainNameIsSafeToLog() throws Throwable {
        StringBuilder host = new StringBuilder("a\r\nFORGED: 1 ");
        while (host.length() < 120) {
            host.append('x');
        }
        byte[] raw = host.toString().getBytes("ISO-8859-1");
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] req = new byte[raw.length + 2];
        req[0] = 0x03;
        req[1] = (byte) raw.length;
        System.arraycopy(raw, 0, req, 2, raw.length);
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(req)),
               Command.CONNECT, new DataOutputStream(baos));
        // the connect target is untouched
        assertEquals(host.toString(), server.connHostName);
        // and the logged form cannot forge a line or run long
        String logged = SOCKSServer.logSafe(server.connHostName);
        assertEquals(64, logged.length());
        assertFalse(logged, logged.contains("\n"));
        assertFalse(logged, logged.contains("\r"));
        assertEquals("a  FORGED: 1 ", logged.substring(0, 13));
    }

    /**
     * <p>A TOR_RESOLVE caches the host under a fake 255.x.x.x address built from it,
     * answers the client with that address, and a later CONNECT naming the fake
     * address gets the original host back.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testTorResolveCachesHostname() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        byte[] req = {0x03, 8, 't', 'e', 's', 't', '.', 'i', '2', 'p'};
        try {
            invoke(server, "parseAddressType",
                   new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
                   new DataInputStream(new ByteArrayInputStream(req)),
                   Command.TOR_RESOLVE, out);
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertEquals("ignore", se.getMessage());
        }
        byte[] reply = baos.toByteArray();
        assertEquals(10, reply.length);
        assertEquals(0x05, reply[0]);
        assertEquals(Reply.SUCCEEDED, reply[1]);
        assertEquals(AddressType.IPV4, reply[3]);
        assertEquals((byte) 0xff, reply[4]);
        String fakeIp = (reply[4] & 0xff) + "." + (reply[5] & 0xff) + "." +
                        (reply[6] & 0xff) + "." + (reply[7] & 0xff);

        ByteArrayOutputStream baos2 = new ByteArrayOutputStream();
        byte[] ascii = fakeIp.getBytes("US-ASCII");
        byte[] req2 = new byte[2 + ascii.length];
        req2[0] = 0x03;
        req2[1] = (byte) ascii.length;
        System.arraycopy(ascii, 0, req2, 2, ascii.length);
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(req2)),
               Command.CONNECT, new DataOutputStream(baos2));
        assertEquals("test.i2p", server.connHostName);
        assertEquals(0, baos2.size());
    }

    /**
     * <p>A CONNECT to a 255.x.x.x address no RESOLVE has cached is refused - the fake
     * address means nothing on its own, and connecting to it literally would go
     * somewhere the client never asked for.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testTorCacheMiss() throws Throwable {
        SOCKS5Server server = newServer();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] req = {0x03, 5, '2', '5', '5', '.', '1'};
        try {
            invoke(server, "parseAddressType",
                   new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
                   new DataInputStream(new ByteArrayInputStream(req)),
                   Command.CONNECT, new DataOutputStream(baos));
            fail("expected SOCKSException");
        } catch (SOCKSException se) {
            assertTrue(se.getMessage().contains("cache"));
            assertArrayEquals(BAD_ADDRTYPE_REPLY, baos.toByteArray());
        }
    }

    /**
     * <p>An `ipmapping.` property turns a client that sent a literal IPV4 address
     * into the mapped domain, and switches the address type with it so the name is
     * looked up rather than connected as a number.
     *
     * @throws Throwable on reflection or protocol failure
     */
    @Test
    public void testIpv4MappedToDomain() throws Throwable {
        Properties props = new Properties();
        props.setProperty("ipmapping.10.0.0.1", "example.i2p");
        SOCKS5Server server = new SOCKS5Server(I2PAppContext.getGlobalContext(), new Socket(), props);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        invoke(server, "parseAddressType",
               new Class<?>[] {DataInputStream.class, int.class, DataOutputStream.class},
               new DataInputStream(new ByteArrayInputStream(new byte[] {0x01, 10, 0, 0, 1})),
               Command.CONNECT, new DataOutputStream(baos));
        assertEquals("example.i2p", server.connHostName);
        assertEquals(AddressType.DOMAINNAME, server.addressType);
    }
}
