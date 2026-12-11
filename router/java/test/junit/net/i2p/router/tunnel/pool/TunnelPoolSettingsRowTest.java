package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.router.TunnelPoolSettings;

/**
 * <p>The settings-change row. A client re-sending its tunnel config is routine, and
 * the row used to append the whole {@link TunnelPoolSettings} dump - a dozen
 * lines of I2CP options including the destination's aliases, which for a torrent
 * are its file names. These tests pin the two-line summary and the rule that a
 * write moving nothing a build reads says nothing at INFO.
 */
public class TunnelPoolSettingsRowTest {

    private static TunnelPoolSettings outbound(int quantity, int length, int variance) {
        TunnelPoolSettings s = new TunnelPoolSettings(new Hash(new byte[32]), false);
        s.setQuantity(quantity);
        s.setLength(length);
        s.setLengthVariance(variance);
        return s;
    }

    /**
     * <p>The summary names the four values that decide what gets built, as one
     * continuation bullet, and carries none of the I2CP property dump.
     */
    @Test
    public void testSummaryNamesOnlyWhatABuildReads() {
        String line = TunnelPool.settingsSummary(outbound(2, 2, 1));
        assertTrue("[" + line + "]", line.startsWith("\n* "));
        assertTrue("[" + line + "]", line.contains("Tunnels: 2"));
        assertTrue("[" + line + "]", line.contains("Length: 2 +/- 1"));
        assertTrue("[" + line + "]", line.contains("Zero hop: never"));
        assertTrue("[" + line + "]", line.contains("Priority: "));
        // the dump this replaced
        assertFalse("[" + line + "]", line.contains("poolMembers"));
        assertFalse("[" + line + "]", line.contains("quantity ="));
        assertFalse("[" + line + "]", line.contains("nickname"));
    }

    /**
     * <p>A pool configured to zero hops says so in words that say what is enabled,
     * not a tick or an int.
     */
    @Test
    public void testSummaryStatesZeroHopAsASetting() {
        TunnelPoolSettings zero = outbound(1, 0, 0);
        assertTrue(zero.isZeroHop());
        assertTrue("[" + TunnelPool.settingsSummary(zero) + ']',
                   TunnelPool.settingsSummary(zero).contains("Zero hop: allowed"));
    }

    /**
     * <p>A re-send that moves nothing a build reads produces no INFO row at all.
     * This is the volume fix: the same config arrives again on every torrent a
     * client starts.
     */
    @Test
    public void testNoChangeNoRow() {
        TunnelPoolSettings same = outbound(2, 2, 1);
        assertEquals("", TunnelPool.settingsChanges(outbound(2, 2, 1), same));
        // a different destination alias is not a build change
        TunnelPoolSettings a = outbound(2, 2, 1);
        TunnelPoolSettings b = outbound(2, 2, 1);
        b.setAliasOf(new Hash(new byte[32]));
        assertEquals("", TunnelPool.settingsChanges(a, b));
    }

    /**
     * <p>A changed value is reported as old -> new, the house form for an outcome,
     * so the row says what the client asked for rather than what its config
     * happens to contain.
     */
    @Test
    public void testQuantityChangeIsReportedAsATransition() {
        String changes = TunnelPool.settingsChanges(outbound(2, 2, 1), outbound(3, 2, 1));
        assertEquals("\n* Tunnels: 2 -> 3", changes);
    }

    /**
     * <p>Length and its variance are one setting - a pool's length is only ever
     * known as a range - so they change on one segment, not two.
     */
    @Test
    public void testLengthAndVarianceChangeOnOneSegment() {
        assertEquals("\n* Length: 2 +/- 1 -> 3 +/- 0",
                     TunnelPool.settingsChanges(outbound(2, 2, 1), outbound(2, 3, 0)));
        assertEquals("\n* Length: 2 +/- 1 -> 2 +/- 0",
                     TunnelPool.settingsChanges(outbound(2, 2, 1), outbound(2, 2, 0)));
    }

    /**
     * <p>Going zero-hop is the change most likely to matter to a pool's anonymity,
     * and it is reported in the same words the summary uses.
     */
    @Test
    public void testZeroHopFlipIsReported() {
        String toZero = TunnelPool.settingsChanges(outbound(2, 2, 1), outbound(2, 0, 0));
        assertTrue("[" + toZero + "]", toZero.contains("Zero hop: never -> allowed"));
        // the length moved with it, and that is reported too
        assertTrue("[" + toZero + "]", toZero.contains("Length: 2 +/- 1 -> 0 +/- 0"));
        String offZero = TunnelPool.settingsChanges(outbound(2, 0, 0), outbound(2, 2, 1));
        assertTrue("[" + offZero + "]", offZero.contains("Zero hop: allowed -> never"));
    }

    /**
     * <p>A pool that changes direction is a different pool, and the row says so.
     */
    @Test
    public void testDirectionFlipIsReported() {
        TunnelPoolSettings out = outbound(2, 2, 1);
        TunnelPoolSettings in = new TunnelPoolSettings(new Hash(new byte[32]), true);
        in.setQuantity(2);
        in.setLength(2);
        in.setLengthVariance(1);
        assertEquals("\n* Direction: outbound -> inbound",
                     TunnelPool.settingsChanges(out, in));
    }

    /**
     * <p>Several changes ride one row, separated the house way, and the row stays
     * inside the log's width even when every build-deciding setting moved at
     * once.
     */
    @Test
    public void testEveryChangeFitsOneRow() {
        TunnelPoolSettings prior = outbound(2, 2, 1);
        TunnelPoolSettings now = new TunnelPoolSettings(new Hash(new byte[32]), true);
        now.setQuantity(4);
        now.setLength(0);
        now.setLengthVariance(0);
        String changes = TunnelPool.settingsChanges(prior, now);
        assertTrue("[" + changes + "]", changes.contains("Tunnels: 2 -> 4"));
        assertTrue("[" + changes + "]", changes.contains("Length: 2 +/- 1 -> 0 +/- 0"));
        assertTrue("[" + changes + "]", changes.contains("Zero hop: never -> allowed"));
        assertTrue("[" + changes + "]",
                   changes.contains("Direction: outbound -> inbound"));
        for (String seg : changes.split("\n")) {
            assertTrue("[" + seg.length() + " " + seg + "]", seg.length() <= 100);
        }
        // segments are separated, never run together
        assertTrue("[" + changes + "]", changes.contains(" * "));
        assertFalse("[" + changes + "]", changes.contains("**"));
    }

    /**
     * <p>An exploratory pool carries a different message priority from a client
     * pool, so a flip in kind shows up as a priority change rather than going
     * unreported.
     */
    @Test
    public void testExploratoryFlipShowsAsAPriorityChange() {
        TunnelPoolSettings client = outbound(2, 2, 1);
        // an exploratory pool is one with no destination, and it carries a
        // different message priority from a client pool
        TunnelPoolSettings expl = new TunnelPoolSettings((Hash) null, false);
        expl.setQuantity(2);
        expl.setLength(2);
        expl.setLengthVariance(1);
        String changes = TunnelPool.settingsChanges(client, expl);
        assertTrue("[" + changes + "]", changes.contains("Priority: 0 -> 30"));
    }
}
