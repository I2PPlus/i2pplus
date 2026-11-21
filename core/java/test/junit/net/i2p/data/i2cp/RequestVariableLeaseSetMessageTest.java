package net.i2p.data.i2cp;

import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.Lease2;
import net.i2p.data.TunnelId;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class RequestVariableLeaseSetMessageTest {

    @Test
    public void classicLeaseUsesExpectedWireLength() throws Exception {
        RequestVariableLeaseSetMessage msg = new RequestVariableLeaseSetMessage();
        msg.setSessionId(new SessionId(1));

        Lease lease = new Lease();
        lease.setGateway(new Hash(new byte[Hash.HASH_LENGTH]));
        lease.setTunnelId(new TunnelId(1));
        lease.setEndDate(1_000_000L);
        msg.addEndpoint(lease);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        msg.writeMessage(out);

        // 4-byte length + 1-byte type + 2-byte SessionId +
        // 1-byte count + one 44-byte Lease.
        assertEquals(52, out.size());
    }

    @Test
    public void lease2EncodingIsRejected() throws Exception {
        RequestVariableLeaseSetMessage msg = new RequestVariableLeaseSetMessage();
        msg.setSessionId(new SessionId(1));

        Lease2 lease = new Lease2();
        lease.setGateway(new Hash(new byte[Hash.HASH_LENGTH]));
        lease.setTunnelId(new TunnelId(1));
        lease.setEndDate(1_000_000L);
        msg.addEndpoint(lease);

        try {
            msg.writeMessage(new ByteArrayOutputStream());
            fail("Lease2 must not silently produce a short RVLSM payload");
        } catch (I2CPMessageException expected) {
            assertEquals(
                    "Invalid serialized RVLSM length: 43, expected 47 for 1 leases",
                    expected.getMessage());
        }
    }
}
