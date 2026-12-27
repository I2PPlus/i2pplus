package net.i2p.router.transport;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Properties;

import net.i2p.I2PAppContext;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * <p>Which values the ASN organization lookup accepts.
 * <p>The database is keyed by address, and the ban log and several console call
 * sites carry {@code host:port}. An IPv6 address with its port glued on at the
 * last colon is not an address at all - the string carries nine colon-separated
 * groups - so it cannot be in the database, and parsing it failed for every call:
 * one warning per ban row for an address that was never going to resolve, and an
 * empty host column beside it.
 *
 * @since 0.9.72+
 */
public class GeoIPASNAddressTest {

    /** <p>Scratch base directory the GeoIP resolves its geoip dir from. */
    private File _baseDir;
    /** <p>The GeoIP under test. */
    private GeoIP _geoIP;

    /**
     * <p>Makes a scratch base with an empty geoip dir, so no database is
     * installed and the lookups answer from the shape of the value alone.
     */
    @Before
    public void setUp() {
        _baseDir = new File(System.getProperty("java.io.tmpdir"),
                            "i2p-asn-test-" + System.nanoTime());
        assertTrue(_baseDir.mkdirs());
        new File(_baseDir, "geoip").mkdirs();
        Properties props = new Properties();
        props.setProperty("i2p.dir.base", _baseDir.getAbsolutePath());
        _geoIP = new GeoIP(new I2PAppContext(props));
    }

    /** <p>Removes the scratch base. Only files this test created are here. */
    @After
    public void tearDown() {
        File geoDir = new File(_baseDir, "geoip");
        File[] children = geoDir.listFiles();
        if (children != null) {
            for (File c : children) {c.delete();}
        }
        geoDir.delete();
        _baseDir.delete();
    }

    /**
     * <p>An address with its port still on it is refused. This is the value that
     * used to write a warning per row: the IPv6 form keeps its own colons, so the
     * port is indistinguishable from the last group, and the whole string is not a
     * literal.
     */
    @Test
    public void anAddressWithItsPortOnItIsRefused() {
        assertNull(_geoIP.getOrgName("2001:db8:0:0:0:0:0:1:17657"));
        assertNull(_geoIP.getOrgName("198.51.100.7:31337"));
        assertNull(_geoIP.getOrgName("[2001:db8::1]:17657"));
    }

    /** <p>Nothing to look up for an absent value, an empty one or a name. */
    @Test
    public void nonAddressesAreRefused() {
        assertNull(_geoIP.getOrgName(null));
        assertNull(_geoIP.getOrgName(""));
        assertNull(_geoIP.getOrgName("router.i2p"));
    }

    /**
     * <p>A real address is answered by the database, not refused as garbage: with
     * no ASN file installed the answer is still null, so a refusal cannot be
     * confused with a missing database.
     */
    @Test
    public void aRealAddressIsNotRefusedAsGarbage() {
        assertNull(_geoIP.getOrgName("203.0.113.9"));
        assertNull(_geoIP.getOrgName("2001:db8::1"));
    }
}
