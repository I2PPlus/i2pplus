package net.i2p.data.i2cp;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.Lease2;
import net.i2p.data.MetaLease;
import net.i2p.data.TunnelId;

/**
 * <p>The wire format of a variable LeaseSet request, and what happens when an
 * endpoint arrives in someone else's encoding.
 * <p>
 * An RVLSM body is fixed-size: two bytes of session id, one count byte, then 44
 * bytes per lease. {@link Lease} writes exactly that, but
 * {@link Lease2} and {@link MetaLease} subclass it and write the 40-byte LS2
 * form, and a lease set stored for an LS2 destination hands back those. Passing
 * one through wrote four bytes fewer per lease than the count declared, and the
 * client read the next lease's gateway as this one's end time - a lease set with
 * garbage in it, on every LS2 request whose leases did not also need extending.
 *
 * @since 0.9.72+
 */
public class RequestVariableLeaseSetMessageTest {

    /** <p>Bytes of a classic lease on the wire: gateway, tunnel id, end time. */
    private static final int CLASSIC_LEASE_BYTES = 44;

    /** <p>Runs the wire-format checks; it holds no state. */
    public RequestVariableLeaseSetMessageTest() {
    }

    /**
     * <p>A digest filled with one byte, so each hash in a test is distinct.
     *
     * @param b the byte to fill the digest with
     * @return a 32-byte hash
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, b);
        return new Hash(data);
    }

    /**
     * <p>A request for session 1 holding the given endpoints.
     *
     * @param leases the endpoints to add
     * @return a request ready to write
     */
    private static RequestVariableLeaseSetMessage requestWith(Lease... leases) {
        RequestVariableLeaseSetMessage msg = new RequestVariableLeaseSetMessage();
        msg.setSessionId(new SessionId(1));
        for (Lease lease : leases) {
            msg.addEndpoint(lease);
        }
        return msg;
    }

    /**
     * <p>A classic lease, with everything set.
     *
     * @param gateway the hop to name
     * @param id the tunnel id at that hop
     * @param end the expiry in ms
     * @return a lease in the classic encoding
     */
    private static Lease lease(Hash gateway, long id, long end) {
        Lease lease = new Lease();
        lease.setGateway(gateway);
        lease.setTunnelId(new TunnelId(id));
        lease.setEndDate(end);
        return lease;
    }

    /**
     * <p>An LS2 lease, whose own encoding is four bytes shorter.
     *
     * @param gateway the hop to name
     * @param id the tunnel id at that hop
     * @param end the expiry in ms
     * @return a lease in the LS2 encoding
     */
    private static Lease2 lease2(Hash gateway, long id, long end) {
        Lease2 lease = new Lease2();
        lease.setGateway(gateway);
        lease.setTunnelId(new TunnelId(id));
        lease.setEndDate(end);
        return lease;
    }

