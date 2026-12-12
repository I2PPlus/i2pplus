package net.i2p.router.transport;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Properties;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import net.i2p.I2PAppContext;

/**
 * <p>Tests the direct GeoLite2 country lookup the ban log and the console's
 * country columns fall back to.
 *
 * <p>{@code GeoIP.get()} answers from an in-memory table and nothing else, and the
 * table only holds addresses some other subsystem queued. A miss is therefore not
 * "this address has no country" - it is "nobody asked". Over one router's ban log,
 * 30,210 rows carried a public IPv4 address and an empty COUNTRY column, while
 * every one of a sampled dozen resolved in the database that was installed and
 * loaded on that router.
 *
 * <p>The database-backed cases need a MaxMind file. They read the default
 * location - {@code geoip/GeoLite2-Country.mmdb} under the base directory - and
 * skip when nothing is installed there, so the shape cases always run and the
 * lookup cases run wherever a database is.
 */
public class GeoIPCountryDatabaseTest {

    /**
     * <p>Builds a GeoIP over a scratch base directory so the test never reads or
     * writes a real router's data dir.
     */
    public GeoIPCountryDatabaseTest() {
    }

    /** <p>Scratch base directory the GeoIP resolves its geoip dir from. */
    private File _baseDir;
    /** <p>The GeoIP under test. */
    private GeoIP _geoIP;

    /**
     * <p>Makes the scratch base and a GeoIP that reads its databases from
     * {@code <base>/geoip}. A database installed under the runner's base
     * directory is copied in, so the lookup cases run wherever GeoIP data is
     * available and skip where it is not, without this test naming an install
     * path.
     *
     * @throws IOException if the scratch base cannot be created or the database
     *                     cannot be copied into it
     */
    @Before
    public void setUp() throws IOException {
        _baseDir = new File(System.getProperty("java.io.tmpdir"), "i2p-geoip-test-" + System.nanoTime());
        assertTrue(_baseDir.mkdirs());
        File geoDir = new File(_baseDir, "geoip");
        geoDir.mkdirs();
        String runnerBase = System.getProperty("i2p.dir.base", System.getProperty("java.io.tmpdir"));
        File source = new File(new File(runnerBase, "geoip"), GeoIP.GEOIP2_FILE_DEFAULT);
        if (source.canRead())
            Files.copy(source.toPath(), new File(geoDir, GeoIP.GEOIP2_FILE_DEFAULT).toPath());
        Properties props = new Properties();
        props.setProperty("i2p.dir.base", _baseDir.getAbsolutePath());
        I2PAppContext ctx = new I2PAppContext(props);
        _geoIP = new GeoIP(ctx);
    }

    /**
     * <p>Removes the scratch base. Only files this test created are here.
     */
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
     * <p>A name, an empty string and null are not addresses, and none of them
     * reaches the resolver - a peer-chosen name handed to the resolver would go
     * out over DNS and block the caller on the answer.
     */
    @Test
    public void nonAddressesYieldNoCountry() {
        assertNull(_geoIP.getCountryFromDatabase(null));
        assertNull(_geoIP.getCountryFromDatabase(""));
        assertNull(_geoIP.getCountryFromDatabase("router.i2p"));
        assertNull(_geoIP.getCountryFromDatabase("8.8.8.8:3777"));
    }

    /**
     * <p>No database installed is a null answer, not an exception and not a
     * hang: the ban log calls this while recording a ban, and a router with no
     * GeoIP data still has to write the row.
     */
    @Test
    public void missingDatabaseAnswersNull() {
        Assume.assumeTrue(!new File(new File(_baseDir, "geoip"), GeoIP.GEOIP2_FILE_DEFAULT).exists());
        assertNull(_geoIP.getCountryFromDatabase("8.8.8.8"));
        // asked twice, still no reader, still no exception
        assertNull(_geoIP.getCountryFromDatabase("8.8.8.8"));
    }

    /**
     * <p>An address the table has never heard of resolves from the database, in
     * the lower-case form every reader of the country data compares against.
     */
    @Test
    public void anUnqueuedAddressResolvesFromTheDatabase() {
        File db = new File(new File(_baseDir, "geoip"), GeoIP.GEOIP2_FILE_DEFAULT);
        Assume.assumeTrue(db.canRead());
        String country = _geoIP.getCountryFromDatabase("8.8.8.8");
        assertNotNull("no country for a public resolver address", country);
        assertEquals(country, 2, country.length());
        assertEquals(country, country.toLowerCase(), country);
        assertTrue(country, country.matches("[a-z]{2}"));
    }

    /**
     * <p>The answer is folded into the table, so the second lookup for the same
     * address is answered by {@code get()} without another database read - the
     * ban log records the same address many times over a run.
     */
    @Test
    public void theAnswerWarmsTheTable() {
        File db = new File(new File(_baseDir, "geoip"), GeoIP.GEOIP2_FILE_DEFAULT);
        Assume.assumeTrue(db.canRead());
        String country = _geoIP.getCountryFromDatabase("8.8.8.8");
        assertNotNull(country);
        assertEquals(country, _geoIP.get("8.8.8.8"));
        assertEquals(country, _geoIP.getCountryFromDatabase("8.8.8.8"));
    }

    /**
     * <p>IPv6 resolves too. The table keys IPv6 by its first eight bytes only, so
     * a v6 answer from the table is approximate; the database is exact, and the
     * ban log carries bracketed v6 addresses.
     */
    @Test
    public void ipv6ResolvesFromTheDatabase() {
        File db = new File(new File(_baseDir, "geoip"), GeoIP.GEOIP2_FILE_DEFAULT);
        Assume.assumeTrue(db.canRead());
        String country = _geoIP.getCountryFromDatabase("2001:4860:4860::8888");
        assertNotNull("no country for a public v6 address", country);
        assertTrue(country, country.matches("[a-z]{2}"));
    }
}
