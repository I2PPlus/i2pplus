package net.i2p.data;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.Date;

/**
 * <p>Test harness for loading / storing Lease objects.
 *
 */
public class LeaseTest extends StructureTest {

    @Override
    public DataStructure createDataStructure() throws DataFormatException {
        Lease lease = new Lease();
        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        lease.setGateway(new Hash(h));
        StructureTest tst = new TunnelIdTest();
        lease.setTunnelId((TunnelId) tst.createDataStructure());

        return lease;
    }

    @Override
    public DataStructure createStructureToRead() {
        return new Lease();
    }

    @Test
    public void testExpiration() throws Exception {
        Lease lease = new Lease();
        assertTrue(lease.isExpired());

        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        lease.setGateway(new Hash(h));
        StructureTest tst = new TunnelIdTest();
        lease.setTunnelId((TunnelId) tst.createDataStructure());

        assertTrue(lease.isExpired());
    }

    @Test
    public void failsWriteWithNullTunnelId() throws Exception {
        Lease lease = new Lease();
        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        lease.setGateway(new Hash(h));
        lease.setTunnelId(null);

        try {
            lease.writeBytes(new ByteArrayOutputStream());
            fail("exception not thrown");
        } catch (DataFormatException expected) {
            assertEquals("Not enough data to write out a Lease", expected.getMessage());
        }
    }

    @Test
    public void failsWriteWithNullGateway() throws Exception {
        Lease lease = new Lease();
        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        lease.setGateway(null);
        StructureTest tst = new TunnelIdTest();
        lease.setTunnelId((TunnelId) tst.createDataStructure());

        try {
            lease.writeBytes(new ByteArrayOutputStream());
            fail("exception not thrown");
        } catch (DataFormatException expected) {
            assertEquals("Not enough data to write out a Lease", expected.getMessage());
        }
    }

    @Test
    public void testNullEquals() throws Exception {
        Lease lease = new Lease();
        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        lease.setGateway(new Hash(h));
        lease.setTunnelId(null);
        assertFalse(lease.equals(null));
    }

    /**
     * <p>The log form brackets only the gateway. The console log viewer linkifies a
     * bracketed token, so a bracketed tunnel ID reads as a broken link and hides
     * the hash that belongs there, and the gateway has to stay the six-character
     * Base64 a router is printed as - an eight-character Base32 token resolves as
     * a lease set, not a router.
     */
    @Test
    public void logFormBracketsOnlyTheGateway() {
        Lease lease = new Lease();
        lease.setEndDate(new Date(1000 * 60 * 2));
        byte[] h = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < h.length; i++) {
            h[i] = (byte) i;
        }
        Hash gw = new Hash(h);
        lease.setGateway(gw);
        lease.setTunnelId(new TunnelId(2984416034L));

        String s = lease.toString();
        assertTrue(s, s.startsWith("\n* Gateway: [" + gw.toShortBase64() + "]"));
        assertTrue(s, s.contains(" * TunnelID: 2984416034"));
        assertFalse(s, s.contains("[TunnelID"));
        assertEquals("only the gateway is bracketed: " + s, 1, s.chars().filter(c -> c == '[').count());
    }
}