    /**
     * <p>The message on the wire: four bytes of length, one type byte, then the body.
     *
     * @param msg the message to write
     * @return the bytes written
     * @throws I2CPMessageException if the message refuses to encode itself
     * @throws IOException if the scratch stream rejects a write
     */
    private static byte[] wire(I2CPMessage msg) throws I2CPMessageException, IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        msg.writeMessage(out);
        return out.toByteArray();
    }

    /**
     * <p>The declared body length from the first four bytes of a written message.
     *
     * @param wire the message as written
     * @return the body length the frame declares
     */
    private static int declaredLength(byte[] wire) {
        return ((wire[0] & 0xff) << 24) | ((wire[1] & 0xff) << 16) |
               ((wire[2] & 0xff) << 8) | (wire[3] & 0xff);
    }

    /**
     * <p>One classic lease: 2 bytes of session, 1 count byte, 44 bytes of lease.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void classicLeaseBodyIsTheDeclaredLength() throws Exception {
        byte[] out = wire(requestWith(lease(hash((byte) 1), 5, 1_000_000L)));
        assertEquals(47, declaredLength(out));
        assertEquals(52, out.length);
    }

    /**
     * <p>An LS2 lease goes out at the classic length. This is the regression: the
     * body used to come back four bytes short per lease, and the frame still
     * looked well-formed, so nothing downstream noticed.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void lease2EndpointIsWrittenInTheClassicForm() throws Exception {
        byte[] out = wire(requestWith(lease2(hash((byte) 1), 5, 1_000_000L)));
        assertEquals(47, declaredLength(out));
        assertEquals(52, out.length);
    }

    /**
     * <p>What the client actually gets: the same gateway, tunnel id and expiry it
     * was given. A short body shifts every field onto the next lease's bytes, so
     * a length check alone would not catch a mis-ordered encoding.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void lease2EndpointSurvivesTheRoundTrip() throws Exception {
        Hash gateway = hash((byte) 2);
        long end = 1_700_000_000_000L;
        byte[] out = wire(requestWith(lease2(gateway, 7, end)));

        RequestVariableLeaseSetMessage read = new RequestVariableLeaseSetMessage();
        read.readMessage(new ByteArrayInputStream(out));
        assertEquals(1, read.getEndpoints());
        Lease back = read.getEndpoint(0);
        assertEquals(Lease.class, back.getClass());
        assertEquals(gateway, back.getGateway());
        assertEquals(7, back.getTunnelId().getTunnelId());
        assertEquals(end, back.getEndTime());
    }

    /**
     * <p>A millisecond expiry survives the copy. The LS2 encoding stores seconds,
     * so a lease copied field for field keeps the exact expiry, while writing
     * the LS2 bytes and re-reading them would have rounded it.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void millisecondExpirySurvivesTheCopy() throws Exception {
        long end = 1_700_000_000_123L;
        byte[] out = wire(requestWith(lease2(hash((byte) 3), 9, end)));

        RequestVariableLeaseSetMessage read = new RequestVariableLeaseSetMessage();
        read.readMessage(new ByteArrayInputStream(out));
        assertEquals(end, read.getEndpoint(0).getEndTime());
    }

    /**
     * <p>The list holds what went on the wire: the endpoint is the classic form, not
     * the object that was handed in, and the object handed in is untouched.
     */
    @Test
    public void endpointListHoldsTheClassicForm() {
        Lease2 original = lease2(hash((byte) 4), 11, 2_000_000L);
        RequestVariableLeaseSetMessage msg = requestWith(original);
        Lease stored = msg.getEndpoint(0);
        assertEquals(Lease.class, stored.getClass());
        assertNotSame(original, stored);
        assertEquals(original.getGateway(), stored.getGateway());
        assertEquals(original.getTunnelId(), stored.getTunnelId());
        assertEquals(original.getEndTime(), stored.getEndTime());
    }

    /**
     * <p>A classic lease is not copied - the request is the only holder and the
     * bytes are already right - and a meta lease cannot be copied at all, since
     * it has no tunnel id to read.
     */
    @Test
    public void classicAndMetaLeasesArePassedThrough() {
        Lease classic = lease(hash((byte) 5), 13, 3_000_000L);
        assertSame(classic, RequestVariableLeaseSetMessage.classicLease(classic));
        MetaLease meta = new MetaLease();
        assertSame(meta, RequestVariableLeaseSetMessage.classicLease(meta));
    }

    /**
     * <p>A meta lease cannot be expressed in this message, so it is refused rather
     * than written short. Truncating silently is what made the original bug
     * invisible: the frame parsed, and only the lease set was wrong.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void metaLeaseEndpointIsRefusedNotTruncated() throws Exception {
        MetaLease meta = new MetaLease();
        meta.setGateway(hash((byte) 6));
        Lease classic = lease(hash((byte) 7), 15, 4_000_000L);
        RequestVariableLeaseSetMessage msg = requestWith(classic, meta);
        try {
            wire(msg);
            fail("A meta lease has no tunnel id and must not be written as a classic lease");
        } catch (I2CPMessageException expected) {
            // 44 + 40 + 3 header written, against 44 + 44 + 3 declared
            assertEquals("Invalid RVLSM body length -> 87 bytes for 2 leases, " +
                         "expected 91, non-classic endpoint: MetaLease",
                         expected.getMessage());
        }
    }

    /**
     * <p>Mixed endpoints still add up: 2 + 1 + 44 per lease.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void mixedEndpointsKeepTheDeclaredLength() throws Exception {
        byte[] out = wire(requestWith(lease(hash((byte) 8), 17, 5_000_000L),
                                      lease2(hash((byte) 9), 19, 6_000_000L),
                                      lease2(hash((byte) 10), 21, 7_000_000L)));
        assertEquals(2 + 1 + 3 * CLASSIC_LEASE_BYTES, declaredLength(out));
        assertEquals(4 + 1 + declaredLength(out), out.length);
    }

    /** <p>An endpoint that was never given is refused at the list, not at the wire. */
    @Test
    public void nullEndpointIsRejected() {
        try {
            requestWith((Lease) null);
            fail("A null endpoint must not be accepted");
        } catch (IllegalArgumentException expected) {
            // the message has no data to name, as before
        }
    }

    /**
     * <p>The base harness round-trip: a request built here must read back equal to
     * itself, which is what every other message test in this package checks.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void requestSurvivesAWriteAndRead() throws Exception {
        RequestVariableLeaseSetMessage msg = requestWith(lease(hash((byte) 11), 23, 8_000_000L),
                                                         lease2(hash((byte) 12), 25, 9_000_000L));
        byte[] out = wire(msg);
        RequestVariableLeaseSetMessage read = new RequestVariableLeaseSetMessage();
        read.readMessage(new ByteArrayInputStream(out));
        assertEquals(msg.getEndpoints(), read.getEndpoints());
        for (int i = 0; i < msg.getEndpoints(); i++) {
            assertEquals(msg.getEndpoint(i), read.getEndpoint(i));
        }
    }

    /**
     * <p>A request with no endpoints writes the two-byte header and the zero count.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void emptyRequestWritesZeroEndpoints() throws Exception {
        byte[] out = wire(requestWith());
        assertEquals(3, declaredLength(out));
        // 4 length bytes, 1 type byte, 2 session bytes, then the count
        assertEquals(0, out[7]);
    }

    /**
     * <p>Reading a body that names more leases than it holds fails cleanly.
     *
     * @throws Exception if the request cannot be written or read back
     */
    @Test
    public void shortBodyIsRejectedOnRead() throws Exception {
        byte[] out = wire(requestWith(lease(hash((byte) 13), 27, 10_000_000L)));
        byte[] truncated = Arrays.copyOf(out, out.length - 10);
        try {
            new RequestVariableLeaseSetMessage().readMessage(new ByteArrayInputStream(truncated));
            fail("A body short of its count must not read as a lease set");
        } catch (I2CPMessageException | IOException expected) {
            // the client refuses the frame rather than building a broken lease set
        }
    }
}
