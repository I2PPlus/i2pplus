package net.i2p.router.crypto.ratchet;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import net.i2p.crypto.EncType;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The ECIES engine's key factories stay stopped once the router has shut them
 * down, so a late caller cannot restart a thread the router is trying to stop.
 */
public class ECIESShutdownLatchTest {

    /**
     * <p>Runs the ECIES shutdown-latch cases; JUnit instantiates one of these
     * per test.
     */
    public ECIESShutdownLatchTest() {}

    /** <p>Context the engine is built against. */
    private RouterContext _ctx;
    /** <p>Engine under test, one per test method. */
    private ECIESAEADEngine _engine;

    /**
     * <p>Builds a fresh engine so each case sees an unshut-down one.
     */
    @Before
    public void setUp() {
        _ctx = new RouterContext(null);
        _engine = new ECIESAEADEngine(_ctx);
    }

    /**
     * <p>Stops the key factory threads a case may have started, so the suite
     * exits.
     */
    @After
    public void tearDown() {
        _engine.shutdown();
    }

    /**
     * startup() starts the ElGamal precalc thread, and it is alive before
     * shutdown() stops it.
     */
    @Test
    public void testStartupStartsTheFactory() {
        _engine.startup();
        assertTrue(_engine.isRunning());
        _engine.shutdown();
        assertFalse(_engine.isRunning());
    }

    /**
     * The engine cannot be restarted after shutdown(), so a late startup()
     * leaves the precalc thread stopped instead of starting it again.
     */
    @Test
    public void testStartupAfterShutdownIsIgnored() {
        _engine.startup();
        _engine.shutdown();
        _engine.startup();
        assertFalse(_engine.isRunning());
    }

    /**
     * shutdown() is idempotent, and the shutdown latch stays set through the
     * repeated calls.
     */
    @Test
    public void testShutdownIsIdempotent() {
        _engine.startup();
        _engine.shutdown();
        _engine.shutdown();
        assertFalse(_engine.isRunning());
    }

    /**
     * Before shutdown() the threaded ML-KEM factory is created on demand; after
     * it, the same call hands back the shared non-threaded factory rather than
     * starting a thread that would only be stopped again.
     */
    @Test
    public void testHybridFactoryAfterShutdownIsNotThreaded() {
        Object before = _engine.getHybridKeyFactory(EncType.MLKEM768_X25519);
        _engine.shutdown();
        Object after = _engine.getHybridKeyFactory(EncType.MLKEM768_X25519);
        assertNotSame(before, after);
        assertSame(net.i2p.router.crypto.pqc.MLKEM.MLKEM768KeyFactory, after);
    }
}
