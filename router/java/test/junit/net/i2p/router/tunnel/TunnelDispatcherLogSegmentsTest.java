package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelDataMessage;

import org.junit.Test;

/**
 * <p>The fragments a dropped transit message is built from: how far a message's
 * expiration sits from now, what the message and our role in the tunnel are
 * called in plain words, and the throttle factor that produced the drop. All
 * of it is printed only when a message is already being thrown away, and all
 * of it used to print a number the reader had to interpret - an expiration
 * difference that is negative whenever the message expired, a message type and
 * a tunnel role printed as codes, and a percentage that was the throttle knob
 * on one path and one minus the same knob on the other.
 *
 * @since 0.9.72+
 */
public class TunnelDispatcherLogSegmentsTest {

    /**
     * <p>Runs the cases; each calls a static helper directly, so there is no
     * dispatcher or router context to build.
     */
    public TunnelDispatcherLogSegmentsTest() {}

    /** <p>One minute, to build values above the sub-second threshold. */
    private static final long MINUTE = 60 * 1000L;

    /**
     * <p>A future expiration is reported as a countdown, and a past one as an age,
     * never as a signed difference the reader has to subtract.
     */
    @Test
    public void testExpirationDeltaIsProseNotASign() {
        long now = 1_700_000_000_000L;
        assertEquals("expires in 45s", TunnelDispatcher.expirationDelta(now + 45 * 1000L, now));
        assertEquals("expired 45s ago", TunnelDispatcher.expirationDelta(now - 45 * 1000L, now));
        assertEquals("expires in 0ms", TunnelDispatcher.expirationDelta(now, now));
    }

    /**
     * <p>The unit comes from the house formatter, so the wording carries no unit
     * of its own and a sub-second value is not rounded away to nothing.
     */
    @Test
    public void testExpirationDeltaUsesTheHouseDurationUnits() {
        long now = 1_700_000_000_000L;
        assertEquals("expired 900ms ago", TunnelDispatcher.expirationDelta(now - 900L, now));
        assertEquals("expires in 120s", TunnelDispatcher.expirationDelta(now + 2 * MINUTE, now));
        assertEquals("expired 3m ago", TunnelDispatcher.expirationDelta(now - 3 * MINUTE, now));
        String past = TunnelDispatcher.expirationDelta(now - 3 * MINUTE, now);
        assertFalse("no signed duration: " + past, past.contains("-"));
        assertTrue("no bare number: " + past, past.matches("expired \\d+[a-z]+ ago"));
    }

    /**
     * <p>The throttle factor is printed as the percentage the Tuner sets it in,
     * the same way on both drop paths.
     */
    @Test
    public void testThrottleFactorIsTheTunedPercentage() {
        assertEquals(" * Throttle factor: 95%", TunnelDispatcher.throttleFactorSegment(0.95f));
        assertEquals(" * Throttle factor: 50%", TunnelDispatcher.throttleFactorSegment(0.5f));
        assertEquals(" * Throttle factor: 100%", TunnelDispatcher.throttleFactorSegment(1.0f));
        assertEquals(" * Throttle factor: 0%", TunnelDispatcher.throttleFactorSegment(0f));
    }

    /**
     * <p>A dropped message is named, with the number kept beside it because that
     * is what the wire and the stat names use.
     */
    @Test
    public void testMessageTypeIsNamedNotJustNumbered() {
        assertEquals("TunnelData", I2NPMessage.typeName(TunnelDataMessage.MESSAGE_TYPE));
        assertEquals("DatabaseLookup", I2NPMessage.typeName(DatabaseLookupMessage.MESSAGE_TYPE));
        assertEquals("Unknown", I2NPMessage.typeName(-1));
        assertEquals("Unknown", I2NPMessage.typeName(42));
    }

    /**
     * <p>Our role in the tunnel is spelled out - the enum shorthand reads as
     * jargon mid-sentence, and a reader cannot tell IBGW from OBEP at a glance.
     */
    @Test
    public void testRolesAreSpelledOut() {
        assertEquals("inbound gateway", TunnelDispatcher.Location.IBGW.describe());
        assertEquals("transit hop", TunnelDispatcher.Location.PARTICIPANT.describe());
        assertEquals("outbound endpoint", TunnelDispatcher.Location.OBEP.describe());
    }

    /**
     * <p>Every drop path reports the same facts in the same order, so the two
     * limits and the two directions differ only in the line above them.
     */
    @Test
    public void testDropSegmentsAreTheSameShapeOnEveryDropPath() {
        String seg = TunnelDispatcher.dropSegments(TunnelDispatcher.Location.OBEP,
                                                   TunnelDataMessage.MESSAGE_TYPE, 1033, 0.95f);
        assertEquals("\n* Role: outbound endpoint * Type: TunnelData (18) * Length: 1033 bytes" +
                     " * Throttle factor: 95%", seg);
        assertFalse("no enum shorthand: " + seg, seg.contains("OBEP"));
        for (TunnelDispatcher.Location loc : TunnelDispatcher.Location.values()) {
            String s = TunnelDispatcher.dropSegments(loc, 42, 0, 0f);
            assertTrue("type 42 named in: " + s, s.contains("Type: Unknown (42)"));
            assertTrue("role spelled out in: " + s, s.startsWith("\n* Role: "));
        }
    }
}
