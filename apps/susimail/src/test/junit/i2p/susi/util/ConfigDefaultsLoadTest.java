package i2p.susi.util;

import static org.junit.Assert.*;

import java.io.InputStream;
import java.util.Properties;

import org.junit.Test;

/**
 * <p>Pins how the shipped webmail defaults are read off the classpath.
 *
 * <p>{@code Config.reloadConfiguration()} called {@code getResourceAsStream()} and
 * handed the result straight to {@code Properties.load()}. That returns null for a
 * resource that is not there, and {@code load(null)} throws
 * {@code NullPointerException} - which the surrounding {@code catch (IOException)}
 * never catches, so a webapp packaged without its properties file did not start on
 * empty defaults, it failed every webmail page with a 500 and one error line naming
 * nothing.
 *
 * @since 0.9.72+
 */
public class ConfigDefaultsLoadTest {

    /**
     * <p>JUnit builds one instance per test method; the loader under test is static
     * and holds nothing between methods.
     */
    public ConfigDefaultsLoadTest() {
    }

    /**
     * <p>The resource the webmail ships is found and read, and carries the settings
     * the pages rely on.
     */
    @Test
    public void theShippedDefaultsLoad() {
        Properties props = Config.loadDefaults("/susimail.properties");
        assertNotNull("the shipped defaults must be found on the classpath", props);
        assertEquals("true", props.getProperty("susimail.pop3.leave.on.server"));
    }

    /**
     * <p>A resource that is not there is reported as null, not as an exception out
     * of the caller.
     */
    @Test
    public void aMissingResourceReportsNull() {
        assertNull(Config.loadDefaults("/no-such-webmail.properties"));
    }

    /**
     * <p>The mechanism, kept honest: {@code Properties.load()} really does take the
     * null that {@code getResourceAsStream()} returns and throw something the
     * {@code IOException} handler cannot catch. Without this line the test above
     * would only show that the loader returns null, not what that null used to do.
     */
    @Test
    public void loadingANullStreamThrowsAnUncatchableNullPointer() {
        try {
            new Properties().load((InputStream) null);
            fail("Properties.load(null) was expected to throw");
        } catch (NullPointerException expected) {
            // the defect: not an IOException, so the old catch let it escape
        } catch (java.io.IOException e) {
            fail("the old handler would have caught this instead: " + e);
        }
    }
}
