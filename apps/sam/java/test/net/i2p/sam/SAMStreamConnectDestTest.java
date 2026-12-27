package net.i2p.sam;

import static org.junit.Assert.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.DataFormatException;
import net.i2p.data.Destination;

/**
 * <p>Pins how a SAM stream connect resolves the destination it is dialing, for
 * every SAM version, since v1, v2 and v3 all reach the same helper.
 *
 * <p>A .b32.i2p address used to go through the router's naming service, so the
 * router fetched the leaseset over its own tunnels and cached it in its own
 * netdb: a destination reachable only over the client's tunnels failed on v1
 * and v2 while working on v3, the router was told which name the client was
 * dialing, and the client could not reuse the leaseset. The lookup now runs on
 * the session that is connecting. A hostname or a full base64 destination is
 * not a leaseset name at all, so it still goes to the naming service and the
 * session is never consulted.
 *
 * <p>The failure text is pinned too: a SAM client matches the message of a
 * failed connect, so all three versions report the same two sentences.
 *
 * @since 0.9.72+
 */
public class SAMStreamConnectDestTest {

    /** <p>A base32 address, the form that names no leases of its own. */
    private static final String B32 =
            "eeeqielburnzxcoxkfbduenhtzdcui2yhpnnwzhcgnk4engjqbjtvi.b32.i2p";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the fake session is built per test, so nothing is shared.
     */
    public SAMStreamConnectDestTest() {}

    /**
     * <p>An I2PSession that records the address it was asked for and answers
     * with the given destination or exception. Only lookupDest() matters here, so
     * every other method of the interface returns its default.
     *
     * @param rv the destination to hand back, null for "no leaseset"
     * @param failure the exception to throw instead, null to answer normally
     * @param asked set to the address the session was asked for, if any
     * @return a session proxy for the helper to look through
     */
    private static I2PSession fakeSession(Destination rv, I2PSessionException failure,
                                          AtomicReference<String> asked) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "lookupDest":
                    asked.set(String.valueOf(args[0]));
                    if (failure != null) {throw failure;}
                    return rv;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "fake session";
                default:
                    return null;
            }
        };
        return (I2PSession) Proxy.newProxyInstance(I2PSession.class.getClassLoader(),
                                                   new Class<?>[] {I2PSession.class}, handler);
    }

    /**
     * <p>A base32 address is resolved by the connecting session, not by the
     * router, so the leaseset arrives over the client's tunnels and lands in
     * the client's netdb.
     */
    @Test
    public void testBase32IsResolvedByTheSession() throws DataFormatException {
        Destination dest = new Destination();
        AtomicReference<String> asked = new AtomicReference<>();
        Destination rv = SAMStreamSession.destForConnect(fakeSession(dest, null, asked), B32);
        assertSame(dest, rv);
        assertEquals(B32, asked.get());
    }

    /**
     * <p>An address with no leaseset fails with the text a SAM client matches,
     * naming the address it could not resolve.
     */
    @Test
    public void testMissingLeaseSetIsNamed() {
        AtomicReference<String> asked = new AtomicReference<>();
        try {
            SAMStreamSession.destForConnect(fakeSession(null, null, asked), B32);
            fail("An address with no leaseset must not connect");
        } catch (DataFormatException dfe) {
            assertEquals(SAMUtils.LEASESET_NOT_FOUND + B32, dfe.getMessage());
        }
    }

    /**
     * <p>A lookup that does not complete is a different failure from one that
     * finds nothing, and the session's reason stays attached as the cause.
     */
    @Test
    public void testFailedLookupKeepsItsCause() {
        I2PSessionException failure = new I2PSessionException("session closed");
        AtomicReference<String> asked = new AtomicReference<>();
        try {
            SAMStreamSession.destForConnect(fakeSession(null, failure, asked), B32);
            fail("A lookup that did not complete must not connect");
        } catch (DataFormatException dfe) {
            assertEquals(SAMUtils.LEASESET_LOOKUP_FAILED + B32, dfe.getMessage());
            assertSame(failure, dfe.getCause());
        }
    }

    /**
     * <p>A hostname names no leaseset, so it goes to the naming service and the
     * session is never asked - the lookup would only delay the same failure.
     */
    @Test
    public void testHostnameDoesNotTouchTheSession() {
        AtomicReference<String> asked = new AtomicReference<>();
        try {
            SAMStreamSession.destForConnect(fakeSession(new Destination(), null, asked),
                                            "nosuchhost.invalid");
            fail("An unknown hostname must not connect");
        } catch (DataFormatException dfe) {
            assertNull(asked.get());
            assertEquals("Hostname not found: nosuchhost.invalid", dfe.getMessage());
        }
    }
}
