package net.i2p.router;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * <p>The one ban logger every subsystem records through. The singleton was a plain
 * static field read outside the lock that writes it, so a thread could take the
 * reference before the writer, the log file and the context sitting inside it had
 * been published, and shutdown() locked a monitor it had just created whenever no
 * instance had won the initialization yet - which excludes nobody.
 *
 * @since 0.9.72+
 */
public class BanLoggerSingletonTest {

    /** <p>Context the logger is asked for.</p> */
    private static RouterContext _ctx;

    /** <p>Builds the context, skipping the class when none can be created. */
    @BeforeClass
    public static void setUpClass() {
        _ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", _ctx != null);
    }

    /** <p>Runs the cases; the state under test is the class's own. */
    public BanLoggerSingletonTest() {}

    /**
     * <p>Every caller gets the same logger, however many ask at once, and
     * {@code getInstance()} reports that same instance.
     *
     * @throws Exception if a worker fails to answer in time
     */
    @Test
    public void testOneInstanceUnderConcurrentGet() throws Exception {
        final CyclicBarrier barrier = new CyclicBarrier(8);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<BanLogger>> futures = new ArrayList<Future<BanLogger>>(8);
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(new Callable<BanLogger>() {
                    @Override
                    public BanLogger call() throws Exception {
                        barrier.await(10, TimeUnit.SECONDS);
                        return BanLogger.get(_ctx);
                    }
                }));
            }
            BanLogger first = null;
            for (Future<BanLogger> f : futures) {
                BanLogger bl = f.get(30, TimeUnit.SECONDS);
                assertNotNull("a caller was given no logger", bl);
                if (first == null) {
                    first = bl;
                }
                assertSame("two ban loggers in one router", first, bl);
            }
            assertSame("getInstance() is not the instance get() returned", first, BanLogger.getInstance());
        } finally {
            pool.shutdownNow();
        }
    }
}
